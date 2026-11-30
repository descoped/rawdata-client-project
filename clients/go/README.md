# rawdata for Go

The rawdata client for Go: topics of raw data messages ordered by UUIDv7 id, with binary content and per-topic
metadata, on S3, Google Cloud Storage, a file system or PostgreSQL.

```sh
go get github.com/descoped/rawdata-client-project/clients/go/v3
```

The client runs the [rawdata bridge](https://rdc.descoped.io/docs/modules/rawdata-bridge/), a Java process, on a runtime of
its own, downloaded on first use for linux-x64, linux-arm64, macos-arm64 and windows-x64 from the GitHub release of
this version and checked against the SHA-256 pinned in the module. No Java to install. The package imports only the
standard library.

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

To choose the JDK and the providers, build a runtime with the bridge's `build-runtime` and set
`RAWDATA_BRIDGE_RUNTIME` to it. The documentation: https://rdc.descoped.io/docs/modules/rawdata-client-go/
