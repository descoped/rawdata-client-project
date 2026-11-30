---
title: "rawdata-client for TypeScript"
description: "The TypeScript client: the rawdata client for Node.js, on the bridge, with the runtime in a package per platform."
order: 13
section: "Clients"
---

# rawdata-client for TypeScript

The npm package `rawdata-client` (`clients/typescript`) is the rawdata client for TypeScript and Node.js. It starts
the [bridge](rawdata-bridge.md) as a child process and talks to it with the bridge's protocol, through a codec of its
own: the package has **no dependencies**.

| | |
|---|---|
| Package | `rawdata-client` on npm, the version of the reactor; ES modules with type declarations |
| Node.js | 22 or later |
| Runtimes | `rawdata-client-runtime-linux-x64`, `-linux-arm64` (glibc), `-darwin-arm64`, `-win32-x64`: optional dependencies, of which npm installs the one of its platform |

## Use

```ts
import { Client } from "rawdata-client";

await using client = await Client.open("filesystem", {
  config: { "filesystem.storage-folder": "/var/lib/app/topics", "local-temp-folder": "/var/lib/app/buffer" },
});
const producer = await client.producer("events");
await producer.publish([{ position: "event-1", data: { payload: new TextEncoder().encode("hello") } }]);
await Promise.all([producer.publish([{ position: "event-2" }]), producer.publish([{ position: "event-3" }])]);
await client.flush("events");
const batch = await (await client.consumer("events")).receiveUpTo(100, 5000);
```

| Name | What it is |
|---|---|
| `Client.open(provider, { config, runtime, command, maxHeap, javaOptions, log, signal })` | starts the bridge and opens its client; `close()`, or `await using` |
| `CallOptions` | `{ signal }`, an `AbortSignal`, the last argument of every call: the call rejects with the signal's reason when it aborts |
| `Producer` | `publish` (publishes not awaited one by one keep the order they were called in), `close` |
| `Consumer` | `receive`, `receiveUpTo` (one request a batch, the fastest), each with an `AbortSignal`; `seek`; `for await` until a batch is empty; `close` |
| `Cursor` | `Client.cursorAtId`, `Client.cursorAtPosition`, for `Client.consumer` |
| `Metadata` | `keys`, `get`, `put`, `remove` |
| `Message`, `ReceivedMessage` | `position`, `data` (`Record<string, Uint8Array>`), `id` (a UUIDv7 in lowercase hex, which orders as a string as the Java API orders ids), `orderingGroup`, `sequenceNumber` |
| `beginningOf`, `timestampMillis` | the lowest UUIDv7 of a millisecond, and the time of an id |
| `RawdataError` and its subclasses | one for each of the bridge's error codes (`WriterConflictError`, `DuplicateIdError`, `ClosedError`, `InvalidArgumentError`, …), and `BridgeEndedError`, `RuntimeNotFoundError`, `ProtocolMismatchError`; each has `kind`, `topic`, `id` |

A receive waits in the bridge in slices of at most a second, so an aborted receive holds its consumer for a second
at most. Publishes not awaited one by one wait in Node's memory until the bridge reads them: size the heap of the
application, and the bridge's `maxHeap`, for the publishes in flight. The bridge keeps Node running only while a
request waits. A client never closed does not hold Node: when Node exits,
the bridge's input ends, and it closes its client and exits on its own. A producer, consumer or cursor that is
garbage-collected is closed in the bridge.

A call whose signal aborts rejects at once with the signal's reason. What it asked of the bridge may still be done: a
publish already sent is still written, and a producer, consumer or cursor the bridge opens for it is closed. Times and
durations are whole milliseconds: a fraction is cut off, and `NaN` or an infinity is refused with
`InvalidArgumentError`.

## The runtime

The client takes the runtime from `Client.open`'s `runtime`, then `RAWDATA_BRIDGE_RUNTIME`, then this platform's
runtime package. `command` starts the bridge with any command instead. To choose the JDK and the providers, build a
runtime with [`build-runtime`](rawdata-bridge.md#a-runtime-of-its-own-build-runtime), set `RAWDATA_BRIDGE_RUNTIME`,
and install with `--omit=optional` to leave the prebuilt one out.

## What the client relies on

As every client: a publish that resolved is written as the provider writes every publish (`local-temp-folder` must
outlive the process); a batch is acknowledged with the next receive only once it was returned, so a receive that
fails or is aborted loses nothing; a dead bridge fails every call with `BridgeEndedError`, and a new client on the same
`local-temp-folder` recovers the windows; a second writer fails with `WriterConflictError`.

## Tests

| Test | What it covers |
|---|---|
| `test/codec.test.ts` | the codec against protobufjs and `rawdata_bridge.proto`: messages and requests it reads, responses it writes, frames split anywhere, the call, result and error numbers |
| `test/connection.test.ts` | the client's own behaviour against a fake bridge (`test/fake-bridge.ts`), with no runtime: calls and `open` that give up, a handle opened for a call that gave up is closed, publishes in the order called, the exit status after the bridge exited, its last log line, times as whole milliseconds |
| `test/conformance.test.ts` | the client guide's reference flow, cursors, seek and `for await`, 9 MiB messages one at a time, unique ids, a second writer, a killed bridge and the recovery after it, refusals, a client never closed, and an aborted receive that loses nothing; on the runtime in `RAWDATA_BRIDGE_RUNTIME` |

`.github/workflows/clients-typescript.yml` builds the bridge and a filesystem runtime from the same commit, then runs
the type check and Biome (`npm run lint`), the tests and the package on Node.js 22 and the newest. Locally:

```sh
./mvnw -pl rawdata-bridge -am package -DskipTests
java -jar rawdata-bridge/target/rawdata-bridge-<version>.jar build-runtime --providers filesystem --output /tmp/rawdata-runtime
cd clients/typescript && npm ci && RAWDATA_BRIDGE_RUNTIME=/tmp/rawdata-runtime npm test
```

## Publishing

`.github/workflows/clients-typescript-publish.yml`, run by the owner after the GitHub release of a version: it
publishes the four runtime packages with the release's runtimes (checked against their SHA-256), then
`rawdata-client` naming them as optional dependencies, with npm's trusted publishing and provenance. See
[releasing](../../RELEASING.md).
