---
title: "rawdata-client for TypeScript"
description: "The TypeScript client: the rawdata client for Node.js, on the bridge, with the runtime in a package per platform."
order: 13
section: "Clients"
---

# rawdata-client for TypeScript

The npm package `rawdata-client` (`clients/typescript`) is the rawdata client for TypeScript and Node.js: topics of
raw data messages ordered by UUIDv7 id, with binary content and per-topic metadata, on a file system, Google Cloud
Storage, S3 or PostgreSQL. It starts the [bridge](rawdata-bridge.md), a Java process, as a child process and talks to
it with the bridge's protocol, through a codec of its own: the package has **no dependencies**. The bridge runs the
same Java library and providers as a Java application, so the client behaves as the [contract](../contract.md) says.

| | |
|---|---|
| Package | `rawdata-client` on npm, the version of the reactor; ES modules (`"type": "module"`) with type declarations |
| Node.js | 22 or later (`engines`) |
| Runtimes | `rawdata-client-runtime-linux-x64`, `-linux-arm64` (glibc), `-darwin-arm64`, `-win32-x64`: optional dependencies, of which npm installs the one of its platform; each holds the bridge and a Java runtime with every provider |
| Source | [`clients/typescript/src`](../../clients/typescript/src) |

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
npm install rawdata-client
```

npm also installs the runtime package of the platform it runs on. No Java has to be installed. On another platform,
or to choose the JDK and the providers, see [the runtime](#the-runtime).

## Quick start

In an ES module (top-level `await`), with the filesystem provider:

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
await client.flush("events"); // uploads the open window: the messages are now visible

await using consumer = await client.consumer("events");
for (const message of await consumer.receiveUpTo(100, 5_000)) {
  console.log(message.id, message.position, decoder.decode(message.data["payload"]));
}
```

`await using` closes the consumer, the producer and the client at the end of the scope, in that order; it needs
`ESNext.Disposable` in the `lib` of `tsconfig.json`, as the package's own
[`tsconfig.json`](../../clients/typescript/tsconfig.json) has. Without it, call `close()` on each.
`local-temp-folder` must be a folder that outlives the process (see
[visibility and durability](#visibility-and-durability)).

## Concepts

Each concept in short, in this client's terms. [Concepts](../concepts.md) explains each in full, and
[the contract](../contract.md) states what every provider guarantees.

### Topics and messages

A topic is a named, ordered stream of messages. A `Message` has a `position` (the application's own key, a string),
`data` (named binary contents, `Record<string, Uint8Array>`), and optionally an `id`, an `orderingGroup` and a
`sequenceNumber` (`bigint` or `number`). A `ReceivedMessage` always has `id`, `data` and `sequenceNumber` (a
`bigint`), and `orderingGroup` if the message has one. See [concepts: message](../concepts.md#message).

### Ids

An id is a UUIDv7, as a lowercase hyphenated string. A message published without an id gets one from the provider.
Compared as strings, ids order as the Java API's `RawdataIds.ORDER` orders them, so `ids.sort()` is the topic's id
order. `timestampMillis(id)` gives an id's time (its first 48 bits); `beginningOf(millis)` gives the lowest id of a
millisecond. An id is unique within a topic: the same message again is a no-op, a different message with a taken id
fails with `DuplicateIdError`. See [the contract: ids and order](../contract.md#ids-and-order).

### Producers

`client.producer(topic)` gives a `Producer`. `publish(messages)` takes any `Iterable<Message>` and resolves once the
provider has written the messages. Publishes that are not awaited one by one keep the order they were called in:

```ts
await Promise.all([producer.publish([{ position: "a" }]), producer.publish([{ position: "b" }])]);
```

### One writer per topic

Only one process writes a topic; any number of producers of one client may publish to it. A second process that
writes the topic fails with `WriterConflictError`. Each client is a bridge process of its own, so two clients writing
the same topic are two writers, even in one Node process. See
[concepts: one writer per topic](../concepts.md#one-writer-per-topic).

### Consumers and cursors

`client.consumer(topic)` reads a topic from its start; `client.consumer(topic, cursor)` reads after the cursor, or at
it if the cursor is inclusive. Consumers are pulled: `receive(timeoutMillis)` gives the next message or `undefined`,
`receiveUpTo(maxMessages, timeoutMillis)` gives a batch, which waits at most `timeoutMillis` for the first message and
then takes those already there, up to 16 MiB together or one larger message. `for await (const message of consumer)`
reads in batches of at most 1000 and ends when no message came within a second. `seek(timestampMillis)` moves the
consumer to the first message at or after a time.

A `Cursor` is made by `client.cursorAtId(topic, id, inclusive)`, or by `client.cursorAtPosition(topic, position,
inclusive, approxTimestampMillis, toleranceSeconds)`, which looks for the position within `toleranceSeconds` of the
time. One cursor can open several consumers. See [concepts: cursor and seek](../concepts.md#cursor-and-seek).

`client.lastMessage(topic)` gives the topic's last message, or `undefined`. See
[concepts: last message](../concepts.md#last-message).

### Metadata

`client.metadata(topic)` gives the topic's `Metadata`: named binary values, with `keys()`, `get(key)`,
`put(key, value)` and `remove(key)`. A key is at most 127 bytes in UTF-8. See
[concepts: metadata](../concepts.md#metadata).

### Visibility and durability

A publish that resolved survives a crash of the process in `postgres`, `filesystem`, `gcs` and `s3`. When consumers
see it depends on the provider: in `postgres` when the publish resolves; in `filesystem`, `gcs` and `s3` once the
topic's upload window is uploaded, which happens when `client.flush(topic)` is called, when the window reaches
`avro-file.max.seconds` (60 by default) or `avro-file.max.bytes`, or when the producer or the client closes. Until
then the window is a file in `local-temp-folder`, which must outlive the process. See
[concepts: visibility and durability](../concepts.md#visibility-and-durability).

## How it works

### The bridge as a child process

`Client.open` starts the bridge with Node's `spawn`, its standard input, output and error as pipes, and sends `Open`
with the provider and its configuration. Each `Client` is one bridge process. Every call is a request on the bridge's
standard input; the answers come on its standard output in any order and are matched to their requests by id. The
protocol is the bridge's: see [rawdata-bridge: the protocol](rawdata-bridge.md#the-protocol).

### The runtime

Unless `command` is given, `Client.open` takes the runtime folder from, in this order:

1. its `runtime` option;
2. the environment variable `RAWDATA_BRIDGE_RUNTIME` (exported as `RUNTIME_ENV`);
3. the package `rawdata-client-runtime-<process.platform>-<process.arch>`, resolved from this package.

A folder is a runtime if it has `bin/java` (`bin/java.exe` on Windows) and `bridge/rawdata-bridge.jar`; otherwise
`open` fails with `RuntimeNotFoundError`. The client starts it as `<runtime>/bin/java -Xmx<maxHeap>
-XX:+UseSerialGC <javaOptions…> -jar <runtime>/bridge/rawdata-bridge.jar`.

The runtime packages hold the runtimes of the GitHub release, which have every provider; each package declares its
`os` and `cpu`, and the Linux ones `libc: glibc`, so npm installs only the one that matches. On any other platform,
or to choose the JDK and the providers, build a runtime with
[`build-runtime`](rawdata-bridge.md#a-runtime-of-its-own-build-runtime), set `RAWDATA_BRIDGE_RUNTIME` to it, and
install with `npm install --omit=optional` to leave the prebuilt one out.

### Concurrency

Every call returns a promise. Calls of one client may be in flight at once: they share the bridge's pipe, and the
bridge answers each when it is done. Two rules order them:

- A producer's publishes are sent when `publish` is called and written in that order, also when they are not awaited
  one by one.
- A consumer's receives run one at a time, in the order they are called.

Every method that asks the bridge something, except `close()`, takes `{ signal }`, an `AbortSignal`, as its last
argument (`Client.open` in its options). A call whose signal aborts rejects at once with
the signal's reason (a `TimeoutError` from `AbortSignal.timeout`, an `AbortError` from `AbortController.abort()`).
What it asked of the bridge may still be done: a publish already sent is still written, and a producer, consumer or
cursor the bridge opens for it is closed when the answer comes. A receive waits in the bridge in slices of at most a
second, so an aborted receive holds its consumer for a second at most.

A received batch is acknowledged with the consumer's next receive, only once it was returned: a receive that fails or
is aborted loses nothing, and the next receive gets the same messages.

Times and durations are whole milliseconds: a fraction is cut off, and `NaN` or an infinity is refused with
`InvalidArgumentError`. A negative timeout is 0.

### Back-pressure and memory

The client does not limit the requests in flight. A request waits in Node's memory until the bridge reads it, so
publishes that are not awaited one by one all wait there: size the application's heap, and the bridge's `maxHeap`,
for the publishes in flight. The bridge needs a heap of at least three times the largest publish (see
[rawdata-bridge: running the bridge](rawdata-bridge.md#running-the-bridge)). In `filesystem`, `gcs` and `s3` a
publish waits while `avro-file.max.pending-uploads` windows of the topic wait for upload, and fails fast with
`StoreError` while uploads fail: see [Avro engine: failures](rawdata-client-provider-avro.md#failures).

### Closing

`client.close()` sends `Close`: the bridge closes its Java client, which uploads the Avro providers' windows (waiting
at most `avro-file.close-timeout-seconds`, 30 by default), and exits. The client then waits at most 30 seconds for the
exit, and kills the bridge after that. `close()` again does nothing.

`Producer.close()` and `Consumer.close()` close their handles in the bridge. A producer, consumer or cursor that is
garbage-collected without being closed is closed in the bridge as well (a `FinalizationRegistry`).

The bridge keeps Node running only while a request waits for its answer. A client never closed therefore does not
hold Node: when Node exits, the bridge's standard input ends, and the bridge closes its client, uploads the windows
and exits on its own.

### Logging

The bridge writes its log to standard error. The client splits it into lines and gives each to the `log` option as
`log(level, line)`, where `level` is `"error"` if the line contains ` ERROR `, `"warn"` if it contains ` WARN `, and
`"info"` otherwise. The default writes the `"error"` and `"warn"` lines with `console.warn` and drops the rest.

```ts
await using client = await Client.open("memory", {
  log: (level, line) => console[level](line),
});
```

## Configuration

`Client.open(provider, options)`, where `provider` is `filesystem`, `gcs`, `s3`, `postgres`, `memory` or `discard`
(the bridge's `providers` property lists those its runtime has), and `options` is an `OpenOptions`:

| Option | Default | Meaning |
|---|---|---|
| `config` | `{}` | the provider's configuration, as string keys and string values |
| `runtime` | `RAWDATA_BRIDGE_RUNTIME`, then the runtime package | the runtime folder (see [the runtime](#the-runtime)) |
| `command` | | the whole command that starts the bridge, instead of a runtime; `runtime`, `maxHeap` and `javaOptions` are then not used |
| `maxHeap` | `"1g"` | the bridge's largest heap, as `-Xmx` takes it: at least three times the largest publish |
| `javaOptions` | `[]` | more options of the JVM, after `-Xmx` and `-XX:+UseSerialGC` |
| `log` | warnings and errors to `console.warn` | where the bridge's log lines go (see [logging](#logging)) |
| `signal` | | an `AbortSignal` that gives up opening: the bridge is killed, and `open` rejects with the signal's reason |

The keys of `config` are the Java provider's keys, read by the Java provider in the bridge: see the configuration of
[filesystem](rawdata-client-provider-filesystem.md#configuration), [gcs](rawdata-client-provider-gcs.md#configuration),
[s3](rawdata-client-provider-s3.md#configuration), [postgres](rawdata-client-provider-postgres.md#configuration), the
[Avro engine](rawdata-client-provider-avro.md#configuration) that filesystem, gcs and s3 share, and the
[API](rawdata-client-api.md#configuration) for the limits. The key `rawdata.client.provider` is set from `provider`,
whatever `config` says.

## Errors

The client's errors are `RawdataError` and its subclasses, with `name`, `message`, `kind`, and `topic` and `id`
where the bridge names them. The bridge's error codes map to the classes in `BY_CODE`; the last three classes are the
client's own.

| Class | `kind` | Raised when | What to do |
|---|---|---|---|
| `InvalidArgumentError` | `invalid_argument` | an argument the API refuses: a limit, a topic name, a NUL, an unpaired surrogate; a provider the bridge lacks, or one that refuses its configuration; a time or count that is not a finite number | fix the argument or the configuration; a producer whose publish was refused goes on |
| `StoreError` | `rawdata` | the store failed, does not exist, or refused the credentials | check the store and the credentials |
| `ClosedError` | `closed` | a call on a client, producer or consumer that is closed | open a new one |
| `WriterConflictError` | `writer_conflict` | another process writes the topic | see [writer conflict](#writer-conflict) |
| `DuplicateIdError` | `duplicate_id` | a message with an id another message of the topic has | give a new id, or none |
| `NoSuchPositionError` | `no_such_position` | `cursorAtPosition` did not find the position within the tolerance | widen `toleranceSeconds`, or use `cursorAtId` |
| `NullArgumentError` | `null_argument` | a required argument is absent | pass it |
| `IllegalStateError` | `illegal_state` | a call the client's state does not allow | |
| `UnsupportedError` | `unsupported` | a call the provider does not support, or a protocol version the bridge does not speak | use a client and runtime of the same version |
| `NoSuchHandleError` | `no_such_handle` | a producer, consumer or cursor that is not open in the bridge | open a new one |
| `BridgeEndedError` | `bridge_ended` | the bridge exited, crashed or was killed; every waiting and later call fails with it | see [the bridge ended](#the-bridge-ended) |
| `RuntimeNotFoundError` | `runtime` | no runtime was found, or the bridge did not start | see [no runtime](#no-runtime) |
| `ProtocolMismatchError` | `protocol` | the bridge answered something this client does not understand, such as a bridge older than protocol 1 | use a client and runtime of the same version |

`RawdataError` itself (`kind` `internal`) is any other failure of the bridge. An id that is not a UUID is refused with
a `TypeError`. An aborted call rejects with its signal's reason, not a `RawdataError`.

```ts
import { WriterConflictError } from "rawdata-client";

try {
  await producer.publish([{ position: "p" }]);
} catch (e) {
  if (e instanceof WriterConflictError) {
    console.error(`another process writes ${e.topic}`);
  }
  throw e;
}
```

## Failure modes and troubleshooting

### No runtime

`RuntimeNotFoundError: No bridge runtime: the package rawdata-client-runtime-<platform>-<arch> is not installed`: the
platform has no runtime package (one exists for linux-x64 and linux-arm64 with glibc, darwin-arm64 and win32-x64), or
it was installed with `--omit=optional`. Build a runtime with
[`build-runtime`](rawdata-bridge.md#a-runtime-of-its-own-build-runtime) and set `RAWDATA_BRIDGE_RUNTIME`.
`… is no bridge runtime`: the folder given has no `bin/java` and `bridge/rawdata-bridge.jar`.

### The bridge ended

When the bridge process ends (killed, out of memory, a crash), every waiting and later call fails with
`BridgeEndedError`, whose message says how it ended (`The bridge ended with status …` or `… by SIGKILL`); its last
log lines went to `log`. A publish that resolved is not lost: open a new client; in `filesystem`, `gcs` and `s3`
with the same `local-temp-folder`, its first producer of the topic uploads the windows the old bridge left. If the
bridge ran out of heap, raise `maxHeap`.

### Writer conflict

`WriterConflictError` means another process, or another client of this process, wrote the topic. In `postgres` the
publish that finds it writes nothing; in `filesystem`, `gcs` and `s3` it shows at a later `publish`, `flush` or
`close`, and the windows not uploaded are kept as `*.invalid` files. The client keeps failing for the topic. Stop the
other writer, then open a new client.

### Messages not visible

A consumer of `filesystem`, `gcs` or `s3` sees nothing until the window is uploaded: call `flush(topic)`, close the
producer, or wait `avro-file.max.seconds`. See [visibility and durability](#visibility-and-durability).

### Close timed out

`close()` rejects with `BridgeEndedError: The bridge did not exit within 30000 ms: killed` if the bridge did not exit
in time after `Close`. The windows not uploaded stay in `local-temp-folder`, and the next writer uploads them.

## Testing

### How the client is tested

| Test | What it covers |
|---|---|
| [`test/codec.test.ts`](../../clients/typescript/test/codec.test.ts) | the codec against protobufjs and `rawdata_bridge.proto`: messages and requests it writes, responses protobufjs writes, frames split anywhere, the call, result and error numbers, ids, and a string with an unpaired surrogate refused |
| [`test/connection.test.ts`](../../clients/typescript/test/connection.test.ts) | the client's own behaviour against a fake bridge (`test/fake-bridge.ts`), with no runtime: calls and `open` that give up, a handle opened for a call that gave up is closed, publishes in the order called, the exit status after the bridge exited, its last log line, times as whole milliseconds |
| [`test/conformance.test.ts`](../../clients/typescript/test/conformance.test.ts) | the reference flow of [writing a host client](rawdata-bridge.md#writing-a-host-client), cursors, seek and `for await`, 9 MiB messages one at a time, unique ids, a second writer, a killed bridge and the recovery after it, refusals, a client never closed, and an aborted receive that loses nothing; on the runtime in `RAWDATA_BRIDGE_RUNTIME`, skipped without it |

[`.github/workflows/clients-typescript.yml`](../../.github/workflows/clients-typescript.yml) builds the bridge and a
filesystem runtime from the same commit, then runs the type check and Biome (`npm run lint`), the tests, the build
and the package on Node.js 22 and the newest. Locally:

```sh
./mvnw -pl rawdata-bridge -am package -DskipTests
java -jar rawdata-bridge/target/rawdata-bridge-<version>.jar build-runtime --providers filesystem --output /tmp/rawdata-runtime
cd clients/typescript && npm ci && RAWDATA_BRIDGE_RUNTIME=/tmp/rawdata-runtime npm test
```

### Testing your own code

The `memory` provider needs no store: every runtime has it, and its topics live in the bridge process until the client
closes. Messages are visible when `publish` resolves.

```ts
import assert from "node:assert/strict";
import { test } from "node:test";
import { Client } from "rawdata-client";

test("publishes an event", async () => {
  await using client = await Client.open("memory", { maxHeap: "64m" });
  await (await client.producer("events")).publish([{ position: "e1" }]);
  const message = await (await client.consumer("events")).receive(5_000);
  assert.equal(message?.position, "e1");
});
```

To test what is specific to the Avro providers (windows, flush, recovery), use `filesystem` with a temporary folder,
as the conformance tests do.

## Reference

Everything is exported from `rawdata-client` ([`src/index.ts`](../../clients/typescript/src/index.ts)). Every method
that takes `options` takes a `CallOptions` (`{ signal?: AbortSignal }`) as its last argument.

### `Client`

| Member | What it does |
|---|---|
| `static open(provider, options?: OpenOptions): Promise<Client>` | starts the bridge and opens its client (see [configuration](#configuration)) |
| `bridgeVersion: string` | the bridge's version |
| `providers: readonly string[]` | the providers the bridge has |
| `closed: boolean` | whether `close` was called |
| `producer(topic, options?): Promise<Producer>` | a producer of the topic |
| `consumer(topic, cursor?, options?): Promise<Consumer>` | a consumer from the topic's start, or after (at, if inclusive) a cursor |
| `cursorAtId(topic, id, inclusive = false, options?): Promise<Cursor>` | a cursor at a message's id |
| `cursorAtPosition(topic, position, inclusive, approxTimestampMillis, toleranceSeconds, options?): Promise<Cursor>` | a cursor at a position, looked for within `toleranceSeconds` of a time |
| `lastMessage(topic, options?): Promise<ReceivedMessage \| undefined>` | the topic's last message |
| `flush(topic, options?): Promise<void>` | uploads the topic's open window and waits (Avro providers); nothing for the others |
| `metadata(topic): Metadata` | the topic's metadata |
| `close(): Promise<void>`, `[Symbol.asyncDispose]` | closes the client and waits for the bridge to exit |

### `Producer`

| Member | What it does |
|---|---|
| `topic: string` | the topic |
| `publish(messages: Iterable<Message>, options?): Promise<void>` | publishes; resolves once the provider has written them |
| `close(): Promise<void>`, `[Symbol.asyncDispose]` | closes the producer, after its publishes |

### `Consumer`

| Member | What it does |
|---|---|
| `topic: string` | the topic |
| `receive(timeoutMillis, options?: ReceiveOptions): Promise<ReceivedMessage \| undefined>` | the next message, or `undefined` if none came in time |
| `receiveUpTo(maxMessages, timeoutMillis, options?: ReceiveOptions): Promise<ReceivedMessage[]>` | up to `maxMessages`, at most 16 MiB together or one larger message |
| `seek(timestampMillis, options?): Promise<void>` | moves to the first message at or after a time; what was read and not received is dropped, and a receive waiting meanwhile returns empty |
| `[Symbol.asyncIterator]` | the messages, in batches of at most 1000, until none came within a second |
| `close(): Promise<void>`, `[Symbol.asyncDispose]` | closes the consumer |

### `Cursor` and `Metadata`

`Cursor` has no public members: it is made by `cursorAtId` or `cursorAtPosition` and given to `consumer`. `Metadata`
has `topic`, `keys(options?): Promise<string[]>`, `get(key, options?): Promise<Uint8Array | undefined>`,
`put(key, value: Uint8Array, options?): Promise<void>` and `remove(key, options?): Promise<void>`.

### Types, functions and constants

| Name | What it is |
|---|---|
| `Message` | `{ position: string; data?: Record<string, Uint8Array>; id?: string; orderingGroup?: string; sequenceNumber?: bigint \| number }` |
| `ReceivedMessage` | a `Message` with `data: Record<string, Uint8Array>`, `id: string` and `sequenceNumber: bigint` |
| `OpenOptions` | `config`, `runtime`, `command`, `maxHeap`, `javaOptions`, `log`, `signal` |
| `CallOptions`, `ReceiveOptions` | `{ signal?: AbortSignal }` |
| `Log` | `(level: "error" \| "warn" \| "info", line: string) => void` |
| `ErrorKind` | the `kind` of an error, one string per class (see [errors](#errors)) |
| `beginningOf(timestampMillis): string` | the lowest UUIDv7 of a millisecond; a time before 1970 is 1970 |
| `timestampMillis(id): number` | the Unix time in milliseconds of a UUIDv7 id |
| `RawdataError` and its subclasses, `BY_CODE` | the errors (see [errors](#errors)), and the class of each of the bridge's error codes |
| `PROTOCOL_VERSION` | the bridge protocol version the client speaks: `1` |
| `RUNTIME_ENV` | `"RAWDATA_BRIDGE_RUNTIME"` |

## Publishing

`.github/workflows/clients-typescript-publish.yml`, run by the owner after the GitHub release of a version: it
publishes the four runtime packages with the release's runtimes (checked against their SHA-256), then
`rawdata-client` naming them as optional dependencies, with npm's trusted publishing and provenance. See
[releasing](../../RELEASING.md).

## See also

- [rawdata-bridge](rawdata-bridge.md): the protocol, what a host can rely on, `build-runtime`
- [Concepts](../concepts.md) and [the contract](../contract.md)
- The other clients: [Rust](rawdata-client-rust.md), [Python](rawdata-client-python.md), [Go](rawdata-client-go.md)
