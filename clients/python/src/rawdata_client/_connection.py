"""The bridge process and its protocol: length-delimited ``Request``s on its standard input, ``Response``s on its
standard output, matched by id since they come in any order.

Requests are queued in the order they are sent and written by a thread of the connection's own, so no caller (no
event loop) ever waits on the bridge's input; the order of the queue is the order the bridge runs a handle's
requests in. Answers are read by another thread, which completes each request's ``Future``."""

from __future__ import annotations

import logging
import queue
import subprocess
import threading
from collections.abc import Callable, Sequence
from concurrent.futures import Future
from typing import IO

from . import _codec
from .errors import BY_CODE, BridgeEndedError, ProtocolMismatchError, RawdataError, RuntimeNotFoundError

_MAX_FRAME = 513 * 1024 * 1024
MAX_QUEUED_BYTES = 64 * 1024 * 1024  # requests queued for the writer beyond the first; a larger one goes in alone
_LOG = logging.getLogger("rawdata_bridge")

Answer = tuple[int, bytes]  # the result's field, and its message


def _error(payload: bytes) -> RawdataError:
    import uuid

    code, message, topic, id = 0, "", None, None
    for number, value in _codec.fields(payload):
        if number == 1 and isinstance(value, int):
            code = value
        elif number == 2 and isinstance(value, bytes):
            message = value.decode("utf-8")
        elif number == 3 and isinstance(value, bytes) and value:
            topic = value.decode("utf-8")
        elif number == 4 and isinstance(value, bytes) and len(value) == 16:
            id = uuid.UUID(bytes=value)
    return BY_CODE.get(code, RawdataError)(message, topic, id)


def _read_exactly(stream: IO[bytes], count: int) -> bytes | None:
    chunks = []
    while count:
        chunk = stream.read(count)
        if not chunk:
            return None
        chunks.append(chunk)
        count -= len(chunk)
    return b"".join(chunks)


def read_frame(stream: IO[bytes]) -> bytes | None:
    """One length-delimited frame; None at the end of the stream between frames."""
    length = 0
    shift = 0
    while True:
        byte = stream.read(1)
        if not byte:
            if shift == 0:
                return None
            raise EOFError("The stream ended inside a frame's length")
        length |= (byte[0] & 0x7F) << shift
        if byte[0] < 0x80:
            break
        shift += 7
        if shift >= 64:
            raise _codec.ProtocolError("A frame length past 64 bits")
    if length > _MAX_FRAME:
        raise _codec.ProtocolError(f"A frame of {length} bytes")
    frame = _read_exactly(stream, length)
    if frame is None:
        raise EOFError("The stream ended inside a frame")
    return frame


class _Request:
    __slots__ = ("body", "future", "head", "id", "reserved", "size")

    def __init__(
        self, request_id: int, call: int, body: bytes | bytearray, future: Future[Answer], reserved: int
    ) -> None:
        self.id = request_id
        self.reserved = reserved
        self.future = future
        self.body = body
        self.head = (
            _codec.Writer().number(_codec.REQUEST_ID, request_id).to_bytes()
            + _codec.varint(call << 3 | 2)
            + _codec.varint(len(body))
        )
        self.size = len(self.head) + len(body)


def settle(future: Future[Answer], result: Answer | None = None, error: BaseException | None = None) -> None:
    """Completes a request's future once; one cancelled meanwhile is left as it is."""
    if future.set_running_or_notify_cancel():
        if error is not None:
            future.set_exception(error)
        else:
            assert result is not None
            future.set_result(result)


class Connection:
    """Thread-safe; free-threading safe: every shared field is guarded by ``_lock`` or ``_space``, and the queue and
    the orphans a finalizer touches take no lock a caller may hold."""

    def __init__(self, command: Sequence[str]) -> None:
        try:
            self._process = subprocess.Popen(
                list(command), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0
            )
        except OSError as e:
            raise RuntimeNotFoundError(f"The bridge did not start ({' '.join(command)}): {e}") from e
        self._lock = threading.Lock()  # _waiting, _ended, _input_closed, _next_id, and the queue's order
        self._waiting: dict[int, Future[Answer]] = {}
        self._ended: str | None = None
        self._input_closed = False
        self._next_id = 0
        self._space = threading.Condition()  # _queued, and the callbacks waiting for room
        self._queued = 0
        self._space_waiters: list[Callable[[], None]] = []
        # SimpleQueue: its put is reentrant, so a finalizer can end the input from any thread
        self._requests: queue.SimpleQueue[_Request | None] = queue.SimpleQueue()
        threading.Thread(target=self._write_requests, name="rawdata-bridge-writer", daemon=True).start()
        threading.Thread(target=self._read_answers, name="rawdata-bridge-reader", daemon=True).start()
        threading.Thread(target=self._forward_log, name="rawdata-bridge-log", daemon=True).start()

    def send(self, call: int, arguments: _codec.Writer, *, wait: bool = True) -> Future[Answer] | None:
        """Queues a request and returns its future without waiting for the answer. While more than
        ``MAX_QUEUED_BYTES`` are queued it waits for room, or, without ``wait``, returns None (see ``on_space``)."""
        body = arguments.payload()
        size = len(body) + 32
        with self._space:
            while self._queued and self._queued + size > MAX_QUEUED_BYTES:
                if not wait:
                    return None
                self._space.wait()
            self._queued += size
        future: Future[Answer] = Future()
        try:
            with self._lock:
                if self._ended is not None:
                    raise BridgeEndedError(self._ended)
                if self._input_closed:
                    raise BridgeEndedError("The bridge's input is closed")
                self._next_id += 1
                self._waiting[self._next_id] = future
                self._requests.put(_Request(self._next_id, call, body, future, size))  # in order, under the lock
        except BaseException:
            self._release(size)
            raise
        return future

    def call(self, call: int, arguments: _codec.Writer) -> Answer:
        future = self.send(call, arguments)
        assert future is not None
        return future.result()

    def on_space(self, callback: Callable[[], None]) -> None:
        """Calls ``callback`` once, on the writer's thread, when queued requests have been written."""
        with self._space:
            self._space_waiters.append(callback)

    def close_input(self) -> None:
        """Ends the bridge's input after the requests queued: a bridge whose input ends closes its client and exits.
        Never blocks."""
        with self._lock:
            if self._input_closed:
                return
            self._input_closed = True
            self._requests.put(None)

    def abandon(self) -> None:
        """Ends the bridge's input without taking a lock, for a finalizer, which may run on a thread that holds one.
        Only for a connection nobody sends on any more."""
        self._requests.put(None)

    def exited(self) -> int | None:
        """The bridge's exit status, or None while it runs."""
        return self._process.poll()

    def wait_for_exit(self, timeout: float) -> None:
        try:
            status = self._process.wait(timeout)
        except subprocess.TimeoutExpired:
            self.kill()
            raise BridgeEndedError(f"The bridge did not exit within {timeout} s: killed") from None
        if status != 0:
            raise BridgeEndedError(f"The bridge exited with status {status}")

    def kill(self, wait: bool = True) -> None:
        """Kills the bridge; without ``wait``, the reader thread reaps it when its output ends."""
        self._process.kill()
        if wait:
            self._process.wait()

    def _release(self, size: int) -> None:
        with self._space:
            self._queued -= size
            self._space.notify_all()
            waiters, self._space_waiters = self._space_waiters, []
        for waiter in waiters:
            waiter()

    def _fail(self, request_id: int, error: BaseException) -> None:
        with self._lock:
            future = self._waiting.pop(request_id, None)
        if future is not None:
            settle(future, error=error)

    def _write_requests(self) -> None:
        stdin = self._process.stdin
        assert stdin is not None
        broken: str | None = None
        while True:
            request = self._requests.get()
            if request is None:
                break
            try:
                if broken is None:
                    stdin.write(_codec.varint(request.size) + request.head)
                    stdin.write(request.body)
                    stdin.flush()
            except (OSError, ValueError) as e:
                broken = f"The bridge took no more requests: {e}"
            finally:
                request.body = b""  # the request's bytes are freed once written
                self._release(request.reserved)
            if broken is not None:
                self._fail(request.id, BridgeEndedError(broken))
        try:
            stdin.close()
        except OSError:
            pass

    def _read_answers(self) -> None:
        stdout = self._process.stdout
        assert stdout is not None
        reason = "The bridge ended"
        try:
            while True:
                frame = read_frame(stdout)
                if frame is None:
                    break
                request_id, result = 0, None
                for number, value in _codec.fields(frame):
                    if number == _codec.RESPONSE_ID and isinstance(value, int):
                        request_id = value
                    elif isinstance(value, bytes):
                        result = (number, value)
                with self._lock:
                    future = self._waiting.pop(request_id, None)
                if future is None:
                    continue
                if result is None:
                    settle(future, error=ProtocolMismatchError("An answer without a result"))
                elif result[0] == _codec.ERROR:
                    settle(future, error=_error(result[1]))
                else:
                    settle(future, result)
        except Exception as e:  # noqa: BLE001 - whatever stops the reader ends the connection, never hangs callers
            reason = f"Reading the bridge's answers failed: {e!r}"
            self.close_input()  # a bridge whose input ends exits
        with self._lock:
            self._ended = reason
            waiting, self._waiting = self._waiting, {}
        for future in waiting.values():
            settle(future, error=BridgeEndedError(reason))
        self._process.wait()  # reaped here, so no bridge outlives its connection as a zombie
        stdout.close()

    def _forward_log(self) -> None:
        stderr = self._process.stderr
        assert stderr is not None
        with stderr:
            for raw in stderr:
                line = raw.decode("utf-8", "replace").rstrip()
                if " ERROR " in line:
                    _LOG.error("%s", line)
                elif " WARN " in line:
                    _LOG.warning("%s", line)
                else:
                    _LOG.info("%s", line)
