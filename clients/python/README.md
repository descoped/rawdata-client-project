# rawdata-client

The rawdata client for Python: topics of messages ordered by UUIDv7 id, with binary contents and per-topic metadata,
stored in Amazon S3, Google Cloud Storage, a file system or PostgreSQL.

The client runs the Java rawdata client in a bridge process of its own and talks to it over the process's standard
input and output. Every provider behaves as it does in Java: the same contract tests run through the bridge. It has
no dependencies.

```python
from rawdata_client import Client, Message

with Client.open(
    "s3", {"s3.bucket-name": "my-bucket", "s3.region": "eu-north-1", "local-temp-folder": "/var/lib/myapp/rawdata"}
) as client:  # must outlive the process
    with client.producer("events") as producer:
        producer.publish([Message("event-1", {"payload": b"hello"})])
    for message in client.consumer("events").receive_up_to(100, timeout=5):
        print(message.id, message.position)
```

`rawdata_client.aio.AsyncClient` is the asyncio face of the client: no call blocks the event loop or holds a thread
while it waits, every call is cancel-safe (a receive whose task is cancelled loses no message), and deadlines can come
from `asyncio.timeout` and `TaskGroup`. The client runs on Python 3.11 or later, also free-threaded (3.14t).

## The bridge's runtime

The wheels for linux-x64, linux-arm64, macos-arm64 and windows-x64 carry the bridge's Java runtime (about 45 MB), so
no Java installation is needed. The client takes the runtime from, in this order: `Client.open(runtime=...)`, the
environment variable `RAWDATA_BRIDGE_RUNTIME`, then the one in the wheel. To choose the JDK (vendor, version,
security patches) and the providers, build a runtime with any JDK 17 or later and set `RAWDATA_BRIDGE_RUNTIME`:

```sh
java -jar rawdata-bridge-3.2.1/rawdata-bridge-3.2.1.jar build-runtime --providers s3 --output rawdata-runtime
```

## Documentation

https://rdc.descoped.io, and the module page `docs/modules/rawdata-client-python.md` in the repository.
