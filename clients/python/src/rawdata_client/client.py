"""The client, its producers, consumers, cursors and metadata."""

from __future__ import annotations

import os
import threading
import uuid
from collections import deque
from collections.abc import Iterable, Mapping, Sequence
from concurrent.futures import Future
from types import TracebackType

from . import _codec, _runtime
from ._connection import Answer, Connection
from .errors import BridgeEndedError, ClosedError, ProtocolMismatchError
from .message import Message

PROTOCOL_VERSION = 1
EXIT_TIMEOUT = 30.0


def _expect(answer: Answer, field: int, what: str) -> bytes:
    if answer[0] != field:
        raise ProtocolMismatchError(f"Expected {what}, got the result field {answer[0]}")
    return answer[1]


def _handle(answer: Answer) -> int:
    for number, value in _codec.fields(_expect(answer, _codec.HANDLE, "a Handle")):
        if number == 1 and isinstance(value, int):
            return value
    return 0


def _messages(answer: Answer) -> tuple[int, list[Message]]:
    batch, messages = 0, []
    for number, value in _codec.fields(_expect(answer, _codec.MESSAGES, "Messages")):
        if number == 1 and isinstance(value, bytes):
            messages.append(Message._decode(value))
        elif number == 2 and isinstance(value, int):
            batch = value
    return batch, messages


def _topic(topic: str) -> _codec.Writer:
    return _codec.Writer().string(1, topic)


class Client:
    """A rawdata client in a bridge process of its own: topics of messages ordered by id, with producers, consumers,
    cursors and metadata. Thread-safe. ``close()`` (or leaving its ``with`` block) closes it and waits for the bridge
    to exit, which uploads the Avro providers' windows."""

    def __init__(self, connection: Connection, bridge_version: str, providers: list[str]) -> None:
        self._connection = connection
        self._closed = threading.Event()
        self._orphans: deque[int] = deque()  # handles whose owners were garbage-collected, closed with the next call
        self.bridge_version = bridge_version
        self.providers = providers

    @staticmethod
    def open(
        provider: str,
        config: Mapping[str, str] | None = None,
        *,
        runtime: str | os.PathLike[str] | None = None,
        command: Sequence[str] | None = None,
        max_heap: str = "1g",
        java_options: Iterable[str] = (),
    ) -> Client:
        """Starts the bridge and opens its client.

        :param provider: ``filesystem``, ``gcs``, ``s3``, ``postgres``, ``memory`` or ``discard``
        :param config: the provider's keys, as the Java providers read them, such as ``s3.bucket-name``
        :param runtime: the runtime folder; by default ``RAWDATA_BRIDGE_RUNTIME``, then the one in this package
        :param command: the whole command that starts the bridge, instead of a runtime
        :param max_heap: the bridge's largest heap, as ``-Xmx`` takes it: at least three times the largest publish
        :raises RuntimeNotFoundError: no runtime, or the bridge did not start
        :raises InvalidArgumentError: the provider refuses its configuration, or the bridge lacks it
        :raises UnsupportedError: the bridge speaks another protocol version
        """
        if command is None:
            folder = _runtime.locate(runtime)
            command = [
                str(_runtime.java(folder)),
                f"-Xmx{max_heap}",
                "-XX:+UseSerialGC",
                *java_options,
                "-jar",
                str(folder / _runtime.LAUNCHER),
            ]
        connection = Connection(command)
        arguments = _codec.Writer().number(2, PROTOCOL_VERSION)
        for key, value in {**(config or {}), "rawdata.client.provider": provider}.items():
            arguments.message(1, _codec.Writer().string(1, key).string(2, value))
        try:
            answer = connection.call(_codec.OPEN, arguments)
        except BaseException:
            connection.close_input()
            try:
                connection.wait_for_exit(5)
            except BridgeEndedError:
                pass
            raise
        if answer[0] != _codec.OPENED:
            connection.kill()
            raise ProtocolMismatchError("Open was not answered with Opened: the bridge is older than protocol 1")
        version = ""
        providers: list[str] = []
        for number, field_value in _codec.fields(answer[1]):
            if number == 2 and isinstance(field_value, bytes):
                version = field_value.decode("utf-8")
            elif number == 3 and isinstance(field_value, bytes):
                providers.append(field_value.decode("utf-8"))
        return Client(connection, version, providers)

    def _call(self, call: int, arguments: _codec.Writer) -> Answer:
        return self._send(call, arguments).result()

    def _send(self, call: int, arguments: _codec.Writer) -> Future[Answer]:
        if self._closed.is_set():
            raise ClosedError("The client is closed")
        while self._orphans:
            try:
                handle = self._orphans.popleft()
            except IndexError:
                break
            self._connection.send(_codec.CLOSE_HANDLE, _codec.Writer().number(1, handle))
        return self._connection.send(call, arguments)

    def _forget(self, handle: int) -> None:
        """Called by finalizers, which may run on a thread holding the connection's locks: the handle is only queued,
        without a lock, and closed in the bridge before the client's next call."""
        self._orphans.append(handle)

    def producer(self, topic: str) -> Producer:
        """A producer of a topic. Only one process writes a topic: a second one raises ``WriterConflictError``."""
        return Producer(self, topic, _handle(self._call(_codec.OPEN_PRODUCER, _topic(topic))))

    def consumer(self, topic: str, cursor: Cursor | None = None) -> Consumer:
        """A consumer of a topic, from its start, or after (or at, if inclusive) a cursor."""
        arguments = _topic(topic).number(2, cursor._handle if cursor else 0)
        return Consumer(self, topic, _handle(self._call(_codec.OPEN_CONSUMER, arguments)))

    def cursor_at_id(self, topic: str, id: uuid.UUID, inclusive: bool = False) -> Cursor:
        """A cursor at a message's id."""
        arguments = _topic(topic).bytes(2, id.bytes).bool(4, inclusive)
        return Cursor(self, _handle(self._call(_codec.OPEN_CURSOR, arguments)))

    def cursor_at_position(
        self, topic: str, position: str, inclusive: bool, approx_timestamp_millis: int, tolerance_seconds: float
    ) -> Cursor:
        """A cursor at a position, looked for within ``tolerance_seconds`` of a time; raises
        ``NoSuchPositionError`` if it is not found there."""
        seconds = int(tolerance_seconds)
        nanos = int(round((tolerance_seconds - seconds) * 1e9))
        arguments = (
            _topic(topic).string(3, position).bool(4, inclusive).number(5, approx_timestamp_millis).number(6, seconds)
        )
        arguments.number(7, nanos)
        return Cursor(self, _handle(self._call(_codec.OPEN_CURSOR, arguments)))

    def last_message(self, topic: str) -> Message | None:
        """The topic's last message, or None."""
        _, messages = _messages(self._call(_codec.LAST_MESSAGE, _topic(topic)))
        return messages[0] if messages else None

    def flush(self, topic: str) -> None:
        """Uploads the topic's open window and waits (Avro providers); nothing to do for the others."""
        _expect(self._call(_codec.FLUSH, _topic(topic)), _codec.OK, "Ok")

    def metadata(self, topic: str) -> Metadata:
        """The topic's metadata: named binary values."""
        return Metadata(self, topic)

    def close(self) -> None:
        """Closes the client (the Avro providers upload their windows) and waits for the bridge to exit."""
        if self._closed.is_set():
            return
        self._closed.set()
        try:
            self._connection.call(_codec.CLOSE, _codec.Writer())
        except BaseException:
            self._connection.close_input()
            try:
                self._connection.wait_for_exit(EXIT_TIMEOUT)
            except BridgeEndedError:
                pass  # the first error is the one to raise
            raise
        self._connection.close_input()
        self._connection.wait_for_exit(EXIT_TIMEOUT)

    @property
    def closed(self) -> bool:
        """Whether ``close`` was called."""
        return self._closed.is_set()

    def _kill_bridge(self) -> None:
        """Kills the bridge at once, as a crash does: for tests of recovery."""
        self._connection.kill()

    def __enter__(self) -> Client:
        return self

    def __exit__(
        self, kind: type[BaseException] | None, error: BaseException | None, trace: TracebackType | None
    ) -> None:
        self.close()

    def __del__(self) -> None:
        # Without waiting and without blocking: the bridge closes its client when its input ends, also after this
        # process exits. A finalizer may run on a thread that holds the connection's locks, so it takes none.
        if not getattr(self, "_closed", threading.Event()).is_set() and hasattr(self, "_connection"):
            self._closed.set()
            self._connection.close_input(wait=False)


class Publication:
    """A publish sent and not yet answered."""

    def __init__(self, future: Future[Answer]) -> None:
        self._future = future

    def wait(self, timeout: float | None = None) -> None:
        """Waits until the provider has written the publish; raises ``concurrent.futures.TimeoutError`` (not a
        ``RawdataError``) if ``timeout`` seconds pass first, and the publish goes on."""
        _expect(self._future.result(timeout), _codec.OK, "Ok")


class Producer:
    """A producer of a topic. Its publishes are written in the order they are sent, also when ``send`` does not wait
    for each one."""

    def __init__(self, client: Client, topic: str, handle: int) -> None:
        self._client = client
        self.topic = topic
        self._handle = handle
        self._closed = False

    def publish(self, messages: Iterable[Message]) -> None:
        """Publishes messages and waits until the provider has written them, as it writes every publish: the Avro
        providers write them to the upload window's file, which survives a crash."""
        self.send(messages).wait()

    def send(self, messages: Iterable[Message]) -> Publication:
        """Sends a publish without waiting for it."""
        if self._closed:
            raise ClosedError(f"The producer of '{self.topic}' is closed")
        arguments = _codec.Writer().number(1, self._handle)
        for message in messages:
            arguments.message(2, message._encode())
        return Publication(self._client._send(_codec.PUBLISH, arguments))

    def close(self) -> None:
        """Closes the producer, after its publishes."""
        if not self._closed:
            self._closed = True
            _expect(self._client._call(_codec.CLOSE_HANDLE, _codec.Writer().number(1, self._handle)), _codec.OK, "Ok")

    def __enter__(self) -> Producer:
        return self

    def __exit__(
        self, kind: type[BaseException] | None, error: BaseException | None, trace: TracebackType | None
    ) -> None:
        self.close()

    def __del__(self) -> None:
        if not getattr(self, "_closed", True):
            self._client._forget(self._handle)


class Consumer:
    """A consumer of a topic, pulled with ``receive`` and ``receive_up_to``; its receives run one at a time. Use a
    consumer through one face: this one, or ``AsyncConsumer``, not both at once. A batch is
    acknowledged with the next receive only once it was returned, so a receive that fails here loses nothing."""

    def __init__(self, client: Client, topic: str, handle: int) -> None:
        self._client = client
        self.topic = topic
        self._handle = handle
        self._closed = False
        self._turn = threading.Lock()
        self._delivered = 0

    def receive(self, timeout: float) -> Message | None:
        """The next message, waiting at most ``timeout`` seconds; None if none came."""
        messages = self.receive_up_to(1, timeout)
        return messages[0] if messages else None

    def receive_up_to(self, max_messages: int, timeout: float) -> list[Message]:
        """Up to ``max_messages``: waits at most ``timeout`` seconds for the first, then takes those already there, at
        most 16 MiB together or one larger message."""
        with self._turn:
            batch, messages = self._fetch(max_messages, timeout, self._delivered)
            if messages:
                self._delivered = batch
            return messages

    def _fetch(self, max_messages: int, timeout: float, ack: int) -> tuple[int, list[Message]]:
        if self._closed:
            raise ClosedError(f"The consumer of '{self.topic}' is closed")
        arguments = (
            _codec.Writer()
            .number(1, self._handle)
            .number(2, min(max(1, max_messages), 0xFFFFFFFF))
            .number(3, max(0, int(timeout * 1000)))
            .number(4, ack)
        )
        return _messages(self._client._call(_codec.RECEIVE, arguments))

    def seek(self, timestamp_millis: int) -> None:
        """Moves to the first message at or after a time (Unix milliseconds); what was read and not received is
        dropped. A receive waiting meanwhile returns empty."""
        if self._closed:
            raise ClosedError(f"The consumer of '{self.topic}' is closed")
        arguments = _codec.Writer().number(1, self._handle).number(2, timestamp_millis)
        _expect(self._client._call(_codec.SEEK, arguments), _codec.OK, "Ok")

    def close(self) -> None:
        """Closes the consumer."""
        if not self._closed:
            self._closed = True
            _expect(self._client._call(_codec.CLOSE_HANDLE, _codec.Writer().number(1, self._handle)), _codec.OK, "Ok")

    def __enter__(self) -> Consumer:
        return self

    def __exit__(
        self, kind: type[BaseException] | None, error: BaseException | None, trace: TracebackType | None
    ) -> None:
        self.close()

    def __del__(self) -> None:
        if not getattr(self, "_closed", True):
            self._client._forget(self._handle)


class Cursor:
    """A place in a topic, made by ``Client.cursor_at_id`` or ``Client.cursor_at_position``, for ``Client.consumer``:
    the consumer starts after it, or at it if it is inclusive. A cursor can open several consumers; it is closed in
    the bridge when it is garbage-collected."""

    def __init__(self, client: Client, handle: int) -> None:
        self._client = client
        self._handle = handle

    def __del__(self) -> None:
        if hasattr(self, "_client"):
            self._client._forget(self._handle)


class Metadata:
    """A topic's metadata: named binary values."""

    def __init__(self, client: Client, topic: str) -> None:
        self._client = client
        self.topic = topic

    def keys(self) -> list[str]:
        """The metadata's keys."""
        payload = _expect(self._client._call(_codec.METADATA_KEYS, _topic(self.topic)), _codec.KEYS, "Keys")
        return [
            value.decode("utf-8")
            for number, value in _codec.fields(payload)
            if number == 1 and isinstance(value, bytes)
        ]

    def get(self, key: str) -> bytes | None:
        """The value of a key, or None."""
        payload = _expect(
            self._client._call(_codec.METADATA_GET, _topic(self.topic).string(2, key)), _codec.VALUE, "a Value"
        )
        for number, value in _codec.fields(payload):
            if number == 1 and isinstance(value, bytes):
                return value
        return None

    def put(self, key: str, value: bytes) -> None:
        """Puts the value of a key; a key is at most 127 bytes in UTF-8."""
        arguments = _topic(self.topic).string(2, key).bytes(3, bytes(value))
        _expect(self._client._call(_codec.METADATA_PUT, arguments), _codec.OK, "Ok")

    def remove(self, key: str) -> None:
        """Removes a key."""
        _expect(self._client._call(_codec.METADATA_REMOVE, _topic(self.topic).string(2, key)), _codec.OK, "Ok")
