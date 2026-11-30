package rawdata

// The conformance scenario every language client runs, against the bridge built from the same commit: the runtime in
// RAWDATA_BRIDGE_RUNTIME (CI builds it with build-runtime). Each test runs the filesystem provider in a folder of its
// own.

import (
	"bytes"
	"context"
	"errors"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

func needRuntime(t *testing.T) {
	t.Helper()
	if os.Getenv(RuntimeEnv) == "" {
		t.Skip("set " + RuntimeEnv + " to a bridge runtime")
	}
	t.Parallel()
}

func fsConfig(folder, buffer string, more map[string]string) map[string]string {
	config := map[string]string{
		"filesystem.storage-folder":    filepath.Join(folder, "topics"),
		"local-temp-folder":            filepath.Join(folder, buffer),
		"avro-file.max.seconds":        "1",
		"listing.min-interval-seconds": "0",
	}
	maps.Copy(config, more)
	return config
}

func openFs(t *testing.T, folder, buffer, heap string, more map[string]string) *Client {
	t.Helper()
	client, err := Open(context.Background(), "filesystem", Options{Config: fsConfig(folder, buffer, more), MaxHeap: heap})
	if err != nil {
		t.Fatal(err)
	}
	return client
}

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func mustKind(t *testing.T, err error, kind Kind) *Error {
	t.Helper()
	e, ok := errors.AsType[*Error](err)
	if !ok || e.Kind != kind {
		t.Fatalf("expected %s, got %v", kind, err)
	}
	return e
}

func receiveAll(t *testing.T, consumer *Consumer, count int) []Message {
	t.Helper()
	deadline := time.Now().Add(30 * time.Second)
	var received []Message
	for len(received) < count && time.Now().Before(deadline) {
		batch, err := consumer.ReceiveUpTo(context.Background(), 100, 500*time.Millisecond)
		must(t, err)
		received = append(received, batch...)
	}
	return received
}

func positions(messages []Message) string {
	var out []string
	for _, m := range messages {
		out = append(out, m.Position)
	}
	return strings.Join(out, ",")
}

func at(position string) Message {
	return Message{Position: position}
}

func TestTheReferenceFlow(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	client := openFs(t, t.TempDir(), "buffer", "256m", nil)
	if client.BridgeVersion == "" {
		t.Fatal("no bridge version")
	}
	for _, provider := range []string{"discard", "filesystem", "memory"} {
		if !slices.Contains(client.Providers, provider) {
			t.Fatalf("no %s in %v", provider, client.Providers)
		}
	}
	producer, err := client.Producer(ctx, "flow")
	must(t, err)
	var sent []*Publication
	for _, p := range []string{"a", "b", "c"} {
		sent = append(sent, producer.Send(ctx, Message{Position: p, Data: map[string][]byte{"payload": []byte(p)}}))
	}
	for _, publication := range sent {
		must(t, publication.Wait(ctx))
	}
	mustKind(t, producer.Publish(ctx, at("bad\x00position")), InvalidArgument)
	// a Go string may hold bytes that are not UTF-8: the bridge refuses them, never stores U+FFFD in their place
	mustKind(t, producer.Publish(ctx, at(string([]byte{'b', 0xff}))), InvalidArgument)
	must(t, producer.Publish(ctx, Message{Position: "d", Data: map[string][]byte{"payload": []byte("d")}}))
	must(t, client.Flush(ctx, "flow"))

	metadata := client.Metadata("flow")
	must(t, metadata.Put(ctx, "owner", []byte("go")))
	value, ok, err := metadata.Get(ctx, "owner")
	must(t, err)
	if !ok || string(value) != "go" {
		t.Fatalf("owner = %q, %v", value, ok)
	}
	keys, err := metadata.Keys(ctx)
	must(t, err)
	if !slices.Equal(keys, []string{"owner"}) {
		t.Fatal(keys)
	}
	must(t, metadata.Remove(ctx, "owner"))
	if _, ok, _ := metadata.Get(ctx, "owner"); ok {
		t.Fatal("owner was not removed")
	}

	consumer, err := client.Consumer(ctx, "flow", nil)
	must(t, err)
	received := receiveAll(t, consumer, 4)
	if positions(received) != "a,b,c,d" {
		t.Fatal(positions(received))
	}
	if !bytes.Equal(received[1].Data["payload"], []byte("b")) {
		t.Fatal(received[1].Data)
	}
	for i, m := range received {
		if m.ID == nil || m.ID[6]>>4 != 7 {
			t.Fatalf("not a UUIDv7: %v", m.ID)
		}
		if i > 0 && received[i-1].ID.Compare(*m.ID) >= 0 {
			t.Fatal("ids order unsigned, as RawdataIds.ORDER")
		}
	}
	if m, err := consumer.Receive(ctx, 200*time.Millisecond); err != nil || m != nil {
		t.Fatal(m, err)
	}
	last, err := client.LastMessage(ctx, "flow")
	must(t, err)
	if last == nil || last.Position != "d" {
		t.Fatal(last)
	}
	if last, err := client.LastMessage(ctx, "empty"); err != nil || last != nil {
		t.Fatal(last, err)
	}
	must(t, producer.Close(ctx))
	mustKind(t, producer.Publish(ctx, at("e")), Closed)
	must(t, client.Close())
	_, err = client.Producer(ctx, "flow")
	mustKind(t, err, Closed)
}

func TestCursorsAndSeek(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	client := openFs(t, t.TempDir(), "buffer", "256m", nil)
	defer client.Close()
	producer, err := client.Producer(ctx, "cursors")
	must(t, err)
	must(t, producer.Publish(ctx, at("a"), at("b"), at("c")))
	must(t, client.Flush(ctx, "cursors"))
	consumer, err := client.Consumer(ctx, "cursors", nil)
	must(t, err)
	b := *receiveAll(t, consumer, 3)[1].ID
	from := func(cursor *Cursor, count int) string {
		consumer, err := client.Consumer(ctx, "cursors", cursor)
		must(t, err)
		return positions(receiveAll(t, consumer, count))
	}
	after, err := client.CursorAtID(ctx, "cursors", b, false)
	must(t, err)
	if got := from(after, 1); got != "c" {
		t.Fatal(got)
	}
	inclusive, err := client.CursorAtID(ctx, "cursors", b, true)
	must(t, err)
	if got := from(inclusive, 2); got != "b,c" {
		t.Fatal(got)
	}
	byPosition, err := client.CursorAtPosition(ctx, "cursors", "b", true, b.TimestampMillis(), time.Minute)
	must(t, err)
	if got := from(byPosition, 2); got != "b,c" {
		t.Fatal(got)
	}
	_, err = client.CursorAtPosition(ctx, "cursors", "nowhere", true, b.TimestampMillis(), time.Second)
	mustKind(t, err, NoSuchPosition)
	if got := positions(receiveAll(t, consumer, 0)); got != "" {
		t.Fatal(got)
	}
	must(t, consumer.Seek(ctx, 0))
	if got := positions(receiveAll(t, consumer, 3)); got != "a,b,c" {
		t.Fatal(got)
	}
}

func TestLargeMessagesComeOneAtATime(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	client := openFs(t, t.TempDir(), "buffer", "512m", nil)
	defer client.Close()
	payload := make([]byte, 9<<20)
	producer, err := client.Producer(ctx, "large")
	must(t, err)
	var messages []Message
	for _, p := range []string{"a", "b", "c"} {
		messages = append(messages, Message{Position: p, Data: map[string][]byte{"payload": payload}})
	}
	must(t, producer.Publish(ctx, messages...))
	must(t, client.Flush(ctx, "large"))
	consumer, err := client.Consumer(ctx, "large", nil)
	must(t, err)
	var seen []Message
	for len(seen) < 3 {
		batch, err := consumer.ReceiveUpTo(ctx, 10, 10*time.Second)
		must(t, err)
		if len(batch) != 1 || len(batch[0].Data["payload"]) != len(payload) {
			t.Fatalf("9 + 9 MiB is past 16: %d", len(batch))
		}
		seen = append(seen, batch...)
	}
	if positions(seen) != "a,b,c" {
		t.Fatal(positions(seen))
	}
}

func TestIDsAreUniqueInATopic(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	client := openFs(t, t.TempDir(), "buffer", "256m", nil)
	defer client.Close()
	producer, err := client.Producer(ctx, "ids")
	must(t, err)
	id := BeginningOf(1_800_000_000_000)
	message := Message{ID: &id, Position: "p", Data: map[string][]byte{"v": []byte("1")}}
	must(t, producer.Publish(ctx, message))
	must(t, producer.Publish(ctx, message))
	refused := mustKind(t, producer.Publish(ctx, Message{ID: &id, Position: "q", Data: map[string][]byte{"v": []byte("2")}}), DuplicateID)
	if refused.Topic != "ids" || refused.ID == nil || *refused.ID != id {
		t.Fatal(refused.Topic, refused.ID)
	}
	if !errors.Is(refused, &Error{Kind: DuplicateID}) {
		t.Fatal("errors.Is by kind")
	}
}

func TestASecondWriterIsAConflict(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	folder := t.TempDir()
	first := openFs(t, folder, "first", "256m", nil)
	producer, err := first.Producer(ctx, "shared")
	must(t, err)
	must(t, producer.Publish(ctx, at("a")))
	must(t, first.Flush(ctx, "shared"))
	second := openFs(t, folder, "second", "256m", nil)
	other, err := second.Producer(ctx, "shared")
	must(t, err)
	must(t, other.Publish(ctx, at("b")))
	must(t, second.Flush(ctx, "shared"))
	must(t, second.Close())
	err = producer.Publish(ctx, at("c"))
	if err == nil {
		err = first.Flush(ctx, "shared")
	}
	if conflict := mustKind(t, err, WriterConflict); conflict.Topic != "shared" {
		t.Fatal(conflict.Topic)
	}
	_ = first.Close()
}

func TestACrashedBridgeLosesNoPublish(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	folder := t.TempDir()
	crashed := openFs(t, folder, "buffer", "256m", map[string]string{"avro-file.max.seconds": "3600"})
	producer, err := crashed.Producer(ctx, "crash")
	must(t, err)
	must(t, producer.Publish(ctx, at("a"), at("b")))
	crashed.killBridge()
	mustKind(t, producer.Publish(ctx, at("c")), BridgeEnded)
	_, err = crashed.LastMessage(ctx, "crash")
	mustKind(t, err, BridgeEnded)
	restarted := openFs(t, folder, "buffer", "256m", nil)
	defer restarted.Close()
	recovering, err := restarted.Producer(ctx, "crash")
	must(t, err)
	must(t, restarted.Flush(ctx, "crash"))
	consumer, err := restarted.Consumer(ctx, "crash", nil)
	must(t, err)
	if got := positions(receiveAll(t, consumer, 2)); got != "a,b" {
		t.Fatal(got)
	}
	must(t, recovering.Close(ctx))
}

func TestRefusalsSayWhatToDo(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	_, err := Open(ctx, "nowhere", Options{})
	if unknown := mustKind(t, err, InvalidArgument); !strings.Contains(unknown.Message, "memory") {
		t.Fatal(unknown.Message)
	}
	_, err = Open(ctx, "memory", Options{Runtime: t.TempDir()})
	mustKind(t, err, RuntimeMissing)
	_, err = Open(ctx, "memory", Options{Command: []string{"/nonexistent/java"}})
	mustKind(t, err, RuntimeMissing)
}

func TestMemoryAndConcurrentPublishes(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	client, err := Open(ctx, "memory", Options{MaxHeap: "64m"})
	must(t, err)
	defer client.Close()
	producer, err := client.Producer(ctx, "m")
	must(t, err)
	var group sync.WaitGroup
	for i := range 20 {
		group.Go(func() {
			if err := producer.Publish(ctx, at(string(rune('a'+i)))); err != nil {
				t.Error(err) // t.Fatal belongs to the test's goroutine
			}
		})
	}
	group.Wait()
	consumer, err := client.Consumer(ctx, "m", nil)
	must(t, err)
	if got := len(receiveAll(t, consumer, 20)); got != 20 {
		t.Fatal(got)
	}
}

func TestAReceiveWhoseContextEndsLosesNothing(t *testing.T) {
	needRuntime(t)
	ctx := context.Background()
	client := openFs(t, t.TempDir(), "buffer", "256m", nil)
	defer client.Close()
	producer, err := client.Producer(ctx, "cancel")
	must(t, err)
	consumer, err := client.Consumer(ctx, "cancel", nil)
	must(t, err)
	short, cancel := context.WithTimeout(ctx, 300*time.Millisecond)
	defer cancel()
	if _, err := consumer.ReceiveUpTo(short, 10, 20*time.Second); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatal(err)
	}
	started := time.Now()
	if batch, err := consumer.ReceiveUpTo(ctx, 10, 100*time.Millisecond); err != nil || len(batch) != 0 {
		t.Fatal(batch, err)
	}
	if waited := time.Since(started); waited > 3*time.Second {
		t.Fatalf("a receive whose context ended held the consumer: the next one waited %s", waited)
	}
	first, second := producer.Send(ctx, at("a")), producer.Send(ctx, at("b"))
	must(t, first.Wait(ctx))
	must(t, second.Wait(ctx))
	must(t, client.Flush(ctx, "cancel"))
	if got := positions(receiveAll(t, consumer, 2)); got != "a,b" {
		t.Fatal("in the order sent, none lost:", got)
	}
	must(t, consumer.Seek(ctx, 0))
	m, err := consumer.Receive(ctx, 10*time.Second)
	must(t, err)
	if m == nil || m.Position != "a" {
		t.Fatal(m)
	}
	must(t, consumer.Close(ctx))
	must(t, producer.Close(ctx))
}
