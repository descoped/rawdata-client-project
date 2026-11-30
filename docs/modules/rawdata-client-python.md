---
title: "rawdata-client for Python"
description: "The Python client: the rawdata client in Python, on the bridge, with the runtime in its platform wheels."
order: 12
section: "Clients"
---

# rawdata-client for Python

The package `rawdata-client` (`clients/python`, imported as `rawdata_client`) is the rawdata client for Python. It
starts the [bridge](rawdata-bridge.md) as a child process and talks to it with the bridge's protocol, through a codec
of its own: the package has **no dependencies**, so it never conflicts with an application's `protobuf`.

| | |
|---|---|
| Package | `rawdata-client` on PyPI, the version of the reactor |
| Python | 3.10 or later; typed (`py.typed`, mypy strict) |
| Wheels | linux-x64, linux-arm64 (`manylinux_2_17`), macos-arm64, windows-x64, each with the bridge's runtime inside; a wheel without one for other platforms |

## Use

```python
from rawdata_client import Client, Message

with Client.open("filesystem", {"filesystem.storage-folder": "/var/lib/app/topics",
                                "local-temp-folder": "/var/lib/app/buffer"}) as client:
    with client.producer("events") as producer:
        producer.publish([Message("event-1", {"payload": b"hello"})])
        producer.send([Message("event-2")]).wait()   # send does not wait; publishes keep their order
    client.flush("events")
    consumer = client.consumer("events")
    batch = consumer.receive_up_to(100, timeout=5)
```

| Name | What it is |
|---|---|
| `Client.open(provider, config, runtime=, command=, max_heap="1g", java_options=())` | starts the bridge and opens its client; a context manager |
| `Producer` | `publish`, `send` (returns a `Publication`), `close` |
| `Consumer` | `receive`, `receive_up_to` (one request a batch, the fastest), `seek`, `close` |
| `Cursor` | `Client.cursor_at_id`, `Client.cursor_at_position`, for `Client.consumer` |
| `Metadata` | `keys`, `get`, `put`, `remove` |
| `Message` | a frozen dataclass: `position`, `data`, `id` (a `uuid.UUID`, which orders unsigned as the Java API does), `ordering_group`, `sequence_number` |
| `beginning_of`, `timestamp_millis` | the lowest UUIDv7 of a millisecond, and the time of an id |
| `RawdataError` and its subclasses | one for each of the bridge's error codes (`WriterConflictError`, `DuplicateIdError`, `ClosedError`, `InvalidArgumentError`, …), and `BridgeEndedError`, `RuntimeNotFoundError`, `ProtocolMismatchError`; each has `message`, `topic`, `id` |
| `rawdata_client.aio` | `AsyncClient`, `AsyncProducer`, `AsyncConsumer`: the asyncio face, on `asyncio.to_thread` |

The client is thread-safe. A client garbage-collected without `close` ends the bridge's input without waiting; the
bridge closes its client and exits on its own. A producer, consumer or cursor garbage-collected is closed in the
bridge with the client's next call. Use a consumer through one face, `Consumer` or `AsyncConsumer`, not both at once.
`AsyncProducer.publish` writes its request on the event loop, which keeps publishes in order: a very large publish
blocks the loop until the bridge has read it.

## The runtime

The client takes the runtime from `Client.open(runtime=...)`, then `RAWDATA_BRIDGE_RUNTIME`, then the one in the
wheel (`rawdata_client/_runtime`). `command=` starts the bridge with any command instead. To choose the JDK and the
providers, build a runtime with [`build-runtime`](rawdata-bridge.md#a-runtime-of-its-own-build-runtime) and set
`RAWDATA_BRIDGE_RUNTIME`.

## What the client relies on

As every client: a publish that returned is written as the provider writes every publish (`local-temp-folder` must
outlive the process); a batch is acknowledged with the next receive only once it was returned, so a receive that
fails, or an async receive whose task is cancelled, loses nothing; a dead bridge raises `BridgeEndedError` on every
call, and a new client on the same `local-temp-folder` recovers the windows; a second writer raises
`WriterConflictError`.

## Tests

| Test | What it covers |
|---|---|
| `tests/test_codec.py` | the codec against Google's protobuf: messages and requests Google reads, responses Google writes, the call, result and error numbers of `rawdata_bridge.proto` (compiled at test time with grpcio-tools) |
| `tests/test_conformance.py` | the client guide's reference flow, cursors and seek, 9 MiB messages one at a time, unique ids, a second writer, a killed bridge and the recovery after it, refusals, the memory provider and garbage collection, and a cancelled async receive that loses nothing; on the runtime in `RAWDATA_BRIDGE_RUNTIME` |

`.github/workflows/clients-python.yml` builds the bridge and a filesystem runtime from the same commit, then runs
ruff, mypy, the tests and the package on Python 3.10 and the newest. Locally:

```sh
./mvnw -pl rawdata-bridge -am package -DskipTests
java -jar rawdata-bridge/target/rawdata-bridge-<version>.jar build-runtime --providers filesystem --output /tmp/rawdata-runtime
cd clients/python && uv sync && RAWDATA_BRIDGE_RUNTIME=/tmp/rawdata-runtime uv run pytest
```

## Publishing

`.github/workflows/clients-python-publish.yml`, run by the owner after the GitHub release of a version: it builds a
wheel per platform with the release's runtime inside (checked against its SHA-256), a wheel without one and the sdist,
and publishes them with PyPI's trusted publishing. See [releasing](../../RELEASING.md).
