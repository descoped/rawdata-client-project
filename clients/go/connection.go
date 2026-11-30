package rawdata

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os/exec"
	"strings"
	"sync"
	"time"
)

// maxFrame is the largest answer the bridge sends: a publish of at most 512 MiB, and its framing.
const maxFrame = 513 << 20

// answer is the result's field and its message, or the error that took its place.
type answer struct {
	field int
	data  []byte
	err   error
}

// connection is the bridge process and its protocol: length-delimited Requests on its standard input, Responses on
// its standard output, matched by id since they come in any order.
type connection struct {
	cmd     *exec.Cmd
	stdin   io.WriteCloser
	writing sync.Mutex // orders the writes to stdin; never held while waiting for mu's holder to write
	mu      sync.Mutex // guards the fields below; never held across I/O, so the reader can always answer
	waiting map[uint64]chan answer
	nextID  uint64
	ended   error
	closed  bool // the input is closed
	exited  chan struct{}
	status  int
}

func startConnection(command []string, log *slog.Logger) (*connection, error) {
	if len(command) == 0 {
		return nil, newError(RuntimeMissing, "An empty command")
	}
	cmd := exec.Command(command[0], command[1:]...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, &Error{Kind: RuntimeMissing, Message: "The bridge did not start: " + err.Error(), cause: err}
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, &Error{Kind: RuntimeMissing, Message: "The bridge did not start: " + err.Error(), cause: err}
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return nil, &Error{Kind: RuntimeMissing, Message: "The bridge did not start: " + err.Error(), cause: err}
	}
	if err := cmd.Start(); err != nil {
		return nil, &Error{Kind: RuntimeMissing, Message: fmt.Sprintf("The bridge did not start (%s): %v",
			strings.Join(command, " "), err), cause: err}
	}
	c := &connection{cmd: cmd, stdin: stdin, waiting: map[uint64]chan answer{}, exited: make(chan struct{})}
	logged := make(chan struct{})
	go func() {
		defer close(logged)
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
	}()
	go func() {
		reason := c.read(bufio.NewReaderSize(stdout, 64<<10))
		<-logged
		err := cmd.Wait()
		var exit *exec.ExitError
		switch {
		case reason != nil:
		case errors.As(err, &exit) && exit.ExitCode() < 0:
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

// read reads answers until the bridge's output ends; a reason if the output broke the protocol.
func (c *connection) read(output *bufio.Reader) error {
	for {
		length, err := readFrameLength(output)
		if err == io.EOF {
			return nil
		}
		if err != nil {
			c.cmd.Process.Kill()
			return err
		}
		frame := make([]byte, length)
		if _, err := io.ReadFull(output, frame); err != nil {
			return fmt.Errorf("the bridge's output ended inside an answer: %w", err)
		}
		if err := c.answer(frame); err != nil {
			c.cmd.Process.Kill()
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
		waiting <- result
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

func (c *connection) end(reason error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.ended != nil {
		return
	}
	c.ended = reason
	for id, waiting := range c.waiting {
		waiting <- answer{err: &Error{Kind: BridgeEnded, Message: capitalized(reason.Error()), cause: reason}}
		delete(c.waiting, id)
	}
}

func capitalized(text string) string {
	if text == "" {
		return text
	}
	return strings.ToUpper(text[:1]) + text[1:]
}

// send sends a request; its answer comes on the channel, which has room for it.
func (c *connection) send(call int, args *writer) <-chan answer {
	result := make(chan answer, 1)
	c.writing.Lock()
	defer c.writing.Unlock()
	c.mu.Lock()
	if c.ended != nil {
		ended := c.ended
		c.mu.Unlock()
		result <- answer{err: &Error{Kind: BridgeEnded, Message: capitalized(ended.Error()), cause: ended}}
		return result
	}
	if c.closed {
		c.mu.Unlock()
		result <- answer{err: newError(BridgeEnded, "The bridge's input is closed")}
		return result
	}
	c.nextID++
	id := c.nextID
	c.waiting[id] = result
	c.mu.Unlock()
	frame := (&writer{}).uint(requestID, id).message(call, args).buf
	if _, err := c.stdin.Write(append(appendVarint(nil, uint64(len(frame))), frame...)); err != nil {
		c.mu.Lock()
		_, still := c.waiting[id]
		delete(c.waiting, id)
		c.mu.Unlock()
		if still {
			result <- answer{err: &Error{Kind: BridgeEnded, Message: "Writing to the bridge failed: " + err.Error(), cause: err}}
		}
	}
	return result
}

// call sends a request and waits for its answer, or for the context to end.
func (c *connection) call(ctx context.Context, call int, args *writer) (answer, error) {
	select {
	case a := <-c.send(call, args):
		return a, a.err
	case <-ctx.Done():
		return answer{}, ctx.Err()
	}
}

// closeInput ends the bridge's input: a bridge whose input ends closes its client and exits.
func (c *connection) closeInput() {
	c.writing.Lock()
	defer c.writing.Unlock()
	c.mu.Lock()
	closed := c.closed
	c.closed = true
	c.mu.Unlock()
	if !closed {
		c.stdin.Close()
	}
}

// waitForExit waits at most this long for the bridge to exit, then kills it.
func (c *connection) waitForExit(timeout time.Duration) error {
	select {
	case <-c.exited:
	case <-time.After(timeout):
		c.cmd.Process.Kill()
		<-c.exited
		return newError(BridgeEnded, fmt.Sprintf("The bridge did not exit within %s: killed", timeout))
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.status != 0 {
		return newError(BridgeEnded, fmt.Sprintf("The bridge exited with status %d", c.status))
	}
	return nil
}

// kill kills the bridge at once, as a crash does.
func (c *connection) kill() {
	c.cmd.Process.Kill()
	<-c.exited
}
