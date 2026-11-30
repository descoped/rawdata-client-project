---
title: "rawdata-client for Go"
description: "The Go client: the rawdata client in Go, on the bridge, with the runtime downloaded on first use and checked against its pinned SHA-256."
order: 14
section: "Clients"
---

# rawdata-client for Go

The Go module `github.com/descoped/rawdata-client-project/clients/go/v3` (`clients/go`, package `rawdata`) is the
rawdata client for Go: topics of raw data messages ordered by UUIDv7 id, with binary content and per-topic metadata, on
a file system, Google Cloud Storage, S3 or PostgreSQL. It starts the [bridge](rawdata-bridge.md), a Java process, as a
child process and talks to it with the bridge's protocol through a codec of its own. The package imports **only the
standard library**; its tests use Google's protobuf and protocompile to check the codec.

| | |
|---|---|
| Module | `github.com/descoped/rawdata-client-project/clients/go/v3`, tagged `clients/go/v<version>`, the version of the reactor |
| Package | `rawdata` |
| Go | `go 1.26.0` in `go.mod`; CI tests the previous and the current Go release |
| Runtime | the bridge on a Java runtime of its own, downloaded on first use for linux-x64, linux-arm64, macos-arm64 and windows-x64 from the GitHub release of its version, checked against the SHA-256 pinned in the module, and kept in the user's cache folder; no Java to install |
| Providers | `filesystem`, `gcs`, `s3`, `postgres`, `memory`, `discard`: the Java providers, run in the bridge |

## Install

```sh
go get github.com/descoped/rawdata-client-project/clients/go/v3
```

## Quick start

Open a client on the `filesystem` provider, publish a message, make it visible with `Flush`, and read it back:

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
	message := rawdata.Message{Position: "event-1", Data: map[string][]byte{"payload": []byte("hello")}}
	if err := producer.Publish(ctx, message); err != nil {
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

The first `Open` downloads the runtime (see [the runtime](#the-runtime)). `client.Close` closes the client, uploads
what is buffered, and waits for the bridge to exit.

## Concepts

Each concept is the Java API's, through the bridge; [concepts](../concepts.md) explains them in full and
[the contract](../contract.md) states what every provider does.

- **Topic.** An ordered stream of messages with its metadata, named by a string such as `"events"`. A topic exists
  from its first use; an unknown topic is empty. The names allowed are in [the contract](../contract.md#topics).
- **Message.** A `Message`: a `Position` (your own identifier of the message, required), `Data` (named binary
  contents), an `ID`, and optionally an `OrderingGroup` and a `SequenceNumber`. A position, an ordering group and a
  content name with a NUL, or bytes that are not UTF-8, are refused with `InvalidArgument`
  ([messages](../contract.md#messages)).
- **Id.** An `ID` is a UUIDv7, 16 bytes. Leave `Message.ID` nil and the provider gives one, greater than every id in
  the topic. Ids order as unsigned bytes: `ID.Compare`. An id is unique within a topic: the same message under the same
  id again is a no-op, another message under it fails with `DuplicateID`
  ([ids and order](../contract.md#ids-and-order)).
- **Producer.** `Client.Producer(ctx, topic)` writes a topic. `Publish` returns once the provider has written the
  messages; `Send` returns at once with a `Publication` to wait for. A producer's publishes are written in the order
  they are sent.
- **One writer per topic.** Only one process writes a topic; a bridge is a process. Several producers of one client
  may publish to it. Another process that writes the topic makes this one fail with `WriterConflict`
  ([one writer per topic](../concepts.md#one-writer-per-topic)).
- **Consumer.** `Client.Consumer(ctx, topic, cursor)` reads a topic, from its start (`cursor` nil) or from a cursor.
  It is pulled: nothing is read until `Receive` or `ReceiveUpTo` asks ([pull reading](../concepts.md#pull-reading)).
  `Seek` moves it to a time.
- **Cursor.** A place in a topic for `Client.Consumer`: `CursorAtID` (after an id, or at it if `inclusive`) and
  `CursorAtPosition` (a position looked for within a tolerance of a time). `LastMessage` is the topic's last message,
  or nil ([cursor and seek](../concepts.md#cursor-and-seek)).
- **Metadata.** `Client.Metadata(topic)` holds the topic's named binary values, such as a checkpoint: `Keys`, `Get`,
  `Put`, `Remove`. A key is at most 127 bytes in UTF-8 ([metadata](../contract.md#metadata)).
- **Visibility and durability.** A `Publish` that returned survives a crash of the process in `postgres`,
  `filesystem`, `gcs` and `s3`; `memory` loses its topics with its client, and `discard` keeps nothing. `memory` and
  `postgres` make a message visible when `Publish` returns. `filesystem`, `gcs` and `s3`
  write it to an upload window in `local-temp-folder`, and consumers see it once the window is uploaded: after
  `avro-file.max.seconds` (60 by default) or `avro-file.max.bytes`, on `Client.Flush(ctx, topic)`, or when the
  producer or the client closes ([visibility and durability](../concepts.md#visibility-and-durability)).

## How it works

### The bridge, a child process

`Open` starts the bridge as `<runtime>/bin/java -Xmx<MaxHeap> -XX:+UseSerialGC <JavaOptions> -jar
<runtime>/bridge/rawdata-bridge.jar`, with its standard input, output and error as pipes, and sends `Open` with the
provider and its configuration ([`client.go`](../../clients/go/client.go)). One `Client` is one bridge process and
one Java client in it. The protocol, and what the bridge guarantees to every host, are on the bridge's page:
[the protocol](rawdata-bridge.md#the-protocol) and [what a host can rely on](rawdata-bridge.md#what-a-host-can-rely-on).

### The runtime

The client takes the runtime from `Options.Runtime`, then `RAWDATA_BRIDGE_RUNTIME` (`rawdata.RuntimeEnv`), then the
user's cache folder (`os.UserCacheDir()/rawdata/<version>/<platform>`), then downloads it with `Open`'s context
([`runtime.go`](../../clients/go/runtime.go)). A runtime is a folder with `bin/java` (`bin/java.exe` on Windows) and
`bridge/rawdata-bridge.jar`.

The download is `rawdata-bridge-runtime-<version>-<platform>.tar.gz` (`.zip` on Windows) from the GitHub release
`v<version>`, at most 512 MiB. Its SHA-256 must match the one pinned in the module (`checksums.go`, written by the
publish workflow). The archive is unpacked through an `os.Root` into a temporary folder next to the cache folder: no
entry is written outside it, and every link must resolve inside it. The folder is then renamed into place; if another
process put the runtime there first, that one is used. A development build (not from a `clients/go/v<version>` tag) pins
no checksums and downloads nothing.

`Options.Command` starts the bridge with any command instead, and skips the lookup. To choose the JDK and the
providers, build a runtime with [`build-runtime`](rawdata-bridge.md#a-runtime-of-its-own-build-runtime) and set
`RAWDATA_BRIDGE_RUNTIME` or `Options.Runtime`.

### Contexts and goroutines

Every call to the bridge takes a `context.Context`, except `Client.Close`. A call whose context ends returns the
context's error at once ([`connection.go`](../../clients/go/connection.go)). What the bridge was asked to do still
happens:

- a `Publish` or `Publication.Wait` whose context ends after the publish was sent leaves the publish to go on. To
  publish it again safely, give the message an `ID` of your own: the same message under the same id is a no-op,
  while a message without one gets a new id and is written twice;
- a `Send` whose context ends while it waits for room in the queue sends nothing, and its `Wait` returns the
  context's error;
- a producer, consumer or cursor the bridge opens for a call that gave up is closed when the bridge's answer comes;
- an `Open` whose context ends kills the bridge.

No call blocks on the bridge's input. Requests are queued in the order they are sent and written by a goroutine of
the client's own; another goroutine reads the answers, which come in any order and are matched by id, and a third
forwards the bridge's log. `Client`, `Producer`, `Consumer`, `Metadata` and `Publication` are safe for concurrent
use. A consumer's receives run one at a time.

### Back-pressure

At most 64 MiB of requests wait for the bridge's input. A call that finds the queue full waits for room, in turn with
the other calls waiting, or for its context. A request larger than 64 MiB goes alone, when nothing else is queued.
A cleanup of a collected handle never waits.

On the reading side, `ReceiveUpTo` waits at most `timeout` for the first message, then takes those already there, up
to `limit` messages and 16 MiB together, or one larger message. It waits in the bridge in slices of at most a second,
so a receive whose context ends holds the consumer a second at most. A batch is acknowledged with the next receive,
and only once it was returned, so a receive that fails or returns because its context ended loses nothing: the next
receive gets the same messages.

### Closing handles

| Handle | Closed by | Also closed |
|---|---|---|
| `Client` | `Close()`: the bridge closes its client (the Avro providers upload their windows), at most 30 seconds, then exits, at most 30 more, after which it is killed; a second `Close` returns nil | when this process exits: the bridge's input ends, and the bridge closes its client and exits |
| `Producer` | `Close(ctx)`, after its publishes | when garbage-collected |
| `Consumer` | `Close(ctx)` | when garbage-collected |
| `Cursor` | no `Close` | when garbage-collected |
| `Metadata` | holds nothing in the bridge | |

A call on a closed client, producer or consumer fails with `Closed`. A handle collected after the client closed is
not sent to the bridge, which closed it with its client.

### Logging

The bridge's log lines (its standard error) go to `Options.Logger`, by default `slog.Default()` with the attribute
`source=rawdata-bridge`. A line with ` ERROR ` is logged at error level, one with ` WARN ` at warning level, any other
at info level.

## Configuration

`rawdata.Open(ctx, provider, options)` takes the provider's name and `Options`:

| Field | Default | Meaning |
|---|---|---|
| `Config` | none | the provider's keys, as the Java provider reads them, such as `filesystem.storage-folder` or `s3.bucket-name`; `rawdata.client.provider` is set from `provider` |
| `Runtime` | `RAWDATA_BRIDGE_RUNTIME`, the cached runtime, or a download | the runtime folder |
| `Command` | nil | the whole command that starts the bridge, instead of a runtime; `Runtime`, `MaxHeap` and `JavaOptions` are then not used |
| `MaxHeap` | `1g` | the bridge's largest heap, as `-Xmx` takes it: at least three times the largest publish ([setting the heap](rawdata-bridge.md#running-the-bridge)) |
| `JavaOptions` | none | more options of the JVM, after `-Xmx` and `-XX:+UseSerialGC` |
| `Logger` | `slog.Default().With("source", "rawdata-bridge")` | takes the bridge's log lines |

The keys of each provider, with their defaults, are on its page:
[filesystem](rawdata-client-provider-filesystem.md#configuration), [gcs](rawdata-client-provider-gcs.md#configuration),
[s3](rawdata-client-provider-s3.md#configuration), [postgres](rawdata-client-provider-postgres.md#configuration), the
upload window's in [the Avro engine](rawdata-client-provider-avro.md#configuration), and the limits in
[the API](rawdata-client-api.md#configuration). `memory` and `discard` need none.

After `Open`, `Client.BridgeVersion` is the bridge's version and `Client.Providers` the providers it has.

## Errors

Every error of the package is an `*rawdata.Error`, with a `Kind`, a `Message`, and the `Topic` and `ID` where the
bridge names them ([`errors.go`](../../clients/go/errors.go)). Its text is `rawdata: <kind>: <message>`, with the
kind in words, such as `rawdata: writer conflict: …`. Test for a kind with
`errors.Is(err, &rawdata.Error{Kind: rawdata.WriterConflict})`, which matches any error of that kind, or with
`rawdata.KindOf(err)`, or take the error with `errors.As`. A call whose context ended returns the context's error
instead, and `Client.Close` returns `context.DeadlineExceeded` when the bridge does not answer its close within 30
seconds.

| Kind | Raised by | What to do |
|---|---|---|
| `Internal` | a failure of the bridge itself, or an error code this client does not know | read the bridge's log |
| `InvalidArgument` | a refusal of the API: a limit, a topic name, a NUL, bytes that are not UTF-8; at `Open`, a configuration the provider refuses or a provider the bridge lacks (the message names those it has); `ParseID` of a malformed id | fix the argument or the configuration |
| `Store` | the store failed, does not exist, or refused the credentials | fix the store or its credentials |
| `Closed` | a call on a closed client, producer or consumer | open a new one |
| `WriterConflict` | another process wrote the topic; `Topic` is set | stop the second writer (below) |
| `DuplicateID` | another message of the topic has the id; `Topic` and `ID` are set | give another id, or none |
| `NoSuchPosition` | `CursorAtPosition` found no such position within the tolerance | widen the tolerance, or check the position |
| `NullArgument` | a required argument is absent | give it |
| `IllegalState` | a call the client's state does not allow | read the message |
| `Unsupported` | a call the provider does not support; at `Open`, a bridge that speaks another protocol version | at `Open`, use a runtime of the client's version |
| `NoSuchHandle` | a producer, consumer or cursor not open in the bridge | open it again |
| `BridgeEnded` | the bridge process ended, and every call after it; `Client.Close` when the bridge exited with a status other than 0 or was killed | open a new client (below) |
| `RuntimeMissing` | `Open`: no runtime found, downloaded or checked, or the bridge did not start | below |
| `Protocol` | the bridge answered something this client does not understand | use a runtime of the client's version |

## Failure modes and troubleshooting

| Symptom | Cause | What to do |
|---|---|---|
| `RuntimeMissing`: `… is no bridge runtime: it has no bin/java and bridge/rawdata-bridge.jar` | `Options.Runtime` or `RAWDATA_BRIDGE_RUNTIME` names a folder that is not a runtime | point it at a folder made by `build-runtime` or unpacked from a release |
| `RuntimeMissing`: `No prebuilt bridge runtime for <os>/<arch>` | no prebuilt runtime for the platform, such as darwin/amd64 | build one with `build-runtime` and set `RAWDATA_BRIDGE_RUNTIME` |
| `RuntimeMissing`: `… pins no runtime checksum for <platform> (a development build)` | the module is not from a tag | set `RAWDATA_BRIDGE_RUNTIME` |
| `RuntimeMissing`: `Downloading <url>: …` | no network, or the release cannot be reached | set `RAWDATA_BRIDGE_RUNTIME` to a runtime on the machine |
| `RuntimeMissing`: `<url> has the SHA-256 …, not the … pinned` | the archive is not the one released | do not use it |
| `RuntimeMissing`: `The bridge did not start` | the command in `Options.Command`, or the runtime's `bin/java`, cannot be run | fix the command or the runtime |
| `InvalidArgument` at `Open`, naming the providers the bridge has | the runtime was built without the provider | build a runtime with it (`--providers`) |
| `BridgeEnded`: `The bridge ended with status <n>` or `by signal …` | the bridge process ended: it crashed or was killed | read its log lines; open a new client. In `filesystem`, `gcs` and `s3`, a new client on the same `local-temp-folder` uploads the windows the old one left, at its first `Producer` of the topic |
| `WriterConflict` from `Publish`, `Flush` or `Close` | another process wrote the topic | stop the second writer; a client opened after it stopped starts from the topic's end ([one writer per topic](../contract.md#one-writer-per-topic)) |
| A consumer receives nothing right after `Publish` | `filesystem`, `gcs` and `s3` hold messages in the upload window | call `Client.Flush`, close the producer, or wait `avro-file.max.seconds` |
| `Send` or `Publish` waits | 64 MiB of requests wait for the bridge | let the bridge catch up; give the call a context with a deadline |

The provider's own failures are on its page:
[filesystem](rawdata-client-provider-filesystem.md#failure-modes-and-troubleshooting),
[the Avro engine](rawdata-client-provider-avro.md#failures), and [troubleshooting](../troubleshooting.md).

## Testing

### How the client is tested

The tests need no Java build of their own: the conformance tests run on the runtime in `RAWDATA_BRIDGE_RUNTIME`, and
are skipped without it.

| Test | What it covers |
|---|---|
| `codec_test.go` | the codec against Google's protobuf and `rawdata_bridge.proto` (compiled at test time with protocompile): messages and requests it reads, responses it writes, the call, result and error numbers; ids; the runtime lookup; archives unpacked only inside their folder; the pinned runtime downloaded and started (only with `RAWDATA_CHECK_DOWNLOAD`, in the publish workflow) |
| `connection_test.go` | the connection against a fake bridge (the test binary itself, needing no runtime): a call returns when its context ends while the bridge reads nothing; publishes are written in the order sent and a `Publication` is waited for any number of times; a handle opened for a call that gave up is closed; a producer is closed once, whether closed or collected; `Close` writes what is queued before ending the input; a call after the bridge exited says how it ended (its exit status), also when a write failed first |
| `conformance_test.go` | the scenario every language client runs, on the `filesystem` provider: the reference flow, cursors and seek, 9 MiB messages one at a time, unique ids, a second writer, a killed bridge and the recovery after it, refusals, concurrent publishes on `memory`, and a receive whose context ends that loses nothing |

`.github/workflows/clients-go.yml` builds the bridge and a filesystem runtime from the same commit, then runs gofmt,
vet, `go fix -diff` (no modernization left undone), staticcheck, govulncheck, `go mod tidy -diff` and the tests with
the race detector on the previous and the current Go release. staticcheck and govulncheck are tools of a module of
their own, `clients/go/tools`, so the client's `go.mod` carries none of their dependencies. Locally:

```sh
./mvnw -pl rawdata-bridge -am package -DskipTests
java -jar rawdata-bridge/target/rawdata-bridge-<version>.jar build-runtime \
  --providers filesystem --output /tmp/rawdata-runtime
cd clients/go && RAWDATA_BRIDGE_RUNTIME=/tmp/rawdata-runtime go test -race ./...
```

### Testing your code

Open a client on the `memory` provider: it needs no configuration, keeps its topics in the bridge's memory until the
client closes, makes a message visible when `Publish` returns, and never reports `WriterConflict`
([memory](rawdata-client-api.md#memory)). The test still needs a runtime: the download, the cache or
`RAWDATA_BRIDGE_RUNTIME`.

```go
func TestOrdersAreRead(t *testing.T) {
	ctx := context.Background()
	client, err := rawdata.Open(ctx, "memory", rawdata.Options{MaxHeap: "64m"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = client.Close() })
	producer, err := client.Producer(ctx, "orders")
	if err != nil {
		t.Fatal(err)
	}
	if err := producer.Publish(ctx, rawdata.Message{Position: "order-1"}); err != nil {
		t.Fatal(err)
	}
	consumer, err := client.Consumer(ctx, "orders", nil)
	if err != nil {
		t.Fatal(err)
	}
	m, err := consumer.Receive(ctx, time.Second)
	if err != nil || m == nil || m.Position != "order-1" {
		t.Fatal(m, err)
	}
}
```

To test against files, open `filesystem` with folders from `t.TempDir()` and call `Client.Flush` before reading, as
`conformance_test.go` does.

## Reference

| Name | What it is |
|---|---|
| `Open(ctx, provider string, options Options) (*Client, error)` | starts the bridge and opens its client |
| `Options` | `Config`, `Runtime`, `Command`, `MaxHeap`, `JavaOptions`, `Logger` ([configuration](#configuration)) |
| `Client` | `BridgeVersion`, `Providers`; `Producer(ctx, topic)`, `Consumer(ctx, topic, cursor)`, `CursorAtID(ctx, topic, id, inclusive)`, `CursorAtPosition(ctx, topic, position, inclusive, approxTimestampMillis, tolerance)`, `LastMessage(ctx, topic) (*Message, error)`, `Flush(ctx, topic)`, `Metadata(topic) *Metadata`, `Close() error` |
| `Producer` | `Topic`; `Publish(ctx, messages ...Message) error`, `Send(ctx, messages ...Message) *Publication`, `Close(ctx)` |
| `Publication` | `Wait(ctx) error`, any number of times, from any goroutine |
| `Consumer` | `Topic`; `Receive(ctx, timeout) (*Message, error)` (nil if none came), `ReceiveUpTo(ctx, limit, timeout) ([]Message, error)`, `Seek(ctx, timestampMillis)` (Unix milliseconds), `Close(ctx)` |
| `Cursor` | a place in a topic, for `Client.Consumer` |
| `Metadata` | `Topic`; `Keys(ctx) ([]string, error)`, `Get(ctx, key) ([]byte, bool, error)`, `Put(ctx, key, value)`, `Remove(ctx, key)` |
| `Message` | `ID *ID` (nil to have the provider give one), `OrderingGroup *string`, `SequenceNumber int64`, `Position string`, `Data map[string][]byte` |
| `ID` | `[16]byte`, a UUIDv7: `ParseID(text)`, `String()` (hyphenated, lowercase), `Compare(other)` (unsigned, as the Java API's `RawdataIds.ORDER`), `TimestampMillis()`, `BeginningOf(timestampMillis)` (the lowest id of a millisecond) |
| `Error`, `Kind` | `Kind`, `Message`, `Topic`, `ID`; `KindOf(err) (Kind, bool)`; the kinds under [errors](#errors) |
| `Version` | the module's version, which is the bridge's and its runtime's |
| `ProtocolVersion` | the version of the bridge protocol the client speaks: 1 |
| `RuntimeEnv` | `"RAWDATA_BRIDGE_RUNTIME"` |

## Publishing

`.github/workflows/clients-go-publish.yml`, run by the owner after the GitHub release of a version: from the tag
`v<version>` it sets `Version`, pins the release's runtime checksums, tests, downloads the linux-x64 runtime
through the client into an empty cache (checked against the new checksums, then started), commits that on top of the
tag, pushes the tag `clients/go/v<version>` (and nothing else) and asks the Go module proxy for it. See
[releasing](../../RELEASING.md).

## See also

- [rawdata-bridge](rawdata-bridge.md): the protocol, `build-runtime`, and what every host can rely on.
- [Concepts](../concepts.md) and [the contract](../contract.md).
- The clients for [Rust](rawdata-client-rust.md), [Python](rawdata-client-python.md) and
  [TypeScript](rawdata-client-typescript.md).
