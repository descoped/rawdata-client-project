"""The bridge process and its protocol: length-delimited ``Request``s on its standard input, ``Response``s on its
standard output, matched by id since they come in any order."""

from __future__ import annotations

import logging
import subprocess
import threading
from collections.abc import Sequence
from concurrent.futures import Future
from typing import IO

from . import _codec
from .errors import BY_CODE, BridgeEndedError, ProtocolMismatchError, RawdataError, RuntimeNotFoundError

_MAX_FRAME = 513 * 1024 * 1024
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


class Connection:
    def __init__(self, command: Sequence[str]) -> None:
        try:
            self._process = subprocess.Popen(
                list(command), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0
            )
        except OSError as e:
            raise RuntimeNotFoundError(f"The bridge did not start ({' '.join(command)}): {e}") from e
        self._stdin = self._process.stdin
        self._write = threading.Lock()
        self._lock = threading.Lock()
        self._waiting: dict[int, Future[Answer]] = {}
        self._ended: str | None = None
        self._next_id = 0
        threading.Thread(target=self._read_answers, name="rawdata-bridge-reader", daemon=True).start()
        threading.Thread(target=self._forward_log, name="rawdata-bridge-log", daemon=True).start()

    def send(self, call: int, arguments: _codec.Writer) -> Future[Answer]:
        """Sends a request without waiting for its answer."""
        future: Future[Answer] = Future()
        with self._lock:
            if self._ended is not None:
                raise BridgeEndedError(self._ended)
            self._next_id += 1
            request_id = self._next_id
            self._waiting[request_id] = future
        frame = _codec.Writer().number(_codec.REQUEST_ID, request_id).message(call, arguments).to_bytes()
        try:
            with self._write:
                if self._stdin is None:
                    raise BrokenPipeError("the bridge's input is closed")
                self._stdin.write(_codec.varint(len(frame)) + frame)
                self._stdin.flush()
        except (OSError, ValueError) as e:
            with self._lock:
                self._waiting.pop(request_id, None)
            raise BridgeEndedError(f"The bridge took no more requests: {e}") from e
        return future

    def call(self, call: int, arguments: _codec.Writer) -> Answer:
        return self.send(call, arguments).result()

    def close_input(self, wait: bool = True) -> None:
        """Ends the bridge's input: a bridge whose input ends closes its client and exits. Without ``wait`` it does
        nothing if a write is under way (for a finalizer, which must never block on a lock its thread may hold)."""
        if not self._write.acquire(blocking=wait):
            return
        try:
            if self._stdin is not None:
                try:
                    self._stdin.close()
                except OSError:
                    pass
                self._stdin = None
        finally:
            self._write.release()

    def wait_for_exit(self, timeout: float) -> None:
        try:
            status = self._process.wait(timeout)
        except subprocess.TimeoutExpired:
            self._process.kill()
            self._process.wait()
            raise BridgeEndedError(f"The bridge did not exit within {timeout} s: killed") from None
        if status != 0:
            raise BridgeEndedError(f"The bridge exited with status {status}")

    def kill(self) -> None:
        self._process.kill()
        self._process.wait()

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
                    future.set_exception(ProtocolMismatchError("An answer without a result"))
                elif result[0] == _codec.ERROR:
                    future.set_exception(_error(result[1]))
                else:
                    future.set_result(result)
        except Exception as e:  # noqa: BLE001 - whatever stops the reader ends the connection, never hangs callers
            reason = f"Reading the bridge's answers failed: {e!r}"
        with self._lock:
            self._ended = reason
            waiting, self._waiting = self._waiting, {}
        for future in waiting.values():
            future.set_exception(BridgeEndedError(reason))

    def _forward_log(self) -> None:
        stderr = self._process.stderr
        assert stderr is not None
        for raw in stderr:
            line = raw.decode("utf-8", "replace").rstrip()
            if " ERROR " in line:
                _LOG.error("%s", line)
            elif " WARN " in line:
                _LOG.warning("%s", line)
            else:
                _LOG.info("%s", line)
