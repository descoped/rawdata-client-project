"""The asyncio face against the bridge built from the same commit (the runtime in RAWDATA_BRIDGE_RUNTIME): order,
cancellation, structured concurrency, and that no call blocks the event loop or holds a thread while it waits."""

from __future__ import annotations

import asyncio
import threading
import time
from collections.abc import Awaitable, Callable
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any

import pytest
from test_conformance import RUNTIME, config, positions

import rawdata_client as rd
import rawdata_client.aio as aio
from rawdata_client import Message
from rawdata_client.aio import AsyncClient, AsyncConsumer

pytestmark = pytest.mark.skipif(not RUNTIME, reason=f"set {rd.RUNTIME_ENV} to a bridge runtime")


def run(scenario: Callable[[AsyncClient], Awaitable[None]], folder: Path, heap: str = "256m") -> None:
    async def main() -> None:
        async with await AsyncClient.open("filesystem", config(folder), max_heap=heap) as client:
            await scenario(client)

    asyncio.run(main())


async def receive_all(consumer: AsyncConsumer, count: int) -> list[Message]:
    received: list[Message] = []
    async with asyncio.timeout(30):
        async for message in consumer:
            received.append(message)
            if len(received) == count:
                break
    return received


def test_publishes_started_together_keep_their_order(tmp_path: Path) -> None:
    async def scenario(client: AsyncClient) -> None:
        producer = await client.producer("order")
        async with asyncio.TaskGroup() as group:
            for i in range(50):
                group.create_task(producer.publish([Message(f"{i:02}")]))
        await client.flush("order")
        received = await receive_all(await client.consumer("order"), 50)
        assert positions(received) == [f"{i:02}" for i in range(50)], "in the order the publishes started"

    run(scenario, tmp_path)


def test_a_large_publish_never_blocks_the_event_loop(tmp_path: Path) -> None:
    async def scenario(client: AsyncClient) -> None:
        producer = await client.producer("large")
        lag = 0.0
        stop = asyncio.Event()

        async def ticker() -> None:
            nonlocal lag
            while not stop.is_set():
                start = time.monotonic()
                await asyncio.sleep(0.005)
                lag = max(lag, time.monotonic() - start - 0.005)

        async with asyncio.TaskGroup() as group:
            group.create_task(ticker())
            await asyncio.sleep(0.05)
            await producer.publish([Message("big", {"payload": bytes(48 * 1024 * 1024)})])
            stop.set()
        assert lag < 0.5, f"the event loop stalled {lag:.2f} s during a 48 MiB publish"
        await client.flush("large")
        last = await client.last_message("large")
        assert last is not None and last.get("payload") == bytes(48 * 1024 * 1024)

    run(scenario, tmp_path, heap="512m")


def test_waiting_consumers_hold_no_threads(tmp_path: Path) -> None:
    async def scenario(client: AsyncClient) -> None:
        asyncio.get_running_loop().set_default_executor(ThreadPoolExecutor(1))
        consumers = [await client.consumer(f"idle-{i}") for i in range(100)]
        threads = threading.active_count()
        with pytest.raises(TimeoutError):
            async with asyncio.timeout(2.5), asyncio.TaskGroup() as group:
                for consumer in consumers:
                    group.create_task(consumer.receive())  # until cancelled
                await asyncio.sleep(1.5)  # every consumer waits, past its first one-second request
                assert threading.active_count() <= threads, "a waiting receive holds no thread"
                start = time.monotonic()
                await asyncio.to_thread(lambda: None)  # the application's one pool thread is free
                assert time.monotonic() - start < 0.5
                await asyncio.sleep(10)

    run(scenario, tmp_path)


def test_receives_cancelled_by_deadlines_lose_nothing(tmp_path: Path) -> None:
    async def scenario(client: AsyncClient) -> None:
        producer = await client.producer("deadlines")
        consumer = await client.consumer("deadlines")
        expected = [f"{i:03}" for i in range(200)]

        async def publish() -> None:
            for i in range(0, 200, 10):
                await producer.publish([Message(p) for p in expected[i : i + 10]])
                await client.flush("deadlines")

        received: list[Message] = []
        async with asyncio.TaskGroup() as group:
            group.create_task(publish())
            deadline = time.monotonic() + 60
            while len(received) < 200 and time.monotonic() < deadline:
                try:
                    async with asyncio.timeout(0.003):  # cancels most receives while they wait
                        received += await consumer.receive_up_to(7)
                except TimeoutError:
                    pass
        assert positions(received) == expected, "every message once, in order"

    run(scenario, tmp_path)


def test_a_cancelled_open_ends_its_bridge(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    started: list[Any] = []

    class Recorded(aio.Connection):
        def __init__(self, command: Any) -> None:
            super().__init__(command)
            started.append(self)

    monkeypatch.setattr(aio, "Connection", Recorded)

    async def main() -> None:
        opening = asyncio.ensure_future(AsyncClient.open("filesystem", config(tmp_path), max_heap="256m"))
        await asyncio.sleep(0.01)
        opening.cancel()
        with pytest.raises(asyncio.CancelledError):
            await opening
        await aio._exited(started[0], 30)

    asyncio.run(main())
    assert started[0].exited() == 0, "the bridge closed its client and exited"


def test_iteration_cursors_metadata_and_close(tmp_path: Path) -> None:
    async def scenario(client: AsyncClient) -> None:
        assert client.bridge_version and "filesystem" in client.providers
        async with await client.producer("all") as producer:
            await producer.publish([Message(p, {"v": p.encode()}) for p in "abcde"])
        await client.flush("all")
        last = await client.last_message("all")
        assert last is not None and last.id is not None
        metadata = client.metadata("all")
        await metadata.put("k", b"v")
        assert await metadata.keys() == ["k"] and await metadata.get("k") == b"v"
        await metadata.remove("k")
        assert await metadata.get("k") is None
        first = await (await client.consumer("all")).receive(10)
        assert first is not None and first.id is not None
        cursor = await client.cursor_at_id("all", first.id)
        after_first = await client.consumer("all", cursor)
        assert positions(await receive_all(after_first, 4)) == list("bcde")
        at_position = await client.cursor_at_position("all", "c", True, rd.timestamp_millis(first.id), 60)
        consumer = await client.consumer("all", at_position)
        seen: list[str] = []

        async def iterate() -> None:
            async for message in consumer:
                seen.append(message.position)

        async with asyncio.TaskGroup() as group:
            group.create_task(iterate())
            while len(seen) < 3:
                await asyncio.sleep(0.01)
            await consumer.close()  # ends the iteration
        assert seen == list("cde")
        await consumer.close()  # again: nothing
        with pytest.raises(rd.ClosedError):
            await consumer.receive(0)

    run(scenario, tmp_path)


def test_a_cancelled_close_still_closes(tmp_path: Path) -> None:
    async def main() -> AsyncClient:
        client = await AsyncClient.open("filesystem", config(tmp_path), max_heap="256m")
        await (await client.producer("closing")).publish([Message("a")])
        closing = asyncio.ensure_future(client.close())
        await asyncio.sleep(0)
        closing.cancel()
        with pytest.raises(asyncio.CancelledError):
            await closing
        await client.close()  # waits for the close under way
        return client

    client = asyncio.run(main())
    assert client.closed and client.client._connection.exited() == 0
    with rd.Client.open("filesystem", config(tmp_path), max_heap="256m") as again:
        last = again.last_message("closing")
        assert last is not None and last.position == "a", "the window was uploaded at the close"


def test_a_receive_keeps_its_timeout_after_a_cancelled_one(tmp_path: Path) -> None:
    async def scenario(client: AsyncClient) -> None:
        producer = await client.producer("quiet")
        consumer = await client.consumer("quiet")
        with pytest.raises(TimeoutError):
            async with asyncio.timeout(0.003):
                await consumer.receive()  # leaves its request waiting in the bridge
        start = time.monotonic()
        assert await consumer.receive(0.05) is None
        assert time.monotonic() - start < 0.5, "not the second the cancelled receive's request waits"
        await producer.publish([Message("late")])
        await client.flush("quiet")
        message = await consumer.receive(30)
        assert message is not None and message.position == "late", "the request left pending loses nothing"

    run(scenario, tmp_path)
