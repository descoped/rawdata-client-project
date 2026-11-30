package rawdata

// The connection's own behaviour, against a fake bridge: this test binary, started with -fake-bridge <mode>, speaks
// the protocol on its standard input and output and logs each request it reads on its standard error, which the
// client forwards to the test's logger. These tests need no runtime.

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"runtime"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestMain(m *testing.M) {
	if len(os.Args) == 3 && os.Args[1] == "-fake-bridge" {
		fakeBridge(os.Args[2])
		os.Exit(0)
	}
	os.Exit(m.Run())
}

// fakeBridge answers Open, then, by mode: "ok" answers every request at once; "slow" answers a Producer after 300
// ms; "stall" reads nothing more, so the client's writes fill the pipe; "exit" answers one request more, closes its
// input, and exits with status 3 half a second later.
func fakeBridge(mode string) {
	input := bufio.NewReader(os.Stdin)
	var handles uint64
	for {
		length, err := readFrameLength(input)
		if err != nil {
			return // the input ended: the client closed it
		}
		frame := make([]byte, length)
		if _, err := io.ReadFull(input, frame); err != nil {
			return
		}
		all, err := fields(frame)
		if err != nil {
			panic(err)
		}
		var id uint64
		var call int
		var args []byte
		for _, f := range all {
			if f.number == requestID && !f.isBytes {
				id = f.varint
			} else if f.isBytes {
				call, args = f.number, f.data
			}
		}
		result, body := resultOk, &writer{}
		switch call {
		case callOpen:
			result, body = resultOpened, (&writer{}).string(2, "fake").string(3, "memory")
		case callProducer, callConsumer, callCursor:
			if mode == "slow" && call == callProducer {
				time.Sleep(300 * time.Millisecond)
			}
			handles++
			result, body = resultHandle, (&writer{}).uint(1, handles)
		case callPublish:
			position := ""
			argFields, _ := fields(args)
			for _, f := range argFields {
				if f.number == 2 && f.isBytes {
					m, _ := decodeMessage(f.data)
					position = m.Position
				}
			}
			fmt.Fprintf(os.Stderr, "fake: publish %s\n", position)
		case callCloseHandle:
			argFields, _ := fields(args)
			fmt.Fprintf(os.Stderr, "fake: close handle %d\n", argFields[0].varint)
		}
		response := (&writer{}).uint(responseID, id).message(result, body).buf
		os.Stdout.Write(append(appendVarint(nil, uint64(len(response))), response...))
		if mode == "stall" && call == callOpen {
			time.Sleep(time.Hour) // killed by the test
		}
		if mode == "exit" && call != callOpen {
			os.Stdin.Close()
			time.Sleep(500 * time.Millisecond)
			os.Exit(3)
		}
	}
}

// lines is a slog handler that keeps the messages it is given.
type lines struct {
	mu   sync.Mutex
	seen []string
}

func (l *lines) Enabled(context.Context, slog.Level) bool { return true }
func (l *lines) WithAttrs([]slog.Attr) slog.Handler       { return l }
func (l *lines) WithGroup(string) slog.Handler            { return l }
func (l *lines) Handle(_ context.Context, r slog.Record) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.seen = append(l.seen, r.Message)
	return nil
}

func (l *lines) with(prefix string) []string {
	l.mu.Lock()
	defer l.mu.Unlock()
	var out []string
	for _, line := range l.seen {
		if after, ok := strings.CutPrefix(line, prefix); ok {
			out = append(out, after)
		}
	}
	return out
}

// awaitLine waits until the fake bridge has logged a line.
func (l *lines) await(t *testing.T, line string) {
	t.Helper()
	for deadline := time.Now().Add(10 * time.Second); time.Now().Before(deadline); time.Sleep(10 * time.Millisecond) {
		if slices.Contains(l.with(""), line) {
			return
		}
	}
	t.Fatalf("the bridge never logged %q: %q", line, l.with(""))
}

func openFake(t *testing.T, mode string) (*Client, *lines) {
	t.Helper()
	t.Parallel()
	log := &lines{}
	client, err := Open(context.Background(), "memory", Options{
		Command: []string{os.Args[0], "-fake-bridge", mode}, Logger: slog.New(log)})
	if err != nil {
		t.Fatal(err)
	}
	return client, log
}

func TestACallReturnsWhenItsContextEndsWhileTheBridgeReadsNothing(t *testing.T) {
	client, _ := openFake(t, "stall")
	defer client.killBridge()
	ctx := context.Background()
	producer := &Producer{client: client, Topic: "t", handle: 1} // the stalled bridge answers no Producer
	big := Message{Position: "big", Data: map[string][]byte{"payload": make([]byte, maxQueued+1)}}
	stuck := producer.Send(ctx, big) // fills the pipe and the queue
	for _, call := range []func(context.Context) error{
		func(ctx context.Context) error { _, err := client.LastMessage(ctx, "t"); return err },
		func(ctx context.Context) error { return producer.Send(ctx, at("a")).Wait(ctx) },
		func(ctx context.Context) error { _, err := client.Consumer(ctx, "t", nil); return err },
	} {
		short, cancel := context.WithTimeout(ctx, 100*time.Millisecond)
		started := time.Now()
		err := call(short)
		cancel()
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("expected the context's error, got %v", err)
		}
		if waited := time.Since(started); waited > 2*time.Second {
			t.Fatalf("a call whose context ended waited %s for the bridge's input", waited)
		}
	}
	client.killBridge()
	mustKind(t, stuck.Wait(ctx), BridgeEnded)
}

func TestPublishesAreWrittenInTheOrderSentAndWaitedForAnyNumberOfTimes(t *testing.T) {
	client, log := openFake(t, "ok")
	defer client.Close()
	ctx := context.Background()
	producer, err := client.Producer(ctx, "t")
	must(t, err)
	var sent []*Publication
	var want []string
	for i := range 50 {
		position := fmt.Sprint(i)
		want = append(want, position)
		sent = append(sent, producer.Send(ctx, at(position)))
	}
	var waits sync.WaitGroup
	for _, publication := range sent {
		for range 3 {
			waits.Go(func() {
				if err := publication.Wait(ctx); err != nil {
					t.Error(err)
				}
			})
		}
	}
	waits.Wait()
	log.await(t, "fake: publish 49") // the bridge's log lines come after its answers
	if got := log.with("fake: publish "); !slices.Equal(got, want) {
		t.Fatalf("written as %q", got)
	}
}

func TestAHandleOpenedForACallThatGaveUpIsClosed(t *testing.T) {
	client, log := openFake(t, "slow")
	defer client.Close()
	short, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	if _, err := client.Producer(short, "t"); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatal(err)
	}
	log.await(t, "fake: close handle 1")
}

func TestAProducerIsClosedOnceWhetherClosedOrCollected(t *testing.T) {
	client, log := openFake(t, "ok")
	defer client.Close()
	ctx := context.Background()
	func() {
		closed, err := client.Producer(ctx, "t") // closed, then dropped
		must(t, err)
		must(t, closed.Close(ctx))
		_, err = client.Producer(ctx, "t") // dropped without a close
		must(t, err)
	}()
	for deadline := time.Now().Add(10 * time.Second); len(log.with("fake: close handle 2")) == 0 && time.Now().Before(deadline); {
		runtime.GC()
		time.Sleep(10 * time.Millisecond)
	}
	log.await(t, "fake: close handle 2")
	runtime.GC()
	time.Sleep(100 * time.Millisecond)
	if closes := log.with("fake: close handle 1"); len(closes) != 1 {
		t.Fatalf("the closed producer was closed %d times", len(closes))
	}
}

func TestCloseWritesWhatIsQueuedThenEndsTheInput(t *testing.T) {
	client, log := openFake(t, "ok")
	ctx := context.Background()
	producer, err := client.Producer(ctx, "t")
	must(t, err)
	last := producer.Send(ctx, at("last"))
	must(t, client.Close())
	must(t, last.Wait(ctx))
	log.await(t, "fake: publish last")
	mustKind(t, producer.Publish(ctx, at("after")), Closed)
}

func TestCallsAfterTheBridgeExitedSayHowItEnded(t *testing.T) {
	client, _ := openFake(t, "exit")
	defer client.Close()
	ctx := context.Background()
	producer, err := client.Producer(ctx, "t") // answered, then the bridge exits
	must(t, err)
	big := Message{Position: "big", Data: map[string][]byte{"payload": make([]byte, 8<<20)}}
	// the write fails while the bridge still runs; the publish's answer is the bridge's exit, not the write's
	if e := mustKind(t, producer.Publish(ctx, big), BridgeEnded); !strings.Contains(e.Message, "status 3") {
		t.Fatal(e.Message)
	}
	if e := mustKind(t, producer.Publish(ctx, at("after")), BridgeEnded); !strings.Contains(e.Message, "status 3") {
		t.Fatal(e.Message)
	}
}
