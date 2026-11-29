---
title: "rawdata-bridge"
description: "The bridge: the rawdata client for Rust, Go, Python and TypeScript, as a process of its own on standard input and output."
order: 10
section: "Tools"
---

# rawdata-bridge: the client for other languages

`rawdata-bridge` runs a rawdata client in a process of its own, for an application written in another language: Rust,
Go, Python, TypeScript. The application (the host) starts the bridge as a child process and talks to it over the
child's standard input and output, with the protocol in
[`rawdata_bridge.proto`](../../rawdata-bridge/src/main/proto/rawdata_bridge.proto). The bridge is the same library a
Java application uses, with every provider, so a host gets the same behaviour: the contract tests run through the
bridge unchanged.

A Java application has no reason to use the bridge. The module's `bridge` provider is the bridge's client in Java,
written so that the contract tests run through it.

## Coordinates and distribution

| | |
|---|---|
| groupId | `io.descoped.rawdata` |
| artifactId | `rawdata-bridge` |
| JPMS module | `io.descoped.rawdata.bridge` (exports nothing; provides the `bridge` provider) |
| Main class | `io.descoped.rawdata.bridge.RawdataBridge` |
| Distributed as | `rawdata-bridge-<version>.zip` on the GitHub release |

Like the copy tool, the bridge is a program: it is **not** published to Maven Central and **not** in
`rawdata-client-bom`. The zip holds one folder:

```
rawdata-bridge-<version>/
  rawdata-bridge-<version>.jar     the bridge; its manifest names the main class and every jar in lib/
  lib/                             the API, all four storage providers, their dependencies, slf4j
  rawdata_bridge.proto             the protocol, for the host's code generator
```

Build it with `./mvnw -pl rawdata-bridge -am package -DskipTests`.

## Running the bridge

A host starts it as:

```sh
java -Xmx1g -XX:+UseSerialGC -jar rawdata-bridge-<version>/rawdata-bridge-<version>.jar
```

and writes requests to its standard input. The bridge needs Java 17 or later. Logs (warnings and errors of the
providers and their libraries) go to standard error; standard output carries the protocol only.

**Set the heap.** Without `-Xmx` the JVM sizes its heap from the machine's memory and keeps what it takes: in the
measurement below, a bridge that published and read 20 MiB grew to about 430 MiB. With `-Xmx128m -XX:+UseSerialGC` it
stayed at 142 MiB, equally fast. A publish is held in the bridge as its frame and as the messages decoded from it, so
give the heap at least three times the largest publish (`rawdata.limits.max-publish-bytes`, 256 MiB by default, so
about 1 GiB), plus 16 MiB for each consumer that reads. With a smaller limit, such as 16 MiB, 128 MiB is enough.

## The protocol

Every request and response is a protobuf message, written length-delimited: a varint byte count, then the message
(protobuf's delimited form, as `writeDelimitedTo` in Java, `encode_length_delimited` in Rust's prost and `protodelim`
in Go). Generate the host's code from `rawdata_bridge.proto`; the file documents every call. The Java side reads and
writes the wire format with a small codec of its own (no protobuf library at run time); its tests check it against
Google's.

| Request | API call | Answer |
|---|---|---|
| `Open` | `RawdataClient.create(configuration)` | `Ok` |
| `Close` | `RawdataClient.close()`, then the bridge exits | `Ok` |
| `OpenProducer` | `producer(topic)` | `Handle` |
| `Publish` | `RawdataProducer.publish(messages)` | `Ok` |
| `OpenCursor` | `cursorOf(topic, id, inclusive)` or `cursorOf(topic, position, …)` | `Handle` |
| `OpenConsumer` | `consumer(topic, cursor)` | `Handle` |
| `Receive` | waits for one message, then takes those already there | `Messages` |
| `Seek` | `RawdataConsumer.seek(timestamp)` | `Ok` |
| `CloseHandle` | closes a producer or consumer, forgets a cursor | `Ok` |
| `LastMessage` | `lastMessage(topic)` | `Messages` (none or one) |
| `Flush` | Avro providers: uploads the topic's open window and waits | `Ok` |
| `MetadataKeys`, `MetadataGet`, `MetadataPut`, `MetadataRemove` | `metadata(topic)` | `Keys`, `Value`, `Ok` |

Responses carry the id of their request and may come in any order, so a host may send the next request before the
last is answered. The `Publish`, `Receive` and `Seek` requests of one handle run one at a time in the order sent: a
producer's messages keep the host's order, also when it does not wait for each answer. Closing a producer waits
behind its publishes; closing a consumer does not wait, and wakes its receive. `Close` waits, at most a minute, for
the requests before it that write (all but receives), then closes the client.

Every request is answered; one whose fields are malformed (an id that is not 16 bytes, a field of the wrong type)
with `INVALID_ARGUMENT`, and the handle goes on. A frame that is not a request at all ends the bridge with exit
status 1, and the host's waiting requests fail.

**Failures** come as an `Error` with a code for each exception of the API (`WRITER_CONFLICT`, `DUPLICATE_ID`,
`CLOSED`, `NO_SUCH_POSITION`, `INVALID_ARGUMENT` for a limit or a topic name the API refuses, `RAWDATA` for a store
that failed or does not exist…), its message, and the topic and id where the exception has them.

**Ids** are UUIDv7, 16 bytes big endian. A host orders them as unsigned bytes, as `RawdataIds.ORDER` does, never as
signed numbers. A message published without an id gets one from the provider.

## What a host can rely on

- **Durability.** A `Publish` is answered once the provider has written it as it writes every publish: the Avro
  providers write it to the upload window's file in `local-temp-folder`, which survives a crash of the bridge.
  `local-temp-folder` must outlive the bridge, as it must outlive any process: a host never gives it a folder it
  deletes.
- **Shutdown.** When the host sends `Close`, or exits (the bridge's standard input ends), the bridge closes its
  client, which closes the Avro providers' windows and uploads them (waiting at most
  `avro-file.close-timeout-seconds`), then exits. A host that crashes therefore still gets its windows uploaded.
- **One writer.** Only one process writes a topic; a bridge is a process, and every provider finds another writer as
  it does for any process. A restarted bridge recovers the windows its predecessor left, at its first producer of the
  topic.
- **Pull.** A consumer reads only when the host sends `Receive`. One `Receive` waits at most `timeout_millis` for the
  first message, then takes the messages already there, up to `max_messages` and 16 MiB. A message that would carry
  the answer past 16 MiB is held back for the next `Receive`, so an answer is never larger than 16 MiB or its one
  message, and a frame never larger than 513 MiB.

## The `bridge` provider

The Java client of the bridge, a provider like the others:

| Key | Default | Meaning |
|---|---|---|
| `rawdata.client.provider` | | `bridge` |
| `bridge.provider` | (required) | the provider the bridge runs |
| `bridge.command` | this JVM's `java`, its class path and the main class | the command that starts the bridge, its words separated by whitespace |
| `bridge.java-options` | | JVM options before the class path, in the default command |

Every other key is the bridge's provider's, sent with `Open`. It asks the bridge for up to 256 messages at a time and
keeps them until they are received; a request waits in the bridge at most a second, so a seek waits at most that long
behind a receive. Messages the bridge read before a seek are dropped, as a seek drops what any consumer has read
ahead. `BridgeRawdataClient.flush(topic)` is the `Flush` request.

## A runtime of its own (jlink)

A host can ship the bridge with a Java runtime cut to the modules it needs, made with `jlink` from a JDK 17:

```sh
jlink --add-modules java.base,java.desktop,java.management,java.naming,java.net.http,java.security.jgss,java.sql,java.xml,jdk.crypto.ec,jdk.unsupported \
      --strip-debug --no-header-files --no-man-pages --compress=2 --output rawdata-bridge-runtime
```

`jdeps` names these modules for the bridge and its libraries. `java.desktop` is there for Avro's and commons-lang3's
`java.beans`, and `java.security.jgss` for the PostgreSQL driver's GSSAPI login. The jars stay on the class path
beside the runtime: Avro and the PostgreSQL driver are automatic modules, which `jlink` cannot link.

Measured on macOS arm64 (JDK 17, the filesystem provider, a warm disk, 20,000 messages of 1 KiB published in
batches of 100 and received one by one):

| | Size | Start and `Open` | Memory, idle | Publish | Receive |
|---|---|---|---|---|---|
| Full JDK | 304 MB | 83–91 ms | 57 MiB | 210 ms | 90 ms |
| jlink, the modules above | 42 MB | 99–108 ms (1.3 s cold) | 55 MiB | 205 ms | 95 ms |
| jlink without `java.desktop` and `java.security.jgss` | 31 MB | | 47 MiB | 204 ms | 90 ms |

The jars add 7.8 MB. The smaller runtime ran this filesystem round trip, but Avro's reflection and the PostgreSQL
driver's GSSAPI login were not run on it; use the full module list unless you test the smaller one with your
providers.

## Tests

| Test | What it covers |
|---|---|
| `BridgeMemoryContractTest` | the contract tests through bridge processes running `memory` |
| `BridgeFilesystemContractTest` | the contract tests of the Avro providers through bridge processes running `filesystem`, each client a process of its own |
| `ProtocolTest` | the codec against protobuf-java, the field numbers against `rawdata_bridge.proto`, framing, malformed messages, every error code |
| `RawdataBridgeTest` | the bridge in this JVM over pipes: requests out of order or for closed handles, a malformed call answered while its handle goes on, a broken frame (exit status 1), `Close` waiting for publishes, the end of the input, receives cut at 16 MiB with a message held back and dropped by a seek, the provider's configuration and start failures |

The bridge processes the tests start get the test JVM's JaCoCo agent, so their coverage counts.
