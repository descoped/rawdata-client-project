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
    batch, messages = 0, list[Message]()
    for number, value in _codec.fields(_expect(answer, _codec.MESSAGES, "Messages")):
        if number == 1 and isinstance(value, bytes):
            messages.append(Message._decode(value))
        elif number == 2 and isinstance(value, int):
            batch = value
    return batch, messages


def _topic(topic: str) -> _codec.Writer:
    return _codec.Writer().string(1, topic)


def _ok(answer: Answer) -> None:
    _expect(answer, _codec.OK, "Ok")


def _keys(answer: Answer) -> list[str]:
    payload = _expect(answer, _codec.KEYS, "Keys")
    return [
        value.decode("utf-8") for number, value in _codec.fields(payload) if number == 1 and isinstance(value, bytes)
    ]


def _value(answer: Answer) -> bytes | None:
    for number, value in _codec.fields(_expect(answer, _codec.VALUE, "a Value")):
        if number == 1 and isinstance(value, bytes):
            return value
    return None


def _first(answer: Answer) -> Message | None:
    _, messages = _messages(answer)
    return messages[0] if messages else None


# The requests, shared by the blocking face here and the asyncio face in aio.py


def _handle_request(handle: int) -> _codec.Writer:
    return _codec.Writer().number(1, handle)


def _consumer_request(topic: str, cursor: Cursor | None) -> _codec.Writer:
    return _topic(topic).number(2, cursor._handle if cursor else 0)


def _cursor_at_id_request(topic: str, id: uuid.UUID, inclusive: bool) -> _codec.Writer:
    return _topic(topic).bytes(2, id.bytes).bool(4, inclusive)


def _cursor_at_position_request(
    topic: str, position: str, inclusive: bool, approx_timestamp_millis: int, tolerance_seconds: float
) -> _codec.Writer:
    seconds = int(tolerance_seconds)
    nanos = int(round((tolerance_seconds - seconds) * 1e9))
    arguments = _topic(topic).string(3, position).bool(4, inclusive).number(5, approx_timestamp_millis)
    return arguments.number(6, seconds).number(7, nanos)


def _publish_request(handle: int, messages: Iterable[Message]) -> _codec.Writer:
    arguments = _codec.Writer().number(1, handle)
    for message in messages:
        arguments.message(2, message._encode())
    return arguments


def _receive_request(handle: int, max_messages: int, timeout: float, ack: int) -> _codec.Writer:
    return (
        _codec.Writer()
        .number(1, handle)
        .number(2, min(max(1, max_messages), 0xFFFFFFFF))
        .number(3, max(0, int(timeout * 1000)))
        .number(4, ack)
    )


def _seek_request(handle: int, timestamp_millis: int) -> _codec.Writer:
    return _codec.Writer().number(1, handle).number(2, timestamp_millis)


def _metadata_key_request(topic: str, key: str) -> _codec.Writer:
    return _topic(topic).string(2, key)


def _metadata_put_request(topic: str, key: str, value: bytes) -> _codec.Writer:
    return _topic(topic).string(2, key).bytes(3, bytes(value))


def _stop(connection: Connection, timeout: float) -> None:
    """Ends the bridge's input and waits for it to exit, after a failure: the first error is the one to raise."""
    connection.close_input()
    try:
        connection.wait_for_exit(timeout)
    except BridgeEndedError:
        pass


class Client:
    """A rawdata client in a bridge process of its own: topics of messages ordered by id, with producers, consumers,
    cursors and metadata. Thread-safe, also on a free-threaded Python. ``close()`` (or leaving its ``with`` block)
    closes it and waits for the bridge to exit, which uploads the Avro providers' windows. For asyncio, open an
    ``rawdata_client.aio.AsyncClient`` instead: its calls never block the event loop."""

    def __init__(self, connection: Connection, bridge_version: str, providers: list[str]) -> None:
        self._connection = connection
        self._state = threading.Lock()
        self._closed = False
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
        connection = Connection(Client._command(runtime, command, max_heap, java_options))
        try:
            answer = connection.call(_codec.OPEN, Client._open_request(provider, config))
        except BaseException:
            _stop(connection, 5)
            raise
        return Client._opened(connection, answer)

    @staticmethod
    def _command(
        runtime: str | os.PathLike[str] | None,
        command: Sequence[str] | None,
        max_heap: str,
        java_options: Iterable[str],
    ) -> list[str]:
        if command is not None:
            return list(command)
        folder = _runtime.locate(runtime)
        return [
            str(_runtime.java(folder)),
            f"-Xmx{max_heap}",
            "-XX:+UseSerialGC",
            *java_options,
            "-jar",
            str(folder / _runtime.LAUNCHER),
        ]

    @staticmethod
    def _open_request(provider: str, config: Mapping[str, str] | None) -> _codec.Writer:
        arguments = _codec.Writer().number(2, PROTOCOL_VERSION)
        for key, value in {**(config or {}), "rawdata.client.provider": provider}.items():
            arguments.message(1, _codec.Writer().string(1, key).string(2, value))
        return arguments

    @staticmethod
    def _opened(connection: Connection, answer: Answer, *, wait: bool = True) -> Client:
        if answer[0] != _codec.OPENED:
            connection.kill(wait)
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
        future = self._send(call, arguments)
        assert future is not None
        return future.result()

    def _send(self, call: int, arguments: _codec.Writer, *, wait: bool = True) -> Future[Answer] | None:
        """Queues a request; without ``wait`` it returns None instead of waiting for room (``Connection.send``)."""
        if self._closed:
            raise ClosedError("The client is closed")
        while self._orphans:
            try:
                handle = self._orphans.popleft()
            except IndexError:
                break
            if self._connection.send(_codec.CLOSE_HANDLE, _handle_request(handle), wait=wait) is None:
                self._orphans.appendleft(handle)
                return None
        return self._connection.send(call, arguments, wait=wait)

    def _forget(self, handle: int) -> None:
        """Called by finalizers, which may run on a thread holding the connection's locks: the handle is only queued,
        without a lock, and closed in the bridge with a later call of the client (in no particular order: handles
        close independently)."""
        self._orphans.append(handle)

    def _begin_close(self) -> bool:
        """Marks the client closed; True for the one call that closes it."""
        with self._state:
            if self._closed:
                return False
            self._closed = True
            return True

    def producer(self, topic: str) -> Producer:
        """A producer of a topic. Only one process writes a topic: a second one raises ``WriterConflictError``."""
        return Producer(self, topic, _handle(self._call(_codec.OPEN_PRODUCER, _topic(topic))))

    def consumer(self, topic: str, cursor: Cursor | None = None) -> Consumer:
        """A consumer of a topic, from its start, or after (or at, if inclusive) a cursor."""
        return Consumer(self, topic, _handle(self._call(_codec.OPEN_CONSUMER, _consumer_request(topic, cursor))))

    def cursor_at_id(self, topic: str, id: uuid.UUID, inclusive: bool = False) -> Cursor:
        """A cursor at a message's id."""
        return Cursor(self, _handle(self._call(_codec.OPEN_CURSOR, _cursor_at_id_request(topic, id, inclusive))))

    def cursor_at_position(
        self, topic: str, position: str, inclusive: bool, approx_timestamp_millis: int, tolerance_seconds: float
    ) -> Cursor:
        """A cursor at a position, looked for within ``tolerance_seconds`` of a time; raises
        ``NoSuchPositionError`` if it is not found there."""
        arguments = _cursor_at_position_request(topic, position, inclusive, approx_timestamp_millis, tolerance_seconds)
        return Cursor(self, _handle(self._call(_codec.OPEN_CURSOR, arguments)))

    def last_message(self, topic: str) -> Message | None:
        """The topic's last message, or None."""
        return _first(self._call(_codec.LAST_MESSAGE, _topic(topic)))

    def flush(self, topic: str) -> None:
        """Uploads the topic's open window and waits (Avro providers); nothing to do for the others."""
        _ok(self._call(_codec.FLUSH, _topic(topic)))

    def metadata(self, topic: str) -> Metadata:
        """The topic's metadata: named binary values."""
        return Metadata(self, topic)

    def close(self) -> None:
        """Closes the client (the Avro providers upload their windows) and waits for the bridge to exit."""
        if not self._begin_close():
            return
        try:
            self._connection.call(_codec.CLOSE, _codec.Writer())
        except BaseException:
            _stop(self._connection, EXIT_TIMEOUT)
            raise
        self._connection.close_input()
        self._connection.wait_for_exit(EXIT_TIMEOUT)

    @property
    def closed(self) -> bool:
        """Whether ``close`` was called."""
        return self._closed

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
        # Without waiting and without a lock: the bridge closes its client when its input ends, also after this
        # process exits. A finalizer may run on any thread, also one that holds the connection's locks.
        if not getattr(self, "_closed", True) and hasattr(self, "_connection"):
            self._closed = True
            self._connection.abandon()


class Publication:
    """A publish sent and not yet answered."""

    def __init__(self, future: Future[Answer]) -> None:
        self._future = future

    def wait(self, timeout: float | None = None) -> None:
        """Waits until the provider has written the publish; raises ``TimeoutError`` (not a ``RawdataError``) if
        ``timeout`` seconds pass first, and the publish goes on."""
        _ok(self._future.result(timeout))


class _Handle:
    """A producer's or consumer's handle in the bridge, closed once."""

    def __init__(self, client: Client, topic: str, handle: int) -> None:
        self._client = client
        self.topic = topic
        self._handle = handle
        self._state = threading.Lock()
        self._closed = False

    def _check_open(self) -> None:
        if self._closed:
            raise ClosedError(f"The {type(self).__name__.lower()} of '{self.topic}' is closed")

    def _begin_close(self) -> bool:
        with self._state:
            if self._closed:
                return False
            self._closed = True
            return True

    def close(self) -> None:
        """Closes it in the bridge, after the requests sent before; again, it does nothing."""
        if self._begin_close():
            _ok(self._client._call(_codec.CLOSE_HANDLE, _handle_request(self._handle)))

    def __del__(self) -> None:
        if not getattr(self, "_closed", True):
            self._client._forget(self._handle)


class Producer(_Handle):
    """A producer of a topic. Its publishes are written in the order they are sent, also when ``send`` does not wait
    for each one."""

    def publish(self, messages: Iterable[Message]) -> None:
        """Publishes messages and waits until the provider has written them, as it writes every publish: the Avro
        providers write them to the upload window's file, which survives a crash."""
        self.send(messages).wait()

    def send(self, messages: Iterable[Message]) -> Publication:
        """Sends a publish without waiting for it."""
        self._check_open()
        future = self._client._send(_codec.PUBLISH, _publish_request(self._handle, messages))
        assert future is not None
        return Publication(future)

    def __enter__(self) -> Producer:
        return self

    def __exit__(
        self, kind: type[BaseException] | None, error: BaseException | None, trace: TracebackType | None
    ) -> None:
        self.close()


class Consumer(_Handle):
    """A consumer of a topic, pulled with ``receive`` and ``receive_up_to``; its receives run one at a time. Use a
    consumer through one face: this one, or ``AsyncConsumer``, not both at once. A batch is
    acknowledged with the next receive only once it was returned, so a receive that fails here loses nothing."""

    def __init__(self, client: Client, topic: str, handle: int) -> None:
        super().__init__(client, topic, handle)
        self._turn = threading.Lock()
        self._delivered = 0  # the last batch returned, acknowledged with the next receive

    def receive(self, timeout: float) -> Message | None:
        """The next message, waiting at most ``timeout`` seconds; None if none came."""
        messages = self.receive_up_to(1, timeout)
        return messages[0] if messages else None

    def receive_up_to(self, max_messages: int, timeout: float) -> list[Message]:
        """Up to ``max_messages``: waits at most ``timeout`` seconds for the first, then takes those already there, at
        most 16 MiB together or one larger message."""
        with self._turn:
            self._check_open()
            arguments = _receive_request(self._handle, max_messages, timeout, self._delivered)
            batch, messages = _messages(self._client._call(_codec.RECEIVE, arguments))
            if messages:
                self._delivered = batch
            return messages

    def seek(self, timestamp_millis: int) -> None:
        """Moves to the first message at or after a time (Unix milliseconds); what was read and not received is
        dropped. A receive waiting meanwhile returns empty."""
        self._check_open()
        _ok(self._client._call(_codec.SEEK, _seek_request(self._handle, timestamp_millis)))

    def __enter__(self) -> Consumer:
        return self

    def __exit__(
        self, kind: type[BaseException] | None, error: BaseException | None, trace: TracebackType | None
    ) -> None:
        self.close()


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
        return _keys(self._client._call(_codec.METADATA_KEYS, _topic(self.topic)))

    def get(self, key: str) -> bytes | None:
        """The value of a key, or None."""
        return _value(self._client._call(_codec.METADATA_GET, _metadata_key_request(self.topic, key)))

    def put(self, key: str, value: bytes) -> None:
        """Puts the value of a key; a key is at most 127 bytes in UTF-8."""
        _ok(self._client._call(_codec.METADATA_PUT, _metadata_put_request(self.topic, key, value)))

    def remove(self, key: str) -> None:
        """Removes a key."""
        _ok(self._client._call(_codec.METADATA_REMOVE, _metadata_key_request(self.topic, key)))
