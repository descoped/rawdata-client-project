// Package rawdata is the rawdata client for Go: topics of raw data messages ordered by UUIDv7 id, with binary content
// and per-topic metadata, on S3, Google Cloud Storage, a file system or PostgreSQL.
//
// The client runs the rawdata bridge, a Java process, on a runtime of its own, and talks to it with the bridge's
// protocol through a codec of its own: the package imports only the standard library. The runtime is the one given in
// [Options.Runtime], then RAWDATA_BRIDGE_RUNTIME, then the one in the user's cache, then the prebuilt one of this
// version, downloaded from its GitHub release on first use and checked against the SHA-256 pinned in this package.
//
//	client, err := rawdata.Open(ctx, "filesystem", rawdata.Options{Config: map[string]string{
//		"filesystem.storage-folder": "/var/lib/app/topics",
//		"local-temp-folder":         "/var/lib/app/buffer",
//	}})
//	if err != nil { ... }
//	defer client.Close()
//	producer, err := client.Producer(ctx, "events")
//	err = producer.Publish(ctx, rawdata.Message{Position: "event-1", Data: map[string][]byte{"payload": []byte("hello")}})
//	err = client.Flush(ctx, "events")
//	consumer, err := client.Consumer(ctx, "events", nil)
//	messages, err := consumer.ReceiveUpTo(ctx, 100, 5*time.Second)
//
// A Client and its producers, consumers and metadata are safe for concurrent use. A call whose context ends returns
// the context's error; a receive that returns so commits nothing, and the next receive gets its messages again.
package rawdata
