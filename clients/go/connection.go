package rawdata

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os/exec"
	"slices"
	"strings"
	"sync"
	"time"
)

// maxFrame is the largest answer the bridge sends: a publish of at most 512 MiB, and its framing.
const maxFrame = 513 << 20

// maxQueued is how many bytes of requests wait for the bridge's input at most. A call that finds the queue full
// waits for room, or for its context to end; a request larger than this is taken alone, when the queue is empty.
const maxQueued = 64 << 20

// answer is the result's field and its message, or the error that took its place.
type answer struct {
	field int
	data  []byte
	err   error
}

// pending is a request's answer to come: done is closed once a is set, so any number of waits see it.
type pending struct {
	done chan struct{}
	a    answer
}

func newPending() *pending {
	return &pending{done: make(chan struct{})}
}

// settle sets the answer; its caller makes sure it is called once (it removed the request from waiting).
func (p *pending) settle(a answer) *pending {
	p.a = a
	close(p.done)
	return p
}

func failed(err error) *pending {
	return newPending().settle(answer{err: err})
}

// wait waits for the answer, or for the context to end.
func (p *pending) wait(ctx context.Context) (answer, error) {
	select {
	case <-p.done:
		return p.a, p.a.err
	case <-ctx.Done():
		return answer{}, ctx.Err()
	}
}

// request is a request waiting for the bridge's input: head is its framing and every field but the call's
// arguments, body the arguments, written as they were built.
type request struct {
	head, body []byte
}

func (r *request) size() int {
	return len(r.head) + len(r.body)
}

// connection is the bridge process and its protocol: length-delimited Requests on its standard input, written in
// the order they were sent by a goroutine of its own, and Responses on its standard output, matched by id since they
// come in any order. No call ever blocks on the bridge's input: it waits for room in the queue, or for its context.
type connection struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	mu     sync.Mutex // guards the fields below; never held across I/O, so the reader and writer always go on
	queue  []*request
	queued int // bytes in the queue and the request being written
	// waiters are the sends waiting for room, in the order they came: the first is told when room is made, and
	// takes it before any later send, so a large request is never passed over for good.
	waiters []*waiter
	wake    chan struct{} // the writer's signal: a request queued, or the input closed
	inputs  bool          // the input is open: closing it writes what is queued, then closes stdin
	ended   error
	nextID  uint64
	// waiting are the requests sent and not answered, by id.
	waiting map[uint64]*pending
	exited  chan struct{}
	status  int
}

func startConnection(command []string, log *slog.Logger) (*connection, error) {
	if len(command) == 0 {
		return nil, newError(RuntimeMissing, "An empty command")
	}
	notStarted := func(err error) error {
		return &Error{Kind: RuntimeMissing, Message: "The bridge did not start: " + err.Error(), cause: err}
	}
	cmd := exec.Command(command[0], command[1:]...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, notStarted(err)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, notStarted(err)
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return nil, notStarted(err)
	}
	if err := cmd.Start(); err != nil {
		return nil, &Error{Kind: RuntimeMissing, Message: fmt.Sprintf("The bridge did not start (%s): %v",
			strings.Join(command, " "), err), cause: err}
	}
	c := &connection{cmd: cmd, stdin: stdin, wake: make(chan struct{}, 1),
		inputs: true, waiting: map[uint64]*pending{}, exited: make(chan struct{})}
	logged := make(chan struct{})
	go func() {
		defer close(logged)
		forward(stderr, log)
	}()
	go c.write()
	go func() {
		reason := c.read(bufio.NewReaderSize(stdout, 64<<10))
		<-logged
		err := cmd.Wait()
		switch exit, ok := errors.AsType[*exec.ExitError](err); {
		case reason != nil:
		case ok && exit.ExitCode() < 0:
			reason = fmt.Errorf("the bridge ended by %s", exit.String())
		default:
			reason = fmt.Errorf("the bridge ended with status %d", cmd.ProcessState.ExitCode())
		}
		c.mu.Lock()
		c.status = cmd.ProcessState.ExitCode()
		c.mu.Unlock()
		c.end(reason)
		close(c.exited)
	}()
	return c, nil
}

// forward forwards the bridge's log lines, at their level.
func forward(stderr io.Reader, log *slog.Logger) {
	lines := bufio.NewScanner(stderr)
	lines.Buffer(make([]byte, 64<<10), 1<<20)
	for lines.Scan() {
		line := lines.Text()
		switch {
		case strings.Contains(line, " ERROR "):
			log.Error(line)
		case strings.Contains(line, " WARN "):
			log.Warn(line)
		default:
			log.Info(line)
		}
	}
	_, _ = io.Copy(io.Discard, stderr)
}

// write writes the queued requests to the bridge's input, in order, until the input is closed or the bridge ends.
func (c *connection) write() {
	for {
		c.mu.Lock()
		for len(c.queue) == 0 && c.inputs && c.ended == nil {
			c.mu.Unlock()
			<-c.wake
			c.mu.Lock()
		}
		if c.ended != nil || len(c.queue) == 0 { // ended: its requests are answered by end; or the input is closed
			c.queue = nil
			c.mu.Unlock()
			_ = c.stdin.Close()
			return
		}
		next := c.queue[0]
		c.queue[0] = nil
		c.queue = c.queue[1:]
		c.mu.Unlock()
		_, err := c.stdin.Write(next.head)
		if err == nil {
			_, err = c.stdin.Write(next.body)
		}
		c.mu.Lock()
		c.queued -= next.size()
		if err != nil {
			// the bridge closed its input, so it ends: the reader reads the answers it gave and ends the
			// connection with the bridge's exit; a send meanwhile finds the input closed
			c.inputs = false
			c.queue = nil
			c.queued = 0
			c.wakeAll()
			c.mu.Unlock()
			_ = c.stdin.Close()
			return
		}
		c.roomMade()
		c.mu.Unlock()
	}
}

// waiter is a send waiting for room.
type waiter struct {
	ready chan struct{}
}

// fits tells whether a request of this size has room in the queue; mu is held.
func (c *connection) fits(size int) bool {
	return c.queued == 0 || c.queued+size <= maxQueued
}

// roomMade tells the first send waiting for room to look again; mu is held.
func (c *connection) roomMade() {
	if len(c.waiters) > 0 {
		select {
		case c.waiters[0].ready <- struct{}{}:
		default:
		}
	}
}

// wakeAll tells every send waiting for room to look again, as the connection ended or its input closed; mu is held.
func (c *connection) wakeAll() {
	for _, w := range c.waiters {
		select {
		case w.ready <- struct{}{}:
		default:
		}
	}
}

// wakeWriter tells the writer to look at the queue again; mu is held.
func (c *connection) wakeWriter() {
	select {
	case c.wake <- struct{}{}:
	default:
	}
}

// read reads answers until the bridge's output ends; a reason if the output broke the protocol.
func (c *connection) read(output *bufio.Reader) error {
	for {
		length, err := readFrameLength(output)
		if err == io.EOF {
			return nil
		}
		if err != nil {
			_ = c.cmd.Process.Kill()
			return err
		}
		frame := make([]byte, length)
		if _, err := io.ReadFull(output, frame); err != nil {
			return fmt.Errorf("the bridge's output ended inside an answer: %w", err)
		}
		if err := c.answer(frame); err != nil {
			_ = c.cmd.Process.Kill()
			return err
		}
	}
}

func readFrameLength(output io.ByteReader) (uint64, error) {
	var length uint64
	for shift := uint(0); shift < 70; shift += 7 {
		b, err := output.ReadByte()
		if err != nil {
			if shift > 0 && err == io.EOF {
				return 0, fmt.Errorf("the bridge's output ended inside a length")
			}
			return 0, err
		}
		length |= uint64(b&0x7f) << shift
		if b < 0x80 {
			if length > maxFrame {
				return 0, protocolError(fmt.Sprintf("A frame of %d bytes", length))
			}
			return length, nil
		}
	}
	return 0, protocolError("A length of more than ten bytes")
}

func (c *connection) answer(frame []byte) error {
	all, err := fields(frame)
	if err != nil {
		return err
	}
	var id uint64
	result := answer{err: protocolError("An answer without a result")}
	for _, f := range all {
		if f.number == responseID && !f.isBytes {
			id = f.varint
		} else if f.isBytes {
			result = answer{field: f.number, data: f.data}
		}
	}
	if result.err == nil && result.field == resultError {
		result = answer{err: errorOf(result.data)}
	}
	c.mu.Lock()
	waiting, ok := c.waiting[id]
	delete(c.waiting, id)
	c.mu.Unlock()
	if ok {
		waiting.settle(result)
	}
	return nil
}

func errorOf(data []byte) error {
	all, err := fields(data)
	if err != nil {
		return err
	}
	e := &Error{Kind: Internal}
	for _, f := range all {
		switch {
		case f.number == 1 && !f.isBytes:
			e.Kind = Kind(f.varint)
		case f.number == 2 && f.isBytes:
			e.Message = string(f.data)
		case f.number == 3 && f.isBytes:
			e.Topic = string(f.data)
		case f.number == 4 && f.isBytes && len(f.data) == 16:
			id := ID(f.data)
			e.ID = &id
		}
	}
	if _, known := kindNames[e.Kind]; !known || e.Kind >= BridgeEnded {
		e.Kind = Internal
	}
	return e
}

func bridgeEnded(reason error) *Error {
	return &Error{Kind: BridgeEnded, Message: capitalized(reason.Error()), cause: reason}
}

// end fails every request not answered, and every send after it, with BridgeEnded.
func (c *connection) end(reason error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.ended != nil {
		return
	}
	c.ended = reason
	for id, waiting := range c.waiting {
		waiting.settle(answer{err: bridgeEnded(reason)})
		delete(c.waiting, id)
	}
	c.wakeAll()
	c.wakeWriter()
}

func capitalized(text string) string {
	if text == "" {
		return text
	}
	return strings.ToUpper(text[:1]) + text[1:]
}

// send queues a request and returns its answer to come. While the queue is full it waits for room, or for the
// context to end, which then is the answer.
func (c *connection) send(ctx context.Context, call int, args *writer) *pending {
	return c.enqueue(ctx, call, args, true)
}

// post queues a small request without waiting for room: for a cleanup, which must not block.
func (c *connection) post(call int, args *writer) *pending {
	return c.enqueue(context.Background(), call, args, false)
}

func (c *connection) enqueue(ctx context.Context, call int, args *writer, wait bool) *pending {
	body := args.buf
	// the head: the frame's length, the id, and the call's tag and length; the arguments follow as they were built
	fieldsTail := appendVarint(appendVarint(nil, uint64(call)<<3|2), uint64(len(body)))
	size := 1 + 10 + len(fieldsTail) + len(body) + 10 // at most: the id's tag and varint, the frame's length
	c.mu.Lock()
	defer c.mu.Unlock()
	if failure := c.refusal(); failure != nil {
		return failure
	}
	if wait && (len(c.waiters) > 0 || !c.fits(size)) {
		w := &waiter{ready: make(chan struct{}, 1)}
		c.waiters = append(c.waiters, w)
		for {
			c.mu.Unlock()
			var cancelled error
			select {
			case <-w.ready:
			case <-ctx.Done():
				cancelled = ctx.Err()
			}
			c.mu.Lock()
			failure := c.refusal()
			if cancelled != nil && failure == nil {
				failure = failed(cancelled)
			}
			if failure != nil {
				c.leave(w)
				return failure
			}
			if c.waiters[0] == w && c.fits(size) {
				c.leave(w)
				break
			}
		}
	}
	c.nextID++
	id := c.nextID
	fieldsHead := append(appendVarint([]byte{requestID << 3}, id), fieldsTail...)
	head := append(appendVarint(make([]byte, 0, len(fieldsHead)+10), uint64(len(fieldsHead)+len(body))), fieldsHead...)
	r := &request{head: head, body: body}
	p := newPending()
	c.waiting[id] = p
	c.queue = append(c.queue, r)
	c.queued += r.size()
	c.wakeWriter()
	c.roomMade() // the next waiter may fit too
	return p
}

// refusal is the answer of a send the connection no longer takes, or nil; mu is held.
func (c *connection) refusal() *pending {
	if c.ended != nil {
		return failed(bridgeEnded(c.ended))
	}
	if !c.inputs {
		return failed(newError(BridgeEnded, "The bridge's input is closed"))
	}
	return nil
}

// leave takes a waiter out of the line, and tells the next first one to look; mu is held.
func (c *connection) leave(w *waiter) {
	if i := slices.Index(c.waiters, w); i >= 0 {
		c.waiters = slices.Delete(c.waiters, i, i+1)
	}
	c.roomMade()
}

// call sends a request and waits for its answer, or for the context to end.
func (c *connection) call(ctx context.Context, call int, args *writer) (answer, error) {
	return c.send(ctx, call, args).wait(ctx)
}

// closeInput ends the bridge's input once what is queued is written: a bridge whose input ends closes its client
// and exits. It never blocks.
func (c *connection) closeInput() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inputs {
		c.inputs = false
		c.wakeAll()
		c.wakeWriter()
	}
}

// waitForExit waits at most this long for the bridge to exit, then kills it.
func (c *connection) waitForExit(timeout time.Duration) error {
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-c.exited:
	case <-timer.C:
		c.kill()
		return newError(BridgeEnded, fmt.Sprintf("The bridge did not exit within %s: killed", timeout))
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.status != 0 {
		return newError(BridgeEnded, fmt.Sprintf("The bridge exited with status %d", c.status))
	}
	return nil
}

// kill kills the bridge at once, as a crash does, and waits until it is gone.
func (c *connection) kill() {
	_ = c.cmd.Process.Kill()
	<-c.exited
}
