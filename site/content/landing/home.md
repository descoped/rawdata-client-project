---
title: "Rawdata Client"
description: >-
  Ordered event streams on object storage: an append-only log of events with their data and per-topic metadata, kept
  in Amazon S3, Google Cloud Storage, a local folder or PostgreSQL, for Java 17, Rust, Python, TypeScript and Go.
eyebrow: "An append-only log for Java 17, Rust, Python, TypeScript and Go"
headline: "Ordered event streams on object storage"
subline: >-
  A topic is an append-only log of events. Each event carries its data as named binary parts, and the topic keeps
  metadata entries beside them. One process writes a topic; consumers read it in order from anywhere: from the start,
  after an id, near a time or from the end. Kept in a bucket, a local folder or PostgreSQL.
primary-label: "Get started"
primary-href: "/docs/tutorial/"
secondary-label: "Read the contract"
secondary-href: "/docs/contract/"
---

## Publish and read in order

Open a client from a map, publish events to a topic, and read them back. Each event gets a UUIDv7 id, which orders
the topic, and carries your own position, a key from the source system. The `memory` provider is in the API module,
so this runs with no store; change the map, and the same code writes to a bucket. [Concepts](/docs/concepts/)

<!-- label: Publish a message and read it back -->
```java
try (RawdataClient client = RawdataClient.create(Map.of(RawdataClient.PROVIDER_KEY, "memory"))) {
    try (RawdataProducer producer = client.producer("invoices")) {
        producer.publish(RawdataMessage.builder()
                .position("invoice-1001")
                .put("document", "{\"amount\": 42}".getBytes(StandardCharsets.UTF_8))
                .build());
    }
    try (RawdataConsumer consumer = client.consumer("invoices")) {
        for (RawdataMessage message : consumer.receiveUpTo(100, Duration.ofSeconds(1))) {
            System.out.println(message.id() + " " + message.position());
        }
    }
}
```

## How a topic is kept

On a bucket or a folder, a producer buffers events on a local disk and uploads them as one Avro file per window,
the topic's next **segment**. A window stays open until it is 64 MiB, a minute old, or its producer closes, all
configurable; then it is sealed and uploaded in the background while publishing goes on: one request for thousands
of events, not one per event. A consumer reads a segment's header to find its place, then only the ranges it needs.
[The upload window](/docs/modules/rawdata-client-provider-avro/#upload-window)

## Guarantees

The same contract in every provider, checked by the same tests, so a store can be swapped without changing a line
of code. [The contract](/docs/contract/)

### Durable when publish returns

A publish that returned survives a crash of the process. On a bucket, each call is written to the window's file
before it returns, and a restarted writer uploads what it left. [Visibility and durability](/docs/concepts/#visibility-and-durability)

### In order, from anywhere

Ids are UUIDv7, ordered as PostgreSQL orders `uuid`. Start a consumer at the beginning, after an id, at a position
near a time, or ask for the last message. [Ids and order](/docs/contract/#ids-and-order)

### One writer, checked

A topic has one writing process. A second one is detected, in every provider, and fails with
`RawdataWriterConflictException`;
nothing it writes reaches the store. [One writer per topic](/docs/contract/#one-writer-per-topic)

### Unique ids

The same message again is a no-op; a different message with an id already taken is refused with
`RawdataDuplicateIdException`. [Messages](/docs/contract/#messages)

## Where topics live

The provider is a runtime dependency named by `rawdata.client.provider` and found by the service loader. Code
depends on the API alone. [Providers at a glance](/docs/#modules)

### PostgreSQL 18

Each topic in tables of its own, numbered by a registry; a message is visible when `publish` returns, and waiting
consumers are woken at once. [postgres](/docs/modules/rawdata-client-provider-postgres/)

### A local folder

Avro segments in a folder, each created only if its number is free. For a single machine, development and tests.
[filesystem](/docs/modules/rawdata-client-provider-filesystem/)

### Google Cloud Storage

Avro segments in a bucket over GCS's JSON API on the JDK's HTTP client, with a CRC32C on every upload. No Google
libraries. [gcs](/docs/modules/rawdata-client-provider-gcs/)

### Amazon S3

Avro segments in a bucket over S3's REST API on the JDK's HTTP clients, each put with `If-None-Match: *` and a
CRC32C, and AWS's credential and region chains. No AWS SDK. [s3](/docs/modules/rawdata-client-provider-s3/)

## Every language

Java uses the library directly. Rust, Python, TypeScript and Go use it through the **bridge**: the client starts a
Java process of its own, on a runtime that needs no Java installation, and talks to it over standard input and
output. Every provider and the whole contract are the same as in Java. [Other languages](/docs/languages/)

### Rust

`cargo add rawdata-client`. Blocking calls, and an async API on Tokio with the `tokio` feature; the runtime is
downloaded on first use and checked against its pinned SHA-256.
[Rust](/docs/modules/rawdata-client-rust/)

### Python

`pip install rawdata-client`. Blocking calls, and asyncio in `rawdata_client.aio`; the wheel carries the runtime.
No dependencies.
[Python](/docs/modules/rawdata-client-python/)

### TypeScript

`npm install @descoped/rawdata-client`. Promises on Node.js; npm installs the runtime for your platform. No dependencies.
[TypeScript](/docs/modules/rawdata-client-typescript/)

### Go

`go get github.com/descoped/rawdata-client-project/clients/go/v3`. The standard library only; the runtime is
downloaded on first use and checked against its pinned SHA-256. [Go](/docs/modules/rawdata-client-go/)

## What it is for

Keeping events as they arrived, in the order they arrived, for as long as you need them, at the price of object
storage: to build what is derived from them, to replay them after a fix, or to move them to another store or cloud.

## What it is not

Not a broker. Nothing is pushed: consumers pull, by one event or a batch. One process writes a topic, and a second
writer is refused. There are no consumer groups or subscriptions; a consumer keeps its own place, for example in the
topic's metadata.

## Copy between stores and clouds

`rawdata-copy` copies topics from one provider to another, between folders, databases, buckets and clouds. It
resumes after the target's last id, so a copy stopped halfway goes on where it was.
[The copy tool](/docs/modules/rawdata-copy-util/)

<!-- label: Copy two topics, the second under a new name -->
```sh
java -jar rawdata-copy-<version>/rawdata-copy-util-<version>.jar \
    --config copy.properties orders events:events-2026
```

## Add it to your project

Import the BOM, compile against the API, and add the provider you use at runtime. The modules take their version
from the BOM, whose import and current version are in [the tutorial](/docs/tutorial/#step-1-create-the-project).

<!-- label: pom.xml -->
```xml
<dependency>
    <groupId>io.descoped.rawdata</groupId>
    <artifactId>rawdata-client-api</artifactId>
</dependency>
<dependency>
    <groupId>io.descoped.rawdata</groupId>
    <artifactId>rawdata-client-provider-s3</artifactId>
    <scope>runtime</scope>
</dependency>
```

## Learn how it works

The documentation goes from your first topic to how each store keeps a topic in order with one writer.
[The documentation](/docs/)

### Tutorial and concepts

From nothing to a producer and a consumer on a real store, step by step, and every idea the API rests on.
[Tutorial](/docs/tutorial/) · [Concepts](/docs/concepts/)

### The contract and architecture

What every provider guarantees, and how each keeps it: segments, the writer's checks, recovery after a crash.
[The contract](/docs/contract/) · [Architecture](/docs/architecture/)

### The modules

One page per module, with its configuration, failure modes, testing and reference.
[Modules](/docs/#modules)
