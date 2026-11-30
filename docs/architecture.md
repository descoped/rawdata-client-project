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

`RawdataClient.create(configuration)` reads `rawdata.client.provider` and asks the service provider API
(`io.descoped.spi:service-provider-api`, `ProviderConfigurator`) for the `RawdataClientInitializer` with that
`@ProviderName`. The service loader finds it:
- through `provides` in the provider's `module-info` on the module path;
- through `META-INF/services/io.descoped.rawdata.api.RawdataClientInitializer` on the class path.

Every provider registers both ways. `configurationKeys()` names the required keys, and `create` refuses a
configuration without them. `initialize` then builds the client.

## Ids and the order of a topic

An id is a UUIDv7 (`RawdataIds`), with the layout PostgreSQL 18's `uuidv7()` uses:
- 48 bits of Unix milliseconds;
- version 7;
- a 12-bit fraction of the millisecond;
- the variant;
- 62 random bits.

`RawdataIds.ORDER` compares ids as unsigned 128-bit numbers, the order PostgreSQL sorts `uuid` in. `UUID.compareTo`
is signed, and is never used for ids.

Only one process writes a topic. A provider must keep the producers of its client in
order, and must notice when another process wrote; a publish that finds another writer throws
`RawdataWriterConflictException` and writes nothing. The providers do it in two ways: `postgres` records the topic's
writing client in its registry, so another writer is found whatever ids it gave; the Avro providers remember where
they last wrote the topic (before the first write, where the topic ended) and find what another writer added after
it.

### `postgres`: an advisory lock per topic

`PostgresRawdataProducer` writes a publish in one transaction:
1. At the topic's first write it creates the topic's tables, in a transaction of its own. Then it takes
   `pg_advisory_xact_lock(TOPIC_LOCK, oid)`, with the OID of the topic's message table, a lock per topic, unique
   in the database, that PostgreSQL releases at commit or rollback.
2. It records this client as the topic's writer in the registry (`rawdata_topic.writer`) and reads the writer
   before it. If this client wrote the topic before and that writer is another client, another process published:
   the publish throws `RawdataWriterConflictException` and rolls back.
3. It reads the topic's last id, and `withIds` gives the new messages ids after it.
4. It inserts them into the topic's message and content tables and commits.

Producers of one client take turns per topic, so they never look like another writer to each other. Connections run
at READ COMMITTED, so steps 2 and 3 see every earlier commit. The topic is always a bind parameter, never part
of the SQL: a topic's tables are named by its number.

The consumer (`PostgresRawdataConsumer`) reads in pages of `prefetch-size` after the last id it has read, and polls
when it finds nothing.

### The Avro engine: conditional create of numbered segments

`AvroRawdataClient` keeps a topic in an `AvroStore` as segments numbered 0, 1, 2… without gaps. Each segment is one
Avro file holding one upload window. The store guarantees one thing: `create(topic, n, bytes)` succeeds only if
segment `n` does not exist, and readers see the whole segment or nothing.

- **filesystem:** a hard link from a temporary file.
- **gcs:** an upload with the `ifGenerationMatch=0` precondition, through GCS's JSON API on the JDK's HTTP client
  (`GcsClient`), with tokens from `GcsCredentials`.
- **s3:** a `PutObject` with `If-None-Match: *`, through the S3 REST API on the JDK's HTTP clients (`S3Client`),
  signed with SigV4 (`S3Signer`), with credentials from `S3Credentials`.

Producers buffer in an [upload window](modules/rawdata-client-provider-avro.md#upload-window) (`AvroTopicWriter`, one
per topic and client):
1. A publish appends to the open window, an Avro file in `local-temp-folder`, with ids after the window's last id, as
   one block written to the file before the publish returns (forced to disk every `avro-file.sync.interval` bytes).
2. When the window closes (on time, on size, or when a producer closes), it is forced to disk, sealed, and queued.
3. A background upload creates it as segment `n + 1`, after the last segment `n` this client created. When the
   client's first producer of the topic is created, `n` is the topic's last segment.

If segment `n + 1` exists, another process wrote the topic, and the writer fails with `RawdataWriterConflictException`.
(A create that finds its own bytes, after a retry whose first response was lost, counts as created.) Segments are thus
created one after another, and ids grow in segment order. When the writer starts, it recovers the windows a crash left;
see [recovery](modules/rawdata-client-provider-avro.md#recovery-after-a-crash).

- **Finding the last segment** (`lastSegment`): from the last one seen, probe forward in doubling steps, then halve
  the step between the last that exists and the first that does not.
- **Starting a consumer at an id** (`firstSegmentReaching`): a binary search over the segments' last ids, read from
  their headers alone.

- **A message is visible and durable once its window is uploaded.** Closing a producer uploads the open window and
  waits; closing the client does it for every topic. That is graceful shutdown.

#### Reading large segments in ranges

A segment can be as large as `avro-file.max.bytes` (64 MiB by default), so nothing reads one whole:
- **The header's summary.** Each segment's Avro header holds its lowest id, the topic's greatest id up to and with
  it, its count and the offset of its last block (`rawdata.first-id`, `rawdata.last-id`, `rawdata.count`, `rawdata.last-block`), as 2.x's file name did. A
  window's header is written when it opens, so these are fixed-width placeholders, filled in place when it is sealed.
- **Seek** reads one header per step of its binary search: on `gcs` one ranged request, whose answer also names
  the object's generation and size; on `s3` and `filesystem` the size and the pin, then one range of 8 KiB.
- **`lastMessage`** reads the last segment's header and its last block, which `AvroSegments.decodeBlock` decodes. The
  block must fill the rest of the segment exactly and end with the last id the header names.
- **A consumer** streams a segment through `AvroSegmentReader`, 4 MiB at a time, and buffers at most 1000 messages.
  Avro checks each block's sync marker, so a range that comes back wrong fails instead of giving wrong messages. A
  failed read drops the stream; the next receive opens the segment again and goes on after the last message given.
- **Pinned.** `AvroStore.open` pins a segment to the object found then: the GCS generation, the S3 ETag, the file's
  key, size and modification time on disk. A segment that changed under a reader (only by hand: the engine never
  replaces one) fails the read instead of mixing two objects. An opened segment holds no connection or file, so a
  dropped reader leaks nothing.

## Reading: pulled, not pushed

Consumers are pulled: `receive`, `receiveUpTo` and `receiveAsync`. There is no `Flow` or reactive-streams API.
`PollingRawdataConsumer`:
- holds a buffer that the provider's `fill` refills, one page or segment at a time;
- when it finds nothing, waits for the poll interval, or until a publish through the same client, a seek or a close
  wakes it;
- never holds its turn while waiting, so `close()` or `seek` are never blocked behind a waiting receive.

## Metadata

Each topic has a small key-value store (`RawdataMetadataClient`):
- **postgres:** rows in the topic's metadata table, `rawdata_<n>_metadata`;
- **Avro engine:** one file or object per key, named `k` plus the hex of the key's UTF-8 bytes, so any key makes a
  safe name.

Writes replace the whole value atomically.

## Closing

A client owns everything it creates. `close()` closes its producers and consumers, makes its metadata clients refuse
further calls with `RawdataClosedException`, stops its
executor (which fails pending asynchronous calls), and closes the store or the connection pool. Every method of a
closed object throws `RawdataClosedException`, except `isClosed` and `close`.

## The copy tool

`RawdataCopyTool` reads `source.*` and `target.*` configurations and opens a client on each. For each topic, it
starts a consumer after the target's last id and runs `RawdataCopy.copy` with the target's limits, which publishes in
batches with the source's ids, each in calls that fit the target's publish limit. Because the ids are kept and the target is written in the source's read order, a copy that stopped can be run
again.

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
