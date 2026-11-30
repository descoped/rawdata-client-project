# rawdata-client

The rawdata client for Rust: topics of messages ordered by UUIDv7 id, with binary contents and per-topic metadata,
stored in Amazon S3, Google Cloud Storage, a file system or PostgreSQL.

The client runs the Java rawdata client in a bridge process of its own and talks to it over the process's standard
input and output. Every provider behaves as it does in Java: the same contract tests run through the bridge.

```rust
use rawdata_client::{Client, Message};
use std::time::Duration;

let client = Client::builder()
    .provider("s3")
    .config("s3.bucket-name", "my-bucket")
    .config("s3.region", "eu-north-1")
    .config("local-temp-folder", "/var/lib/myapp/rawdata") // must outlive the process
    .open()?;
let producer = client.producer("events")?;
producer.publish(&[Message::new("event-1").with_data("payload", b"hello".to_vec())])?;
client.flush("events")?; // a message is visible once its upload window is uploaded

let consumer = client.consumer("events", None)?;
let messages = consumer.receive_up_to(100, Duration::from_secs(5))?;
client.close()?;
```

## The bridge's runtime

The bridge runs on a Java runtime of its own, about 45 MB, which no Java installation is needed for. The client
takes it from, in this order:

1. `ClientBuilder::runtime(folder)`;
2. the environment variable `RAWDATA_BRIDGE_RUNTIME`;
3. the cache, `~/.cache/rawdata/<version>/<platform>`;
4. with the default feature `download`, a download of this version's prebuilt runtime from the GitHub release,
   checked against the SHA-256 pinned in the crate (linux-x64, linux-arm64, macos-arm64, windows-x64).

In production, put the runtime in the image and set `RAWDATA_BRIDGE_RUNTIME`, so nothing is downloaded when the
application starts:

```dockerfile
ARG RAWDATA=https://github.com/descoped/rawdata-client-project/releases/download/v3.2.0/rawdata-bridge-runtime-3.2.0-linux-x64.tar.gz
RUN curl -fsSLO "$RAWDATA" && curl -fsSLO "$RAWDATA.sha256" && sha256sum -c "${RAWDATA##*/}.sha256" \
    && tar -xzf "${RAWDATA##*/}" -C /opt && rm "${RAWDATA##*/}"*
ENV RAWDATA_BRIDGE_RUNTIME=/opt/rawdata-bridge-runtime-3.2.0-linux-x64
```

(`linux-arm64` on an arm host.)

To choose the JDK (vendor, version, security patches) and the providers, build the runtime yourself with any JDK 17
or later:

```sh
java -jar rawdata-bridge-3.2.0/rawdata-bridge-3.2.0.jar build-runtime --providers s3 --output rawdata-runtime
```

## Features

- `download` (default): download the prebuilt runtime on first use.
- `tokio`: `AsyncClient`, an async API on tokio. Its calls await their turn and their answer without holding a
  thread, and every future is cancel-safe: a receive whose future is dropped loses no message, and a producer,
  consumer or cursor opened for a dropped call is closed.

## Documentation

https://rdc.descoped.io, and the module page `docs/modules/rawdata-client-rust.md` in the repository.
