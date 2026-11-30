---
title: "Architecture"
description: "How the modules fit together, and how each provider keeps a topic in order with one writer."
order: 6
section: "Developing"
---

# Architecture

How the modules fit together, and how each provider keeps the [contract](contract.md), in particular the order of a
topic and its one writer.

## Modules and their dependencies

```
                         rawdata-client-api  ◄── rawdata-client-tck (tests; also the store TCK, so it
                                                  requires rawdata-client-provider-avro too)
                         (API, spi, memory, discard)
                        ▲                     ▲
        rawdata-client-provider-postgres   rawdata-client-provider-avro
        (HikariCP, pgjdbc)                 (the Avro engine: AvroRawdataClient, AvroStore)
                                              ▲              ▲              ▲
                         rawdata-client-provider-filesystem  -gcs           -s3
                         (local folder)        (java.net.http, Jackson)   (java.net.http, Jackson)

   rawdata-copy-util: the API at compile time, every provider at run time
   rawdata-bridge:    the API and the Avro engine at compile time, every provider at run time
        ▲
   clients/rust, clients/python, clients/typescript, clients/go: start the bridge as a process
```

- **`rawdata-client-api`** (`io.descoped.rawdata.api`) is the only module an application compiles against. It holds:
  - the interfaces: `RawdataClient`, `RawdataProducer`, `RawdataConsumer`, `RawdataMetadataClient`,
    `RawdataMessage`;
  - the rules: `RawdataIds` for UUIDv7 ids and their order, `RawdataTopics` for topic names;
  - `RawdataCopy`, and the provider service `RawdataClientInitializer`.
  
  The `memory` and `discard` providers are in it too.
- **`io.descoped.rawdata.api.spi`** (exported from the API module) has two base classes for providers:
  - `OrderedRawdataProducer`: argument checks, asynchronous publish, closing, and `withIds`, which gives ids after the
    topic's last id;
  - `PollingRawdataConsumer`: the receive loop, waking, `receiveAsync`, `seek` and closing.
  
  `postgres` and the Avro engine are built on them.
- **`rawdata-client-tck`** holds `RawdataClientContractTest`, the contract as abstract JUnit 6 tests. Each provider's
  test module extends it with its configuration.
- **The providers** depend on the API, and `filesystem`, `gcs` and `s3` also on the Avro engine, which is not a
  provider itself. No provider depends on another one's
  internals.
- **`rawdata-bridge`** runs a client for an application in another language, and the **language clients** in
  `clients/` talk to it; see [the bridge and the language clients](#the-bridge-and-the-language-clients).

## Finding a provider

`RawdataClient.create(configuration)` finds the provider named by `rawdata.client.provider` through the service
loader, on the module path and the class path; see [creating a client](modules/rawdata-client-api.md#creating-a-client).

## Ids and the order of a topic

Ids are UUIDv7s, ordered by `RawdataIds.ORDER`; see [id and order](concepts.md#id-and-order).

Only one process writes a topic. A provider must keep the producers of its client in
order, and must notice when another process wrote; a publish that finds another writer throws
`RawdataWriterConflictException` and writes nothing. The providers do it in two ways: `postgres` records the topic's
writing client in its registry, so another writer is found whatever ids it gave; the Avro providers remember where
they last wrote the topic (before the first write, where the topic ended) and find what another writer added after
it.

### `postgres`: an advisory lock per topic

A publish holds the topic's advisory lock (`pg_advisory_xact_lock(TOPIC_LOCK, oid)`, a lock per topic) for its
whole transaction, so publishes to a topic happen one at a time. In that transaction it records its client as the
topic's writer in the registry (`rawdata_topic.writer`), so another writer is found whatever ids it gave. See
[a publish](modules/rawdata-client-provider-postgres.md#a-publish) and
[reading](modules/rawdata-client-provider-postgres.md#reading).

### The Avro engine: conditional create of numbered segments

`AvroRawdataClient` keeps a topic in an `AvroStore` as segments numbered 0, 1, 2… without gaps. Each segment is one
Avro file holding one upload window. The store guarantees one thing: `create(topic, n, bytes)` succeeds only if
segment `n` does not exist, and readers see the whole segment or nothing.

- **filesystem:** a hard link from a temporary file.
- **gcs:** an upload with the `ifGenerationMatch=0` precondition, through GCS's JSON API on the JDK's HTTP client
  (`GcsClient`), with tokens from `GcsCredentials`.
- **s3:** a `PutObject` with `If-None-Match: *`, through the S3 REST API on the JDK's HTTP clients (`S3Client`),
  signed with SigV4 (`S3Signer`), with credentials from `S3Credentials`.

Producers buffer in an upload window on local disk and upload each closed window as segment `n + 1`, after the
last segment `n` this client created; see
[the life of a message](modules/rawdata-client-provider-avro.md#the-life-of-a-message).
If segment `n + 1` exists, another process wrote the topic, and the writer fails with
`RawdataWriterConflictException`. Segments are thus created one after another, and ids grow in segment order.
Readers never read a segment whole: they find the tail and seek through the segments' header summaries and stream
segments in ranges; see [reading](modules/rawdata-client-provider-avro.md#reading) and
[header summary](modules/rawdata-client-provider-avro.md#header-summary).

## Reading: pulled, not pushed

Consumers are pulled (`receive`, `receiveUpTo`, `receiveAsync`); `postgres` and the Avro engine wait for new messages
through [`PollingRawdataConsumer`](modules/rawdata-client-api.md#the-spi-package), as
[how a receive waits](modules/rawdata-client-api.md#how-a-receive-waits) describes.

## Metadata

Each provider keeps a topic's metadata its own way: see
[postgres: metadata](modules/rawdata-client-provider-postgres.md#metadata) and
[Avro engine: metadata entries](modules/rawdata-client-provider-avro.md#metadata-entries).

## Closing

A client owns everything it creates. `close()` closes its producers and consumers, makes its metadata clients refuse
further calls with `RawdataClosedException`, stops its executor (which fails pending asynchronous calls), and closes
the store or the connection pool. What a closed object then does is [the contract's](contract.md#closing).

## The copy tool

`RawdataCopyTool` copies topics between two clients, resuming after the target's last id; see
[how it works](modules/rawdata-copy-util.md#how-it-works).

## The bridge and the language clients

`RawdataBridge` runs one `RawdataClient` in a process of its own, for an application in Rust, Python, TypeScript or
Go. Each language client (`clients/rust`, `clients/python`, `clients/typescript`, `clients/go`) starts the bridge as a
child process, writes requests to its standard input and reads answers from its standard output, each a
length-delimited protobuf message of
[`rawdata_bridge.proto`](../rawdata-bridge/src/main/proto/rawdata_bridge.proto). The bridge makes the calls on the
Java client of the configured provider, so every provider behaves through it as it does in Java. Its `Flush` request
calls `AvroRawdataClient.flush`, which is why the bridge depends on the Avro engine at compile time.

The module's `bridge` provider is the bridge's client in Java, and the TCK runs through it unchanged. The language
clients are not Maven modules: each is built with its own toolchain and tested against the bridge built from the same
commit. See [rawdata-bridge](modules/rawdata-bridge.md) and [Using rawdata from other languages](languages.md).
