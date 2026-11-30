"""The asyncio face of the client: each call runs the blocking client in a thread (``asyncio.to_thread``). A receive
that is cancelled delivers nothing and acknowledges nothing, so the bridge answers its messages again."""

from __future__ import annotations

import asyncio
import time
from collections.abc import Iterable, Mapping, Sequence
from typing import Any

from .client import Client, Consumer, Cursor, Metadata, Producer
from .message import Message

_SLICE = 1.0  # seconds one request of an async receive waits in the bridge


class AsyncClient:
    """The asyncio face of a ``Client``; ``client`` is the blocking client it runs."""

    def __init__(self, client: Client) -> None:
        self.client = client

    @staticmethod
    async def open(provider: str, config: Mapping[str, str] | None = None, **options: Any) -> AsyncClient:
        """Starts the bridge and opens its client, as ``Client.open`` with the same arguments."""
        return AsyncClient(await asyncio.to_thread(Client.open, provider, config, **options))

    async def producer(self, topic: str) -> AsyncProducer:
        """A producer of a topic, as ``Client.producer``."""
        return AsyncProducer(await asyncio.to_thread(self.client.producer, topic))

    async def consumer(self, topic: str, cursor: Cursor | None = None) -> AsyncConsumer:
        """A consumer of a topic, as ``Client.consumer``."""
        return AsyncConsumer(await asyncio.to_thread(self.client.consumer, topic, cursor))

    async def last_message(self, topic: str) -> Message | None:
        """The topic's last message, or None."""
        return await asyncio.to_thread(self.client.last_message, topic)

    async def flush(self, topic: str) -> None:
        """Uploads the topic's open window and waits, as ``Client.flush``."""
        await asyncio.to_thread(self.client.flush, topic)

    def metadata(self, topic: str) -> Metadata:
        """The topic's metadata; its calls block, so run them with ``asyncio.to_thread`` on a busy loop."""
        return self.client.metadata(topic)

    async def close(self) -> None:
        """Closes the client and waits for the bridge to exit."""
        await asyncio.to_thread(self.client.close)

    async def __aenter__(self) -> AsyncClient:
        return self

    async def __aexit__(self, *exc: object) -> None:
        await self.close()


class AsyncProducer:
    """The asyncio face of a ``Producer``."""

    def __init__(self, producer: Producer) -> None:
        self.producer = producer

    async def publish(self, messages: Iterable[Message]) -> None:
        """Publishes and waits; publishes are written in the order they are called, also when awaited together. To keep
        that order, the request is written to the bridge's input on the event loop, before the first await: a very
        large publish (up to ``rawdata.limits.max-publish-bytes``, 256 MiB by default) blocks the loop until the
        bridge has read it. The wait for the answer runs in a thread."""
        publication = self.producer.send(list(messages))  # sent now, in the caller's order
        await asyncio.to_thread(publication.wait)

    async def close(self) -> None:
        """Closes the producer, after its publishes."""
        await asyncio.to_thread(self.producer.close)


class AsyncConsumer:
    """The asyncio face of a ``Consumer``. Its receives run one at a time; cancel-safe: a receive whose task is
    cancelled loses no message. Use a consumer through one face: this one, or the ``Consumer``, not both at once."""

    def __init__(self, consumer: Consumer) -> None:
        self.consumer = consumer
        self._turn = asyncio.Lock()

    async def receive(self, timeout: float) -> Message | None:
        """The next message, waiting at most ``timeout`` seconds; None if none came."""
        messages = await self.receive_up_to(1, timeout)
        return messages[0] if messages else None

    async def receive_up_to(self, max_messages: int, timeout: float) -> list[Message]:
        """Up to ``max_messages``, as ``Consumer.receive_up_to``."""
        async with self._turn:
            deadline = time.monotonic() + timeout
            while True:
                slice_ = max(0.0, min(_SLICE, deadline - time.monotonic()))
                ack = self.consumer._delivered
                batch, messages = await asyncio.to_thread(self.consumer._fetch, max_messages, slice_, ack)
                if messages:
                    self.consumer._delivered = batch  # only here, with the messages in the caller's hands
                    return messages
                if time.monotonic() >= deadline:
                    return messages

    async def seek(self, timestamp_millis: int) -> None:
        """Moves to the first message at or after a time (Unix milliseconds), as ``Consumer.seek``."""
        await asyncio.to_thread(self.consumer.seek, timestamp_millis)

    async def close(self) -> None:
        """Closes the consumer."""
        await asyncio.to_thread(self.consumer.close)


__all__: Sequence[str] = ("AsyncClient", "AsyncConsumer", "AsyncProducer")
