"""The asyncio face of the client. Every call is a request queued for the bridge and awaited on the event loop: no
call blocks the loop or holds a thread while it waits, so a thousand waiting consumers cost a thousand futures, not a
thousand threads. Calls are cancel-safe and fit structured concurrency: a receive takes its deadline from
``asyncio.timeout`` or a ``TaskGroup`` as well as from ``timeout``, and a receive whose task is cancelled loses no
message. The objects of one ``AsyncClient`` belong to the event loop that opened it."""

from __future__ import annotations

import asyncio
import os
import uuid
from collections import deque
from collections.abc import Callable, Iterable, Mapping, Sequence
from concurrent.futures import Future
from types import TracebackType

from . import _codec
from ._connection import Answer, Connection
from .client import (
    EXIT_TIMEOUT,
    Client,
    Consumer,
    Cursor,
    Producer,
    _consumer_request,
    _cursor_at_id_request,
    _cursor_at_position_request,
    _first,
    _handle,
    _handle_request,
    _keys,
    _messages,
    _metadata_key_request,
    _metadata_put_request,
    _ok,
    _publish_request,
    _receive_request,
    _seek_request,
    _topic,
    _value,
)
from .errors import BridgeEndedError
from .message import Message

_SLICE = 1.0  # seconds one receive request waits in the bridge; a longer receive sends the next
_ENCODE_IN_THREAD = 1024 * 1024  # a publish with more content than this is encoded off the event loop
_ITERATION_BATCH = 100  # messages one request of ``async for`` asks for


def _awaitable(future: Future[Answer]) -> asyncio.Future[Answer]:
    """An asyncio future of a request's future. Cancelling it leaves the request's future alone: the connection's
    reader completes that one whatever happens here."""
    loop = asyncio.get_running_loop()
    waiter: asyncio.Future[Answer] = loop.create_future()

    def copy(done: Future[Answer]) -> None:
        if waiter.done():  # cancelled
            return
        error = done.exception()
        if error is not None:
            waiter.set_exception(error)
        else:
            waiter.set_result(done.result())

    def answered(done: Future[Answer]) -> None:
        try:
            loop.call_soon_threadsafe(copy, done)
        except RuntimeError:  # the loop is closed: nobody waits
            pass

    future.add_done_callback(answered)
    return waiter


async def _submit(connection: Connection, send: Callable[[], Future[Answer] | None]) -> Future[Answer]:
    """Queues a request with ``send`` (one that returns None when the queue is full), awaiting room for it."""
    loop = asyncio.get_running_loop()
    while True:
        future = send()
        if future is not None:
            return future
        room: asyncio.Future[None] = loop.create_future()

        def wake(room: asyncio.Future[None] = room) -> None:
            try:
                loop.call_soon_threadsafe(_resolve, room)
            except RuntimeError:  # the loop is closed: nobody waits
                pass

        connection.on_space(wake)
        future = send()  # the room may have come before the callback was in place
        if future is not None:
            return future
        await room


def _resolve(room: asyncio.Future[None]) -> None:
    if not room.done():
        room.set_result(None)


async def _request(client: Client, call: int, arguments: _codec.Writer) -> Answer:
    future = await _submit(client._connection, lambda: client._send(call, arguments, wait=False))
    return await _awaitable(future)


async def _open_handle(client: Client, call: int, arguments: _codec.Writer) -> int:
    """A request that opens a handle; one whose task is cancelled after it was sent has its handle closed."""
    future = await _submit(client._connection, lambda: client._send(call, arguments, wait=False))
    try:
        return _handle(await _awaitable(future))
    except asyncio.CancelledError:
        future.add_done_callback(lambda done: _orphan(client, done))
        raise


def _orphan(client: Client, done: Future[Answer]) -> None:
    try:
        client._forget(_handle(done.result()))
    except Exception:  # noqa: BLE001 - the open failed: there is no handle to close
        pass


async def _exited(connection: Connection, timeout: float) -> None:
    """Waits for the bridge to exit, as ``Connection.wait_for_exit`` does, without holding a thread."""
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    pause = 0.005
    while (status := connection.exited()) is None:
        if loop.time() >= deadline:
            connection.kill()
            raise BridgeEndedError(f"The bridge did not exit within {timeout} s: killed")
        await asyncio.sleep(pause)
        pause = min(pause * 2, 0.1)
    if status != 0:
        raise BridgeEndedError(f"The bridge exited with status {status}")


class AsyncClient:
    """The asyncio face of a ``Client``; ``client`` is the blocking client it runs on, which other threads may use
    too. ``async with await AsyncClient.open(...)`` closes it at the end of the block."""

    def __init__(self, client: Client) -> None:
        self.client = client
        self._closing: asyncio.Future[None] | None = None

    @staticmethod
    async def open(
        provider: str,
        config: Mapping[str, str] | None = None,
        *,
        runtime: str | os.PathLike[str] | None = None,
        command: Sequence[str] | None = None,
        max_heap: str = "1g",
        java_options: Iterable[str] = (),
    ) -> AsyncClient:
        """Starts the bridge and opens its client, as ``Client.open`` with the same arguments. If its task is
        cancelled, the bridge it started ends."""
        connection = Connection(Client._command(runtime, command, max_heap, java_options))
        future = connection.send(_codec.OPEN, Client._open_request(provider, config))  # the queue is empty: no wait
        assert future is not None
        try:
            answer = await _awaitable(future)
        except asyncio.CancelledError:
            connection.close_input()  # the bridge exits on its own
            raise
        except BaseException:
            connection.close_input()
            try:
                await _exited(connection, 5)
            except BridgeEndedError:
                pass
            raise
        return AsyncClient(Client._opened(connection, answer, wait=False))  # the reader reaps a killed bridge

    @property
    def bridge_version(self) -> str:
        """The bridge's version."""
        return self.client.bridge_version

    @property
    def providers(self) -> list[str]:
        """The providers in the bridge's runtime."""
        return self.client.providers

    @property
    def closed(self) -> bool:
        """Whether ``close`` was called."""
        return self.client.closed

    async def producer(self, topic: str) -> AsyncProducer:
        """A producer of a topic, as ``Client.producer``."""
        handle = await _open_handle(self.client, _codec.OPEN_PRODUCER, _topic(topic))
        return AsyncProducer(Producer(self.client, topic, handle))

    async def consumer(self, topic: str, cursor: Cursor | None = None) -> AsyncConsumer:
        """A consumer of a topic, as ``Client.consumer``."""
        handle = await _open_handle(self.client, _codec.OPEN_CONSUMER, _consumer_request(topic, cursor))
        return AsyncConsumer(Consumer(self.client, topic, handle))

    async def cursor_at_id(self, topic: str, id: uuid.UUID, inclusive: bool = False) -> Cursor:
        """A cursor at a message's id, as ``Client.cursor_at_id``."""
        arguments = _cursor_at_id_request(topic, id, inclusive)
        return Cursor(self.client, await _open_handle(self.client, _codec.OPEN_CURSOR, arguments))

    async def cursor_at_position(
        self, topic: str, position: str, inclusive: bool, approx_timestamp_millis: int, tolerance_seconds: float
    ) -> Cursor:
        """A cursor at a position, as ``Client.cursor_at_position``."""
        arguments = _cursor_at_position_request(topic, position, inclusive, approx_timestamp_millis, tolerance_seconds)
        return Cursor(self.client, await _open_handle(self.client, _codec.OPEN_CURSOR, arguments))

    async def last_message(self, topic: str) -> Message | None:
        """The topic's last message, or None."""
        return _first(await _request(self.client, _codec.LAST_MESSAGE, _topic(topic)))

    async def flush(self, topic: str) -> None:
        """Uploads the topic's open window and waits, as ``Client.flush``."""
        _ok(await _request(self.client, _codec.FLUSH, _topic(topic)))

    def metadata(self, topic: str) -> AsyncMetadata:
        """The topic's metadata."""
        return AsyncMetadata(self.client, topic)

    async def close(self) -> None:
        """Closes the client (the Avro providers upload their windows) and waits for the bridge to exit. Shielded:
        cancelling the task that waits does not stop the close, and a client whose close was cancelled still
        closes, since the bridge closes its client when its input ends."""
        if self._closing is None:
            self._closing = asyncio.ensure_future(self._close())
        await asyncio.shield(self._closing)

    async def _close(self) -> None:
        client = self.client
        if not client._begin_close():
            return
        connection = client._connection
        try:
            future = await _submit(connection, lambda: connection.send(_codec.CLOSE, _codec.Writer(), wait=False))
            await _awaitable(future)
        except BaseException:
            connection.close_input()
            try:
                await _exited(connection, EXIT_TIMEOUT)
            except BridgeEndedError:
                pass  # the first error is the one to raise
            raise
        connection.close_input()
        await _exited(connection, EXIT_TIMEOUT)

    async def __aenter__(self) -> AsyncClient:
        return self

    async def __aexit__(
        self, kind: type[BaseException] | None, error: BaseException | None, trace: TracebackType | None
    ) -> None:
        await self.close()


class AsyncProducer:
    """The asyncio face of a ``Producer``. Its publishes are written in the order they are called, also when several
    run at once (``asyncio.gather``, a ``TaskGroup``)."""

    def __init__(self, producer: Producer) -> None:
        self.producer = producer
        self._order = asyncio.Lock()  # fair: publishes queue for the bridge in the order they started

    @property
    def topic(self) -> str:
        return self.producer.topic

    async def publish(self, messages: Iterable[Message]) -> None:
        """Publishes messages and waits until the provider has written them, as ``Producer.publish``. A large publish
        is encoded off the event loop. A publish whose task is cancelled after it was queued is still written."""
        producer = self.producer
        batch = list(messages)
        async with self._order:
            producer._check_open()
            if sum(len(value) for message in batch for value in message.data.values()) > _ENCODE_IN_THREAD:
                arguments = await asyncio.to_thread(_publish_request, producer._handle, batch)
            else:
                arguments = _publish_request(producer._handle, batch)
            client = producer._client
            future = await _submit(client._connection, lambda: client._send(_codec.PUBLISH, arguments, wait=False))
        _ok(await _awaitable(future))

    async def close(self) -> None:
        """Closes the producer, after its publishes."""
        async with self._order:
            if self.producer._begin_close():
                client = self.producer._client
                _ok(await _request(client, _codec.CLOSE_HANDLE, _handle_request(self.producer._handle)))

    async def __aenter__(self) -> AsyncProducer:
        return self

    async def __aexit__(
        self, kind: type[BaseException] | None, error: BaseException | None, trace: TracebackType | None
    ) -> None:
        await self.close()


class AsyncConsumer:
    """The asyncio face of a ``Consumer``: ``receive``, ``receive_up_to``, and ``async for message in consumer``,
    which ends when the consumer is closed. Its receives run one at a time. Cancel-safe: a receive whose task is
    cancelled loses no message; one answered meanwhile is kept for the next receive. Use a consumer through one face:
    this one, or the ``Consumer``, not both at once."""

    def __init__(self, consumer: Consumer) -> None:
        self.consumer = consumer
        self._turn = asyncio.Lock()
        self._received: deque[Message] = deque()  # answered and not yet returned; returned first
        self._pending: tuple[Future[Answer], int] | None = None  # a receive sent, and the seeks before it
        self._seeks = 0

    @property
    def topic(self) -> str:
        return self.consumer.topic

    async def receive(self, timeout: float | None = None) -> Message | None:
        """The next message, waiting at most ``timeout`` seconds, or until cancelled if None; None if none came."""
        messages = await self.receive_up_to(1, timeout)
        return messages[0] if messages else None

    async def receive_up_to(self, max_messages: int, timeout: float | None = None) -> list[Message]:
        """Up to ``max_messages``: waits at most ``timeout`` seconds for the first (until cancelled if None), then
        takes those already there, as ``Consumer.receive_up_to``."""
        return await self._take(max_messages, max_messages, timeout)

    async def _take(self, ask: int, take: int, timeout: float | None) -> list[Message]:
        loop = asyncio.get_running_loop()
        deadline = None if timeout is None else loop.time() + max(0.0, timeout)
        async with self._turn:
            while True:
                if self._received:
                    return [self._received.popleft() for _ in range(min(max(1, take), len(self._received)))]
                if self._pending is None:
                    wait = _SLICE if deadline is None else max(0.0, min(_SLICE, deadline - loop.time()))
                    self._pending = (await self._send_receive(ask, wait), self._seeks)
                future, seeks = self._pending
                waiter = _awaitable(future)
                if deadline is not None:
                    # A receive left pending by a cancelled one may wait in the bridge past this one's deadline.
                    done, _ = await asyncio.wait({waiter}, timeout=max(0.0, deadline - loop.time()))
                    if not done:
                        waiter.cancel()
                        return []  # the receive stays pending for the next one
                try:
                    answer = await waiter  # cancelled: the receive stays pending for the next one
                finally:
                    if future.done():
                        self._pending = None
                batch, messages = _messages(answer)
                if messages and seeks == self._seeks:  # a seek since drops what was read before it
                    self.consumer._delivered = batch  # acknowledged with the next receive
                    self._received.extend(messages)
                elif deadline is not None and loop.time() >= deadline:
                    return []

    async def _send_receive(self, max_messages: int, wait: float) -> Future[Answer]:
        consumer = self.consumer
        consumer._check_open()
        arguments = _receive_request(consumer._handle, max_messages, wait, consumer._delivered)
        client = consumer._client
        return await _submit(client._connection, lambda: client._send(_codec.RECEIVE, arguments, wait=False))

    def __aiter__(self) -> AsyncConsumer:
        return self

    async def __anext__(self) -> Message:
        if self.consumer._closed:
            raise StopAsyncIteration
        try:
            return (await self._take(_ITERATION_BATCH, 1, None))[0]
        except Exception:
            if self.consumer._closed:
                raise StopAsyncIteration from None
            raise

    async def seek(self, timestamp_millis: int) -> None:
        """Moves to the first message at or after a time (Unix milliseconds), as ``Consumer.seek``: what was read and
        not received is dropped, also by a receive waiting meanwhile, which goes on waiting."""
        consumer = self.consumer
        consumer._check_open()
        self._seeks += 1
        self._received.clear()
        _ok(await _request(consumer._client, _codec.SEEK, _seek_request(consumer._handle, timestamp_millis)))

    async def close(self) -> None:
        """Closes the consumer; a receive waiting meanwhile raises, and ``async for`` ends."""
        if self.consumer._begin_close():
            self._received.clear()
            client = self.consumer._client
            _ok(await _request(client, _codec.CLOSE_HANDLE, _handle_request(self.consumer._handle)))

    async def __aenter__(self) -> AsyncConsumer:
        return self

    async def __aexit__(
        self, kind: type[BaseException] | None, error: BaseException | None, trace: TracebackType | None
    ) -> None:
        await self.close()


class AsyncMetadata:
    """The asyncio face of a topic's ``Metadata``."""

    def __init__(self, client: Client, topic: str) -> None:
        self._client = client
        self.topic = topic

    async def keys(self) -> list[str]:
        """The metadata's keys."""
        return _keys(await _request(self._client, _codec.METADATA_KEYS, _topic(self.topic)))

    async def get(self, key: str) -> bytes | None:
        """The value of a key, or None."""
        return _value(await _request(self._client, _codec.METADATA_GET, _metadata_key_request(self.topic, key)))

    async def put(self, key: str, value: bytes) -> None:
        """Puts the value of a key; a key is at most 127 bytes in UTF-8."""
        _ok(await _request(self._client, _codec.METADATA_PUT, _metadata_put_request(self.topic, key, value)))

    async def remove(self, key: str) -> None:
        """Removes a key."""
        _ok(await _request(self._client, _codec.METADATA_REMOVE, _metadata_key_request(self.topic, key)))


__all__: Sequence[str] = ("AsyncClient", "AsyncConsumer", "AsyncMetadata", "AsyncProducer")
