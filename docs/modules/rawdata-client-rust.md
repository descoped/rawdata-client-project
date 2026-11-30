---
title: "rawdata-client for Rust"
description: "The Rust client: the rawdata client in Rust, on the bridge, with a runtime it finds, builds or downloads."
order: 11
section: "Clients"
---

# rawdata-client for Rust

The crate `rawdata-client` (`clients/rust`, used as `rawdata_client`) is the rawdata client for Rust: topics of
messages ordered by UUIDv7 id, with binary contents and per-topic metadata, stored in S3, GCS, a file system or
PostgreSQL. It starts the [bridge](rawdata-bridge.md) as a child process on a Java runtime of its own and talks to
it with the bridge's protocol. Every provider behaves as it does in Java, and the crate's tests run the bridge's
conformance scenario against the bridge built from the same commit.

| | |
|---|---|
| Crate | `rawdata-client` on crates.io, the version of the reactor; API documentation on docs.rs |
| Source | [`clients/rust`](../../clients/rust) |
| Minimum Rust | 1.96 (`rust-version`), edition 2024 |
| Features | `download` (default): download the prebuilt runtime; `tokio`: the async API |
| Runtime dependencies | `prost` and `log`; with `download`, `ureq`, `flate2`, `tar`, `zip` and `sha2`; with `tokio`, `tokio` |
| Bridge runtime | a Java runtime folder made by the bridge's `build-runtime`; prebuilt for `linux-x64`, `linux-arm64`, `macos-arm64` and `windows-x64` |

## Contents

- [Install](#install)
- [Quick start](#quick-start)
- [Concepts](#concepts)
- [How it works](#how-it-works)
- [Configuration](#configuration)
- [Errors](#errors)
- [Failure modes and troubleshooting](#failure-modes-and-troubleshooting)
- [Testing](#testing)
- [Reference](#reference)
- [Publishing](#publishing)
- [See also](#see-also)

## Install

```sh
cargo add rawdata-client                      # blocking API, downloads the runtime on first use
cargo add rawdata-client --features tokio     # and the async API
cargo add rawdata-client --no-default-features  # no download: the runtime is given (see below)
```

The crate needs no Java installation and no `protoc`: the protocol code is generated and committed, and the bridge
runs on its own runtime (see [the runtime](#the-runtime)).

## Quick start

```rust
use rawdata_client::{Client, Message};
use std::time::Duration;

fn main() -> rawdata_client::Result<()> {
    let client = Client::builder()
        .provider("filesystem")
        .config("filesystem.storage-folder", "/var/lib/myapp/topics")
        .config("local-temp-folder", "/var/lib/myapp/buffer") // must outlive the process
        .open()?;

    let producer = client.producer("events")?;
    producer.publish(&[
        Message::new("event-1").with_data("payload", b"hello".to_vec()),
        Message::new("event-2").with_data("payload", b"world".to_vec()),
    ])?;
    client.flush("events")?; // filesystem, gcs and s3: upload the open window, so consumers see it

    let consumer = client.consumer("events", None)?;
    for message in consumer.receive_up_to(100, Duration::from_secs(5))? {
        let id = message.id().expect("a received message has an id");
        println!("{id} {} {:?}", message.position(), message.get("payload"));
    }
    client.close()?;
    Ok(())
}
```

`open` starts the bridge; the first time, with the feature `download`, it downloads the runtime of the crate's
version. The same with the async API (feature `tokio`, and tokio's `macros` and `rt-multi-thread` in the
application), on the `memory` provider:

```rust
use rawdata_client::{AsyncClient, Client, Message};
use std::time::Duration;

#[tokio::main]
async fn main() -> rawdata_client::Result<()> {
    let client = AsyncClient::open(Client::builder().provider("memory")).await?;
    let producer = client.producer("events").await?;
    let consumer = client.consumer("events", None).await?;
    producer.publish(vec![Message::new("event-1")]).await?;
    let messages = consumer.receive_up_to(100, Duration::from_secs(5)).await?;
    assert_eq!(messages[0].position(), "event-1");
    client.close().await?;
    Ok(())
}
```

## Concepts

Each concept is the Java API's, through the bridge; [concepts](../concepts.md) explains it in full and
[the contract](../contract.md) states what every provider guarantees.

- **Topic.** A named, ordered stream of messages, with its metadata. It exists from its first use; a name is 1 to
  100 characters of `A-Z a-z 0-9 _ . -`, starting with a letter or digit. Topics are `&str` arguments of `Client`'s
  calls. See
  [contract: topics](../contract.md#topics).
- **Message.** `Message::new(position)` with `with_data(key, bytes)` for its contents (in the order put, a key put
  again replaces its value), and optionally `with_id`, `with_ordering_group` and `with_sequence_number`. The position
  is the application's own identifier of the message. See [concepts: message](../concepts.md#message).
- **Id.** `Id` is a UUIDv7 of 16 bytes. A message published without one gets one from the provider. `Ord` on `Id` is
  unsigned byte order, as the Java API's `RawdataIds.ORDER` and PostgreSQL order it. `Id` prints and parses (`FromStr`)
  the hyphenated form; `timestamp_millis` gives its time and `Id::beginning_of(millis)` the lowest id of a
  millisecond. An id is unique in a topic: the same message again changes nothing, another message with it fails with
  `ErrorKind::DuplicateId`. See [concepts: id and order](../concepts.md#id-and-order).
- **Producer.** `Client::producer(topic)`. `publish` returns once the provider has written the messages; `send`
  returns a `Publication` at once, to `wait` for later. The publishes of a producer are written in the order sent.
  See [concepts: producer](../concepts.md#producer).
- **Consumer.** `Client::consumer(topic, cursor)` reads the topic from its start, or from a cursor. It is pulled:
  `receive` returns the next message or `None` after the timeout, `receive_up_to` up to `max` messages, at most
  16 MiB together or one larger message. `seek(millis)` moves it to the first message at or after a time. See
  [concepts: consumer](../concepts.md#consumer) and [pull reading](../concepts.md#pull-reading).
- **Cursor.** `Client::cursor_at_id(topic, id, inclusive)` or `Client::cursor_at_position(topic, position, inclusive,
  approx_millis, tolerance)`, given to `Client::consumer`. A position not found in that time range fails with
  `ErrorKind::NoSuchPosition`. See [concepts: cursor and seek](../concepts.md#cursor-and-seek).
- **Last message.** `Client::last_message(topic)`, `None` for an empty topic. See
  [concepts: last message](../concepts.md#last-message).
- **Metadata.** `Client::metadata(topic)`: named binary values of a topic, `keys`, `get`, `put`, `remove`. A key is
  at most 127 bytes in UTF-8. See [concepts: metadata](../concepts.md#metadata).
- **One writer per topic.** Only one process writes a topic; each client is a bridge, so a process of its own. A
  second writer fails with `ErrorKind::WriterConflict`. Producers of one client may share a topic, and consumers may
  be anywhere. See [contract: one writer per topic](../contract.md#one-writer-per-topic).
- **Visibility.** In `filesystem`, `gcs` and `s3` a publish goes to an upload window on the local disk; consumers
  see it once the window is uploaded. `Client::flush(topic)` uploads the open window and waits; a window also closes,
  and is uploaded in the background, when a producer of the topic closes or on time or size (`avro-file.max.seconds`,
  60 by default). In `postgres` and `memory` a message is visible when `publish` returns. See
  [concepts: visibility and durability](../concepts.md#visibility-and-durability).

## How it works

### The bridge process

`ClientBuilder::open` finds the runtime, starts `<runtime>/bin/java -Xmx<max_heap> -XX:+UseSerialGC <java options>
-jar <runtime>/bridge/rawdata-bridge.jar` with its standard input, output and error as pipes, and sends `Open` with
the configuration and `PROTOCOL_VERSION` (1). If the answer is not `Opened`, `open` ends the bridge and fails. Each
`Client` is one bridge process; its clones share it. The requests and answers are the bridge's protocol, described in
[the bridge: the protocol](rawdata-bridge.md#the-protocol).

### The runtime

The client finds the runtime in this order:

1. `ClientBuilder::runtime(folder)`;
2. the environment variable `RAWDATA_BRIDGE_RUNTIME` (`rawdata_client::RUNTIME_ENV`), if not empty;
3. the cache: `$XDG_CACHE_HOME/rawdata` or `~/.cache/rawdata` on Linux, `~/Library/Caches/rawdata` on macOS,
   `%LOCALAPPDATA%\rawdata` on Windows, then `<version>/<platform>`;
4. with the feature `download`, the GitHub release of the crate's version:
   `rawdata-bridge-runtime-<version>-<platform>.tar.gz` (`.zip` on Windows).

A folder is a runtime if it has `bin/java` (`bin\java.exe`) and `bridge/rawdata-bridge.jar`. A folder given by
`runtime` or `RAWDATA_BRIDGE_RUNTIME` that is not one fails at once, without trying the next. On a platform without
a prebuilt runtime, the cache and the download are not tried. The download is checked against the SHA-256 the
published crate pins for that platform, then unpacked in a folder of its own in the cache and moved into place, so
two processes may download at once. A development build (from git or a path) pins none and downloads nothing. A
download times out after 30 seconds to connect, 60 seconds to the response and 30 minutes in all, and reads at most
512 MiB. It is logged at info on the target `rawdata_client`.

`ClientBuilder::command` starts the bridge with any command instead, such as
`["java", "-jar", "rawdata-bridge-3.2.0/rawdata-bridge-3.2.0.jar"]`; the runtime, `max_heap` and `java_option` are
then not used.

In production, put the runtime in the image and set `RAWDATA_BRIDGE_RUNTIME`, so nothing is downloaded when the
application starts. The bridge page shows
[the container image steps and how to build a runtime](rawdata-bridge.md#a-runtime-of-its-own-build-runtime), which
chooses the JDK and the providers.

### Threads, tasks and back-pressure

Each client has three threads of its own: `rawdata-bridge-writer` writes the requests to the bridge's input in the
order they were sent, `rawdata-bridge-reader` reads the answers and gives each to its caller by request id, and
`rawdata-bridge-log` forwards the bridge's log. No call writes to the bridge itself.

- **Blocking API.** A call queues its request and waits on its own thread for the answer. `Client`, `Producer`,
  `Consumer`, `Cursor` and `Metadata` are `Send` and `Sync`, and `Client` is cheap to clone, so threads may share a
  client, producer or consumer. The receives of one consumer run one at a time.
- **Async API** (feature `tokio`). A call takes its place in the line when it is made, then awaits its turn and its
  answer without holding a thread; only `AsyncClient::open` and `AsyncClient::close` run on tokio's blocking pool.
  `AsyncProducer::publish` keeps the order it was called in, however its futures are awaited or spawned. Every future
  is cancel-safe: a call dropped before its turn sends nothing, a producer, consumer or cursor the bridge opens for a
  dropped call is closed when its answer comes, and a dropped receive loses no message. An async receive asks the
  bridge in requests of at most one second, so a dropped one holds the bridge's consumer at most that long.
  `AsyncClient::blocking` gives the same client's blocking face.
- **Back-pressure.** At most 64 MiB of requests wait for the bridge's input; a larger request goes alone, when nothing
  else waits. A call waits only for its turn while the queue is full, in the order the calls came, and the connection
  queues the requests of the line itself as room is made, so a waiting call never depends on another being polled.
  An answer is at most 16 MiB or one larger message. In the bridge, a publish to `filesystem`, `gcs` or `s3` waits
  while `avro-file.max.pending-uploads` windows wait for upload.
- **Receives lose nothing.** A consumer acknowledges a batch with its next receive only once it returned the batch,
  so a receive that fails, or an async receive whose future is dropped, loses nothing: the bridge answers its
  messages again.

### Closing

- `Client::close` sends `Close`, ends the bridge's input and waits for the bridge to exit. The bridge closes its
  client, which uploads the Avro providers' windows (waiting at most `avro-file.close-timeout-seconds`). A bridge that
  has not exited 30 seconds after the close was answered is killed. Every call after it fails with
  `ErrorKind::Closed`; `close` again does nothing.
- Dropping the last clone of a `Client` sends `Close` and ends the bridge's input without waiting. The bridge closes
  its client and exits on its own, also after the application's process has exited.
- Dropping a `Producer` or `Consumer` closes it in the bridge, and dropping a `Cursor` forgets it, without waiting:
  a `Drop` never blocks. `Producer::close` and `Consumer::close` close and wait for the answer; closing a producer
  waits behind its publishes, and the Avro providers close its window.
- The reader thread waits for the bridge to exit in every case, so no bridge process is left behind, and
  `ErrorKind::BridgeEnded` says how it ended (its exit status or signal).

### Logging

The bridge writes its log (warnings and errors of the providers and their libraries) to its standard error. The
client forwards each line to the [`log`](https://docs.rs/log) crate, on the target `rawdata_bridge`: at `error` for a
line with ` ERROR `, `warn` for one with ` WARN `, else `info`. Bytes that are not UTF-8 are replaced, and the pipe is
read to its end, so the bridge never blocks on its log. The client itself logs only the runtime's download, on the
target `rawdata_client`. Any `log` backend (`env_logger`, `tracing-log`, …) shows them.

## Configuration

`Client::builder()` returns a `ClientBuilder`; `open` (or `AsyncClient::open(builder)`) starts the client.

| Method | Default | Meaning |
|---|---|---|
| `provider(name)` | none, required | `filesystem`, `gcs`, `s3`, `postgres`, `memory` or `discard`: the key `rawdata.client.provider` |
| `config(key, value)` | | a configuration key of the provider; the same key again replaces its value |
| `runtime(folder)` | `RAWDATA_BRIDGE_RUNTIME`, the cache, the download | the runtime folder, as `build-runtime` makes it |
| `command(words)` | | the whole command that starts the bridge, instead of a runtime; `max_heap` and `java_option` are not used |
| `max_heap(size)` | `1g` | the bridge's `-Xmx`: at least three times the largest publish, plus 16 MiB for each consumer |
| `java_option(option)` | | one more JVM option, after `-Xmx` and `-XX:+UseSerialGC`; call it once for each |

The configuration keys are the Java providers' own, passed to the bridge untouched: see
[filesystem](rawdata-client-provider-filesystem.md#configuration), [gcs](rawdata-client-provider-gcs.md#configuration),
[s3](rawdata-client-provider-s3.md#configuration), [postgres](rawdata-client-provider-postgres.md#configuration), the
Avro engine's `avro-file.*` keys of the first three in [the Avro engine](rawdata-client-provider-avro.md#configuration),
and the limits `rawdata.limits.max-position-bytes` and `rawdata.limits.max-publish-bytes` in
[the contract](../contract.md). Values are strings, read as the Java providers read them. `memory` needs no key
besides the provider.

## Errors

Every call returns `rawdata_client::Result<T>`, whose error is `Error`: `kind()` (an `ErrorKind`), `message()`,
`topic()` for a writer conflict or a duplicate id, and `id()` for a duplicate id. It implements `std::error::Error`,
and prints as `<kind>: <message>`. `ErrorKind` is `#[non_exhaustive]`. The first eleven kinds are the bridge's error
codes, each the Java API's exception of the same meaning ([API: exceptions](rawdata-client-api.md#exceptions)); the
last four are the client's own.

| Kind | Raised when | What to do |
|---|---|---|
| `InvalidArgument` | an argument the API refuses: a topic name, a NUL or unpaired surrogate, a limit, a metadata key over 127 bytes, a configuration key missing or malformed, a provider the bridge lacks (the message names those it has) | fix the argument or configuration |
| `NullArgument` | a required argument is absent | give it |
| `Rawdata` | the store failed, does not exist, or refused the credentials; an upload failed at `flush` | fix the store or credentials; see the provider's page |
| `Closed` | the client, producer or consumer is closed | open a new one |
| `WriterConflict` | another process writes the topic | stop the other writer; see [one writer per topic](../contract.md#one-writer-per-topic) |
| `DuplicateId` | a publish gives an id another message of the topic has | give another id, or none |
| `NoSuchPosition` | `cursor_at_position` finds no message with the position in the time range | widen the tolerance, or check the position |
| `IllegalState` | a call the client's state does not allow | — |
| `Unsupported` | a call the provider does not support, or the bridge speaks another protocol version | for the protocol version: use the runtime of the crate's version |
| `NoSuchHandle` | the producer, consumer or cursor is not open in the bridge | open a new one |
| `Internal` | a bug, or a library's failure in the bridge | read the bridge's log |
| `BridgeEnded` | the bridge process exited, crashed or was killed; or did not exit within 30 seconds of `close` | read the bridge's log; open a new client |
| `Runtime` | the runtime could not be found, downloaded or started | see below |
| `Protocol` | the bridge answered something the client does not understand | use the runtime of the crate's version |
| `Io` | reading or writing the bridge's pipes, or a file, failed | the message says what failed: a download, the cache folder, a thread of the connection |

## Failure modes and troubleshooting

| Symptom | Cause | What to do |
|---|---|---|
| `Runtime: <folder> is no bridge runtime: it has no bin/java and bridge/rawdata-bridge.jar` | the folder given by `runtime` or `RAWDATA_BRIDGE_RUNTIME` is not a runtime | make one with `build-runtime`, or give the unpacked folder |
| `Runtime: No prebuilt bridge runtime for <os>-<arch>` | no prebuilt runtime for the platform (such as macOS on x86-64) | build one with `build-runtime` and set `RAWDATA_BRIDGE_RUNTIME` |
| `Runtime: This build of rawdata-client <version> pins no runtime checksum … (a development build)` | the crate is from git or a path, not crates.io | set `RAWDATA_BRIDGE_RUNTIME` |
| `Runtime: No bridge runtime: set RAWDATA_BRIDGE_RUNTIME …` | the crate is built without the feature `download` and no runtime is cached | set `RAWDATA_BRIDGE_RUNTIME` |
| `Runtime: Downloading <url> failed` | no network, or GitHub unreachable | put the runtime in the image and set `RAWDATA_BRIDGE_RUNTIME` |
| `Runtime: <url> has the SHA-256 …, not the … pinned` | the download is not the released runtime | nothing is used or cached; download again or give a runtime |
| `Runtime: The bridge did not start (…)` | the command or `java` cannot be run | check the command, or the runtime's `bin/java` |
| `InvalidArgument` at `open`, naming the providers the bridge has | the runtime was built without the provider (`build-runtime --providers`) | build a runtime with it |
| `Unsupported` at `open` | the bridge speaks another protocol version | use the runtime of the crate's version |
| `BridgeEnded: The bridge exited with …` on every call | the bridge crashed or was killed | read its log on the target `rawdata_bridge`; open a new client on the same `local-temp-folder`, which recovers the windows at its first producer of a topic |
| `BridgeEnded: The bridge did not exit within 30s: killed` from `close` | the bridge's close took longer, such as uploads past `avro-file.close-timeout-seconds` | the windows not uploaded stay in `local-temp-folder`; the next writer recovers them |
| `WriterConflict` from `publish`, `flush` or `close` | another process wrote the topic | stop one writer; a client created after the other stopped starts from the topic's end |
| a consumer sees nothing after `publish` | `filesystem`, `gcs` or `s3`: the messages are in the open window | `flush` the topic, close the producer, or wait `avro-file.max.seconds` |
| publishes lost after a crash | `local-temp-folder` was a folder that is deleted (a temporary folder, a container's writable layer) | give it a folder that outlives the process |

## Testing

### How the client is tested

| Test | What it covers |
|---|---|
| unit tests | ids (text, order, time), messages, frames, errors with the bridge's code, topic and id, runtime folders, every handle `Send` and `Sync` |
| [`tests/generated.rs`](../../clients/rust/tests/generated.rs) | `src/generated` is what prost generates from `rawdata_bridge.proto` (`REGENERATE=1 cargo test --test generated` writes it) |
| [`tests/connection.rs`](../../clients/rust/tests/connection.rs) | the connection against a fake bridge, which the test's own binary plays (`harness = false`, no runtime needed): a bridge that reads nothing blocks no task and no `Drop`; publishes keep the order they were called in; a publish waiting for room that no one polls holds back no later call; a handle opened for a dropped call is closed; calls after the bridge exited give its exit status; log lines that are not UTF-8 never block the bridge; `close` writes what is queued |
| [`tests/conformance.rs`](../../clients/rust/tests/conformance.rs) | the bridge's [reference flow](rawdata-bridge.md#writing-a-host-client), cursors and seek, 9 MiB messages one at a time, unique ids, a second writer, a killed bridge and the recovery after it, refusals, the memory provider and drop, and with `tokio` a cancelled receive that loses nothing; each test but the memory one on the filesystem provider in a folder of its own, on the runtime in `RAWDATA_BRIDGE_RUNTIME` |

[`.github/workflows/clients-rust.yml`](../../.github/workflows/clients-rust.yml) builds the bridge and a filesystem
runtime from the same commit, then runs format, cargo-deny's advisories (RustSec), clippy with its pedantic group
(with and without features, every warning an error), the tests, docs, the minimum Rust version and the package.
Locally:

```sh
./mvnw -pl rawdata-bridge -am package -DskipTests
java -jar rawdata-bridge/target/rawdata-bridge-<version>.jar build-runtime --providers filesystem --output /tmp/rawdata-runtime
cd clients/rust && RAWDATA_BRIDGE_RUNTIME=/tmp/rawdata-runtime cargo test --all-features
```

### Testing your own code

Use the `memory` provider: a store in the bridge's memory, gone when the client closes, with a message visible when
`publish` returns. It needs a runtime as any provider does (`RAWDATA_BRIDGE_RUNTIME`, or the download), and a small
heap is enough:

```rust
use rawdata_client::{Client, Message};
use std::time::Duration;

#[test]
fn publishes_and_reads() -> rawdata_client::Result<()> {
    let client = Client::builder().provider("memory").max_heap("64m").open()?;
    client.producer("t")?.publish(&[Message::new("x")])?;
    let received = client.consumer("t", None)?.receive(Duration::from_secs(5))?;
    assert_eq!(received.map(|m| m.position().to_string()).as_deref(), Some("x"));
    client.close()
}
```

Each client is a store of its own, and `memory` never fails with `WriterConflict`. To test the upload window, a
writer conflict or recovery, use `filesystem` in a temporary folder with `avro-file.max.seconds` set low, as
`tests/conformance.rs` does. See [API: the memory provider](rawdata-client-api.md#memory).

## Reference

The full API is on docs.rs; every public item:

| Item | What it is |
|---|---|
| `Client` | `builder()`, `producer`, `consumer`, `cursor_at_id`, `cursor_at_position`, `last_message`, `flush`, `metadata`, `close`, `is_closed`, `bridge_version`, `providers`; `Clone` |
| `ClientBuilder` | `provider`, `config`, `runtime`, `command`, `max_heap`, `java_option`, `open` |
| `Producer` | `publish(&[Message])`, `send(&[Message]) -> Publication`, `close`, `topic` |
| `Publication` | a publish sent: `wait` |
| `Consumer` | `receive(timeout)`, `receive_up_to(max, timeout)`, `seek(millis)`, `close`, `topic` |
| `Cursor` | a place in a topic, for `Client::consumer` |
| `Metadata` | `keys`, `get`, `put`, `remove` |
| `Message` | `new(position)`, `with_id`, `with_ordering_group`, `with_sequence_number`, `with_data`; `id`, `position`, `ordering_group`, `sequence_number`, `get(key)`, `keys`, `data` |
| `Id` | `from_bytes`, `from_slice`, `as_bytes`, `timestamp_millis`, `beginning_of`; `Display`, `FromStr`, `Ord` (unsigned) |
| `Error`, `ErrorKind`, `Result` | see [errors](#errors) |
| `PROTOCOL_VERSION` | the protocol version the client speaks, 1 |
| `RUNTIME_ENV` | `"RAWDATA_BRIDGE_RUNTIME"` |
| `AsyncClient` (`tokio`) | `open(builder)`, `producer`, `consumer`, `cursor_at_id`, `cursor_at_position`, `last_message`, `flush`, `close`, awaited; `metadata`; `blocking` for the rest of `Client`; `Clone` |
| `AsyncProducer` (`tokio`) | `publish(Vec<Message>)`, `close`, `topic`; `Clone` |
| `AsyncConsumer` (`tokio`) | `receive`, `receive_up_to`, `seek`, `close`, `topic`; `Clone` |
| `AsyncMetadata` (`tokio`) | `keys`, `get`, `put`, `remove` |

## Publishing

`.github/workflows/clients-rust-publish.yml`, run by the owner after the GitHub release of a version: it sets the
crate's version to the tag's, pins the runtimes' SHA-256 from the release, and publishes with crates.io's trusted
publishing. See [releasing](../../RELEASING.md).

## See also

- [rawdata-bridge](rawdata-bridge.md): the protocol, what a host can rely on, `build-runtime`
- [Concepts](../concepts.md) and [the contract](../contract.md)
- The other clients: [Python](rawdata-client-python.md), [TypeScript](rawdata-client-typescript.md),
  [Go](rawdata-client-go.md)
