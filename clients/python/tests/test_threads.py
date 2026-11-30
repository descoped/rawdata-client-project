"""The blocking client used by many threads at once, as on a free-threaded Python (3.14t), where nothing relies on
the GIL. With RAWDATA_EXPECT_NO_GIL set (CI's free-threaded job runs these tests without the codec test, whose
grpcio-tools enables the GIL), the GIL must have stayed disabled."""

from __future__ import annotations

import os
import sys
import sysconfig
import threading
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pytest
from test_conformance import RUNTIME, open_fs, receive_all

import rawdata_client as rd
from rawdata_client import Message

pytestmark = pytest.mark.skipif(not RUNTIME, reason=f"set {rd.RUNTIME_ENV} to a bridge runtime")


def test_the_gil_stays_disabled() -> None:
    if not os.environ.get("RAWDATA_EXPECT_NO_GIL"):
        pytest.skip("set RAWDATA_EXPECT_NO_GIL on a free-threaded Python")
    assert sysconfig.get_config_var("Py_GIL_DISABLED"), "a free-threaded build"
    gil_enabled = getattr(sys, "_is_gil_enabled", None)  # Python 3.13 and later
    assert gil_enabled is not None and not gil_enabled(), "nothing the client loads enables the GIL"


def test_threads_share_a_client(tmp_path: Path) -> None:
    with open_fs(tmp_path) as client:
        producers = [client.producer(f"t{i}") for i in range(4)]
        start = threading.Barrier(16)

        def publish(worker: int) -> None:
            producer = producers[worker % 4]
            start.wait()
            for i in range(50):
                producer.send([Message(f"{worker:02}-{i:02}")]).wait()

        with ThreadPoolExecutor(16) as pool:
            list(pool.map(publish, range(16)))
        for i in range(4):
            client.flush(f"t{i}")

        def read(topic: int) -> list[str]:
            return [m.position for m in receive_all(client.consumer(f"t{topic}"), 200)]

        with ThreadPoolExecutor(4) as pool:
            topics = list(pool.map(read, range(4)))
        for topic, received in enumerate(topics):
            assert len(received) == 200 and len(set(received)) == 200, f"t{topic}: every message once"
            for worker in range(topic, 16, 4):
                mine = [p for p in received if p.startswith(f"{worker:02}-")]
                assert mine == sorted(mine), "each thread's publishes in the order it sent them"

        closing = threading.Barrier(8)

        def close() -> None:
            closing.wait()
            producers[0].close()  # once in the bridge, whichever thread comes first

        with ThreadPoolExecutor(8) as pool:
            list(pool.map(lambda _: close(), range(8)))
        with pytest.raises(rd.ClosedError):
            producers[0].publish([Message("late")])

    def close_client() -> None:
        client.close()  # again, from many threads: nothing

    with ThreadPoolExecutor(8) as pool:
        list(pool.map(lambda _: close_client(), range(8)))
