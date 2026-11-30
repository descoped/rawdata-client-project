package rawdata

import (
	"fmt"
	"math"
)

// The protobuf wire format of the bridge protocol (rawdata_bridge.proto): varints and length-delimited fields, which
// is all the protocol uses. codec_test.go checks it against Google's protobuf and the .proto.

// Request: id = 1, then the call's field.
const (
	requestID       = 1
	callOpen        = 2
	callClose       = 3
	callProducer    = 4
	callPublish     = 5
	callCursor      = 6
	callConsumer    = 7
	callReceive     = 8
	callSeek        = 9
	callCloseHandle = 10
	callLastMessage = 11
	callFlush       = 12
	callKeys        = 13
	callGet         = 14
	callPut         = 15
	callRemove      = 16
)

// Response: id = 1, then the result's field.
const (
	responseID     = 1
	resultOk       = 2
	resultHandle   = 3
	resultMessages = 4
	resultKeys     = 5
	resultValue    = 6
	resultError    = 7
	resultOpened   = 8
)

func appendVarint(out []byte, value uint64) []byte {
	for value > 0x7f {
		out = append(out, byte(value)|0x80)
		value >>= 7
	}
	return append(out, byte(value))
}

// writer writes one message. Numbers equal to 0 and false are left out, as proto3 leaves out a default; bytes and
// strings are written whenever they are given (the *Opt methods), so that an optional field keeps its presence.
type writer struct {
	buf []byte
}

func (w *writer) tag(field int, wireType int) {
	w.buf = appendVarint(w.buf, uint64(field)<<3|uint64(wireType))
}

func (w *writer) uint(field int, value uint64) *writer {
	if value != 0 {
		w.tag(field, 0)
		w.buf = appendVarint(w.buf, value)
	}
	return w
}

func (w *writer) int(field int, value int64) *writer {
	return w.uint(field, uint64(value))
}

func (w *writer) bool(field int, value bool) *writer {
	if value {
		return w.uint(field, 1)
	}
	return w
}

func (w *writer) bytes(field int, value []byte) *writer {
	w.tag(field, 2)
	w.buf = appendVarint(w.buf, uint64(len(value)))
	w.buf = append(w.buf, value...)
	return w
}

func (w *writer) string(field int, value string) *writer {
	w.tag(field, 2)
	w.buf = appendVarint(w.buf, uint64(len(value)))
	w.buf = append(w.buf, value...)
	return w
}

func (w *writer) message(field int, message *writer) *writer {
	return w.bytes(field, message.buf)
}

// field is one field of a message: a varint, or the bytes of a length-delimited field.
type field struct {
	number  int
	varint  uint64
	data    []byte
	isBytes bool
}

func readVarint(data []byte, offset int) (uint64, int, error) {
	var value uint64
	for shift := uint(0); shift < 70; shift += 7 {
		if offset >= len(data) {
			return 0, 0, protocolError("A varint ends past the end of its message")
		}
		b := data[offset]
		offset++
		value |= uint64(b&0x7f) << shift
		if b < 0x80 {
			return value, offset, nil
		}
	}
	return 0, 0, protocolError("A varint of more than ten bytes")
}

// fields reads the fields of a message; fixed-size fields, which the protocol does not use, are skipped.
func fields(data []byte) ([]field, error) {
	var out []field
	for offset := 0; offset < len(data); {
		key, next, err := readVarint(data, offset)
		if err != nil {
			return nil, err
		}
		offset = next
		number := int(key >> 3)
		if number == 0 || key>>3 > math.MaxInt32 {
			return nil, protocolError(fmt.Sprintf("Field number %d", key>>3))
		}
		switch key & 7 {
		case 0:
			value, next, err := readVarint(data, offset)
			if err != nil {
				return nil, err
			}
			offset = next
			out = append(out, field{number: number, varint: value})
		case 2:
			length, next, err := readVarint(data, offset)
			if err != nil {
				return nil, err
			}
			if length > uint64(len(data)-next) {
				return nil, protocolError("A field ends past the end of its message")
			}
			end := next + int(length)
			out = append(out, field{number: number, data: data[next:end], isBytes: true})
			offset = end
		case 1:
			offset += 8
		case 5:
			offset += 4
		default:
			return nil, protocolError(fmt.Sprintf("Wire type %d", key&7))
		}
		if offset > len(data) {
			return nil, protocolError("A field ends past the end of its message")
		}
	}
	return out, nil
}
