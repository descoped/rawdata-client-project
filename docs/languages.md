---
title: "Other languages"
description: "How an application in Rust, Python, TypeScript or Go uses the rawdata client: the bridge, the four clients side by side, one program in each, and what costs what."
order: 2.5
section: "Start here"
---

# Using rawdata from other languages

An application in Rust, Python, TypeScript (Node.js) or Go uses the rawdata client through a language client of its
own: [Rust](modules/rawdata-client-rust.md), [Python](modules/rawdata-client-python.md),
[TypeScript](modules/rawdata-client-typescript.md) or [Go](modules/rawdata-client-go.md). Each client starts the
[bridge](modules/rawdata-bridge.md), the Java rawdata client in a process of its own, and talks to it over the
process's standard input and output.

## Contents

- [The bridge](#the-bridge)
- [The four clients](#the-four-clients)
- [One program in each language](#one-program-in-each-language)
- [What costs what](#what-costs-what)
- [See also](#see-also)

## The bridge

The bridge ([`RawdataBridge`](../rawdata-bridge/src/main/java/io/descoped/rawdata/bridge/RawdataBridge.java)) is a
Java program. A language client starts it as a child process, writes requests to its standard input and reads
answers from its standard output, each a length-delimited protobuf message of
[`rawdata_bridge.proto`](../rawdata-bridge/src/main/proto/rawdata_bridge.proto). The bridge makes the calls on a
Java `RawdataClient` of the provider named in the configuration, and that provider reads and writes the store. Its
log goes to standard error, and each client passes the lines to a logger (see its page).

```mermaid
flowchart LR
    App["Application"] --> Lang["Language client<br/>(Rust, Python, TypeScript, Go)"]
    Lang -->|"requests on stdin<br/>(protobuf frames)"| Bridge["Bridge process<br/>(a JVM)"]
    Bridge -->|"answers on stdout"| Lang
    Bridge --> Client["Java RawdataClient"]
    Client --> Provider["Provider<br/>(filesystem, gcs, s3, postgres, memory, discard)"]
    Provider --> Store[("Store")]
```

Every provider is there, with its configuration keys, and every call of the API: producers, consumers, cursors,
seek, the last message and metadata, plus `Flush`, which uploads a topic's open window in the Avro providers. Each
behaves as it does in Java, since the bridge runs the same library. The contract tests run through the bridge
unchanged: the `bridge` provider is the bridge's client in Java, and `BridgeMemoryContractTest` and
`BridgeFilesystemContractTest` run [the TCK](modules/rawdata-client-tck.md) through bridge processes running `memory`
and `filesystem` ([`rawdata-bridge/src/test`](../rawdata-bridge/src/test/java/io/descoped/rawdata/bridge)). Each
language client's tests run [the same scenarios](modules/rawdata-bridge.md#writing-a-host-client) against the bridge
built from the same commit. What every provider guarantees is in [the contract](contract.md), and each idea of the
API in [concepts](concepts.md).

The bridge runs on a Java runtime of its own: a folder with `bin/java` and `bridge/rawdata-bridge.jar`, made by the
bridge's [`build-runtime`](modules/rawdata-bridge.md#a-runtime-of-its-own-build-runtime) command. Each GitHub
release has one prebuilt for `linux-x64`, `linux-arm64`, `macos-arm64` and `windows-x64`, with every provider, so no
Java has to be installed on those platforms. Every client also takes a runtime from the environment variable
`RAWDATA_BRIDGE_RUNTIME`, which is how a container image or another platform gives one.

## The four clients

| | Rust | Python | TypeScript | Go |
|---|---|---|---|---|
| Package | crate `rawdata-client`, used as `rawdata_client` | `rawdata-client` on PyPI, imported as `rawdata_client` | `rawdata-client` on npm, ES modules | module `github.com/descoped/rawdata-client-project/clients/go/v3`, package `rawdata` |
| Install | `cargo add rawdata-client` | `pip install rawdata-client` | `npm install rawdata-client` | `go get github.com/descoped/rawdata-client-project/clients/go/v3` |
| Toolchain | Rust 1.96, edition 2024 | Python 3.11 or later, also free-threaded | Node.js 22 or later | Go 1.26 |
| Dependencies | `prost` and `log`, more with features | none | none | the standard library only |
| Runtime | downloaded on first use (feature `download`, on by default), checked against the SHA-256 pinned in the crate, kept in the user's cache folder | inside the platform wheel | a runtime package per platform, an optional dependency npm installs for its platform | downloaded on first use, checked against the SHA-256 pinned in the module, kept in the user's cache folder |
| Async model | blocking calls, `Send` and `Sync`; an async API on tokio with the feature `tokio` (`AsyncClient`) | blocking calls, thread-safe; an asyncio API in `rawdata_client.aio` (`AsyncClient`) | promises | blocking calls, safe for concurrent goroutines |
| Cancelling a call | async: drop the future; blocking: a receive ends at its timeout | asyncio: cancel the task (`asyncio.timeout`, a `TaskGroup`); blocking: a receive's timeout, `Publication.wait(timeout)` | `{ signal }`, an `AbortSignal`, on every call to the bridge but the `close()` calls | the call's `context.Context`, on every call to the bridge but `Client.Close` |
| Error type | `rawdata_client::Error`, with `kind()` an `ErrorKind` | `RawdataError` and a subclass per kind | `RawdataError` and a subclass per kind | `*rawdata.Error`, with a `Kind` |
| Closing | `close()`; dropping a handle closes it in the bridge without waiting | `close()` or a `with` block; a handle that is garbage-collected is closed in the bridge | `close()` or `await using`; a handle that is garbage-collected is closed in the bridge | `Close()` on the client, `Close(ctx)` on a producer or consumer; a handle that is garbage-collected is closed in the bridge |

In every client a cancelled call can still be done by the bridge: a publish already sent is still written, and a
producer, consumer or cursor the bridge opens for a call that gave up is closed when its answer comes. A receive
that is cancelled or fails loses no message: a batch is acknowledged with the consumer's next receive, only once it
was returned. The error kinds are the bridge's [error codes](modules/rawdata-bridge.md#error-codes), each the Java
exception of the same meaning, plus the client's own for the runtime, the bridge process and the protocol.

## One program in each language

The same program in each language, from the clients' quick starts: open a client on the `filesystem` provider,
publish two messages, flush the topic so consumers see them, and read them back. `local-temp-folder` holds the upload
window and must be a folder that outlives the process
([visibility and durability](concepts.md#visibility-and-durability)).

Rust:

```rust
use rawdata_client::{Client, Message};
use std::time::Duration;

fn main() -> rawdata_client::Result<()> {
    let client = Client::builder()
        .provider("filesystem")
        .config("filesystem.storage-folder", "/var/lib/app/topics")
        .config("local-temp-folder", "/var/lib/app/buffer")
        .open()?;

    let producer = client.producer("events")?;
    producer.publish(&[
        Message::new("event-1").with_data("payload", b"hello".to_vec()),
        Message::new("event-2").with_data("payload", b"world".to_vec()),
    ])?;
    client.flush("events")?;

    let consumer = client.consumer("events", None)?;
    for message in consumer.receive_up_to(100, Duration::from_secs(5))? {
        let id = message.id().expect("a received message has an id");
        println!("{id} {} {:?}", message.position(), message.get("payload"));
    }
    client.close()?;
    Ok(())
}
```

Python:

```python
from rawdata_client import Client, Message

config = {
    "filesystem.storage-folder": "/var/lib/app/topics",
    "local-temp-folder": "/var/lib/app/buffer",
}

with Client.open("filesystem", config) as client:
    with client.producer("events") as producer:
        producer.publish([
            Message("event-1", {"payload": b"hello"}),
            Message("event-2", {"payload": b"world"}),
        ])
        client.flush("events")

    with client.consumer("events") as consumer:
        for message in consumer.receive_up_to(100, timeout=5):
            print(message.id, message.position, message.get("payload"))
```

TypeScript, in an ES module:

```ts
import { Client } from "rawdata-client";

const encoder = new TextEncoder();
const decoder = new TextDecoder();

await using client = await Client.open("filesystem", {
  config: {
    "filesystem.storage-folder": "/var/lib/app/topics",
    "local-temp-folder": "/var/lib/app/buffer",
  },
});

await using producer = await client.producer("events");
await producer.publish([
  { position: "event-1", data: { payload: encoder.encode("hello") } },
  { position: "event-2", data: { payload: encoder.encode("world") } },
]);
await client.flush("events");

await using consumer = await client.consumer("events");
for (const message of await consumer.receiveUpTo(100, 5_000)) {
  console.log(message.id, message.position, decoder.decode(message.data["payload"]));
}
```

Go:

```go
package main

import (
	"context"
	"fmt"
	"log"
	"time"

	"github.com/descoped/rawdata-client-project/clients/go/v3"
)

func main() {
	if err := run(context.Background()); err != nil {
		log.Fatal(err)
	}
}

func run(ctx context.Context) error {
	client, err := rawdata.Open(ctx, "filesystem", rawdata.Options{Config: map[string]string{
		"filesystem.storage-folder": "/var/lib/app/topics",
		"local-temp-folder":         "/var/lib/app/buffer",
	}})
	if err != nil {
		return err
	}
	defer client.Close()

	producer, err := client.Producer(ctx, "events")
	if err != nil {
		return err
	}
	err = producer.Publish(ctx,
		rawdata.Message{Position: "event-1", Data: map[string][]byte{"payload": []byte("hello")}},
		rawdata.Message{Position: "event-2", Data: map[string][]byte{"payload": []byte("world")}})
	if err != nil {
		return err
	}
	if err := client.Flush(ctx, "events"); err != nil {
		return err
	}

	consumer, err := client.Consumer(ctx, "events", nil)
	if err != nil {
		return err
	}
	messages, err := consumer.ReceiveUpTo(ctx, 100, 5*time.Second)
	if err != nil {
		return err
	}
	for _, m := range messages {
		fmt.Println(m.ID, m.Position, string(m.Data["payload"]))
	}
	return nil
}
```

Closing the client sends `Close` to the bridge, which closes its Java client (the `filesystem`, `gcs` and `s3`
providers upload their open windows) and exits; the client waits for the exit.

## What costs what

- **One bridge process per client.** Each client is a bridge process, a JVM, with the Java client in it, started by
  `open` and ended by `close`. Open one client per process and share it between threads, tasks or goroutines, as
  each client's page describes. Only one process writes a topic, and two clients are two bridge processes, so
  two clients that write the same topic fail with a writer conflict, also in one application
  ([one writer per topic](concepts.md#one-writer-per-topic)). The start time and memory of a bridge are measured on
  [the bridge's page](modules/rawdata-bridge.md#a-runtime-of-its-own-build-runtime).
- **The bridge's heap.** Each client starts the bridge with `-Xmx` from its heap option (`max_heap` in Rust and
  Python, `maxHeap` in TypeScript, `MaxHeap` in Go), `1g` by default, and `-XX:+UseSerialGC`. How to size it is in
  [running the bridge](modules/rawdata-bridge.md#running-the-bridge).
- **Requests.** Every call but a receive is one request to the bridge and one answer; a publish of many messages is
  one request. Calls may be in flight at once, and a producer's publishes are written in the order they were sent, so
  an application need not wait for each publish before sending the next.
- **Batches.** `receive` is `receive_up_to` (`receiveUpTo`, `ReceiveUpTo`) of one message. `receive_up_to` waits at
  most its timeout for the first message, then takes those already there, up to the count asked for and 16 MiB
  together (or one larger message), in one answer: use it to read many messages. The blocking APIs of Rust and Python
  wait in one request; Rust's and Python's async APIs, TypeScript and Go wait in requests of at most a second each, so
  a receive that is cancelled holds the consumer in the bridge a second at most.

## See also

- [rawdata-bridge](modules/rawdata-bridge.md): the process, [the protocol](modules/rawdata-bridge.md#the-protocol),
  [what a host can rely on](modules/rawdata-bridge.md#what-a-host-can-rely-on) and
  [the runtime](modules/rawdata-bridge.md#a-runtime-of-its-own-build-runtime)
- The clients: [Rust](modules/rawdata-client-rust.md), [Python](modules/rawdata-client-python.md),
  [TypeScript](modules/rawdata-client-typescript.md), [Go](modules/rawdata-client-go.md)
- [Concepts](concepts.md) and [the contract](contract.md)
