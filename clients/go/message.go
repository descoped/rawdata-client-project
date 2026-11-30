package rawdata

import (
	"bytes"
	"encoding/hex"
	"fmt"
	"strings"
)

// ID is a message id: a UUIDv7, 16 bytes big endian, laid out as PostgreSQL 18's uuidv7(). Ids order as unsigned
// bytes, as the Java API's RawdataIds.ORDER does: [ID.Compare] is that order.
type ID [16]byte

// ParseID parses the hyphenated form, such as 0190f5a2-7c1e-7d3a-9f00-0123456789ab.
func ParseID(text string) (ID, error) {
	var id ID
	if len(text) != 36 || text[8] != '-' || text[13] != '-' || text[18] != '-' || text[23] != '-' {
		return id, newError(InvalidArgument, "Not a UUID: "+text)
	}
	if _, err := hex.Decode(id[:], []byte(strings.ReplaceAll(text, "-", ""))); err != nil {
		return id, newError(InvalidArgument, "Not a UUID: "+text)
	}
	return id, nil
}

// String is the hyphenated form, in lowercase.
func (id ID) String() string {
	h := hex.EncodeToString(id[:])
	return fmt.Sprintf("%s-%s-%s-%s-%s", h[0:8], h[8:12], h[12:16], h[16:20], h[20:])
}

// Compare orders ids unsigned: -1, 0 or 1.
func (id ID) Compare(other ID) int {
	return bytes.Compare(id[:], other[:])
}

// TimestampMillis is the Unix time in milliseconds of a UUIDv7 id: its first 48 bits.
func (id ID) TimestampMillis() int64 {
	var t int64
	for _, b := range id[:6] {
		t = t<<8 | int64(b)
	}
	return t
}

// BeginningOf is the lowest UUIDv7 id of a millisecond: every id given at or after it orders at or after it.
func BeginningOf(timestampMillis int64) ID {
	var id ID
	for i := 5; i >= 0; i-- {
		id[i] = byte(timestampMillis)
		timestampMillis >>= 8
	}
	id[6] = 0x70 // version 7
	id[8] = 0x80 // variant
	return id
}

// Message is a message of a topic: a position, its data as named binary contents, and an id (given by the provider
// if none is), an ordering group and a sequence number.
type Message struct {
	ID             *ID // nil to publish: the provider gives one
	OrderingGroup  *string
	SequenceNumber int64
	Position       string
	Data           map[string][]byte
}

func (m *Message) encode() *writer {
	w := &writer{}
	if m.ID != nil {
		w.bytes(1, m.ID[:])
	}
	if m.OrderingGroup != nil {
		w.string(2, *m.OrderingGroup)
	}
	w.int(3, m.SequenceNumber).string(4, m.Position)
	for key, value := range m.Data {
		w.message(5, (&writer{}).string(1, key).bytes(2, value))
	}
	return w
}

func decodeMessage(data []byte) (Message, error) {
	var m Message
	all, err := fields(data)
	if err != nil {
		return m, err
	}
	m.Data = map[string][]byte{}
	for _, f := range all {
		switch {
		case f.number == 1 && f.isBytes && len(f.data) > 0:
			if len(f.data) != 16 {
				return m, protocolError(fmt.Sprintf("An id of %d bytes", len(f.data)))
			}
			id := ID(f.data)
			m.ID = &id
		case f.number == 2 && f.isBytes:
			group := string(f.data)
			m.OrderingGroup = &group
		case f.number == 3 && !f.isBytes:
			m.SequenceNumber = int64(f.varint)
		case f.number == 4 && f.isBytes:
			m.Position = string(f.data)
		case f.number == 5 && f.isBytes:
			entry, err := fields(f.data)
			if err != nil {
				return m, err
			}
			var key string
			value := []byte{}
			for _, e := range entry {
				if e.number == 1 && e.isBytes {
					key = string(e.data)
				} else if e.number == 2 && e.isBytes {
					value = bytes.Clone(e.data)
				}
			}
			m.Data[key] = value
		}
	}
	return m, nil
}
