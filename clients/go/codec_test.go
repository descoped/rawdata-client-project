package rawdata

// The codec against Google's protobuf: what it writes, protobuf reads as the same message, and what protobuf writes,
// it reads; the field numbers come from rawdata_bridge.proto itself, compiled at test time with protocompile.

import (
	"archive/tar"
	"archive/zip"
	"bufio"
	"bytes"
	"compress/gzip"
	"context"
	"os"
	"path/filepath"
	"slices"
	"testing"

	"github.com/bufbuild/protocompile"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protoreflect"
	"google.golang.org/protobuf/types/dynamicpb"
)

func protoFile(t *testing.T) protoreflect.FileDescriptor {
	t.Helper()
	compiler := protocompile.Compiler{Resolver: protocompile.WithStandardImports(&protocompile.SourceResolver{
		ImportPaths: []string{filepath.Join("..", "..", "rawdata-bridge", "src", "main", "proto")},
	})}
	files, err := compiler.Compile(context.Background(), "rawdata_bridge.proto")
	if err != nil {
		t.Fatal(err)
	}
	return files[0]
}

func newMessage(t *testing.T, file protoreflect.FileDescriptor, name string) *dynamicpb.Message {
	t.Helper()
	descriptor := file.Messages().ByName(protoreflect.Name(name))
	if descriptor == nil {
		t.Fatalf("no message %s", name)
	}
	return dynamicpb.NewMessage(descriptor)
}

func get(m *dynamicpb.Message, name string) protoreflect.Value {
	return m.Get(m.Descriptor().Fields().ByName(protoreflect.Name(name)))
}

func TestVarintsAsProtobufWritesThem(t *testing.T) {
	cases := map[int64][]byte{0: {0}, 300: {0xac, 0x02}, -1: append(bytes.Repeat([]byte{0xff}, 9), 1)}
	for value, want := range cases {
		if got := appendVarint(nil, uint64(value)); !bytes.Equal(got, want) {
			t.Errorf("%d: %x, not %x", value, got, want)
		}
	}
	if value, next, err := readVarint([]byte{0xac, 0x02}, 0); value != 300 || next != 2 || err != nil {
		t.Fatal(value, next, err)
	}
	if _, _, err := readVarint([]byte{0x80}, 0); err == nil {
		t.Fatal("a varint past the end")
	}
	if _, err := fields([]byte{0x0a, 0x05, 'a'}); err == nil {
		t.Fatal("a field past the end")
	}
}

func TestAMessageProtobufReadsAsWritten(t *testing.T) {
	file := protoFile(t)
	id, _ := ParseID("0190f5a2-7c1e-7d3a-9f00-0123456789ab")
	group := "group"
	message := Message{ID: &id, OrderingGroup: &group, SequenceNumber: -3, Position: "pos",
		Data: map[string][]byte{"a": []byte("1"), "b": {}}}
	data := message.encode().buf
	parsed := newMessage(t, file, "Message")
	if err := proto.Unmarshal(data, parsed); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(get(parsed, "id").Bytes(), id[:]) || get(parsed, "ordering_group").String() != "group" ||
		get(parsed, "sequence_number").Int() != -3 || get(parsed, "position").String() != "pos" {
		t.Fatal(parsed)
	}
	entries := get(parsed, "data").List()
	got := map[string]string{}
	for i := range entries.Len() {
		entry := entries.Get(i).Message()
		got[entry.Get(entry.Descriptor().Fields().ByName("key")).String()] =
			string(entry.Get(entry.Descriptor().Fields().ByName("value")).Bytes())
	}
	if len(got) != 2 || got["a"] != "1" || got["b"] != "" {
		t.Fatal(got)
	}
	back, err := decodeMessage(data)
	if err != nil || *back.ID != id || *back.OrderingGroup != group || back.SequenceNumber != -3 || back.Position != "pos" ||
		string(back.Data["a"]) != "1" || back.Data["b"] == nil {
		t.Fatal(back, err)
	}
}

func TestARequestProtobufReads(t *testing.T) {
	file := protoFile(t)
	receive := (&writer{}).uint(1, 7).uint(2, 100).uint(3, 5000).uint(4, 3)
	request := newMessage(t, file, "Request")
	must(t, proto.Unmarshal((&writer{}).uint(requestID, 42).message(callReceive, receive).buf, request))
	call := request.WhichOneof(request.Descriptor().Oneofs().ByName("call"))
	if get(request, "id").Uint() != 42 || call.Name() != "receive" {
		t.Fatal(request)
	}
	r := get(request, "receive").Message()
	values := []uint64{}
	for _, name := range []string{"handle", "max_messages", "timeout_millis", "ack"} {
		values = append(values, r.Get(r.Descriptor().Fields().ByName(protoreflect.Name(name))).Uint())
	}
	if !slices.Equal(values, []uint64{7, 100, 5000, 3}) {
		t.Fatal(values)
	}
	empty := newMessage(t, file, "Request")
	must(t, proto.Unmarshal((&writer{}).uint(1, 1).message(callClose, &writer{}).buf, empty))
	if empty.WhichOneof(empty.Descriptor().Oneofs().ByName("call")).Name() != "close" {
		t.Fatal("an empty message is told by its presence")
	}
	put := newMessage(t, file, "MetadataPut")
	must(t, proto.Unmarshal((&writer{}).string(1, "t").string(2, "k").bytes(3, nil).buf, put))
	if !put.Has(put.Descriptor().Fields().ByName("value")) {
		t.Fatal("an empty optional value keeps its presence")
	}
}

func TestTheCallResultAndErrorNumbersAreTheProtos(t *testing.T) {
	file := protoFile(t)
	numbers := func(message, oneof string) map[string]int {
		out := map[string]int{}
		fs := file.Messages().ByName(protoreflect.Name(message)).Oneofs().ByName(protoreflect.Name(oneof)).Fields()
		for i := range fs.Len() {
			out[string(fs.Get(i).Name())] = int(fs.Get(i).Number())
		}
		return out
	}
	calls := map[string]int{"open": callOpen, "close": callClose, "open_producer": callProducer, "publish": callPublish,
		"open_cursor": callCursor, "open_consumer": callConsumer, "receive": callReceive, "seek": callSeek,
		"close_handle": callCloseHandle, "last_message": callLastMessage, "flush": callFlush, "metadata_keys": callKeys,
		"metadata_get": callGet, "metadata_put": callPut, "metadata_remove": callRemove}
	results := map[string]int{"ok": resultOk, "handle": resultHandle, "messages": resultMessages, "keys": resultKeys,
		"value": resultValue, "error": resultError, "opened": resultOpened}
	for name, want := range calls {
		if got := numbers("Request", "call")[name]; got != want {
			t.Errorf("call %s: %d, not %d", name, got, want)
		}
	}
	if len(numbers("Request", "call")) != len(calls) {
		t.Error("calls", numbers("Request", "call"))
	}
	for name, want := range results {
		if got := numbers("Response", "result")[name]; got != want {
			t.Errorf("result %s: %d, not %d", name, got, want)
		}
	}
	if len(numbers("Response", "result")) != len(results) {
		t.Error("results", numbers("Response", "result"))
	}
	codes := file.Messages().ByName("Error").Enums().ByName("Code").Values()
	want := map[string]Kind{"INTERNAL": Internal, "INVALID_ARGUMENT": InvalidArgument, "RAWDATA": Store, "CLOSED": Closed,
		"WRITER_CONFLICT": WriterConflict, "DUPLICATE_ID": DuplicateID, "NO_SUCH_POSITION": NoSuchPosition,
		"NULL_ARGUMENT": NullArgument, "ILLEGAL_STATE": IllegalState, "UNSUPPORTED": Unsupported, "NO_SUCH_HANDLE": NoSuchHandle}
	if codes.Len() != len(want) {
		t.Fatal("a kind for every code:", codes.Len())
	}
	for i := range codes.Len() {
		code := codes.Get(i)
		if kind, ok := want[string(code.Name())]; !ok || int(kind) != int(code.Number()) {
			t.Errorf("code %s = %d", code.Name(), code.Number())
		}
	}
}

func TestResponsesProtobufWrites(t *testing.T) {
	file := protoFile(t)
	response := newMessage(t, file, "Response")
	response.Set(response.Descriptor().Fields().ByName("id"), protoreflect.ValueOfUint64(9))
	messages := newMessage(t, file, "Messages")
	messages.Set(messages.Descriptor().Fields().ByName("batch"), protoreflect.ValueOfUint64(4))
	m := newMessage(t, file, "Message")
	m.Set(m.Descriptor().Fields().ByName("position"), protoreflect.ValueOfString("p"))
	m.Set(m.Descriptor().Fields().ByName("id"), protoreflect.ValueOfBytes(make([]byte, 16)))
	list := messages.Mutable(messages.Descriptor().Fields().ByName("messages")).List()
	list.Append(protoreflect.ValueOfMessage(m))
	response.Set(response.Descriptor().Fields().ByName("messages"), protoreflect.ValueOfMessage(messages))
	frame, err := proto.Marshal(response)
	must(t, err)
	length, err := readFrameLength(bufio.NewReader(bytes.NewReader(appendVarint(nil, uint64(len(frame))))))
	if err != nil || length != uint64(len(frame)) {
		t.Fatal(length, err)
	}
	all, err := fields(frame)
	must(t, err)
	// protobuf may write the fields in any order: find them by number
	var requestID uint64
	var result answer
	for _, f := range all {
		if f.number == responseID && !f.isBytes {
			requestID = f.varint
		} else if f.isBytes {
			result = answer{field: f.number, data: f.data}
		}
	}
	if requestID != 9 {
		t.Fatal(all)
	}
	batch, decoded, err := messagesOf(result)
	if err != nil || batch != 4 || len(decoded) != 1 || decoded[0].Position != "p" {
		t.Fatal(batch, decoded, err)
	}

	failure := newMessage(t, file, "Error")
	set := func(name string, v protoreflect.Value) {
		failure.Set(failure.Descriptor().Fields().ByName(protoreflect.Name(name)), v)
	}
	set("code", protoreflect.ValueOfEnum(5))
	set("message", protoreflect.ValueOfString("taken"))
	set("topic", protoreflect.ValueOfString("t"))
	id := make([]byte, 16)
	for i := range id {
		id[i] = byte(i)
	}
	set("id", protoreflect.ValueOfBytes(id))
	data, err := proto.Marshal(failure)
	must(t, err)
	e := mustKind(t, errorOf(data), DuplicateID)
	if e.Message != "taken" || e.Topic != "t" || e.ID.String() != "00010203-0405-0607-0809-0a0b0c0d0e0f" {
		t.Fatal(e)
	}
}

func TestIDs(t *testing.T) {
	start := BeginningOf(1_700_000_000_000)
	if start.TimestampMillis() != 1_700_000_000_000 || start[6]>>4 != 7 {
		t.Fatal(start)
	}
	id, err := ParseID("0190f5a2-7c1e-7d3a-9f00-0123456789ab")
	if err != nil || id.String() != "0190f5a2-7c1e-7d3a-9f00-0123456789ab" {
		t.Fatal(id, err)
	}
	high := ID{0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff}
	if id.Compare(high) != -1 {
		t.Fatal("unsigned: 0xff orders last, unlike Java's signed UUID.compareTo")
	}
	for _, wrong := range []string{"not-a-uuid", "0190f5a27c1e7d3a9f000123456789ab0000", "0190f5a2-7c1e-7d3a-9f00-0123456789zz"} {
		if _, err := ParseID(wrong); err == nil {
			t.Fatal(wrong)
		}
	}
}

func TestARuntimeIsAFolderWithJavaAndTheLauncher(t *testing.T) {
	folder := t.TempDir()
	if _, err := checkRuntime(folder); err == nil {
		t.Fatal("an empty folder")
	}
	if _, err := locate(context.Background(), folder); err == nil {
		t.Fatal("the runtime given comes first")
	}
	if _, err := inside(folder, "../escape"); err == nil {
		t.Fatal("an entry outside the folder")
	}
	t.Setenv(RuntimeEnv, "")
	if platform() != "" {
		_, err := download(context.Background(), platform(), filepath.Join(folder, "cache"))
		mustKind(t, err, RuntimeMissing) // a development build pins no checksum, and downloads nothing
	}
}

func tarOf(t *testing.T, entries ...*tar.Header) []byte {
	t.Helper()
	var out bytes.Buffer
	compressed := gzip.NewWriter(&out)
	archive := tar.NewWriter(compressed)
	for _, header := range entries {
		if header.Typeflag == tar.TypeReg {
			header.Size = int64(len(header.Name))
		}
		must(t, archive.WriteHeader(header))
		if header.Typeflag == tar.TypeReg {
			_, err := archive.Write([]byte(header.Name))
			must(t, err)
		}
	}
	must(t, archive.Close())
	must(t, compressed.Close())
	return out.Bytes()
}

func TestArchivesUnpackOnlyInsideTheirFolder(t *testing.T) {
	file := func(name string) *tar.Header { return &tar.Header{Name: name, Typeflag: tar.TypeReg, Mode: 0o644} }
	link := func(name, target string) *tar.Header {
		return &tar.Header{Name: name, Typeflag: tar.TypeSymlink, Linkname: target}
	}
	folder := t.TempDir()
	must(t, untar(tarOf(t, file("rt/bin/java"), file("rt/legal/base/NOTICE"), link("rt/legal/xml/NOTICE", "../base/NOTICE")), folder))
	if content, err := os.ReadFile(filepath.Join(folder, "rt", "legal", "xml", "NOTICE")); err != nil || string(content) != "rt/legal/base/NOTICE" {
		t.Fatal("a relative link inside the folder works:", string(content), err)
	}
	outside := t.TempDir()
	refused := map[string][]*tar.Header{
		"a name with ..":              {file("../escape")},
		"an absolute name":            {file("/escape")},
		"an absolute link":            {link("rt/out", outside), file("rt/out/x")},
		"a link up and out":           {link("rt/out", "../../escape")},
		"chained links":               {link("s/y", ".."), link("t", "s/y/../..")},
		"an entry through a link out": {link("rt/up", ".."), link("rt/up/out", "..")},
	}
	for name, entries := range refused {
		dir := t.TempDir()
		if err := untar(tarOf(t, entries...), dir); err == nil {
			t.Errorf("%s: unpacked", name)
		}
	}
	if leftovers, _ := os.ReadDir(outside); len(leftovers) != 0 {
		t.Fatal("written outside:", leftovers)
	}

	var zipped bytes.Buffer
	archive := zip.NewWriter(&zipped)
	w, err := archive.Create("../escape")
	must(t, err)
	_, _ = w.Write([]byte("x"))
	must(t, archive.Close())
	if err := unzip(zipped.Bytes(), t.TempDir()); err == nil {
		t.Fatal("a zip entry with ..")
	}
}

// TestThePinnedRuntimeDownloads runs only when RAWDATA_CHECK_DOWNLOAD is set, in the publish workflow before it tags:
// the runtime of this version is downloaded from its release, checked against checksums.go, and started.
func TestThePinnedRuntimeDownloads(t *testing.T) {
	if os.Getenv("RAWDATA_CHECK_DOWNLOAD") == "" {
		t.Skip("set RAWDATA_CHECK_DOWNLOAD (and a fresh cache folder) to download the pinned runtime")
	}
	t.Setenv(RuntimeEnv, "")
	client, err := Open(context.Background(), "memory", Options{MaxHeap: "64m"})
	must(t, err)
	must(t, client.Close())
}
