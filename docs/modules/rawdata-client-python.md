---
title: "rawdata-client for Python"
description: "The Python client: the rawdata client in Python, on the bridge, with the runtime in its platform wheels."
order: 12
section: "Clients"
---

# rawdata-client for Python

The package `rawdata-client` (`clients/python`, imported as `rawdata_client`) is the rawdata client for Python. It
starts the [bridge](rawdata-bridge.md), the Java rawdata client in a process of its own, as a child process and talks
to it over the child's standard input and output. Every provider (`filesystem`, `gcs`, `s3`, `postgres`, `memory`,
`discard`) therefore behaves as it does in Java. The client speaks the bridge's protocol through a codec of its own:
the package has **no dependencies**, so it never conflicts with an application's `protobuf`.

| | |
|---|---|
| Package | `rawdata-client` on PyPI, the version of the reactor; imported as `rawdata_client` |
| Python | 3.11 or later, also free-threaded (3.14t, without the GIL); typed (`py.typed`, checked with ty) |
| Dependencies | none |
| Wheels | linux-x64, linux-arm64 (`manylinux_2_17`), macos-arm64, windows-x64, each with the bridge's runtime inside; a wheel without one for other platforms, and the sdist |
| Protocol | version 1 (`rawdata_client.PROTOCOL_VERSION`) |
| Licence | Apache-2.0 |

## Install

```sh
pip install rawdata-client
```

On linux-x64, linux-arm64, macos-arm64 and windows-x64, pip installs the wheel with the runtime, so no Java
installation is needed. On any other platform it installs the wheel without a runtime: build one with
[`build-runtime`](rawdata-bridge.md#a-runtime-of-its-own-build-runtime) and set `RAWDATA_BRIDGE_RUNTIME` to it
([the runtime](#the-runtime)).

## Quick start

```python
from rawdata_client import Client, Message

config = {
    "filesystem.storage-folder": "/var/lib/app/topics",
    "local-temp-folder": "/var/lib/app/buffer",  # buffers the upload window: must outlive the process
}

with Client.open("filesystem", config) as client:
    with client.producer("events") as producer:
        producer.publish([
            Message("event-1", {"payload": b"hello"}),
            Message("event-2", {"payload": b"world"}),
        ])
        client.flush("events")  # uploads the open window: the messages are now visible

    with client.consumer("events") as consumer:
        while batch := consumer.receive_up_to(100, timeout=5):  # empty once 5 s pass without a message
            for message in batch:
                print(message.id, message.position, message.get("payload"))
```

Leaving the `with` blocks closes the producer, the consumer and the client; closing the client waits for the bridge
to exit.

The same with asyncio:

```python
import asyncio

from rawdata_client import Message
from rawdata_client.aio import AsyncClient

async def main() -> None:
    async with await AsyncClient.open("filesystem", config) as client:  # config as above
        async with await client.producer("events") as producer:
            async with asyncio.TaskGroup() as group:   # written in the order the publishes started
                for i in range(10):
                    group.create_task(producer.publish([Message(f"event-{i}")]))
        await client.flush("events")
        async with await client.consumer("events") as consumer, asyncio.timeout(30):  # a deadline of the caller's
            async for message in consumer:
                print(message.position)
                if message.position == "event-9":
                    break

asyncio.run(main())
```

## Concepts

Each concept is the Java API's, explained in full in [concepts](../concepts.md) and fixed by
[the contract](../contract.md).

- **Topic.** A named, ordered stream of messages with its own metadata. It exists from its first use; an unknown
  topic reads as empty. Names are 1 to 100 characters of `A-Z a-z 0-9 _ . -` and start with a letter or a digit;
  another name raises `InvalidArgumentError` ([topic](../concepts.md#topic)).
- **Message.** `Message`, a frozen dataclass: `position` (your own identifier of the message, required), `data` (a
  mapping of names to `bytes`), `id`, `ordering_group` and `sequence_number` (0 when not used). Messages compare by
  value and are not hashable. A NUL in a position, ordering group or content name raises `InvalidArgumentError`; a
  string with an unpaired surrogate cannot be encoded as UTF-8, so Python raises `UnicodeEncodeError` before anything
  is sent ([message](../concepts.md#message)).
- **Id.** A `uuid.UUID`, UUIDv7: the first 48 bits are the Unix time in milliseconds. A message published without an
  id gets one from the provider, greater than every id in the topic. `uuid.UUID` compares as an unsigned 128-bit
  number, which is the order of the Java API's `RawdataIds.ORDER`, so `sorted(ids)` is the topic's order.
  `timestamp_millis(id)` gives an id's time, and `beginning_of(millis)` the lowest id of a millisecond. An id is
  unique within a topic: the same message again is a no-op, a different one raises `DuplicateIdError`
  ([id and order](../concepts.md#id-and-order), [ids and order](../contract.md#ids-and-order)).
- **Producer.** `client.producer(topic)` publishes to one topic. `publish` writes one call, all of it or none of it,
  in the order given, and returns once the provider has written it. A producer may be used from several threads;
  its publishes are written in the order they are sent ([producer](../concepts.md#producer)).
- **Consumer.** `client.consumer(topic)` reads one topic from its start, or from a cursor, and keeps its own
  position. Reading is pulled: nothing is delivered until you call `receive` or `receive_up_to`
  ([consumer](../concepts.md#consumer), [pull reading](../concepts.md#pull-reading)).
- **Cursor.** A starting point for a consumer: `client.cursor_at_id(topic, id, inclusive)`, or
  `client.cursor_at_position(topic, position, inclusive, approx_timestamp_millis, tolerance_seconds)`, which looks
  for the position only within the tolerance of a time. The consumer starts after the cursor, or at it if it is
  inclusive. `consumer.seek(timestamp_millis)` moves an open consumer to the first message at or after a time
  ([cursor and seek](../concepts.md#cursor-and-seek)).
- **Metadata.** `client.metadata(topic)`: a small store of `bytes` values under string keys, which belongs to the
  topic. A key is at most 127 bytes in UTF-8. Metadata is written to the store at once, not through the upload
  window ([metadata](../concepts.md#metadata)).
- **One writer per topic.** Only one process writes a topic; each `Client` is a bridge, and a bridge is a process.
  Any number of producers and threads of one client may publish; consumers may be anywhere. A second writer raises
  `WriterConflictError` ([one writer per topic](../concepts.md#one-writer-per-topic)).
- **Visibility.** In `postgres`, `filesystem`, `gcs` and `s3`, a `publish` that returned survives a crash of the
  bridge. In `postgres` it is visible when `publish` returns. `filesystem`, `gcs` and `s3` write it to an upload
  window on the local disk (`local-temp-folder`), which becomes visible when it is uploaded: when it closes on time
  (`avro-file.max.seconds`, 60 by default) or size, when the topic's producer closes, or at `client.flush(topic)`. In
  `memory` a message is visible at once, in this client only, and gone when it closes
  ([visibility and durability](../concepts.md#visibility-and-durability)).

## How it works

### The bridge process

`Client.open` starts one bridge process per client:

```text
<runtime>/bin/java -Xmx<max_heap> -XX:+UseSerialGC <java_options...> -jar <runtime>/bridge/rawdata-bridge.jar
```

It sends `Open` with the provider and its configuration, and the bridge answers with its version and providers
(`client.bridge_version`, `client.providers`). Each call of the client is then one request to the bridge. The
protocol is described in [rawdata-bridge: the protocol](rawdata-bridge.md#the-protocol).

### The runtime

The client takes the runtime folder from, in this order:

1. `Client.open(runtime=...)`;
2. the environment variable `RAWDATA_BRIDGE_RUNTIME` (`rawdata_client.RUNTIME_ENV`);
3. the one in the wheel (`rawdata_client/_runtime`).

A folder is a runtime if it has `bin/java` (`bin/java.exe` on Windows) and `bridge/rawdata-bridge.jar`; otherwise,
or if there is none, `Client.open` raises `RuntimeNotFoundError`. The client downloads nothing at run time: the
platform wheels carry the runtime of the GitHub release, checked against its SHA-256 when the wheel is built
([publishing](#publishing)). `command=` starts the bridge with any command instead, and then no runtime is looked
for. To choose the JDK (vendor, version, security patches) and the providers, build a runtime with
[`build-runtime`](rawdata-bridge.md#a-runtime-of-its-own-build-runtime) and set `RAWDATA_BRIDGE_RUNTIME`.

### Threads and asyncio

`Client` and its producers, consumers and metadata are thread-safe, also on a free-threaded Python: nothing in them
relies on the GIL. Each client has three daemon threads of its own: `rawdata-bridge-writer` writes the queued
requests to the bridge in the order they were sent, `rawdata-bridge-reader` reads the answers, which come in any
order, and completes each request's future, and `rawdata-bridge-log` reads the bridge's standard error. A blocking
call waits on its request's future.

`rawdata_client.aio` is the asyncio face of the same client. No call blocks the event loop or holds a thread while
it waits: each is a request queued for the bridge and awaited as a future, so many waiting consumers cost no
threads, and a publish of more than 1 MiB of content is encoded off the loop (`asyncio.to_thread`). Publishes of an
`AsyncProducer` are written in the order they started, also when they run at once (`asyncio.gather`, a
`TaskGroup`). Every call is cancel-safe:

| Cancelled | What happens |
|---|---|
| a receive (by `asyncio.timeout`, a `TaskGroup`, `cancel`) | no message is lost: a batch is acknowledged only once returned, and one answered meanwhile goes to the next receive |
| a publish, once queued | it is still written |
| `AsyncClient.open` | the bridge it started closes its client and exits |
| `close` | it goes on: it is shielded, and a bridge whose input ended closes its client anyway |
| a `producer`, `consumer` or cursor being opened | its handle is closed in the bridge with the client's next call |

The objects of an `AsyncClient` belong to the event loop that opened it; its `client` attribute is the blocking
`Client`, which other threads may use. A consumer is used through one face, `Consumer` or `AsyncConsumer`, not both
at once; the receives of a consumer run one at a time.

### Back-pressure

Requests wait in a queue for the writer thread. A call whose request would take the queue past 64 MiB waits for
room (`send` and `publish` included), and an async call awaits it without holding a thread; a request larger than
64 MiB goes alone, once the queue is empty. One receive returns at most 16 MiB of messages, or one larger message.

### Closing

- `client.close()`, or leaving its `with` block, sends `Close`: the bridge closes its client, so the Avro providers
  upload their windows, and exits. The client waits up to 30 seconds for the exit after the answer, then kills the
  bridge and raises `BridgeEndedError`. Closing again does nothing; every call to the bridge afterwards raises
  `ClosedError`.
- `producer.close()` and `consumer.close()` close the handle in the bridge, after the requests sent before; closing
  again does nothing. In the Avro providers closing a producer uploads its topic's open window.
- A producer, consumer or cursor that is garbage-collected is closed in the bridge with the client's next call. A
  cursor has no `close`.
- A client that is garbage-collected without `close` ends the bridge's input without waiting. So does the end of the
  Python process. A bridge whose input ends closes its client and exits on its own
  ([what a host can rely on](rawdata-bridge.md#what-a-host-can-rely-on)).

### Logging

The bridge logs warnings and errors of the providers and their libraries to its standard error. The client forwards
each line to the Python logger `rawdata_bridge`: a line with ` ERROR ` at `ERROR`, one with ` WARN ` at `WARNING`,
any other line at `INFO`. Configure that logger as any other:

```python
import logging

logging.getLogger("rawdata_bridge").setLevel(logging.WARNING)
```

## Configuration

`Client.open` and `AsyncClient.open` take the same arguments:

| Argument | Default | Meaning |
|---|---|---|
| `provider` | required | `filesystem`, `gcs`, `s3`, `postgres`, `memory` or `discard`; sent as `rawdata.client.provider`, which it overrides in `config` |
| `config` | `None` | the provider's keys, a mapping of `str` to `str`, as the Java provider reads them |
| `runtime` | `RAWDATA_BRIDGE_RUNTIME`, then the wheel's | the runtime folder ([the runtime](#the-runtime)) |
| `command` | `None` | the whole command that starts the bridge, instead of a runtime; `max_heap` and `java_options` are then not used |
| `max_heap` | `"1g"` | the bridge's largest heap, as `-Xmx` takes it: at least three times the largest publish |
| `java_options` | `()` | more JVM options, before `-jar` |

The keys of `config` are the Java provider's, with the same defaults and the same strict values: numbers are
strings such as `"60"`. They are on the provider pages:
[filesystem](rawdata-client-provider-filesystem.md#configuration),
[gcs](rawdata-client-provider-gcs.md#configuration), [s3](rawdata-client-provider-s3.md#configuration),
[postgres](rawdata-client-provider-postgres.md#configuration), the upload window's in
[the Avro engine](rawdata-client-provider-avro.md#configuration), and the limits
(`rawdata.limits.max-position-bytes`, `rawdata.limits.max-publish-bytes`) in [the contract](../contract.md).
`memory` and `discard` need no keys. A key the provider refuses raises `InvalidArgumentError` from `open`. If you
raise `rawdata.limits.max-publish-bytes` (256 MiB by default), raise `max_heap` with it
([running the bridge](rawdata-bridge.md#running-the-bridge)).

## Errors

Every error of the client is a `RawdataError`, with `message`, `topic` and `id` (a `uuid.UUID`) where the bridge
names them, and `kind`, a string. The bridge's error codes each have a class; the last three are the client's own.

| Class | `kind` | Raised when | What to do |
|---|---|---|---|
| `InvalidArgumentError` (also a `ValueError`) | `invalid_argument` | the API refuses an argument: a topic name, a limit, a NUL, a metadata key over 127 bytes, a provider the bridge lacks (the message names those it has), a configuration the provider refuses | fix the argument or the configuration |
| `NullArgumentError` (also a `ValueError`) | `null_argument` | a required argument is absent | pass it |
| `StoreError` | `rawdata` | the store failed, does not exist, or refused the credentials; in the Avro providers also a store held back by the circuit breaker after failed uploads | fix the store or its credentials; the windows wait on disk |
| `WriterConflictError` | `writer_conflict` | another process writes the topic; the client keeps failing for that topic | stop the other writer; open a new client once only one is left |
| `DuplicateIdError` | `duplicate_id` | a message with an id another message of the topic has; `topic` and `id` name it | give another id, or none |
| `NoSuchPositionError` | `no_such_position` | `cursor_at_position` finds no message with that position within the tolerance | widen the tolerance, or start from an id |
| `ClosedError` | `closed` | a call on a closed client, producer or consumer | open a new one |
| `IllegalStateError` | `illegal_state` | a call the client's state does not allow | read the message and the bridge's log |
| `UnsupportedError` | `unsupported` | a call the provider does not support, or a protocol version the bridge does not speak | use a bridge runtime of the client's version |
| `NoSuchHandleError` | `no_such_handle` | a producer, consumer or cursor that is not open in the bridge | read the message and the bridge's log |
| `RawdataError` | `internal` | any other failure in the bridge | read the message and the bridge's log |
| `BridgeEndedError` | `bridge_ended` | the bridge process ended: it exited, crashed or was killed, or did not exit within 30 seconds of `close`; every call afterwards raises it | open a new client ([below](#failure-modes-and-troubleshooting)) |
| `RuntimeNotFoundError` | `runtime` | no runtime, a folder that is not one, or a command that does not start | install a platform wheel, or set `RAWDATA_BRIDGE_RUNTIME` |
| `ProtocolMismatchError` | `protocol` | the bridge answered something this client does not understand, such as a bridge older than protocol 1 | use a bridge runtime of the client's version |

`Publication.wait(timeout)` raises the built-in `TimeoutError`, not a `RawdataError`, when the timeout passes first;
the publish goes on.

## Failure modes and troubleshooting

| Symptom | Cause | What to do |
|---|---|---|
| `RuntimeNotFoundError: No bridge runtime` | the wheel without a runtime was installed (another platform, or the sdist) and `RAWDATA_BRIDGE_RUNTIME` is not set | build a runtime with `build-runtime` and set `RAWDATA_BRIDGE_RUNTIME` |
| `RuntimeNotFoundError: ... is no bridge runtime` | the folder given has no `bin/java` and `bridge/rawdata-bridge.jar` | point to the folder `build-runtime` made, not to a JDK or the bridge's zip |
| `BridgeEndedError` from `open` | the JVM did not start, for example on a `java_options` it refuses; its message is in the logger `rawdata_bridge`, at `INFO` | fix the option |
| `BridgeEndedError` on every call | the bridge crashed or was killed | open a new client on the same `local-temp-folder`: its first producer of the topic recovers what the bridge had published |
| `WriterConflictError` | two clients, in two processes or one, write the topic; each client is a bridge process | write each topic from one client only, and share that client between threads and tasks |
| a consumer receives nothing from `filesystem`, `gcs` or `s3` | the upload window is not uploaded yet (60 seconds by default) | `client.flush(topic)`, close the producer, or lower `avro-file.max.seconds` |
| publishes lost after a crash | `local-temp-folder` was in a folder that is deleted, such as a temporary folder or a container's writable layer | give it a folder that outlives the process |
| `StoreError` that the store is unavailable | the circuit breaker is open after uploads failed | fix the store; the windows stay on disk and are uploaded when it recovers ([Avro engine: failures](rawdata-client-provider-avro.md#failures)) |

## Testing

### How the client is tested

The tests that start a bridge run the runtime in `RAWDATA_BRIDGE_RUNTIME`, built from the same commit, and are
skipped without it. They use the `filesystem` provider in a folder of their own, and one uses `memory`.

| Test | What it covers |
|---|---|
| `tests/test_codec.py` | the codec against Google's protobuf: messages and requests Google reads, responses Google writes, the call, result and error numbers of `rawdata_bridge.proto` (compiled at test time with grpcio-tools, in the dependency group `codec`; skipped without it, as on free-threaded Python, which grpcio-tools has no Linux wheel for) |
| `tests/test_conformance.py` | the bridge's [reference flow](rawdata-bridge.md#writing-a-host-client), which every language client runs, cursors and seek, 9 MiB messages one at a time, unique ids, a second writer, a killed bridge and the recovery after it, refusals, the memory provider and garbage collection, and a cancelled async receive that loses nothing |
| `tests/test_async.py` | the asyncio face: publishes started together keep their order, a 48 MiB publish never stalls the event loop, 100 waiting consumers hold no thread, receives cancelled by deadlines lose nothing, a cancelled `open` ends its bridge, a cancelled `close` still closes, iteration, cursors and metadata |
| `tests/test_threads.py` | 16 threads sharing a client, and closes racing; on a free-threaded Python, that the GIL stayed disabled |

`.github/workflows/clients-python.yml` builds the bridge and a filesystem runtime from the same commit, then runs
ruff, ty, the tests and the package on Python 3.11, the newest, and free-threaded 3.14 (`3.14t`). Locally:

```sh
./mvnw -pl rawdata-bridge -am package -DskipTests
java -jar rawdata-bridge/target/rawdata-bridge-<version>.jar build-runtime --providers filesystem --output /tmp/rawdata-runtime
cd clients/python && uv sync && RAWDATA_BRIDGE_RUNTIME=/tmp/rawdata-runtime uv run pytest
```

### Testing your own code

Open a client on the `memory` provider, which every runtime has. It needs no configuration, keeps topics in the
bridge's memory until the client closes, and makes a message visible as soon as `publish` returns:

```python
from rawdata_client import Client, Message

def test_my_pipeline() -> None:
    with Client.open("memory", max_heap="64m") as client:
        client.producer("events").publish([Message("event-1", {"payload": b"hello"})])
        message = client.consumer("events").receive(timeout=5)
        assert message is not None and message.get("payload") == b"hello"
```

`memory` never raises `WriterConflictError`, and two clients never share its topics
([memory](rawdata-client-api.md#memory)). To test against the upload window, use `filesystem` in a temporary
folder with `"avro-file.max.seconds": "1"` and `"listing.min-interval-seconds": "0"`, as the client's own tests do,
and call `client.flush(topic)` before reading.

## Reference

`rawdata_client`:

| Name | What it is |
|---|---|
| `Client.open(provider, config=None, *, runtime=None, command=None, max_heap="1g", java_options=())` | starts the bridge and opens its client; a context manager |
| `Client` | `producer(topic)`, `consumer(topic, cursor=None)`, `cursor_at_id(topic, id, inclusive=False)`, `cursor_at_position(topic, position, inclusive, approx_timestamp_millis, tolerance_seconds)`, `last_message(topic)` (the topic's last message, or `None`), `flush(topic)` (uploads the topic's open window and waits, in the Avro providers; nothing in the others), `metadata(topic)`, `close()`; attributes `bridge_version`, `providers`, `closed` |
| `Producer` | `publish(messages)` (waits until the provider has written them), `send(messages)` (returns a `Publication` without waiting for the answer), `close()`; `topic`; a context manager |
| `Publication` | `wait(timeout=None)`: waits until the provider has written the publish |
| `Consumer` | `receive(timeout)` (the next message, or `None`), `receive_up_to(max_messages, timeout)` (waits at most `timeout` seconds for the first, then takes those already there; one request a batch, the fastest), `seek(timestamp_millis)`, `close()`; `topic`; a context manager |
| `Cursor` | a starting point for `Client.consumer`; it can open several consumers |
| `Metadata` | `keys()`, `get(key)` (`bytes` or `None`), `put(key, value)`, `remove(key)`; `topic` |
| `Message(position, data={}, id=None, ordering_group=None, sequence_number=0)` | a frozen dataclass; `get(key)` returns the content under a key, or `None` |
| `beginning_of(timestamp_millis)` | the lowest UUIDv7 of a millisecond |
| `timestamp_millis(id)` | the Unix time in milliseconds of a UUIDv7 |
| `RawdataError` and its subclasses | [errors](#errors) |
| `PROTOCOL_VERSION` | the protocol version the client speaks: 1 |
| `RUNTIME_ENV` | `"RAWDATA_BRIDGE_RUNTIME"` |

`rawdata_client.aio`:

| Name | What it is |
|---|---|
| `AsyncClient.open(...)` | a coroutine, with `Client.open`'s arguments: `async with await AsyncClient.open(...) as client` |
| `AsyncClient` | the `Client` calls as coroutines (`producer`, `consumer`, `cursor_at_id`, `cursor_at_position`, `last_message`, `flush`, `close`); `metadata(topic)` returns an `AsyncMetadata` at once; attributes `client` (the blocking `Client`), `bridge_version`, `providers`, `closed` |
| `AsyncProducer` | `publish(messages)`, `close()`; `producer`, `topic`; an async context manager |
| `AsyncConsumer` | `receive(timeout=None)`, `receive_up_to(max_messages, timeout=None)` (without a timeout they wait until a message comes or the task is cancelled), `seek(timestamp_millis)`, `close()`, `async for message in consumer` (ends when the consumer is closed); `consumer`, `topic`; an async context manager |
| `AsyncMetadata` | `keys()`, `get(key)`, `put(key, value)`, `remove(key)` as coroutines |

## Publishing

`.github/workflows/clients-python-publish.yml`, run by the owner after the GitHub release of a version: it builds a
wheel per platform with the release's runtime inside (checked against its SHA-256), a wheel without one and the sdist,
and publishes them with PyPI's trusted publishing. See [releasing](../../RELEASING.md).

## See also

- [rawdata-bridge](rawdata-bridge.md): the process, the protocol and `build-runtime`
- [Concepts](../concepts.md) and [the contract](../contract.md)
- The other language clients: [Rust](rawdata-client-rust.md), [Go](rawdata-client-go.md),
  [TypeScript](rawdata-client-typescript.md)
