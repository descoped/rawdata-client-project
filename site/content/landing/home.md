---
title: "Rawdata Client"
description: >-
  A Java library that writes and reads ordered streams of raw data messages through one API, kept in PostgreSQL, a
  local folder, Google Cloud Storage or Amazon S3, with one writer per topic and the same contract in every store.
eyebrow: "Ordered streams of raw data for Java 17, on the store you choose"
headline: "Raw data in order, kept where it is cheap"
subline: >-
  Publish messages to a topic and read them back in order, from the start, after an id, near a time or from the
  end. One API over PostgreSQL, a local folder, Google Cloud Storage and Amazon S3; on a bucket, a topic is one large
  Avro file per upload window, not an object per message.
primary-label: "Get started"
primary-href: "/docs/tutorial/"
secondary-label: "Read the contract"
secondary-href: "/docs/contract/"
---

## The problem

Data collected from other systems has to be kept as it arrived, in the order it arrived, and read again later by
other processes: to build what is derived from it, to replay it after a fix, or to move it somewhere else.

A message broker keeps order, but it is a service to run and pay for around the clock, and keeping data for years is
not what it is made for. Object storage keeps data cheaply for as long as you like, but it has no order, no append and
no notion of a stream; and an object per message costs a request each to write and to read.

## How the rawdata client solves it

A **topic** is a stream of messages, each with a UUIDv7 id, your own position (a key in the source system),
optional ordering fields and named binary content. Your code uses one interface, `RawdataClient`, and configuration
chooses where topics are kept.

On a bucket or a folder, a producer buffers messages on a local disk and uploads them as one Avro file per window,
the topic's next **segment**. Consumers pull: they take one message or a batch, and read segments in ranges. One
process writes a topic; consumers can be anywhere. [Concepts](/docs/concepts/)

## One upload per window, not per message

A window stays open until it is 64 MiB, a minute old, or its producer closes, all configurable. Then it is sealed and
uploaded in the background as the next segment while publishing goes on: one request for thousands of messages. A
consumer reads a segment's header to find its place, and then only the ranges it needs, never the whole file.
[The upload window](/docs/modules/rawdata-client-provider-avro/#upload-window)

## What every store guarantees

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
`RawdataWriterConflictException`, writing nothing. [One writer per topic](/docs/contract/#one-writer-per-topic)

### Unique ids

The same message again is a no-op; a different message with an id already taken is refused with
`RawdataDuplicateIdException`. [Messages](/docs/contract/#messages)

## One API, the store you choose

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

## Write and read your first topic

Create a client from a map, publish, and read. The `memory` provider is in the API module, so this runs with no
store; change the map, and the same code writes to a bucket.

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
