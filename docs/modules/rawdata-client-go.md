---
title: "rawdata-client for Go"
description: "The Go client: the rawdata client in Go, on the bridge, with the runtime downloaded on first use and checked against its pinned SHA-256."
order: 14
section: "Clients"
---

# rawdata-client for Go

The Go module `github.com/descoped/rawdata-client-project/clients/go/v3` (`clients/go`, package `rawdata`) is the
rawdata client for Go. It starts the [bridge](rawdata-bridge.md) as a child process and talks to it with the bridge's
protocol, through a codec of its own: the package imports **only the standard library** (its tests use Google's
protobuf and protocompile to check the codec).

| | |
|---|---|
| Module | `github.com/descoped/rawdata-client-project/clients/go/v3`, tagged `clients/go/v<version>`, the version of the reactor |
| Go | the two supported releases (`go 1.26` in `go.mod`) |
| Runtime | downloaded on first use for linux-x64, linux-arm64, macos-arm64 and windows-x64 from the GitHub release of its version, checked against the SHA-256 pinned in the module, and kept in the user's cache folder |

## Use

```go
client, err := rawdata.Open(ctx, "filesystem", rawdata.Options{Config: map[string]string{
	"filesystem.storage-folder": "/var/lib/app/topics",
	"local-temp-folder":         "/var/lib/app/buffer",
}})
if err != nil {
	return err
}
defer client.Close()
producer, err := client.Producer(ctx, "events")
err = producer.Publish(ctx, rawdata.Message{Position: "event-1", Data: map[string][]byte{"payload": []byte("hello")}})
err = client.Flush(ctx, "events")
consumer, err := client.Consumer(ctx, "events", nil)
messages, err := consumer.ReceiveUpTo(ctx, 100, 5*time.Second)
```

| Name | What it is |
|---|---|
| `Open(ctx, provider, Options{Config, Runtime, Command, MaxHeap, JavaOptions, Logger})` | starts the bridge and opens its client; `Close` closes it and waits for the bridge |
| `Producer` | `Publish`, `Send` (returns a `Publication` to `Wait` for, any number of times; publishes keep the order they were sent in), `Close` |
| `Consumer` | `Receive`, `ReceiveUpTo` (one request a batch, the fastest), `Seek`, `Close` |
| `Cursor` | `Client.CursorAtID`, `Client.CursorAtPosition`, for `Client.Consumer` |
| `Metadata` | `Keys`, `Get`, `Put`, `Remove` |
| `Message` | `ID` (`*ID`, nil to have the provider give one), `OrderingGroup`, `SequenceNumber`, `Position`, `Data` |
| `ID` | a UUIDv7: `ParseID`, `String`, `Compare` (unsigned, as the Java API orders ids), `TimestampMillis`, `BeginningOf` |
| `*Error`, `Kind` | `Kind` (one for each of the bridge's error codes: `WriterConflict`, `DuplicateID`, `Closed`, `InvalidArgument`, …, and `BridgeEnded`, `RuntimeMissing`, `Protocol`), `Message`, `Topic`, `ID`; `KindOf(err)`, and `errors.Is(err, &rawdata.Error{Kind: rawdata.WriterConflict})` |

Every call takes a `context.Context`, and a call whose context ends returns the context's error at once. No call
blocks on the bridge's input: requests are queued in the order they are sent and written by a goroutine of the
client's own. When 64 MiB of requests wait for the bridge, a call waits for room, in turn with the other calls
waiting, or for its context (a larger publish goes alone, when nothing else waits). Everything is safe for concurrent use. The bridge's log lines go to `Options.Logger` (`slog`).

A producer, consumer or cursor that is garbage-collected is closed in the bridge, unless it was closed. A handle
the bridge opens for a call that gave up (its context ended) is closed when the bridge's answer comes. A client
never closed is closed by the bridge when the process exits.

## The runtime

The client takes the runtime from `Options.Runtime`, then `RAWDATA_BRIDGE_RUNTIME`, then the user's cache folder
(`os.UserCacheDir()/rawdata/<version>/<platform>`), then downloads it, with `Open`'s context. Archives are unpacked through an `os.Root`: no entry is written outside
the runtime's folder, and every link must resolve inside it. A development build (not from a tag) pins no
checksums and downloads nothing. `Options.Command` starts the bridge with any command instead. To choose the JDK and
the providers, build a runtime with [`build-runtime`](rawdata-bridge.md#a-runtime-of-its-own-build-runtime) and set
`RAWDATA_BRIDGE_RUNTIME`.

## What the client relies on

As every client: a publish that returned is written as the provider writes every publish (`local-temp-folder` must
outlive the process); a batch is acknowledged with the next receive only once it was returned, so a receive that
fails, or returns because its context ended, loses nothing; a dead bridge fails every call with `BridgeEnded`, and a
new client on the same `local-temp-folder` recovers the windows; a second writer fails with `WriterConflict`.

## Tests

| Test | What it covers |
|---|---|
| `codec_test.go` | the codec against Google's protobuf and `rawdata_bridge.proto` (compiled at test time with protocompile): messages and requests it reads, responses it writes, the call, result and error numbers; ids; the runtime lookup |
| `connection_test.go` | the connection against a fake bridge (the test binary itself, needing no runtime): a call returns when its context ends while the bridge reads nothing; publishes are written in the order sent and a `Publication` is waited for any number of times; a handle opened for a call that gave up is closed; a producer is closed once, whether closed or collected; `Close` writes what is queued before ending the input; a call after the bridge exited says how it ended (status, signal), also when a write failed first |
| `conformance_test.go` | the client guide's reference flow, cursors and seek, 9 MiB messages one at a time, unique ids, a second writer, a killed bridge and the recovery after it, refusals, concurrent publishes, and a receive whose context ends that loses nothing; on the runtime in `RAWDATA_BRIDGE_RUNTIME` |

`.github/workflows/clients-go.yml` builds the bridge and a filesystem runtime from the same commit, then runs gofmt,
vet, `go fix -diff` (no modernization left undone), staticcheck, govulncheck, `go mod tidy -diff` and the tests with
the race detector on the previous and the current Go release. staticcheck and govulncheck are tools of a module of
their own, `clients/go/tools`, so the client's `go.mod` carries none of their dependencies. Locally:

```sh
./mvnw -pl rawdata-bridge -am package -DskipTests
java -jar rawdata-bridge/target/rawdata-bridge-<version>.jar build-runtime --providers filesystem --output /tmp/rawdata-runtime
cd clients/go && RAWDATA_BRIDGE_RUNTIME=/tmp/rawdata-runtime go test -race ./...
```

## Publishing

`.github/workflows/clients-go-publish.yml`, run by the owner after the GitHub release of a version: from the tag
`v<version>` it sets `Version`, pins the release's runtime checksums, tests, downloads the linux-x64 runtime
through the client into an empty cache (checked against the new checksums, then started), commits that on top of the tag, pushes
the tag `clients/go/v<version>` (and nothing else) and asks the Go module proxy for it. See
[releasing](../../RELEASING.md).
