---
title: "rawdata-client for Rust"
description: "The Rust client: the rawdata client in Rust, on the bridge, with a runtime it finds, builds or downloads."
order: 11
section: "Clients"
---

# rawdata-client for Rust

The crate `rawdata-client` (`clients/rust`) is the rawdata client for Rust. It starts the
[bridge](rawdata-bridge.md) as a child process on a Java runtime of its own and talks to it with the bridge's
protocol. Every provider behaves as it does in Java, and the crate's tests run the bridge's conformance scenario
against the bridge built from the same commit.

| | |
|---|---|
| Crate | `rawdata-client` on crates.io, the version of the reactor |
| Minimum Rust | 1.96 (`rust-version`), edition 2024 |
| Features | `download` (default): download the prebuilt runtime; `tokio`: the async API |
| Runtime dependencies | `prost` and `log`; with `download`, `ureq`, `flate2`, `tar`, `zip` and `sha2`; with `tokio`, `tokio` |

## Use

```rust
use rawdata_client::{Client, Message};
use std::time::Duration;

let client = Client::builder()
    .provider("filesystem")
    .config("filesystem.storage-folder", "/var/lib/myapp/topics")
    .config("local-temp-folder", "/var/lib/myapp/buffer")
    .open()?;
let producer = client.producer("events")?;
producer.publish(&[Message::new("event-1").with_data("payload", b"hello".to_vec())])?;
client.flush("events")?;

let consumer = client.consumer("events", None)?;
let batch = consumer.receive_up_to(100, Duration::from_secs(5))?;
client.close()?;
```

| Type | What it is |
|---|---|
| `Client`, `ClientBuilder` | the client and its configuration: the provider, its keys (as the Java providers read them), the runtime or command, the heap (`max_heap`, default `1g`) and JVM options |
| `Producer` | `publish` waits until the provider wrote the messages; `send` returns a `Publication` without waiting, and the publishes of a producer are written in the order sent |
| `Consumer` | `receive`, `receive_up_to` (one request a batch, the fastest), `seek`, `close` |
| `Cursor` | `cursor_at_id`, `cursor_at_position`, for `Client::consumer` |
| `Metadata` | `keys`, `get`, `put`, `remove` |
| `Message`, `Id` | a message, and its UUIDv7 id, ordered as unsigned bytes |
| `Error`, `ErrorKind` | the bridge's error codes, and `BridgeEnded`, `Runtime`, `Protocol`, `Io` of the client's own |
| `AsyncClient`, `AsyncProducer`, `AsyncConsumer`, `AsyncMetadata` | the async API (feature `tokio`): the same calls, cursors included, awaited without a thread; only `open` and `close` run on tokio's blocking pool |

Every type is `Send` and `Sync`. `Client` is cheap to clone. Dropping a producer, consumer or cursor closes it in
the bridge; dropping the last `Client` sends `Close` and ends the bridge's input without waiting, and the bridge
closes its client (uploading the Avro providers' windows) and exits on its own. `Client::close` waits for that.
The connection waits for the bridge to exit in any case, so no process is left behind, and `BridgeEnded` says how
it ended (its exit status or signal).

No call writes to the bridge itself. Requests are queued in the order they are sent and written by a thread of the
connection's own; a call waits only for its turn while 64 MiB of requests wait for the bridge (a larger publish
goes alone), in the order the calls came, and a `Drop` never waits. The connection queues the requests of the
line itself as room is made, so a waiting call never depends on another being polled. In the async API a call takes its place when
it is made: `AsyncProducer::publish` keeps the order it was called in, however its futures are awaited or
spawned. Its futures are cancel-safe: a call dropped before its turn sends nothing, a producer, consumer or cursor
the bridge opens for a dropped call is closed when its answer comes, and a dropped receive loses no message. The
bridge's log lines go to `log` (target `rawdata_bridge`), whatever bytes they hold.

## The runtime

The client finds the runtime in this order: `ClientBuilder::runtime`, `RAWDATA_BRIDGE_RUNTIME`, the cache
(`$XDG_CACHE_HOME/rawdata`, `~/.cache/rawdata`, `~/Library/Caches/rawdata` or `%LOCALAPPDATA%\rawdata`, then
`<version>/<platform>`), and, with the feature `download`, the GitHub release of its version:
`rawdata-bridge-runtime-<version>-<platform>`. It downloads only a runtime whose SHA-256 is the one the published
crate pins for that platform; a development build pins none and downloads nothing. `ClientBuilder::command` starts
the bridge with any command instead, such as `java -jar rawdata-bridge-<version>.jar`.

The bridge's runtime is made by its `build-runtime` (see [the bridge](rawdata-bridge.md#a-runtime-of-its-own-build-runtime)):
build it to choose the JDK and the providers, and set `RAWDATA_BRIDGE_RUNTIME`.

## What the client relies on

- **Durability.** A publish that returned is written as the provider writes every publish. `local-temp-folder` must
  outlive the process: never a temporary folder that is deleted.
- **Receives.** A consumer acknowledges a batch with its next receive only once it returned the batch, so a receive
  that fails, or an async receive whose future is dropped, loses nothing: the bridge answers its messages again.
- **A dead bridge** (killed, crashed) fails every waiting and later call with `ErrorKind::BridgeEnded`. Restarting is
  the application's choice: a new client on the same `local-temp-folder` recovers the windows at its first producer of
  a topic.
- **One writer per topic.** A second process writing a topic fails with `ErrorKind::WriterConflict`.

## Tests

| Test | What it covers |
|---|---|
| unit tests | ids (text, order, time), messages, frames, errors with the bridge's code, topic and id, a reader that ends, runtime folders |
| `tests/generated.rs` | `src/generated` is what prost generates from `rawdata_bridge.proto` (`REGENERATE=1 cargo test --test generated` writes it) |
| `tests/connection.rs` | the connection against a fake bridge, which the test's own binary plays (`harness = false`, no runtime needed): a bridge that reads nothing blocks no task and no `Drop`; publishes keep the order they were called in; a publish waiting for room that no one polls holds back no later call; a handle opened for a dropped call is closed; calls after the bridge exited give its exit status; log lines that are not UTF-8 never block the bridge; `close` writes what is queued |
| `tests/conformance.rs` | the client guide's reference flow, cursors and seek, 9 MiB messages one at a time, unique ids, a second writer, a killed bridge and the recovery after it, refusals, the memory provider and drop, and with `tokio` a cancelled receive that loses nothing; on the runtime in `RAWDATA_BRIDGE_RUNTIME` |

`.github/workflows/clients-rust.yml` builds the bridge and a filesystem runtime from the same commit, then runs format,
cargo-deny's advisories (RustSec), clippy with its pedantic group (with and without features, every warning an
error), the tests, docs, the minimum Rust version and the package. Locally:

```sh
./mvnw -pl rawdata-bridge -am package -DskipTests
java -jar rawdata-bridge/target/rawdata-bridge-<version>.jar build-runtime --providers filesystem --output /tmp/rawdata-runtime
cd clients/rust && RAWDATA_BRIDGE_RUNTIME=/tmp/rawdata-runtime cargo test --all-features
```

## Publishing

`.github/workflows/clients-rust-publish.yml`, run by the owner after the GitHub release of a version: it sets the
crate's version to the tag's, pins the runtimes' SHA-256 from the release, and publishes with crates.io's trusted
publishing. See [releasing](../../RELEASING.md).
