---
title: "Concepts"
description: "Every idea the rawdata client rests on, in teaching order: topics, messages, ids, producers, consumers, metadata, the one writer, visibility and the Avro engine."
order: 2
section: "Start here"
---

# Concepts

This page explains every idea in the rawdata client, from a topic to the TCK. It goes in teaching order, so read it
from the top. Each concept says what it is, why it is that way, and where to read more. The
[glossary](#glossary) at the end gives each term in one line.

For a hands-on start, follow the [tutorial](tutorial.md) first and come back here.

The ideas are the same in Rust, Python, TypeScript and Go, whose clients run this library through the bridge; see
[Using rawdata from other languages](languages.md).

## Contents

- [The data model](#the-data-model): [topic](#topic), [message](#message), [id and order](#id-and-order),
  [position](#position), [ordering group and sequence number](#ordering-group-and-sequence-number)
- [Writing and reading](#writing-and-reading): [client](#client), [producer](#producer), [consumer](#consumer),
  [pull reading](#pull-reading), [cursor and seek](#cursor-and-seek), [last message](#last-message),
  [metadata](#metadata), [closing](#closing)
- [Providers and configuration](#providers-and-configuration): [provider and discovery](#provider-and-discovery),
  [configuration](#configuration), [the value rules](#the-value-rules)
- [Guarantees](#guarantees): [one writer per topic](#one-writer-per-topic),
  [visibility and durability](#visibility-and-durability)
- [Inside the Avro engine](#inside-the-avro-engine): [the upload window](#the-upload-window),
  [segments](#segments), [the segment header and ranged reads](#the-segment-header-and-ranged-reads),
  [crash recovery](#crash-recovery), [throttling and AIMD](#throttling-and-aimd), [checksums](#checksums)
- [Compatibility](#compatibility): [the TCK](#the-tck), [JPMS](#jpms), [copying](#copying)
- [Glossary](#glossary)

## The data model

### Topic

**What.** A topic is a named, ordered stream of messages, together with a small key-value store of
[metadata](#metadata). A topic exists from its first use: there is no "create topic" call, and an unknown topic reads
as empty.

A topic name is 1 to 100 characters of `A-Z a-z 0-9 _ . -`, and starts with a letter or a digit. Names are
case-sensitive: `Invoices` and `invoices` are two topics, in every provider. `RawdataTopics.isValid(name)` checks a
name, and every method that takes a topic refuses an invalid one with `IllegalArgumentException`.

**Why.** A provider puts the name into a table row, a file path or an object name. A strict rule (no `/`, no
whitespace, no `..`) means a name can never escape its place in any store, and the same name works everywhere. The
`postgres` provider keeps the name only in its registry of topics, always bound as a parameter, never SQL text, and
names each topic's tables by its number; the
`filesystem` provider encodes upper-case letters in the folder name, so two topics never share a folder on a
case-insensitive file system.

**Read more.** [API: topic](modules/rawdata-client-api.md#topic),
[filesystem: the topic folder](modules/rawdata-client-provider-filesystem.md#the-topic-folder),
[postgres: each topic has tables of its own](modules/rawdata-client-provider-postgres.md#each-topic-has-tables-of-its-own).

### Message

**What.** A `RawdataMessage` is one immutable record in a topic:

| Field | Set by | Meaning |
|---|---|---|
| `id()` | the producer, or you | a UUIDv7; the topic is read in the order of ids |
| `timestamp()` | derived | the millisecond in the id |
| `position()` | you, required | your own identifier of the message in its source system |
| `orderingGroup()` | you, optional | the name of a sequence that several threads write in parallel |
| `sequenceNumber()` | you, optional | the message's number in its ordering group; 0 when not used |
| `keys()`, `get(key)`, `data()` | you | named binary content, in the order the keys were put |

You build a message with `RawdataMessage.builder()`, or start from an existing one with `message.copy()`.
`RawdataMessage` is a sealed interface, so the builder is the only way to make one. Content is copied in and out:
changing an array you published, or one you read, changes nothing in the store.

The position, the ordering group and the content keys may be any string without the NUL character (U+0000) or an
unpaired surrogate. The builder refuses both with `IllegalArgumentException`.

**Why.** The client stores raw data as it came from a source, so content is bytes with names, and the store never
interprets it. Immutability and copying mean a message read from the store is always the message that was written.
NUL is refused because a PostgreSQL text column cannot hold it, and an unpaired surrogate because it has no UTF-8 form
(the stores would write it as `?`, so two positions could become one): every provider must store the same messages.

**Read more.** [API: message](modules/rawdata-client-api.md#message),
[API reference: `RawdataMessage`](modules/rawdata-client-api.md#rawdatamessage-and-rawdatamessagebuilder).

### Id and order

**What.** Every message id is a UUIDv7 ([RFC 9562](https://www.rfc-editor.org/rfc/rfc9562)), laid out as
PostgreSQL 18's `uuidv7()` lays it out:

```text
 48 bits  unix_ts_ms   milliseconds since 1970-01-01T00:00Z
  4 bits  version      7
 12 bits  rand_a       sub-millisecond fraction
  2 bits  variant      0b10
 62 bits  rand_b       random
```

Ids are ordered by `RawdataIds.ORDER`: the 128 bits compared as an unsigned number, the order PostgreSQL sorts
`uuid` values in.

- An id the producer assigns is greater than every id in the topic. `RawdataIds.next(previous)` makes it: an id for
  now if that is greater than the previous one, otherwise the previous id plus one. So ids keep increasing also
  within one millisecond and when the clock moves back.
- An id you give is kept as it is, in any order. An application that makes its ids before it publishes, from several
  threads, publishes them as they come. Ids are unique within a topic: the same message again is a no-op, and a
  different message under an id already taken is refused with `RawdataDuplicateIdException`.

`RawdataIds` also has `generate()`, `isValid(id)`, `timestamp(id)`, `beginningOf(millis)` (the smallest id of a
millisecond) and `beginningOfTime()`.

**Why.** An id that starts with the time sorts by time, so a topic in id order is a topic in time order, and a time
is easy to turn into a starting point. A consumer of a topic that is still written gets no guarantee of arrival: a
message whose id lands behind its position is not read by it. A completed topic, read from the beginning, gives every
message once. The layout is PostgreSQL's so the
`postgres` provider can order, index and compare ids in the database the way the API does.

**Pitfall.** Never sort ids with `UUID.compareTo`, a `TreeMap<UUID, ?>` without a comparator, or
`Comparator.naturalOrder()`. `UUID.compareTo` compares two signed `long`s and gets the order wrong whenever the top
bit of either half differs. Use `RawdataIds.ORDER`. An id from `UUID.randomUUID()` (version 4) is refused.

```java
ids.sort(RawdataIds.ORDER);              // right
ids.sort(Comparator.naturalOrder());     // wrong: UUID.compareTo is signed
```

**Read more.** [API: id and order](modules/rawdata-client-api.md#id-and-order),
[API: how ids are assigned](modules/rawdata-client-api.md#how-ids-are-assigned),
[postgres: ids are PostgreSQL UUIDv7s](modules/rawdata-client-provider-postgres.md#ids-are-postgresql-uuidv7s).

### Position

**What.** The position is your own identifier of a message, for example the key of the record in the system it came
from: `invoice-1001`. Every message must have one (`build()` without it throws `IllegalArgumentException`). It need
not be unique and need not sort.

You can start reading at a position, but only with a time window:
`cursorOf(topic, position, inclusive, approxTimestamp, tolerance)` searches the messages written in
`[approxTimestamp - tolerance, approxTimestamp + tolerance]` and throws `RawdataNoSuchPositionException` if no message
with that position is there; a negative tolerance is refused.

**Why.** The id belongs to the store; the position belongs to you. It lets you find "the message for invoice 1001"
without keeping the id. Because a position need not be unique, and because file and object stores cannot index it,
a search must be bounded by time. `postgres` searches an index on the position's hash within the window; the Avro
providers stream the segments that cover the window.

**Read more.** [API: cursor](modules/rawdata-client-api.md#cursor),
[Avro engine: reading](modules/rawdata-client-provider-avro.md#reading).

### Ordering group and sequence number

**What.** Two optional fields for a sequence that several threads or producers write in parallel. Messages of one
sequence share an ordering group, a name, and are numbered 1, 2, 3… without gaps in `sequenceNumber`. A sequence
number of 0, the default, means the field is not used.

**Why.** When several threads publish parts of one logical sequence, the order of ids is the order the calls
arrived, which may differ from the order the source meant. The two fields carry the intended order with the messages.
Providers store them and give them back; restoring the order is up to the consumer.

**Read more.** [API: message](modules/rawdata-client-api.md#message).

## Writing and reading

### Client

**What.** A `RawdataClient` is a connection to one store: a database, a folder, a bucket, or the client's own memory.
`RawdataClient.create(configuration)` makes one. It makes producers, consumers and metadata clients for topics, finds
cursors, and reads a topic's last message.

**Why.** One object per store keeps the resources a provider needs in one place: a connection pool in `postgres`,
upload threads and buffer folders in the Avro providers. A client is meant to be shared by the whole process and
closed once, at shutdown.

**Read more.** [API: client](modules/rawdata-client-api.md#client),
[API reference: `RawdataClient`](modules/rawdata-client-api.md#rawdataclient).

### Producer

**What.** A `RawdataProducer`, from `client.producer(topic)`, publishes messages to one topic.
`publish(RawdataMessage...)` and `publish(List<RawdataMessage>)` write one call: all of it or none of it, in the order
given. `publishAsync` does the same on the client's threads and returns a `CompletableFuture<Void>`. A producer may be
used from several threads, and a client may have several producers on one topic: the client keeps them in one order.

**Why.** A call written whole means a batch that belongs together is never half written, which is what a copy or an
import needs. The client, not the producer, owns the order of a topic, so any number of producers in one process can
feed it.

**Read more.** [API: producer](modules/rawdata-client-api.md#producer),
[postgres: a publish](modules/rawdata-client-provider-postgres.md#a-publish),
[Avro engine: the life of a message](modules/rawdata-client-provider-avro.md#the-life-of-a-message).

### Consumer

**What.** A `RawdataConsumer`, from `client.consumer(...)`, reads one topic from a starting point, and keeps its own
position. Ids published in increasing order are read in that order (see [Ids and order](contract.md#ids-and-order)).
It is for one thread at a time, and at most one `receiveAsync` may be outstanding.

| Call | Does |
|---|---|
| `receive(timeout)` | the next message, waiting up to the timeout (a `Duration`, or an `int` and a `TimeUnit`); null if none came |
| `receiveUpTo(max, timeout)` | waits up to the timeout for the first message, then takes what is there at once, up to `max` |
| `receiveAsync()` | a future of the next message, completed on the client's threads; cancelled, timed out or completed by the caller, it takes no message |
| `seek(timestamp)` | moves the position to the first message whose id time is at or after the timestamp |

**Why.** A consumer is cheap and holds its own position, so each reading thread makes its own. Consumers may be in
any process: reading needs no coordination with the writer.

**Read more.** [API: consumer](modules/rawdata-client-api.md#consumer),
[API: how a receive waits](modules/rawdata-client-api.md#how-a-receive-waits).

### Pull reading

**What.** Reading is pulled by the caller. Nothing is delivered until you call `receive`, `receiveUpTo` or
`receiveAsync`, so you take only as much as you can handle. There is no reactive-streams or `Flow` API.

A waiting receive polls the store, and a publish through the same client wakes it; see
[API: how a receive waits](modules/rawdata-client-api.md#how-a-receive-waits) for each provider.

**Why.** Pulling gives back-pressure for free: a slow consumer simply asks less often, and no buffer grows between
the store and your code. The owner decided on pull and decided against `Flow`; it will be looked at again when the JDK
offers something better.

**Read more.** [API: consumer](modules/rawdata-client-api.md#consumer),
[Architecture: reading, pulled, not pushed](architecture.md#reading-pulled-not-pushed).

### Cursor and seek

**What.** A `RawdataCursor` is a starting point for a consumer, made by the client and specific to its provider.
The `consumer(...)` overloads make one for you:

| Consumer | Starts |
|---|---|
| `consumer(topic)` | at the beginning |
| `consumer(topic, id)` | after the message with that id |
| `consumer(topic, id, true)` | at the message with that id |
| `consumer(topic, position, approxTimestamp, tolerance)` | after the first message with that position in the time window |
| `consumer(topic, position, true, approxTimestamp, tolerance)` | at that message |
| `consumer(topic, cursor)` | at a cursor from `cursorOf` |

A null id, position or cursor means the beginning. The id need not be the id of a message: reading starts at the
first message with a greater id (or an equal one, if inclusive). So `cursorOf(topic, RawdataIds.beginningOf(t), true)`
starts at the first message written at or after time `t`, and `consumer.seek(t)` moves an open consumer there.

A cursor of one provider given to another provider's client is refused with `IllegalArgumentException`.

**Why.** A starting point by id is exact and cheap in every store, and because ids carry time, a time is also an id.
Resuming after the last id you handled is the normal way to continue where you stopped.

**Read more.** [API: cursor](modules/rawdata-client-api.md#cursor),
[Avro engine: reading](modules/rawdata-client-provider-avro.md#reading),
[postgres: reading](modules/rawdata-client-provider-postgres.md#reading).

### Last message

**What.** `client.lastMessage(topic)` returns the last message a reader of the whole topic gets, or null if the topic
is empty: the greatest id in `memory` and `postgres`, the last written in `filesystem`, `gcs` and `s3`.

**Why.** The end of a topic is where a writer starts and where a copy resumes: the copy tool reads the target's last
message and continues after its id. It is cheap in every provider: one indexed query in `postgres`, and in the Avro
providers the header and the last block of the last segment.

**Read more.** [API reference: `RawdataClient`](modules/rawdata-client-api.md#rawdataclient),
[copy tool: resuming after the target's last id](modules/rawdata-copy-util.md#resuming-after-the-targets-last-id).

### Metadata

**What.** `client.metadata(topic)` returns a `RawdataMetadataClient`: a small key-value store (a string key, a byte
array value) that belongs to the topic and lasts as long as its messages. Every metadata client of a topic sees the
same entries, also across clients of a shared store. A typical entry is a consumer's checkpoint: the id of the last
message it handled.

| Call | Does |
|---|---|
| `keys()` | an unmodifiable snapshot of the keys |
| `get(key)` | a copy of the value, or null |
| `put(key, value)` | writes, replacing any value; returns the metadata client |
| `remove(key)` | removes; does nothing for a missing key; returns the metadata client |

A key is any string without NUL or an unpaired surrogate, the empty string included, and case matters, of at most 127 bytes of UTF-8
(`RawdataMetadataClient.MAX_KEY_BYTES`) in every provider: the smallest every store holds (the filesystem provider
stores a key as a file name in hex), so metadata copies between providers. A longer key is refused by `put`, `get` and `remove` with `IllegalArgumentException`. Metadata is written to the
store at once, also in the Avro providers: it does not go through the upload window.

**Why.** A checkpoint next to the data it describes moves with the topic (the copy tool copies it with `--metadata`)
and needs no second database. Keep keys within 127 bytes and they work in every provider.

**Read more.** [API: metadata](modules/rawdata-client-api.md#metadata),
[Avro engine: metadata entries](modules/rawdata-client-provider-avro.md#metadata-entries),
[postgres: metadata](modules/rawdata-client-provider-postgres.md#metadata).

### Closing

**What.** `client.close()` closes the client and everything it made, after which its methods throw
`RawdataClosedException` ([the contract: closing](contract.md#closing)).

In the Avro providers, closing also uploads what is buffered
([Avro engine: graceful shutdown](modules/rawdata-client-provider-avro.md#graceful-shutdown)).

**Why.** A client holds threads, connections and buffers. A clear end makes shutdown graceful: an application closes
the client on SIGTERM, and what it published is in the store. The client registers no shutdown hook of its own.

**Read more.** [API: closed state](modules/rawdata-client-api.md#closed-state),
[Avro engine: graceful shutdown](modules/rawdata-client-provider-avro.md#graceful-shutdown).

## Providers and configuration

### Provider and discovery

**What.** A provider is the implementation of the API for one kind of store, found by name at run time:

| Name | Module | Store |
|---|---|---|
| `memory` | `rawdata-client-api` | the client's own memory; for tests |
| `discard` | `rawdata-client-api` | none: accepts every publish and keeps nothing |
| `postgres` | `rawdata-client-provider-postgres` | PostgreSQL 18 |
| `filesystem` | `rawdata-client-provider-filesystem` | Avro files in a local folder |
| `gcs` | `rawdata-client-provider-gcs` | Avro files in a Google Cloud Storage bucket |
| `s3` | `rawdata-client-provider-s3` | Avro files in an Amazon S3 bucket |
| `bridge` | `rawdata-bridge` | the store of the provider a [bridge process](modules/rawdata-bridge.md#the-bridge-provider) runs |

`RawdataClient.create` finds the provider named in `rawdata.client.provider` with the JDK's `ServiceLoader`, on the
module path or the class path ([API: creating a client](modules/rawdata-client-api.md#creating-a-client)).

`filesystem`, `gcs` and `s3` share one implementation, the Avro engine (`rawdata-client-provider-avro`), and differ
only in their store. The engine is not a provider itself.

**Why.** Your code depends on the API alone, and the store is a runtime dependency chosen by configuration. Moving
from a database to a bucket is a change of configuration and of one dependency, not of code.

**Pitfall.** `ProviderException: No provider named 'postgres'; available: [discard, memory]` means the provider's jar
is not on the class path or module path.

**Read more.** [API: creating a client](modules/rawdata-client-api.md#creating-a-client),
[API: the memory and discard providers](modules/rawdata-client-api.md#the-memory-and-discard-providers),
[Avro engine: the engine and the store](modules/rawdata-client-provider-avro.md#the-engine-and-the-store),
[Writing a provider](writing-a-provider.md).

### Configuration

**What.** A client is configured by one `Map<String, String>`. The API reads one key, `rawdata.client.provider`
(`RawdataClient.PROVIDER_KEY`), and passes the whole map to the provider, which reads its own keys:

| Provider | Required keys | Module page |
|---|---|---|
| `memory`, `discard` | none | [API](modules/rawdata-client-api.md#configuration) |
| `postgres` | `postgres.driver.user`, `postgres.driver.password`, `postgres.driver.database` | [postgres](modules/rawdata-client-provider-postgres.md#configuration) |
| `filesystem` | `filesystem.storage-folder`, `local-temp-folder` | [filesystem](modules/rawdata-client-provider-filesystem.md#configuration) |
| `gcs` | `gcs.bucket-name`, `local-temp-folder`, and with the default credentials `gcs.service-account.key-file` | [gcs](modules/rawdata-client-provider-gcs.md#configuration) |
| `s3` | `s3.bucket-name`, `local-temp-folder`, and a region from `s3.region` or AWS's region chain | [s3](modules/rawdata-client-provider-s3.md#configuration) |

The upload window keys (`avro-file.*`) are the same in `filesystem`, `gcs` and `s3`; see
[the upload window](#the-upload-window).

**Why.** A flat map of strings comes from anywhere: a properties file, environment variables, or a configuration
library. A missing required key fails `RawdataClient.create` with an `IllegalArgumentException` that names it, so a
wrong configuration fails at start, not on the first publish.

**Read more.** The configuration section of each module page:
[postgres](modules/rawdata-client-provider-postgres.md#configuration),
[filesystem](modules/rawdata-client-provider-filesystem.md#configuration),
[gcs](modules/rawdata-client-provider-gcs.md#configuration), [s3](modules/rawdata-client-provider-s3.md#configuration),
[Avro engine](modules/rawdata-client-provider-avro.md#configuration).

### The value rules

**What.** The Avro engine, and so `filesystem`, `gcs` and `s3`, reads values as the
[dynamic-configuration](https://github.com/descoped/dynamic-configuration) library reads them:

- **Numbers** are strict: `60`, not `60s` and not ` 60`. A blank number is an error.
- **A default covers a missing key only**, never a malformed or blank value.
- **Strings** are trimmed. A blank optional string takes its default; a blank required string counts as missing.
- **Enums** (`gcs.credential-provider`) are case-insensitive, trimmed, and read `-` as `_`.
- **Every error names its key**, as an `IllegalArgumentException`, for example
  `Configuration 'avro-file.max.seconds' must be a whole number: '60s'`.

Two providers differ in places. `s3` matches the values of `s3.credentials`, `s3.path-style-access` and `s3.sse`
exactly and case-sensitively. `postgres` trims its numbers and gives a blank number its default.

**Why.** Strict values catch a typo at start instead of silently running with a default. Following
dynamic-configuration means an application can pass `config.asMap()` or a `config.subset(..)` straight to
`RawdataClient.create`.

**Read more.** [gcs: how values are read](modules/rawdata-client-provider-gcs.md#how-values-are-read),
[Avro engine: configuration](modules/rawdata-client-provider-avro.md#configuration).

## Guarantees

### One writer per topic

**What.** Only one process writes a topic. In that process any number of producers of its client may publish;
consumers may be anywhere. If a second process publishes anyway, the provider notices: a client remembers where it
last wrote a topic (before it first writes, where the topic ended: in postgres at its first publish, in the Avro
providers when its first producer of the topic is created), and a publish that finds more after that point
throws `RawdataWriterConflictException`, which names the topic (`topic()`). The client then keeps failing for that
topic, so two writers never merge into one stream. A new client, created after the other writer stopped, starts from
the topic's current end.

When the failure shows in each provider is in [the contract](contract.md#one-writer-per-topic), and how each provider
detects the other writer in [architecture](architecture.md#ids-and-the-order-of-a-topic).

**Why.** A single writer gives one total order with no coordination between processes, which is what lets a consumer
read "everything after id X" and never miss or repeat a message. Supporting several writing processes would need a
distributed order that the stores cannot give cheaply. The owner chose one writer, and nothing supports or tests
several writing processes. The check exists so that a misconfiguration (an old instance still running, two services
on one topic) fails loudly instead of corrupting the order.

**Read more.** [The contract: one writer per topic](contract.md#one-writer-per-topic),
[postgres: the one-writer check](modules/rawdata-client-provider-postgres.md#the-one-writer-check),
[Avro engine: one writer per topic](modules/rawdata-client-provider-avro.md#one-writer-per-topic),
[TCK: the second-writer test](modules/rawdata-client-tck.md#the-second-writer-test).

### Visibility and durability

**What.** In every provider, a `publish` that returned survives a crash of the process, and once a client has a
producer of a topic, `lastMessage` holds everything the topic will hold: `producer` finishes what a crash left before it
returns, and can throw `RawdataException` if the topic cannot be taken for writing. When consumers see the messages
depends on the provider:

| Provider | Survives a crash of the process | Visible to consumers |
|---|---|---|
| `memory` | no: a test provider, gone with its process | when `publish` returns, in this client only |
| `postgres` | when `publish` returns: the call is one committed transaction | when `publish` returns |
| `filesystem`, `gcs`, `s3` | when `publish` returns: forced to the local disk, uploaded by the next writer after a crash | when the topic's upload window is uploaded as a segment |
| `discard` | never | never |

**Resuming after a crash.** Create the topic's producer first, then read `lastMessage`: it is exact, crash or not,
and holds every publish that returned. In the Avro providers this needs `local-temp-folder` to outlive the process.

In every provider, closing a producer makes what it published visible and durable in the store. In the Avro providers,
`AvroRawdataClient.flush(topic)` does the same without closing anything.

**Why.** `postgres` is a database and commits each call. File and object stores are cheap for large files and
expensive for many small ones, so the Avro providers buffer and upload in windows, trading latency for throughput
and cost. See [the upload window](#the-upload-window).

**Pitfall.** A test that publishes to `filesystem`, `gcs` or `s3` and reads at once sees nothing until the window
closes (60 seconds by default). Close the producer first.

**Read more.** [API: when a message is visible and
durable](modules/rawdata-client-api.md#when-a-message-is-visible-and-durable),
[Avro engine: visibility and durability](modules/rawdata-client-provider-avro.md#visibility-and-durability),
[postgres: writes are visible when `publish`
returns](modules/rawdata-client-provider-postgres.md#writes-are-visible-when-publish-returns).

## Inside the Avro engine

`filesystem`, `gcs` and `s3` run one engine, `AvroRawdataClient`, on a store of their own (`AvroStore`). This part
explains how the engine writes and reads. You need it to tune and operate these providers; an application that only
publishes and consumes can skip it.

### The upload window

**What.** A producer does not upload each `publish`: it appends the call, as one Avro block, to the topic's open window
in `local-temp-folder`, and the window is sealed and uploaded as the topic's next segment when it closes, on time
(`avro-file.max.seconds`), on size (`avro-file.max.bytes`), when a producer closes, or when the topic is flushed or
the client closed.

**Why.** An object per publish would cost a request each and fill a bucket with small objects; a window turns many small
publishes into a few large files.

**Read more.** [Avro engine: upload window](modules/rawdata-client-provider-avro.md#upload-window),
[Avro engine: block](modules/rawdata-client-provider-avro.md#block),
[Avro engine: configuration](modules/rawdata-client-provider-avro.md#configuration),
[Avro engine: failures](modules/rawdata-client-provider-avro.md#failures).

### Segments

**What.** In the store, a topic is a sequence of segments numbered 0, 1, 2… without gaps, each one uploaded window,
created once, only if its number is free, and never changed; the last one is the topic's tail.

**Why.** "Create segment n unless it exists" is the one atomic operation every store offers, and from it alone the
engine gets a total order, a cheap way to find the tail and the detection of a second writer.

**Read more.** [Avro engine: segment](modules/rawdata-client-provider-avro.md#segment),
[Avro engine: tail and the topic writer](modules/rawdata-client-provider-avro.md#tail-and-the-topic-writer).

### The segment header and ranged reads

**What.** Each segment's Avro header carries a summary (its lowest id, the topic's greatest id so far, its count and the
offset of its last block), and readers use it to read segments in ranges, pinned to the object they opened.

**Why.** Segments are large, and a consumer, a seek or `lastMessage` should cost a few small requests, not a download.

**Read more.** [Avro engine: header summary](modules/rawdata-client-provider-avro.md#header-summary),
[Avro engine: reading](modules/rawdata-client-provider-avro.md#reading),
[Avro engine: pinned segment](modules/rawdata-client-provider-avro.md#pinned-segment),
[Avro engine: the segment's Avro file](modules/rawdata-client-provider-avro.md#the-segments-avro-file).

### Crash recovery

**What.** When a writer starts again on the same `local-temp-folder`, its first `producer` of the topic uploads the
windows a crash left, cut back to their complete blocks, only where they belong right after the topic's end, and sets
aside as `*.invalid` any that no longer belong.

**Why.** Consumers must never see a gap, a duplicate or messages out of order, also after a crash.

**Read more.** [Avro engine: recovery after a crash](modules/rawdata-client-provider-avro.md#recovery-after-a-crash).

### Throttling and AIMD

**What.** A topic's uploads run one at a time, in order, and across topics a client adapts how many run at once with
additive increase, multiplicative decrease (AIMD), halving when the store reports a segment upload throttled.

**Why.** The right number of concurrent uploads depends on the bucket and the network, and AIMD finds it without
configuration.

**Read more.**
[Avro engine: upload concurrency (AIMD)](modules/rawdata-client-provider-avro.md#upload-concurrency-aimd),
[gcs: throttling report](modules/rawdata-client-provider-gcs.md#throttling-report),
[s3: throttling feedback](modules/rawdata-client-provider-s3.md#throttling-feedback).

### Checksums

**What.** Every segment upload to GCS and S3 carries the CRC32C of its bytes, so the service refuses bytes damaged on
the way, and the same checksum tells a lost response from another writer.

**Why.** A damaged segment would be a permanent error in an append-only topic, so it is stopped at the door.

**Read more.** [Avro engine: checksum](modules/rawdata-client-provider-avro.md#checksum),
[gcs: the CRC32C upload hash](modules/rawdata-client-provider-gcs.md#the-crc32c-upload-hash),
[s3: telling a lost response from another
writer](modules/rawdata-client-provider-s3.md#telling-a-lost-response-from-another-writer).

## Compatibility

### The TCK

**What.** The TCK (technology compatibility kit, `rawdata-client-tck`) is the provider contract written as abstract
JUnit 6 tests: `RawdataClientContractTest` checks everything an application can see through the API.
A provider's test class extends it and runs every inherited test; a provider is compliant only if it passes them
unchanged ([TCK: compliance means passing unchanged](modules/rawdata-client-tck.md#compliance-means-passing-unchanged)).

**Why.** Providers can be swapped only if they behave the same. One set of tests, run against every provider, is the
proof, and the reason [code tested against one provider holds for another](tutorial.md#step-12-switch-the-store).

**Read more.** [TCK](modules/rawdata-client-tck.md),
[TCK: compliance means passing unchanged](modules/rawdata-client-tck.md#compliance-means-passing-unchanged),
[Building and testing: the contract tests](building-and-testing.md#the-contract-tests-tck).

### JPMS

**What.** Every module is a named JPMS module:

| Module | JPMS name |
|---|---|
| `rawdata-client-api` | `io.descoped.rawdata.api` |
| `rawdata-client-tck` | `io.descoped.rawdata.tck` (open) |
| `rawdata-client-provider-postgres` | `io.descoped.rawdata.provider.postgres` |
| `rawdata-client-provider-avro` | `io.descoped.rawdata.provider.avro` |
| `rawdata-client-provider-filesystem` | `io.descoped.rawdata.provider.filesystem` |
| `rawdata-client-provider-gcs` | `io.descoped.rawdata.provider.gcs` |
| `rawdata-client-provider-s3` | `io.descoped.rawdata.provider.s3` |
| `rawdata-copy-util` | `io.descoped.rawdata.copy` |
| `rawdata-bridge` | `io.descoped.rawdata.bridge` |

What an application module requires, and how it runs on the module path or the class path, is in
[logging and the module path](logging-and-the-module-path.md#the-module-path).

**Why.** Applications choose their own layout. With both `provides` and `META-INF/services`, a provider works either
way. A module whose exported API shows another module's types `requires transitive` it, so an application's
`requires` list stays short: the API brings `io.descoped.service.provider.api`, for its `ProviderException`.

**Read more.** [Logging and the module path](logging-and-the-module-path.md#the-module-path),
[Building and testing: the JPMS smoke test](building-and-testing.md#the-jpms-smoke-test).

### Copying

**What.** `RawdataCopy.copy` copies from a consumer to a producer, keeping ids and order. The copy tool,
`rawdata-copy`, is a command-line program on top of it that copies topics between any two providers and resumes after
the target's last id.

**Why.** Because every provider keeps the same contract and ids are kept, a copy is the way to move a system from one
store or cloud to another. Resuming after the target's last id makes a copy safe to run again, as long as nothing
else writes the target topic.

**Read more.** [API: copying](modules/rawdata-client-api.md#copying), [The copy tool](modules/rawdata-copy-util.md).

## Glossary

| Term | Meaning | More |
|---|---|---|
| AIMD | additive increase, multiplicative decrease: how a client adapts its concurrent uploads | [Throttling and AIMD](#throttling-and-aimd) |
| `AvroRawdataClient` | the Avro engine's client, shared by `filesystem`, `gcs` and `s3` | [Avro engine](modules/rawdata-client-provider-avro.md) |
| `AvroStore` | the backend interface a provider on the Avro engine implements | [Avro engine: the store](modules/rawdata-client-provider-avro.md#the-store-avrostore) |
| block | an Avro block in a window: one per publish call, written to the file before the call returns | [The upload window](#the-upload-window) |
| BOM | `rawdata-client-bom`, which pins the version of every rawdata library module | [BOM](modules/rawdata-client-bom.md) |
| checkpoint | a metadata entry holding the id of the last message a consumer handled | [Metadata](#metadata) |
| client | `RawdataClient`, a connection to one store | [Client](#client) |
| consumer | `RawdataConsumer`, reads one topic from a starting point | [Consumer](#consumer) |
| CRC32C | the checksum every segment upload to GCS and S3 carries | [Checksums](#checksums) |
| cursor | `RawdataCursor`, a provider's starting point for a consumer | [Cursor and seek](#cursor-and-seek) |
| `discard` | the provider that accepts every publish and keeps nothing | [Provider and discovery](#provider-and-discovery) |
| ETag / generation pinning | reads of a segment bound to the object found when it was opened | [The segment header and ranged reads](#the-segment-header-and-ranged-reads) |
| header summary | lowest id, the topic's greatest id so far, count and last block offset in a segment's Avro header | [The segment header and ranged reads](#the-segment-header-and-ranged-reads) |
| id | a message's UUIDv7, ordered by `RawdataIds.ORDER` | [Id and order](#id-and-order) |
| last message | `lastMessage(topic)`, the last message a reader of the whole topic gets | [Last message](#last-message) |
| `local-temp-folder` | the local folder where Avro producers buffer their windows | [The upload window](#the-upload-window) |
| `memory` | the provider that keeps topics in the client's own memory, for tests | [Provider and discovery](#provider-and-discovery) |
| message | `RawdataMessage`, an immutable record of id, position and named bytes | [Message](#message) |
| metadata | a topic's small key-value store | [Metadata](#metadata) |
| ordering group | the name of a sequence written by several threads | [Ordering group and sequence number](#ordering-group-and-sequence-number) |
| `ORDER` | `RawdataIds.ORDER`, the unsigned order of ids | [Id and order](#id-and-order) |
| position | your own identifier of a message | [Position](#position) |
| `MAX_KEY_BYTES` | 127, the longest metadata key, in UTF-8 bytes, in every provider | [Metadata](#metadata) |
| producer | `RawdataProducer`, publishes to one topic | [Producer](#producer) |
| provider | the implementation of the API for one kind of store, chosen by name | [Provider and discovery](#provider-and-discovery) |
| pull | reading only when the caller asks | [Pull reading](#pull-reading) |
| `rawdata.client.provider` | the configuration key that names the provider | [Configuration](#configuration) |
| `RawdataWriterConflictException` | thrown when another process wrote a topic this client writes | [One writer per topic](#one-writer-per-topic) |
| sealed window | a closed window, forced to disk, waiting for its upload | [The upload window](#the-upload-window) |
| seek | `consumer.seek(timestamp)`, moves a consumer to a time | [Cursor and seek](#cursor-and-seek) |
| segment | one uploaded window, a numbered Avro file in the store | [Segments](#segments) |
| sequence number | a message's number in its ordering group, from 1 | [Ordering group and sequence number](#ordering-group-and-sequence-number) |
| tail | a topic's last segment and the topic's greatest id | [Segments](#segments) |
| TCK | the provider contract as abstract JUnit 6 tests | [The TCK](#the-tck) |
| topic | a named, ordered stream of messages with its metadata | [Topic](#topic) |
| upload window | the local file a topic's producers append to before it is uploaded | [The upload window](#the-upload-window) |
| UUIDv7 | a time-ordered UUID, laid out as PostgreSQL 18's `uuidv7()` | [Id and order](#id-and-order) |
| visibility | when a published message can be read; depends on the provider | [Visibility and durability](#visibility-and-durability) |
