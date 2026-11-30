"""The conformance scenario every language client runs, against the bridge built from the same commit: the runtime
in RAWDATA_BRIDGE_RUNTIME (CI builds it with build-runtime). Each test runs the filesystem provider in a folder of its
own."""

from __future__ import annotations

import asyncio
import gc
import os
import time
from pathlib import Path

import pytest

import rawdata_client as rd
from rawdata_client import Client, Message
from rawdata_client.aio import AsyncClient

RUNTIME = os.environ.get(rd.RUNTIME_ENV)
pytestmark = pytest.mark.skipif(not RUNTIME, reason=f"set {rd.RUNTIME_ENV} to a bridge runtime")


def config(folder: Path, buffer: str = "buffer", **more: str) -> dict[str, str]:
    return {
        "filesystem.storage-folder": str(folder / "topics"),
        "local-temp-folder": str(folder / buffer),
        "avro-file.max.seconds": "1",
        "listing.min-interval-seconds": "0",
        **more,
    }


def open_fs(folder: Path, buffer: str = "buffer", heap: str = "256m", **more: str) -> Client:
    return Client.open("filesystem", config(folder, buffer, **more), max_heap=heap)


def receive_all(consumer: rd.Consumer, count: int) -> list[Message]:
    deadline = time.monotonic() + 30
    received: list[Message] = []
    while len(received) < count and time.monotonic() < deadline:
        received += consumer.receive_up_to(100, 0.5)
    return received


def positions(messages: list[Message]) -> list[str]:
    return [m.position for m in messages]


def test_the_reference_flow(tmp_path: Path) -> None:
    with open_fs(tmp_path) as client:
        assert client.bridge_version
        assert {"discard", "filesystem", "memory"} <= set(client.providers)
        producer = client.producer("flow")
        sent = [producer.send([Message(p, {"payload": p.encode()})]) for p in "abc"]
        for publication in sent:
            publication.wait()
        with pytest.raises(rd.InvalidArgumentError):
            producer.publish([Message("bad\0position")])
        producer.publish([Message("d", {"payload": b"d"})])
        client.flush("flow")

        metadata = client.metadata("flow")
        metadata.put("owner", b"python")
        assert metadata.get("owner") == b"python"
        assert metadata.keys() == ["owner"]
        metadata.remove("owner")
        assert metadata.get("owner") is None

        consumer = client.consumer("flow")
        received = receive_all(consumer, 4)
        assert positions(received) == ["a", "b", "c", "d"]
        assert received[1].get("payload") == b"b"
        ids = [m.id for m in received if m.id is not None]
        assert len(ids) == 4 and all(i.version == 7 for i in ids)
        assert ids == sorted(ids), "uuid.UUID orders unsigned, as RawdataIds.ORDER"
        assert consumer.receive(0.2) is None

        last = client.last_message("flow")
        assert last is not None and last.position == "d"
        assert client.last_message("empty") is None

        producer.close()
        with pytest.raises(rd.ClosedError):
            producer.publish([Message("e")])
    with pytest.raises(rd.ClosedError):
        client.producer("flow")


def test_cursors_and_seek(tmp_path: Path) -> None:
    with open_fs(tmp_path) as client:
        client.producer("cursors").publish([Message(p) for p in "abc"])
        client.flush("cursors")
        all_ = receive_all(client.consumer("cursors"), 3)
        b = all_[1].id
        assert b is not None
        after = client.cursor_at_id("cursors", b, inclusive=False)
        assert positions(receive_all(client.consumer("cursors", after), 1)) == ["c"]
        at = client.cursor_at_id("cursors", b, inclusive=True)
        assert positions(receive_all(client.consumer("cursors", at), 2)) == ["b", "c"]
        by_position = client.cursor_at_position("cursors", "b", True, rd.timestamp_millis(b), 60)
        assert positions(receive_all(client.consumer("cursors", by_position), 2)) == ["b", "c"]
        with pytest.raises(rd.NoSuchPositionError):
            client.cursor_at_position("cursors", "nowhere", True, rd.timestamp_millis(b), 1)
        consumer = client.consumer("cursors")
        assert positions(receive_all(consumer, 3)) == ["a", "b", "c"]
        consumer.seek(0)
        assert positions(receive_all(consumer, 3)) == ["a", "b", "c"]


def test_large_messages_come_one_at_a_time(tmp_path: Path) -> None:
    with open_fs(tmp_path, heap="512m") as client:
        payload = bytes(9 * 1024 * 1024)
        client.producer("large").publish([Message(p, {"payload": payload}) for p in "abc"])
        client.flush("large")
        consumer = client.consumer("large")
        seen = []
        while len(seen) < 3:
            batch = consumer.receive_up_to(10, 10)
            assert len(batch) == 1, "9 + 9 MiB is past 16"
            assert len(batch[0].data["payload"]) == len(payload)
            seen.append(batch[0].position)
        assert seen == ["a", "b", "c"]


def test_ids_are_unique_in_a_topic(tmp_path: Path) -> None:
    with open_fs(tmp_path) as client:
        producer = client.producer("ids")
        id = rd.beginning_of(1_800_000_000_000)
        message = Message("p", {"v": b"1"}, id)
        producer.publish([message])
        producer.publish([message])
        with pytest.raises(rd.DuplicateIdError) as refused:
            producer.publish([Message("q", {"v": b"2"}, id)])
        assert refused.value.topic == "ids"
        assert refused.value.id == id


def test_a_second_writer_is_a_conflict(tmp_path: Path) -> None:
    first = open_fs(tmp_path, "first")
    producer = first.producer("shared")
    producer.publish([Message("a")])
    first.flush("shared")
    with open_fs(tmp_path, "second") as second:
        second.producer("shared").publish([Message("b")])
        second.flush("shared")
    with pytest.raises(rd.WriterConflictError) as conflict:
        producer.publish([Message("c")])
        first.flush("shared")
    assert conflict.value.topic == "shared"
    try:
        first.close()
    except rd.RawdataError:
        pass


def test_a_crashed_bridge_loses_no_publish(tmp_path: Path) -> None:
    crashed = open_fs(tmp_path, **{"avro-file.max.seconds": "3600"})
    producer = crashed.producer("crash")
    producer.publish([Message("a"), Message("b")])
    crashed._kill_bridge()
    with pytest.raises(rd.BridgeEndedError):
        producer.publish([Message("c")])
    with pytest.raises(rd.BridgeEndedError):
        crashed.last_message("crash")
    with open_fs(tmp_path) as restarted:
        recovering = restarted.producer("crash")
        restarted.flush("crash")
        assert positions(receive_all(restarted.consumer("crash"), 2)) == ["a", "b"]
        recovering.close()


def test_refusals_say_what_to_do(tmp_path: Path) -> None:
    with pytest.raises(rd.InvalidArgumentError) as unknown:
        Client.open("nowhere")
    assert "memory" in unknown.value.message
    with pytest.raises(rd.RuntimeNotFoundError):
        Client.open("memory", runtime=tmp_path)
    with pytest.raises(rd.RuntimeNotFoundError):
        Client.open("memory", command=["/nonexistent/java"])


def test_memory_and_garbage_collection() -> None:
    client = Client.open("memory", max_heap="64m")
    producer = client.producer("m")
    producer.publish([Message("x")])
    message = client.consumer("m").receive(5)
    assert message is not None and message.position == "x"
    del producer
    gc.collect()  # the producer's handle is queued, and closed in the bridge with the next call
    last = client.last_message("m")
    assert last is not None and last.position == "x"
    del client


def test_a_cancelled_async_receive_loses_nothing(tmp_path: Path) -> None:
    async def scenario() -> None:
        async with await AsyncClient.open("filesystem", config(tmp_path), max_heap="256m") as client:
            producer = await client.producer("async")
            consumer = await client.consumer("async")
            with pytest.raises(asyncio.TimeoutError):
                await asyncio.wait_for(consumer.receive_up_to(10, 20), 0.3)
            await asyncio.gather(producer.publish([Message("a")]), producer.publish([Message("b")]))
            await client.flush("async")
            received: list[Message] = []
            deadline = time.monotonic() + 30
            while len(received) < 2 and time.monotonic() < deadline:
                received += await consumer.receive_up_to(10, 0.5)
            assert positions(received) == ["a", "b"], "in the order sent, none lost"
            await consumer.seek(0)
            first = await consumer.receive(10)
            assert first is not None and first.position == "a"
            await consumer.close()
            await producer.close()

    asyncio.run(scenario())
