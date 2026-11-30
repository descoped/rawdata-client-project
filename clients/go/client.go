package rawdata

import (
	"context"
	"fmt"
	"log/slog"
	"maps"
	"math"
	"path/filepath"
	"runtime"
	"slices"
	"sync"
	"sync/atomic"
	"time"
)

// ProtocolVersion is the version of the bridge protocol this client speaks.
const ProtocolVersion = 1

const exitTimeout = 30 * time.Second

// receiveSlice is how long one request of a receive waits in the bridge at most.
const receiveSlice = time.Second

// Options are how to start the bridge, and its client's configuration.
type Options struct {
	// Config holds the provider's keys, as the Java providers read them, such as s3.bucket-name.
	Config map[string]string
	// Runtime is the runtime folder; by default RAWDATA_BRIDGE_RUNTIME, the cached one, or a download.
	Runtime string
	// Command is the whole command that starts the bridge, instead of a runtime.
	Command []string
	// MaxHeap is the bridge's largest heap, as -Xmx takes it: at least three times the largest publish. Default 1g.
	MaxHeap string
	// JavaOptions are more options of the JVM.
	JavaOptions []string
	// Logger takes the bridge's log lines; by default slog.Default() with the attribute source=rawdata-bridge.
	Logger *slog.Logger
}

// Client is a rawdata client in a bridge process of its own: topics of messages ordered by id, with producers,
// consumers, cursors and metadata. Safe for concurrent use. Close closes it and waits for the bridge to exit, which
// uploads the Avro providers' windows.
type Client struct {
	connection *connection
	closed     atomic.Bool
	// BridgeVersion is the bridge's version.
	BridgeVersion string
	// Providers are the providers the bridge has.
	Providers []string
}

// Open starts the bridge and opens its client. provider is filesystem, gcs, s3, postgres, memory or discard. It fails
// with RuntimeMissing if there is no runtime or the bridge did not start, InvalidArgument if the provider refuses its
// configuration or the bridge lacks it, and Unsupported if the bridge speaks another protocol version.
func Open(ctx context.Context, provider string, options Options) (*Client, error) {
	command := options.Command
	if command == nil {
		folder, err := locate(ctx, options.Runtime)
		if err != nil {
			return nil, err
		}
		heap := options.MaxHeap
		if heap == "" {
			heap = "1g"
		}
		command = append([]string{javaOf(folder), "-Xmx" + heap, "-XX:+UseSerialGC"}, options.JavaOptions...)
		command = append(command, "-jar", filepath.Join(folder, launcher))
	}
	logger := options.Logger
	if logger == nil {
		logger = slog.Default().With("source", "rawdata-bridge")
	}
	conn, err := startConnection(command, logger)
	if err != nil {
		return nil, err
	}
	args := (&writer{}).uint(2, ProtocolVersion)
	keys := make([]string, 0, len(options.Config)+1)
	config := map[string]string{}
	maps.Copy(config, options.Config)
	config["rawdata.client.provider"] = provider
	for key := range config {
		keys = append(keys, key)
	}
	slices.Sort(keys)
	for _, key := range keys {
		args.message(1, (&writer{}).string(1, key).string(2, config[key]))
	}
	opened, err := conn.call(ctx, callOpen, args)
	if err != nil {
		if ctx.Err() != nil { // the caller gave up: the bridge has opened nothing the caller holds
			conn.kill()
		} else { // the bridge refused: it closes and exits
			conn.closeInput()
			_ = conn.waitForExit(5 * time.Second)
		}
		return nil, err
	}
	if opened.field != resultOpened {
		conn.kill()
		return nil, protocolError("Open was not answered with Opened: the bridge is older than protocol 1")
	}
	all, err := fields(opened.data)
	if err != nil {
		conn.kill()
		return nil, err
	}
	client := &Client{connection: conn}
	for _, f := range all {
		if f.number == 2 && f.isBytes {
			client.BridgeVersion = string(f.data)
		} else if f.number == 3 && f.isBytes {
			client.Providers = append(client.Providers, string(f.data))
		}
	}
	return client, nil
}

func (c *Client) call(ctx context.Context, call int, args *writer) (answer, error) {
	if c.closed.Load() {
		return answer{}, newError(Closed, "The client is closed")
	}
	return c.connection.call(ctx, call, args)
}

func expect(a answer, field int, what string) ([]byte, error) {
	if a.field != field {
		return nil, protocolError(fmt.Sprintf("Expected %s, got the result field %d", what, a.field))
	}
	return a.data, nil
}

// handle opens a producer, consumer or cursor in the bridge. If the context ends first, the handle the bridge
// opens anyway is closed when its answer comes.
func (c *Client) handle(ctx context.Context, call int, args *writer) (uint64, error) {
	if c.closed.Load() {
		return 0, newError(Closed, "The client is closed")
	}
	sent := c.connection.send(ctx, call, args)
	a, err := sent.wait(ctx)
	if err != nil {
		if ctx.Err() != nil {
			go func() {
				<-sent.done
				if handle, err := handleOf(sent.a); err == nil && handle != 0 {
					c.forget(handle)
				}
			}()
		}
		return 0, err
	}
	return handleOf(a)
}

func handleOf(a answer) (uint64, error) {
	if a.err != nil {
		return 0, a.err
	}
	data, err := expect(a, resultHandle, "a Handle")
	if err != nil {
		return 0, err
	}
	all, err := fields(data)
	if err != nil {
		return 0, err
	}
	for _, f := range all {
		if f.number == 1 && !f.isBytes {
			return f.varint, nil
		}
	}
	return 0, nil
}

func (c *Client) ok(ctx context.Context, call int, args *writer) error {
	a, err := c.call(ctx, call, args)
	if err != nil {
		return err
	}
	_, err = expect(a, resultOk, "Ok")
	return err
}

// forget closes a handle in the bridge without waiting: its owner was garbage-collected, or the call that opened it
// gave up. It never blocks, so a cleanup may run it.
func (c *Client) forget(handle uint64) {
	if !c.closed.Load() {
		c.connection.post(callCloseHandle, (&writer{}).uint(1, handle))
	}
}

func topicArgs(topic string) *writer {
	return (&writer{}).string(1, topic)
}

// Producer opens a producer of a topic. Only one process writes a topic: a second one fails with WriterConflict.
func (c *Client) Producer(ctx context.Context, topic string) (*Producer, error) {
	handle, err := c.handle(ctx, callProducer, topicArgs(topic))
	if err != nil {
		return nil, err
	}
	p := &Producer{client: c, Topic: topic, handle: handle}
	p.cleanup = runtime.AddCleanup(p, c.forget, handle)
	return p, nil
}

// Consumer opens a consumer of a topic, from its start, or after (or at, if inclusive) a cursor; cursor may be nil.
func (c *Client) Consumer(ctx context.Context, topic string, cursor *Cursor) (*Consumer, error) {
	args := topicArgs(topic)
	if cursor != nil {
		args.uint(2, cursor.handle)
	}
	handle, err := c.handle(ctx, callConsumer, args)
	runtime.KeepAlive(cursor)
	if err != nil {
		return nil, err
	}
	consumer := &Consumer{client: c, Topic: topic, handle: handle}
	consumer.cleanup = runtime.AddCleanup(consumer, c.forget, handle)
	return consumer, nil
}

func (c *Client) cursor(ctx context.Context, args *writer) (*Cursor, error) {
	handle, err := c.handle(ctx, callCursor, args)
	if err != nil {
		return nil, err
	}
	cursor := &Cursor{handle: handle}
	runtime.AddCleanup(cursor, c.forget, handle)
	return cursor, nil
}

// CursorAtID is a cursor at a message's id.
func (c *Client) CursorAtID(ctx context.Context, topic string, id ID, inclusive bool) (*Cursor, error) {
	return c.cursor(ctx, topicArgs(topic).bytes(2, id[:]).bool(4, inclusive))
}

// CursorAtPosition is a cursor at a position, looked for within tolerance of a time; it fails with NoSuchPosition if
// the position is not found there.
func (c *Client) CursorAtPosition(ctx context.Context, topic, position string, inclusive bool, approxTimestampMillis int64, tolerance time.Duration) (*Cursor, error) {
	args := topicArgs(topic).string(3, position).bool(4, inclusive).int(5, approxTimestampMillis).
		int(6, int64(tolerance/time.Second)).int(7, int64(tolerance%time.Second))
	return c.cursor(ctx, args)
}

func messagesOf(a answer) (uint64, []Message, error) {
	data, err := expect(a, resultMessages, "Messages")
	if err != nil {
		return 0, nil, err
	}
	all, err := fields(data)
	if err != nil {
		return 0, nil, err
	}
	var batch uint64
	var messages []Message
	for _, f := range all {
		if f.number == 1 && f.isBytes {
			m, err := decodeMessage(f.data)
			if err != nil {
				return 0, nil, err
			}
			messages = append(messages, m)
		} else if f.number == 2 && !f.isBytes {
			batch = f.varint
		}
	}
	return batch, messages, nil
}

// LastMessage is the topic's last message, or nil.
func (c *Client) LastMessage(ctx context.Context, topic string) (*Message, error) {
	a, err := c.call(ctx, callLastMessage, topicArgs(topic))
	if err != nil {
		return nil, err
	}
	_, messages, err := messagesOf(a)
	if err != nil || len(messages) == 0 {
		return nil, err
	}
	return &messages[0], nil
}

// Flush uploads the topic's open window and waits (Avro providers); nothing to do for the others.
func (c *Client) Flush(ctx context.Context, topic string) error {
	return c.ok(ctx, callFlush, topicArgs(topic))
}

// Metadata is the topic's metadata: named binary values.
func (c *Client) Metadata(topic string) *Metadata {
	return &Metadata{client: c, Topic: topic}
}

// Close closes the client (the Avro providers upload their windows) and waits for the bridge to exit: at most 30
// seconds for the bridge to close its client, and at most 30 more for it to exit, after which it is killed. A client
// never closed is closed by the bridge when this process exits and the bridge's input ends.
func (c *Client) Close() error {
	if !c.closed.CompareAndSwap(false, true) {
		return nil
	}
	closing, cancel := context.WithTimeout(context.Background(), exitTimeout)
	defer cancel()
	_, err := c.connection.call(closing, callClose, &writer{})
	c.connection.closeInput()
	if exit := c.connection.waitForExit(exitTimeout); err == nil {
		err = exit
	}
	return err
}

// killBridge kills the bridge at once, as a crash does: for tests of recovery.
func (c *Client) killBridge() {
	c.connection.kill()
}

// Producer is a producer of a topic. Its publishes are written in the order they are sent, also when Send does not
// wait for each one. Safe for concurrent use.
type Producer struct {
	client *Client
	// Topic is the producer's topic.
	Topic   string
	handle  uint64
	closed  atomic.Bool
	cleanup runtime.Cleanup
}

// Publication is a publish sent and not yet answered. Wait for it as often as you like, from any goroutine.
type Publication struct {
	sent *pending
}

// Wait waits until the provider has written the publish, or the context ends; the publish goes on if it does.
func (p *Publication) Wait(ctx context.Context) error {
	a, err := p.sent.wait(ctx)
	if err != nil {
		return err
	}
	_, err = expect(a, resultOk, "Ok")
	return err
}

// Publish publishes messages and waits until the provider has written them, as it writes every publish: the Avro
// providers write them to the upload window's file, which survives a crash.
func (p *Producer) Publish(ctx context.Context, messages ...Message) error {
	return p.Send(ctx, messages...).Wait(ctx)
}

// Send sends a publish without waiting for it to be written: publishes are written in the order they are sent. It
// waits only while 64 MiB of requests wait for the bridge, until there is room or the context ends; the
// Publication's Wait then returns the context's error, and the publish was not sent.
func (p *Producer) Send(ctx context.Context, messages ...Message) *Publication {
	switch {
	case p.closed.Load():
		return &Publication{sent: failed(newError(Closed, fmt.Sprintf("The producer of '%s' is closed", p.Topic)))}
	case p.client.closed.Load():
		return &Publication{sent: failed(newError(Closed, "The client is closed"))}
	}
	args := (&writer{}).uint(1, p.handle)
	for i := range messages {
		args.message(2, messages[i].encode())
	}
	sent := p.client.connection.send(ctx, callPublish, args)
	runtime.KeepAlive(p)
	return &Publication{sent: sent}
}

// Close closes the producer, after its publishes.
func (p *Producer) Close(ctx context.Context) error {
	if !p.closed.CompareAndSwap(false, true) {
		return nil
	}
	err := p.client.ok(ctx, callCloseHandle, (&writer{}).uint(1, p.handle))
	if err == nil {
		p.cleanup.Stop()
	}
	return err
}

// Consumer is a consumer of a topic, pulled with Receive and ReceiveUpTo; its receives run one at a time. A batch is
// acknowledged with the next receive only once it was returned: a receive that fails, or returns because its
// context ended, loses nothing. Safe for concurrent use.
type Consumer struct {
	client *Client
	// Topic is the consumer's topic.
	Topic     string
	handle    uint64
	closed    atomic.Bool
	cleanup   runtime.Cleanup
	turn      sync.Mutex
	delivered uint64
}

// Receive is the next message, waiting at most timeout; nil if none came.
func (c *Consumer) Receive(ctx context.Context, timeout time.Duration) (*Message, error) {
	messages, err := c.ReceiveUpTo(ctx, 1, timeout)
	if err != nil || len(messages) == 0 {
		return nil, err
	}
	return &messages[0], nil
}

// ReceiveUpTo is up to limit messages: it waits at most timeout for the first, then takes those already there, at
// most 16 MiB together or one larger message. It waits in the bridge in slices of at most a second, so a receive
// whose context ends holds the consumer a second at most.
func (c *Consumer) ReceiveUpTo(ctx context.Context, limit int, timeout time.Duration) ([]Message, error) {
	c.turn.Lock()
	defer c.turn.Unlock()
	deadline := time.Now().Add(timeout)
	for {
		slice := min(receiveSlice, time.Until(deadline))
		messages, err := c.receiveSlice(ctx, limit, slice)
		if err != nil || len(messages) > 0 || !time.Now().Before(deadline) {
			return messages, err
		}
	}
}

// receiveSlice is one Receive; it commits the batch only when it returns its messages.
func (c *Consumer) receiveSlice(ctx context.Context, limit int, wait time.Duration) ([]Message, error) {
	if c.closed.Load() {
		return nil, newError(Closed, fmt.Sprintf("The consumer of '%s' is closed", c.Topic))
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	millis := max(0, wait.Milliseconds())
	args := (&writer{}).uint(1, c.handle).uint(2, uint64(min(math.MaxInt32, max(1, limit)))).
		uint(3, uint64(millis)).uint(4, c.delivered)
	a, err := c.client.call(ctx, callReceive, args)
	runtime.KeepAlive(c)
	if err != nil {
		return nil, err
	}
	batch, messages, err := messagesOf(a)
	if err != nil {
		return nil, err
	}
	if len(messages) > 0 {
		c.delivered = batch
	}
	return messages, nil
}

// Seek moves to the first message at or after a time (Unix milliseconds); what was read and not received is dropped.
// A receive waiting meanwhile returns empty.
func (c *Consumer) Seek(ctx context.Context, timestampMillis int64) error {
	if c.closed.Load() {
		return newError(Closed, fmt.Sprintf("The consumer of '%s' is closed", c.Topic))
	}
	return c.client.ok(ctx, callSeek, (&writer{}).uint(1, c.handle).int(2, timestampMillis))
}

// Close closes the consumer.
func (c *Consumer) Close(ctx context.Context) error {
	if !c.closed.CompareAndSwap(false, true) {
		return nil
	}
	err := c.client.ok(ctx, callCloseHandle, (&writer{}).uint(1, c.handle))
	if err == nil {
		c.cleanup.Stop()
	}
	return err
}

// Cursor is a place in a topic, for Client.Consumer; closed in the bridge when it is garbage-collected.
type Cursor struct {
	handle uint64
}

// Metadata is a topic's metadata: named binary values.
type Metadata struct {
	client *Client
	// Topic is the metadata's topic.
	Topic string
}

// Keys are the metadata's keys.
func (m *Metadata) Keys(ctx context.Context) ([]string, error) {
	a, err := m.client.call(ctx, callKeys, topicArgs(m.Topic))
	if err != nil {
		return nil, err
	}
	data, err := expect(a, resultKeys, "Keys")
	if err != nil {
		return nil, err
	}
	all, err := fields(data)
	if err != nil {
		return nil, err
	}
	keys := []string{}
	for _, f := range all {
		if f.number == 1 && f.isBytes {
			keys = append(keys, string(f.data))
		}
	}
	return keys, nil
}

// Get is the value of a key, and false if it has none.
func (m *Metadata) Get(ctx context.Context, key string) ([]byte, bool, error) {
	a, err := m.client.call(ctx, callGet, topicArgs(m.Topic).string(2, key))
	if err != nil {
		return nil, false, err
	}
	data, err := expect(a, resultValue, "a Value")
	if err != nil {
		return nil, false, err
	}
	all, err := fields(data)
	if err != nil {
		return nil, false, err
	}
	for _, f := range all {
		if f.number == 1 && f.isBytes {
			return append([]byte{}, f.data...), true, nil
		}
	}
	return nil, false, nil
}

// Put puts the value of a key; a key is at most 127 bytes in UTF-8.
func (m *Metadata) Put(ctx context.Context, key string, value []byte) error {
	return m.client.ok(ctx, callPut, topicArgs(m.Topic).string(2, key).bytes(3, value))
}

// Remove removes a key.
func (m *Metadata) Remove(ctx context.Context, key string) error {
	return m.client.ok(ctx, callRemove, topicArgs(m.Topic).string(2, key))
}
