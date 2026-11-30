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
    """The asyncio face of a ``Client``."""

    def __init__(self, client: Client) -> None:
        self.client = client

    @staticmethod
    async def open(provider: str, config: Mapping[str, str] | None = None, **options: Any) -> AsyncClient:
        return AsyncClient(await asyncio.to_thread(Client.open, provider, config, **options))

    async def producer(self, topic: str) -> AsyncProducer:
        return AsyncProducer(await asyncio.to_thread(self.client.producer, topic))

    async def consumer(self, topic: str, cursor: Cursor | None = None) -> AsyncConsumer:
        return AsyncConsumer(await asyncio.to_thread(self.client.consumer, topic, cursor))

    async def last_message(self, topic: str) -> Message | None:
        return await asyncio.to_thread(self.client.last_message, topic)

    async def flush(self, topic: str) -> None:
        await asyncio.to_thread(self.client.flush, topic)

    def metadata(self, topic: str) -> Metadata:
        return self.client.metadata(topic)

    async def close(self) -> None:
        await asyncio.to_thread(self.client.close)

    async def __aenter__(self) -> AsyncClient:
        return self

    async def __aexit__(self, *exc: object) -> None:
        await self.close()


class AsyncProducer:
    def __init__(self, producer: Producer) -> None:
        self.producer = producer

    async def publish(self, messages: Iterable[Message]) -> None:
        """Publishes and waits; publishes are written in the order they are called, also when awaited together."""
        publication = self.producer.send(list(messages))  # sent now, in the caller's order
        await asyncio.to_thread(publication.wait)

    async def close(self) -> None:
        await asyncio.to_thread(self.producer.close)


class AsyncConsumer:
    """Its receives run one at a time; cancel-safe: a receive whose task is cancelled loses no message."""

    def __init__(self, consumer: Consumer) -> None:
        self.consumer = consumer
        self._turn = asyncio.Lock()

    async def receive(self, timeout: float) -> Message | None:
        messages = await self.receive_up_to(1, timeout)
        return messages[0] if messages else None

    async def receive_up_to(self, max_messages: int, timeout: float) -> list[Message]:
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
        await asyncio.to_thread(self.consumer.seek, timestamp_millis)

    async def close(self) -> None:
        await asyncio.to_thread(self.consumer.close)


__all__: Sequence[str] = ("AsyncClient", "AsyncConsumer", "AsyncProducer")
