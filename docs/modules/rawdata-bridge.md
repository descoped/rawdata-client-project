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

This page is the reference for the process and its protocol. How to use rawdata from each language is in
[Using rawdata from other languages](../languages.md) and the client pages:
[Rust](rawdata-client-rust.md), [Go](rawdata-client-go.md), [Python](rawdata-client-python.md),
[TypeScript](rawdata-client-typescript.md).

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
  lib/                             the API, the Avro engine, the four storage providers, their dependencies, slf4j
  rawdata_bridge.proto             the protocol, for the host's code generator
```

Build it with `./mvnw -pl rawdata-bridge -am package -DskipTests`.

## Running the bridge

A host starts it as:

```sh
java -Xmx1g -XX:+UseSerialGC -jar rawdata-bridge-<version>/rawdata-bridge-<version>.jar
```

and writes requests to its standard input. The bridge needs Java 17 or later. Logs (warnings and errors of the
providers and their libraries) go to standard error; standard output carries the protocol only. With an argument the
jar runs a command instead: `build-runtime` ([below](#a-runtime-of-its-own-build-runtime)) or `check-tls`; an unknown
command exits with status 2.

**Set the heap.** Without `-Xmx` the JVM sizes its heap from the machine's memory and keeps what it takes: in the
measurement below, a bridge that published and read 20 MiB grew to about 430 MiB. With `-Xmx128m -XX:+UseSerialGC` it
stayed at 142 MiB, equally fast. A publish is held in the bridge as its frame and as the messages decoded from it, so
give the heap at least three times the largest publish (`rawdata.limits.max-publish-bytes`, 256 MiB by default, so
about 1 GiB), plus 16 MiB for each consumer that reads. With a smaller limit, such as 16 MiB, 128 MiB is enough.

## How a language client uses the bridge

Each language client is a thin layer over the protocol. It starts one bridge process per client, sends requests on
the bridge's standard input and reads answers from its standard output. The bridge runs the Java `RawdataClient` of
the provider named in the configuration, and that provider reads and writes the store.

```mermaid
flowchart LR
    App["Host application"] -->|"calls"| Lang["Language client<br/>(Rust, Go, Python, TypeScript)"]
    Lang -->|"Request frames on stdin<br/>(length-delimited protobuf)"| Bridge["Bridge process<br/>RawdataBridge"]
    Bridge -->|"Response frames on stdout"| Lang
    Bridge -.->|"logs on stderr"| Lang
    Bridge --> Client["Java RawdataClient"]
    Client --> Provider["Provider<br/>(filesystem, gcs, s3, postgres, memory, discard)"]
    Provider --> Store[("Store")]
```

The life of the process, of a handle and of a call:

```mermaid
sequenceDiagram
    participant A as Host application
    participant L as Language client
    participant B as Bridge process
    participant P as RawdataClient and provider
    A->>L: open a client
    L->>B: start java -jar … (stdin, stdout and stderr as pipes)
    L->>B: Request{id 1, Open{configuration, protocol_version}}
    B->>P: RawdataClient.create(configuration)
    B-->>L: Response{id 1, Opened{protocol_version, bridge_version, providers}}
    A->>L: producer("events")
    L->>B: Request{id 2, OpenProducer{topic}}
    B-->>L: Response{id 2, Handle{7}}
    A->>L: publish(messages)
    L->>B: Request{id 3, Publish{handle 7, messages}}
    B->>P: producer.publish(messages)
    B-->>L: Response{id 3, Ok} or Response{id 3, Error{code, message, topic, id}}
    L-->>A: returns, or raises the language's error for the code
    A->>L: close the producer
    L->>B: Request{id 4, CloseHandle{handle 7}}
    B-->>L: Response{id 4, Ok}
    A->>L: close the client
    L->>B: Request{id 5, Close}
    B->>P: RawdataClient.close()
    B-->>L: Response{id 5, Ok}
    B->>B: exits, status 0
```

- **A call** is one `Request` with an id the client chooses and one of the calls in its `oneof`. The bridge answers
  it with one `Response` carrying the same id: the call's result, or an `Error` with a code
  ([below](#error-codes)).
- **A handle** is a number the bridge gives for an open producer (`OpenProducer`), cursor (`OpenCursor`) or consumer
  (`OpenConsumer`). Later requests name it; `CloseHandle` closes the producer or consumer, or forgets the cursor. A
  request for a handle that is not open is answered `NO_SUCH_HANDLE`. A consumer is read with `Receive`
  ([what a host can rely on](#what-a-host-can-rely-on)).
- **The process** serves one client. The first request is `Open`; the bridge exits after it answers `Close`, or when
  its standard input ends, closing the client either way.

## The protocol

Every request and response is a protobuf message, written length-delimited: a varint byte count, then the message
(protobuf's delimited form, as `writeDelimitedTo` in Java, `encode_length_delimited` in Rust's prost and `protodelim`
in Go). A frame is at most 513 MiB. Generate the host's code from `rawdata_bridge.proto`; the file documents every
call. The Java side reads and writes the wire format with a small codec of its own (no protobuf library at run time);
its tests check it against Google's.

| Request | API call | Answer |
|---|---|---|
| `Open` | `RawdataClient.create(configuration)`, with the protocol version the host speaks | `Opened`: the protocol version, the bridge's version, its providers |
| `Close` | `RawdataClient.close()`, then the bridge exits | `Ok` |
| `OpenProducer` | `producer(topic)` | `Handle` |
| `Publish` | `RawdataProducer.publish(messages)` | `Ok` |
| `OpenCursor` | `cursorOf(topic, id, inclusive)` when `id` is set, otherwise `cursorOf(topic, position, …)` | `Handle` |
| `OpenConsumer` | `consumer(topic, cursor)`; cursor 0 reads from the start of the topic | `Handle` |
| `Receive` | waits for one message, then takes those already there; acknowledges the last batch delivered | `Messages`, with its batch number |
| `Seek` | `RawdataConsumer.seek(timestamp)`; a `Receive` sent before it is answered empty | `Ok` |
| `CloseHandle` | closes a producer or consumer, forgets a cursor | `Ok` |
| `LastMessage` | `lastMessage(topic)` | `Messages` (none or one) |
| `Flush` | Avro providers: uploads the topic's open window and waits; the others answer at once | `Ok` |
| `MetadataKeys`, `MetadataGet`, `MetadataPut`, `MetadataRemove` | `metadata(topic)` | `Keys`, `Value`, `Ok` |

**Versions.** The protocol is version 1. Its fields are only ever added, never renumbered or given another meaning,
so a host built for an older bridge of the same protocol keeps working. A host sends the version it speaks in `Open`
(`protocol_version`; absent means 1), and a bridge that does not speak it answers `UNSUPPORTED`. `Opened` names the
bridge's version and the providers it has; an `Open` for a provider the bridge lacks is answered `INVALID_ARGUMENT`,
naming those it has. A second `Open` is answered `ILLEGAL_STATE`, as is a call that needs the client, such as
`OpenProducer`, sent before `Open`.

**Order.** Responses carry the id of their request and may come in any order, so a host may send the next request
before the last is answered. A request id must be unique among the host's unanswered requests. The `Publish`,
`Receive` and `Seek` requests of one handle run one at a time in the order sent: a producer's messages keep the host's
order, also when it does not wait for each answer. Closing a producer waits behind its publishes; closing a consumer
does not wait, and wakes its receive. `Close` waits, at most a minute, for the requests before it that write (all but
receives), then closes the client; the bridge reads no request after `Close`.

**Malformed requests.** Every request is answered; one whose fields are malformed (an id that is not 16 bytes, a field
of the wrong type, a string field that is not valid UTF-8, as proto3 requires) with `INVALID_ARGUMENT`, and the handle
goes on. A frame that is not a request this bridge knows (a broken frame, a length over 513 MiB, a request with no
call or a call it does not have) ends the bridge with exit status 1, and the host's waiting requests fail.

**Exit status.** 0 after `Close` or the end of standard input; 1 when a frame ended it, or when closing the client at
the end of standard input failed. A failure to close in answer to `Close` is that request's `Error`.

### Error codes

An `Error` carries a code for the Java exception it stands for, its message, and the topic and id where the exception
has them.

| Code | Java exception | Meaning |
|---|---|---|
| `INTERNAL` (0) | anything else | a bug, or a library's failure |
| `INVALID_ARGUMENT` (1) | `IllegalArgumentException`, or a malformed field | a limit or a topic name the API refuses, a provider the bridge lacks |
| `RAWDATA` (2) | `RawdataException` | the store failed, does not exist, or refused the credentials |
| `CLOSED` (3) | `RawdataClosedException` | the client, producer or consumer is closed, or the bridge is closing |
| `WRITER_CONFLICT` (4) | `RawdataWriterConflictException` | another process writes the topic; `topic` is set |
| `DUPLICATE_ID` (5) | `RawdataDuplicateIdException` | the id is taken by another message; `topic` and `id` are set |
| `NO_SUCH_POSITION` (6) | `RawdataNoSuchPositionException` | `OpenCursor` found no such position |
| `NULL_ARGUMENT` (7) | `NullPointerException` | a required field is absent |
| `ILLEGAL_STATE` (8) | `IllegalStateException` | such as a request before `Open` |
| `UNSUPPORTED` (9) | `UnsupportedOperationException` | such as a protocol version the bridge does not speak |
| `NO_SUCH_HANDLE` (10) | | the handle is not open in this bridge |

**Ids** are UUIDv7, 16 bytes big endian. A host orders them as unsigned bytes, as `RawdataIds.ORDER` does, never as
signed numbers. A message published without an id (an empty `id`) gets one from the provider.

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
  message.
- **No message lost by a host that gives up on an answer.** Each non-empty `Messages` answer has a batch number. The
  next `Receive` acknowledges, in `ack`, the last batch the host delivered to its application; until then the bridge
  answers the same messages again, at most `max_messages` of them, under a new batch number (only the last number
  acknowledges). A host whose receive was cancelled or timed out on its side, after the bridge had answered, does not
  acknowledge that batch, and gets its messages again. The read-ahead lives in the bridge, so a host keeps no
  messages of its own.
- **Seek.** A `Seek` drops what the bridge read and the host has not acknowledged. A `Receive` sent before it is
  answered empty, within a quarter of a second if it waits; the next `Receive` reads from the new position.

## Writing a host client

Descoped maintains a client per language in this repository, and each follows these rules:

1. **Start** the bridge as a child process with its standard input and output as pipes, and its standard error read
   into the host's logging. Set the heap ([above](#running-the-bridge)). Send `Open` with `protocol_version` and the
   provider's configuration; refuse to go on if the answer is not `Opened`.
2. **Match answers to requests by id**: they come in any order. A request id is unique among the unanswered requests;
   a counter for the connection gives that.
3. **Keep one `Receive` per consumer at a time**, and acknowledge the batch the application got in the next
   `Receive` of that consumer. Never acknowledge a batch the application did not get.
4. **Never put `local-temp-folder` in a folder that is deleted**: a temporary folder of the host, a container's
   writable layer that is thrown away. It must outlive the bridge, or a crash loses what was published.
5. **One writer per topic.** Two bridges (or a bridge and a Java process) writing the same topic is a writer conflict:
   `WRITER_CONFLICT`.
6. **Close** with `Close` and wait for the bridge to exit; if it has not exited after
   `avro-file.close-timeout-seconds` and a margin, kill it. If the bridge dies, fail every waiting request; restarting
   it is the application's choice, and the new bridge recovers the windows at its first producer of a topic.
7. **Map each `Error` code** to the language's error of the same meaning, keeping the message, topic and id.

Every client's conformance tests run the same scenarios against the bridge of the same commit. The reference flow:
`Open` (the bridge's version and providers), `OpenProducer`, pipelined `Publish` (answered in order), a refused
`Publish` (`INVALID_ARGUMENT`, the producer goes on), `Flush`, metadata put, get, keys and remove, `OpenConsumer`,
`Receive` (ids UUIDv7, in unsigned order), nothing more after them, `LastMessage` (none for an empty topic), closing the
producer, a publish refused as closed, and `Close`. The other scenarios: cursors and seek, 9 MiB messages one at a time
(two would pass 16 MiB), unique ids, a second writer, a crashed bridge losing no publish, refusals that say what to do,
and a cancelled receive losing nothing.

## The `bridge` provider

The Java client of the bridge, a provider like the others:

| Key | Default | Meaning |
|---|---|---|
| `rawdata.client.provider` | | `bridge` |
| `bridge.provider` | (required) | the provider the bridge runs |
| `bridge.command` | this JVM's `java`, with its module path or class path, and the bridge's main class | the command that starts the bridge, its words separated by whitespace |
| `bridge.java-options` | | JVM options before the module path or class path, in the default command |

Every key that does not start with `bridge.` is the bridge's provider's, sent with `Open`. The bridge's standard
error goes to this JVM's. The client keeps no messages of its own: each receive is one `Receive`, acknowledging the
batch the last one delivered, so a receive that is interrupted or cancelled loses nothing; `receive` asks for one
message, so for throughput use `receiveUpTo`, one request per batch. A seek does not wait for a receive: the bridge
answers a waiting one empty within a quarter of a second. `BridgeRawdataClient.flush(topic)` is the `Flush` request;
`bridgeVersion()` and `providers()` give what `Opened` answered. The module exports no package, so these three are
reachable on the class path only.

## A runtime of its own: `build-runtime`

**In short.** The bridge is a Java program, and a Java program runs on a Java runtime, as a JavaScript program runs
on Node.js. Every language client brings one: the Python wheels and the npm runtime packages contain it, and the Rust
and Go clients download it from the GitHub release on first use and check its SHA-256. You install no Java, and most
applications never build a runtime.

Build one yourself when you want to:

- choose the Java it runs on, its vendor, version and security patches (the prebuilt runtimes are the latest Temurin
  17);
- leave out the providers you do not use, and their libraries (an `s3` runtime has no PostgreSQL driver);
- run on a platform with no prebuilt runtime: there is one for `linux-x64`, `linux-arm64`, `macos-arm64` and
  `windows-x64`, and none for Alpine (musl), an Intel Mac or another platform.

A runtime is a folder with a `java` program and only the parts of Java the bridge needs. `jlink`, a tool of the Java
Development Kit (JDK), makes it; the bridge's `build-runtime` command runs `jlink` for you, adds the bridge and the
chosen providers, and checks the result.

### Build one, step by step

1. Install a JDK, version 17 or later. For example:

   <!-- label: macOS, with Homebrew -->
   ```sh
   brew install openjdk@17
   export PATH="$(brew --prefix openjdk@17)/bin:$PATH"
   ```

   <!-- label: Debian 12, Ubuntu 22.04 and 24.04 -->
   ```sh
   sudo apt install openjdk-17-jdk-headless
   ```

   <!-- label: Debian 13, which has no JDK 17 -->
   ```sh
   sudo apt install openjdk-21-jdk-headless
   ```

   <!-- label: Windows -->
   ```powershell
   winget install EclipseAdoptium.Temurin.17.JDK
   ```

   Then `java -version` prints 17 or later; on Windows, in a new PowerShell window, which has the installer's `PATH`.

2. Download the bridge of your client's version from the
   [GitHub releases](https://github.com/descoped/rawdata-client-project/releases) and unpack it:

   ```sh
   curl -fsSLO https://github.com/descoped/rawdata-client-project/releases/download/v<version>/rawdata-bridge-<version>.zip
   unzip rawdata-bridge-<version>.zip
   ```

   <!-- label: Windows -->
   ```powershell
   Invoke-WebRequest https://github.com/descoped/rawdata-client-project/releases/download/v<version>/rawdata-bridge-<version>.zip -OutFile rawdata-bridge.zip
   Expand-Archive rawdata-bridge.zip .
   ```

3. Build the runtime, here with the `s3` provider only (leave out `--providers` for all of them):

   ```sh
   java -jar rawdata-bridge-<version>/rawdata-bridge-<version>.jar build-runtime --providers s3 --output rawdata-runtime
   ```

   It prints `Checked: the bridge <version> starts on it, …` and `Built <folder>: <providers>, <size>`.

4. Point the client at it, in the environment of the application:

   ```sh
   export RAWDATA_BRIDGE_RUNTIME="$PWD/rawdata-runtime"
   ```

   <!-- label: Windows -->
   ```powershell
   $env:RAWDATA_BRIDGE_RUNTIME = "$PWD\rawdata-runtime"
   ```

   Or give the folder in code; each client's page says how.

### Options and what it builds

The command links a Java runtime cut to the JDK modules of the chosen providers, with the bridge's jars for them, in
one folder, the same on macOS, Linux and Windows, with any JDK 17 or later.

| Option | Default | Meaning |
|---|---|---|
| `--providers` | all | the providers, separated by commas: `filesystem`, `gcs`, `s3`, `postgres` (`memory` and `discard` are always there) |
| `--jdk` | the JDK running the command | the JDK to link from, 17 or later: its vendor, version and security patches are the runtime's |
| `--output` | `rawdata-runtime` | the runtime's folder, which must not exist |
| `--target-jmods` | | another platform's JDK's `jmods` folder, of the same Java version: links for that platform, such as Linux for a container built on a Mac |

A JDK below 24 needs its `jmods` folder; from JDK 24, `jlink` can link from the JDK's own runtime image where the
JDK's build allows it (JEP 493). The command links with the JDK's own `jlink`, copies the jars of the chosen providers
(an s3 runtime has no PostgreSQL driver or HikariCP), and checks the runtime by starting the bridge on it; for `gcs`,
`s3` and `postgres` also by `check-tls`, a command of the bridge's jar that sets up TLS and its elliptic-curve key
exchange on the runtime. A runtime for another platform (`--target-jmods`) is not started. A build that fails removes
the folder it made. The folder:

```
rawdata-runtime/
  bin/java, lib/, legal/, release     the linked runtime; legal/ holds the JDK's notices
  bridge/rawdata-bridge.jar           the launcher: a manifest naming the main class and the jars below, relative to it
  bridge/jars/                        the bridge and the jars of the chosen providers, nothing else
  rawdata-runtime.properties          the bridge's version, protocol version, providers and launcher
```

A host starts the bridge on it as `rawdata-runtime/bin/java -Xmx… -XX:+UseSerialGC -jar
rawdata-runtime/bridge/rawdata-bridge.jar`, from any folder: the folder can be moved. Every language client uses the
runtime named by `RAWDATA_BRIDGE_RUNTIME` when no runtime is given in code; its page says where else it looks. In a
container image, download the prebuilt runtime of the image's platform (here `linux-x64`; `linux-arm64` on an arm
host), check it against its SHA-256 and unpack it (Docker's `ADD` does not unpack an archive from a URL):

```dockerfile
ARG RAWDATA=https://github.com/descoped/rawdata-client-project/releases/download/v<version>/rawdata-bridge-runtime-<version>-linux-x64.tar.gz
RUN curl -fsSLO "$RAWDATA" && curl -fsSLO "$RAWDATA.sha256" && sha256sum -c "${RAWDATA##*/}.sha256" \
    && tar -xzf "${RAWDATA##*/}" -C /opt && rm "${RAWDATA##*/}"*
ENV RAWDATA_BRIDGE_RUNTIME=/opt/rawdata-bridge-runtime-<version>-linux-x64
```

**Prebuilt runtimes.** Each GitHub release has `rawdata-bridge-runtime-<version>-<platform>.tar.gz` (`.zip` for
Windows) with its SHA-256, for `linux-x64`, `linux-arm64`, `macos-arm64` and `windows-x64`: every provider, linked by
this command from the latest Temurin 17 ([`runtimes.yml`](../../.github/workflows/runtimes.yml), which also builds
each provider alone on every platform).

**Which modules.** The base, which every runtime has, is the bridge, the API and the Avro engine (the bridge's
`Flush`), with `java.base`, `java.desktop` (Avro's and commons-lang3's `java.beans`), `java.logging`, `java.sql`
(Avro) and `jdk.unsupported`. `gcs` and `s3` add `java.net.http` and `jdk.crypto.ec` (TLS), `s3` also `java.xml`;
`postgres` adds `java.naming`, `java.management`, `java.security.jgss` (GSSAPI login) and `jdk.crypto.ec`.
`jdk.crypto.ec` is left out of a JDK that no longer has it: from JDK 22 the curves are in `java.base`. The jars stay
on the class path: Avro and the PostgreSQL driver are automatic modules, which `jlink` cannot link.
`RuntimeBuilderTest` checks the sets against the bridge's Maven dependencies (each in exactly one set) and against
`jdeps`.

Measured on macOS arm64 (JDK 17, the filesystem provider, a warm disk, 20,000 messages of 1 KiB published in
batches of 100 and received one by one):

| | Size | Start and `Open` | Memory, idle | Publish | Receive |
|---|---|---|---|---|---|
| Full JDK | 304 MB | 83–91 ms | 57 MiB | 210 ms | 90 ms |
| jlink, every provider's modules | 42 MB | 99–108 ms (1.3 s cold) | 55 MiB | 205 ms | 95 ms |
| jlink without `java.desktop` and `java.security.jgss` | 31 MB | | 47 MiB | 204 ms | 90 ms |

The jars add 7.8 MB with every provider. `build-runtime` from the same Homebrew JDK 17: 46 MB for `s3`, 49 MB with
every provider.

## Tests

| Test | What it covers |
|---|---|
| `BridgeMemoryContractTest` | the contract tests through bridge processes running `memory` |
| `BridgeFilesystemContractTest` | the contract tests of the Avro providers through bridge processes running `filesystem`, each client a process of its own |
| `ProtocolTest` | the codec against protobuf-java, the field numbers against `rawdata_bridge.proto`, framing, malformed messages, every error code |
| `RuntimeBuilderTest` | `build-runtime` with the JDK running the tests: a filesystem runtime linked, its jars and no others, the launcher, the properties, the bridge started on it; a runtime for another platform not started; the refusals (an output that exists, no jlink, Java older than 17, no jmods), each leaving no folder, and a build that fails after jlink removing its folder; an s3 runtime passing `check-tls`; the jar names of `dependency:list` (timestamped SNAPSHOTs, classifiers); the bridge's commands; the command line; the provider sets against Maven's dependencies and jdeps |
| `RawdataBridgeTest` | the bridge in this JVM over pipes: requests out of order or for closed handles, a malformed call answered while its handle goes on, a broken frame (exit status 1), `Close` waiting for publishes, the end of the input, `Open`'s protocol version and providers, receives cut at 16 MiB with a message held back and dropped by a seek, a batch answered again until acknowledged and cut to the count asked for, a seek answering a waiting receive, the provider's configuration and start failures |

The bridge processes the tests start get the test JVM's JaCoCo agent, so their coverage counts.

## See also

- [Using rawdata from other languages](../languages.md)
- The clients: [Rust](rawdata-client-rust.md), [Go](rawdata-client-go.md), [Python](rawdata-client-python.md),
  [TypeScript](rawdata-client-typescript.md)
- [rawdata-copy-util](rawdata-copy-util.md), the other program on the GitHub release
