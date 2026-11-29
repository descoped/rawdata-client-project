# rawdata-client-provider-s3

The `s3` provider keeps topics as Avro files in an Amazon S3 bucket. It is the Avro engine
([`rawdata-client-provider-avro`](rawdata-client-provider-avro.md)) on a bucket, through the AWS SDK for Java 2. Use
it when your raw data should live in S3, or in an S3-compatible store, and you want the SDK's usual credentials and
region handling.

| | |
|---|---|
| Maven | `io.descoped.rawdata:rawdata-client-provider-s3`, version managed by `rawdata-client-bom` |
| JPMS module | `io.descoped.rawdata.provider.s3` (exports nothing; found through the service loader) |
| Provider name | `s3` (the value of `rawdata.client.provider`) |
| Depends on | the Avro engine and the AWS SDK's `s3` on the JDK's `java.net.http`, and at run time `sts`, `sso`, `ssooidc` and `url-connection-client` for the SDK's credential providers |

## Quick start

1. Import the BOM and add the provider:

   ```xml
   <dependencyManagement>
       <dependencies>
           <dependency>
               <groupId>io.descoped.rawdata</groupId>
               <artifactId>rawdata-client-bom</artifactId>
               <version>3.0.1</version>
               <type>pom</type>
               <scope>import</scope>
           </dependency>
       </dependencies>
   </dependencyManagement>

   <dependencies>
       <dependency>
           <groupId>io.descoped.rawdata</groupId>
           <artifactId>rawdata-client-provider-s3</artifactId>
       </dependency>
   </dependencies>
   ```

2. Make sure the AWS SDK can find credentials, for example `AWS_PROFILE=my-profile` (after `aws sso login` for an
   SSO profile), or run on AWS with a role.

3. Create a client, publish and read:

   ```java
   Map<String, String> configuration = Map.of(
           RawdataClient.PROVIDER_KEY, "s3",                    // "rawdata.client.provider"
           "s3.bucket-name", "my-rawdata-bucket",
           "s3.region", "eu-north-1",
           "s3.prefix", "rawdata/",
           "local-temp-folder", "/var/lib/my-app/rawdata-buffer");

   try (RawdataClient client = RawdataClient.create(configuration)) {
       try (RawdataProducer producer = client.producer("orders")) {
           producer.publish(RawdataMessage.builder()
                   .position("order-1")
                   .put("payload", "{\"amount\":42}".getBytes(StandardCharsets.UTF_8))
                   .build());
       } // closing the producer uploads its window to S3

       try (RawdataConsumer consumer = client.consumer("orders")) {
           RawdataMessage message = consumer.receive(5, TimeUnit.SECONDS); // null if none arrived in time
           System.out.println(message.position() + " " + message.id());
       }
   }
   ```

The bucket must exist; the provider never creates one. After the run the bucket holds
`rawdata/orders/segments/0000000000000000000.avro`.

## Concepts

The concepts every provider shares (topics, messages, ids, positions, cursors, metadata) are in
[concepts](../concepts.md). The Avro engine's concepts (segments, upload windows, recovery) are in
[the Avro engine](rawdata-client-provider-avro.md). This section covers what `s3` adds.

### A topic is objects under a prefix

A topic is a set of objects whose keys start with `<prefix><topic>/`:

```
s3://<bucket>/<prefix><topic>/segments/0000000000000000000.avro    segment 0, content type avro/binary
s3://<bucket>/<prefix><topic>/segments/0000000000000000001.avro    segment 1
s3://<bucket>/<prefix><topic>/metadata/k<hex of the key>           one metadata entry, application/octet-stream
```

- A **segment** is one Avro file: the messages of one upload window. Segments are numbered 0, 1, 2 and so on, in 19
  digits, so the keys sort in segment order. There are never gaps.
- A **metadata entry** is one object. Its name is `k` followed by the key's UTF-8 bytes in lowercase hexadecimal, so
  any key is a safe object name. The entry `checkpoint` is the object `metadata/k636865636b706f696e74`.
- The **prefix** (`s3.prefix`) is a folder for all topics, so one bucket can hold several applications' data. It must
  not start with `/`; a `/` is added at the end if missing (`folder` becomes `folder/`).

The layout is the same as in `gcs`, so the [copy tool](rawdata-copy-util.md) and the engine treat both alike.

### The conditional put: how one writer is guaranteed

A segment is uploaded in one `PutObject` with the header `If-None-Match: *`. S3 then creates the object only if no
object has that key. This is the property the Avro engine needs from a store: a segment is created once, whole, and
readers see all of it or none of it.

It is also how another writer is detected. Only one process may write a topic (see
[one writer per topic](../contract.md#one-writer-per-topic)). The writer uploads the segment after the last one it
knows. If that key is taken by someone else's bytes, another process wrote the topic, and the publish fails with
`RawdataWriterConflictException`.

### Telling a lost response from another writer

The SDK retries a put whose response did not arrive. If the first attempt did succeed, the retry finds its own
object and S3 answers 412 Precondition Failed. The store must not mistake that for another writer, so it checks what
the key holds:

1. a `HeadObject` with checksum mode on gives the object's size and CRC32C;
2. if either differs from the bytes the store tried to put, it is another writer's segment (one HEAD, no download);
3. if both match, the store reads the object in 8 MiB ranges pinned to the ETag the HEAD saw (`If-Match`) and
   compares each byte for byte, so the segment is never held whole in memory next to the window.

Only identical bytes count as "created". No other writer's file can be identical, because every Avro file carries a
random 16-byte sync marker.

### Integrity: CRC32C on every segment

Every segment put carries its CRC32C in `x-amz-checksum-crc32c`. S3 computes its own checksum of what it received
and refuses the put if they differ, so bytes damaged on the way are never stored. The SDK then retries.

### Reads are pinned to one object version: ETag pinning

A segment can be up to `avro-file.max.bytes` (64 MiB by default), so consumers read it in byte ranges. When the
engine opens a segment, the store sends one `HeadObject` and remembers the object's size and ETag. Every range is
then a `GetObject` with `Range: bytes=a-b` and `If-Match: <ETag>`.

The engine never replaces a segment, so in normal use the ETag never changes. If someone replaces or deletes the
object by hand while it is open, the next range fails with `IOException` ("is no longer the object that was opened")
instead of returning bytes from two different files.

### Throttling feedback

S3 answers an overloaded prefix with 503 `SlowDown`. The SDK retries such responses by itself, but the engine also
needs to know, so it can run fewer uploads at once. `S3Throttling` tells the engine of each attempt of a **segment
put** (a `PutObject` with `If-None-Match: *`) that, also when a retry then saves the put, as gcs does:

- got a 503 or a 429 (it sees each response as an SDK execution interceptor), or
- hit its attempt timeout (it reads each attempt's error type as the put's metric publisher, which only segment puts
  carry), when the put ends, whether a retry saved it or not. The HTTP client's response timeout is a minute longer
  than the attempt timeout of the largest segment (`avro-file.max.bytes` plus `rawdata.limits.max-publish-bytes`, at
  1 MiB a second), so a stalled put always ends this way.

Reads and metadata writes are not reported: they say nothing about the bucket's upload capacity. The engine halves
its upload concurrency on a report, at most once a second, and grows it again after uploads succeed (AIMD, see
[the Avro engine](rawdata-client-provider-avro.md)).

### A missing bucket is an error, never an empty topic

S3 answers a `HeadObject` for a missing object and for a missing bucket with the same bodyless 404. A wrong bucket
name could therefore look like an empty topic. The first time the store sees a 404 on a HEAD, it lists the prefix
once (`ListObjectsV2`, one key). For a missing bucket S3 answers `NoSuchBucket`, and the call fails. Once the bucket
has been seen, the store does not check again. A `GetObject` tells the two apart by itself (`NoSuchKey` reads as
missing, `NoSuchBucket` fails).

This is the contract's rule: a store that does not exist fails with `RawdataException`, it never reads as empty.

### Metadata entries are plain puts

A metadata write is an ordinary `PutObject`, which S3 applies atomically. The last write wins, and a retry is
harmless. A remove is a `DeleteObject`.

### The HTTP client: JDK only

The provider gives the SDK an HTTP client of its own, `S3Http`, on the JDK's `java.net.http.HttpClient`, the client
gcs uses, for every request it makes. The SDK's own credential providers (web identity and assume-role through STS,
SSO) build their clients themselves and find an HTTP client by the service loader: for them the module brings the
SDK's `url-connection-client` at run time, on the JDK's `HttpURLConnection`. The SDK's other HTTP clients (Apache,
Apache 5, Netty and the CRT) are excluded from the dependencies and banned by the Maven Enforcer, so they never reach
your application through this module.

**HTTP versions.** `s3.http.version` chooses `http-1-1` (the default), `http-2`, or `http-3` on a Java 26 or later
runtime, with the same values and checks as `gcs.http.version`. The client asks for that version and the store
answers with the highest it speaks. **AWS S3 speaks HTTP/1.1 only** (checked 2026-11-29 for `s3.amazonaws.com` and
`s3.eu-north-1.amazonaws.com`: offered HTTP/2, they choose HTTP/1.1, and they advertise no HTTP/3), so against AWS
every version runs on HTTP/1.1. The setting matters for an S3-compatible store that speaks HTTP/2; the tests run the
store contract over HTTP/2 against SeaweedFS. Over plain `http://`, the JDK asks for HTTP/2 by an upgrade that a
store may ignore. On Java 17, `http-2` needs 17.0.17 or later and is refused on an older update: before it, the JDK's
client waited until its timeout on a put refused without `100 Continue` (JDK-8286171), which is how a taken segment
number is answered.

`s3.http.connections` sets how many JDK clients the provider keeps and uses in turn: 8 by default for `http-2`, else
1, at most 64. For HTTP/1.1 one client is enough, as it opens a connection per concurrent request from its own pool
(the JDK keeps at most `jdk.httpclient.connectionPoolSize` idle ones, unlimited by default). For HTTP/2 and HTTP/3
the JDK keeps one connection per host and client, and each client adds one.

**Proxies.** The clients follow the JVM's proxy settings (`https.proxyHost`, `https.proxyPort`, `http.proxyHost`,
`http.nonProxyHosts` and the rest), which the JDK's client takes from `ProxySelector.getDefault()` by itself. A proxy
that asks for credentials is not supported: the client is given no `Authenticator`, because with one the JDK turns a
401 without `WWW-Authenticate` into an `IOException`.

**Requests.** A body is sent with its length, never chunked by HTTP, as S3 refuses a put without one; a body without
a length is refused before it is sent. The SDK's own `aws-chunked` encoding of a body with its checksum is sent as it
is. `Expect: 100-continue`, which the SDK asks for on puts, is honoured, so a put refused for a taken segment number
(412) is answered before its body is sent. The JDK's client waits for the `100` with no fallback, where
`HttpURLConnection` sends the body after a few seconds: a store or proxy that ignores `Expect` would hold every put
until its attempt timeout, which counts as throttling. AWS S3, S3Mock and SeaweedFS answer it.

**Timeouts and retries.** A connection must open within 10 s. A request must have its response's headers, counted
from its start and so sending its body included, within a minute more than the largest segment's attempt timeout (see [throttling feedback](#throttling-feedback)). The JDK's
client has no read timeout, but every read takes its whole body inside the SDK's call, so the SDK's attempt timeout
aborts a body that stalls: an attempt may take 60 s, and a segment put as long as its bytes need at 1 MiB/s (64 s for
a 64 MiB window, 1024 s for 1 GiB), and a timed-out segment put is reported as throttling. The SDK's standard retry
strategy (throttling, 5xx and I/O errors) runs with gcs's backoff: 200 ms doubling to 5 s, half jitter, and as many
attempts as fit the retry budget (`retry.max-seconds`, 60: 16 attempts). The SDK's own circuit breaker, a token bucket
that stops retries for the whole client after about 100 failed attempts without a word, is turned off; the engine's
[circuit breaker](rawdata-client-provider-avro.md#failures) holds uploads back instead, the same in every provider.

### Upload concurrency, measured

The engine runs up to `avro-file.upload.max-concurrency` uploads of a client at once (16), starting at 4 and growing
while uploads succeed. Measured with `S3TransportBenchmarkTest` against a bucket in eu-north-1: 8 MiB segments,
4 times as many as run at once, each setting three times, interleaved; upload throughput as the mean (range), and
64 KiB range reads by the same client while the uploads run:

| Uploads at once | From a client in Norway (32 segments) | Read p95 | From inside eu-north-1 (Fargate, 4 vCPU) | Read p95 |
|---|---|---|---|---|
| 4 | 31 MiB/s (29–34) | 43 ms | 252 MiB/s (238–266) | 130 ms |
| 8 | 44 MiB/s (40–46) | 43 ms | 450 MiB/s (433–483) | 199 ms |
| 16 (the default) | 59 MiB/s (57–60) | 43 ms | 522 MiB/s (480–573) | 302 ms |
| 32 | 71 MiB/s or more (69–72) | 45–113 ms | 789 MiB/s (691–920) | 631 ms |

S3 throttled none of these uploads. Throughput grows with every step, within the region about half again from 16 to
32, but a client's own reads wait longer while its uploads run, and each upload holds its window on the heap, so 32
at once holds twice the memory (2 GiB at the default 64 MiB windows). From the client in Norway, 32 at once ran as a
single wave, so its figure is a lower bound. One at a time, a lookup (`HeadObject`) took 23 ms from Norway and 14 ms
within the region, a small upload 42 and 34 ms.

The default stays 16. Raise `avro-file.upload.max-concurrency` where uploads must go faster, the heap holds the
windows, and reads during uploads may wait longer.

### Credentials and region come from the SDK

With the default `s3.credentials=default`, the provider uses the SDK's `DefaultCredentialsProvider`, which looks in
order at:

1. environment variables (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`);
2. Java system properties (`aws.accessKeyId`, `aws.secretAccessKey`, `aws.sessionToken`);
3. web identity (EKS IRSA or another OIDC provider: `AWS_WEB_IDENTITY_TOKEN_FILE` and `AWS_ROLE_ARN`);
4. the profile in `AWS_PROFILE` (or `default`) in `~/.aws/credentials` and `~/.aws/config`, including SSO and role
   profiles;
5. container credentials (ECS, EKS Pod Identity);
6. the EC2 instance metadata service.

The STS, SSO and SSO OIDC modules come with the provider at run time, so web identity and SSO profiles work without
adding anything. Credentials are resolved on the first request, not when the client is created.

Without `s3.region`, the SDK's region chain decides: `AWS_REGION`, the profile's `region`, then the instance metadata.
The region is resolved when the client is created, so a missing region fails `RawdataClient.create`.

Other kinds: `profile` (a named profile, `s3.profile`), `static` (`s3.access-key-id` and `s3.secret-access-key`, for
an emulator or a store with fixed keys) and `anonymous` (unsigned requests, for a public bucket or an emulator). The
credentials provider is closed with the client.

### Bucket names with dots: path style

S3 has two URL styles:

- virtual-hosted: `https://my-bucket.s3.eu-north-1.amazonaws.com/key`, the default;
- path style: `https://s3.eu-north-1.amazonaws.com/my-bucket/key`.

AWS's TLS certificate covers one name level below `s3.<region>.amazonaws.com`, so a virtual-hosted request to
`my.bucket` fails the TLS check. The provider therefore uses path style for a bucket name with a dot and
virtual-hosted otherwise, unless `s3.path-style-access` says otherwise. S3-compatible stores and emulators often need
`s3.path-style-access=true`.

### Server-side encryption

S3 encrypts every object at rest with the bucket's default encryption. Set `s3.sse` to ask for a specific kind on
every put, segment and metadata alike:

- `AES256`: S3-managed keys (SSE-S3);
- `aws:kms`: AWS KMS (SSE-KMS), with the account's default key, or the key in `s3.sse-kms-key-id` (a key id, ARN or
  `alias/...`).

`s3.sse-kms-key-id` without `s3.sse=aws:kms` is refused. Reads need nothing extra: S3 decrypts for any caller allowed
to use the key.

## How it works

The engine does the buffering, ordering and recovery; the store does the S3 calls. A publish appends to the topic's
open window on local disk. When the window closes (by age, size or a producer's close), the engine seals it and uploads
it in the background as the topic's next segment. **A message is visible to consumers, and durable in S3, once its
window is uploaded**, not when `publish` returns. Details of the window are in
[the Avro engine](rawdata-client-provider-avro.md).

### Uploading a segment

```mermaid
sequenceDiagram
    participant E as Avro engine
    participant St as S3AvroStore
    participant S3
    E->>St: create(topic, n, bytes)
    loop on 409, at most 10 more times, waiting 50 ms doubling to 1 s with jitter
        St->>S3: PutObject segments/n.avro, If-None-Match: *, x-amz-checksum-crc32c
        alt 200 OK
            S3-->>St: created
            St-->>E: true
        else 412 Precondition Failed (key taken)
            St->>S3: HeadObject (checksum mode)
            alt size and CRC32C match
                St->>S3: GetObject
                St-->>E: true if the bytes are identical (a retry of our own put)
            else they differ
                St-->>E: false: another writer
            end
        else 409 Conflict (another conditional put on the key in flight)
            St->>St: wait, then ask again
        end
    end
    Note over E: false fails the writer with RawdataWriterConflictException
```

- **200**: the segment exists, whole. Consumers can see it from now on.
- **412**: the key was taken. Either our own earlier attempt (counts as created) or another process (the engine
  fails the topic's writer with `RawdataWriterConflictException`).
- **409** (`ConditionalRequestConflict`): two conditional puts on the same key were in flight at once. The store waits
  a random time between half and all of 50 ms, 100 ms, 200 ms and so on, capped at 1 s, and puts again to learn who
  won. After the first put and ten more it gives up with `IOException`.
- Anything else, after the SDK's retries, is an `IOException`. The engine's circuit breaker counts it; the sealed
  window stays on disk and is uploaded again once a trial succeeds.

The engine runs a topic's uploads one at a time, in segment order, so segments are never created out of order.

### Reading

- `exists(topic, n)` and `open(topic, n)` are a `HeadObject` on the segment key. `open` keeps the size and ETag.
- Ranges of an opened segment are `GetObject` with `Range` and `If-Match`.
- A consumer that has read everything waits and looks for the next segment at most every
  `s3.listing.min-interval-seconds` seconds (default 1). Each look is a HEAD on the next segment's key, so a waiting
  consumer costs about one request a second.
- Metadata keys are a `ListObjectsV2` of `<prefix><topic>/metadata/` (paginated); values are `GetObject`.

### Requests and permissions

| Operation | S3 request | IAM permission |
|---|---|---|
| upload a segment | `PutObject` with `If-None-Match: *` | `s3:PutObject` |
| check a taken key | `HeadObject`, then maybe `GetObject` | `s3:GetObject` |
| find, open, read a segment | `HeadObject`, ranged `GetObject` with `If-Match` | `s3:GetObject` |
| check the bucket after a 404 | `ListObjectsV2` of the prefix, one key | `s3:ListBucket` |
| list metadata keys | `ListObjectsV2` of the topic's `metadata/` | `s3:ListBucket` |
| read, write, remove metadata | `GetObject`, `PutObject`, `DeleteObject` | `s3:GetObject`, `s3:PutObject`, `s3:DeleteObject` |

**Every role needs `s3:ListBucket` on the bucket**, readers too: without it, S3 answers a HEAD or GET of a key that
does not exist with 403 `AccessDenied`, not 404, so a consumer waiting for the next segment, `exists`, and a read of a
missing metadata entry fail instead of finding nothing.

With a customer-managed KMS key the role also needs `kms:Encrypt`, `kms:Decrypt` and `kms:GenerateDataKey` on it.

## Configuration

Keys are passed in the map given to `RawdataClient.create`. String values are trimmed; a blank value counts as
missing.

| Key | Default | Meaning |
|---|---|---|
| `rawdata.client.provider` | | `s3` |
| `s3.bucket-name` | | Required. The bucket; it must exist. |
| `s3.prefix` | none | A folder in the bucket for the topics, for example `rawdata/`. Must not start with `/`; `/` is added at the end. At most 659 bytes in UTF-8 with that `/`. |
| `s3.region` | the SDK's region chain | The bucket's region, for example `eu-north-1`. |
| `s3.credentials` | `default` | `default`, `profile`, `static` or `anonymous` (exact, lowercase). |
| `s3.profile` | | Required for `profile`: the profile in `~/.aws/config` and `~/.aws/credentials`. |
| `s3.access-key-id` | | Required for `static`. |
| `s3.secret-access-key` | | Required for `static`. |
| `s3.endpoint` | AWS's | Another endpoint URI with a scheme and a host, for an S3-compatible store or an emulator, for example `http://localhost:9090`; another value is refused, naming the key. The store must honour `If-None-Match: *` on `PutObject`: one that ignores it overwrites another writer's segment instead of refusing it, and the one-writer check cannot work. |
| `s3.path-style-access` | `true` if the bucket name has a dot, else `false` | `true` or `false` (exact): path-style requests. |
| `s3.sse` | the bucket's default encryption | `AES256` or `aws:kms` (exact), asked for on every put. |
| `s3.sse-kms-key-id` | the account's default KMS key | The KMS key for `aws:kms`; refused with any other `s3.sse`. |
| `s3.listing.min-interval-seconds` | `1` | How often a waiting consumer looks for new segments, in whole seconds; `0` looks as often as a receive asks (but at most every 10 ms). |
| `s3.http.version` | `http-1-1` | `http-1-1`, `http-2`, or `http-3` (Java 26 and later); AWS S3 answers in HTTP/1.1 whatever is asked. See [the HTTP client](#the-http-client-jdk-only). |
| `s3.http.connections` | `8` with `http-2`, else `1` | How many HTTP clients the provider keeps, used in turn, each with a connection of its own for HTTP/2 and HTTP/3; 1 to 64. |
| `local-temp-folder` | | Required. Where producers buffer windows: a local disk, one folder per process. |
| `avro-file.max.seconds` | `60` | The longest a window stays open. |
| `avro-file.max.bytes` | `67108864` (64 MiB) | The size at which a window closes; at most 1 GiB. |
| `avro-file.sync.interval` | `524288` (512 KiB) | The block size Avro's buffer is sized for; every publish call ends its own block, written to the file; the file is forced to disk every this many bytes. |
| `avro-file.max.pending-uploads` | `4` | Sealed windows of a topic that may wait for upload before `publish` waits. |
| `avro-file.close-timeout-seconds` | `30` | The longest `close()` waits for the uploads. |
| `avro-file.upload.max-concurrency` | `16` | The most uploads of a client at once, across its topics. Over HTTP/1.1 each runs on a connection of its own. |
| `avro-file.upload.circuit-breaker.failures` | `3` | Uploads in a row that must fail, each after the SDK's retries, before the client's circuit breaker opens. |
| `avro-file.upload.circuit-breaker.open-seconds` | `30` | How long an open breaker holds every upload back before it tries one again. |
| `retry.max-seconds` | `60` | The retry budget of a request: as many attempts as fit, with waits between them that add up to at most this. |

Numbers are strict: `60`, not `60s`. A default covers a missing key, never a malformed value, and every error is an
`IllegalArgumentException` that names the key. The window keys are explained in
[the Avro engine](rawdata-client-provider-avro.md).

### Limits

- **Object keys** are at most 1024 bytes in S3. A metadata entry's object key is `<prefix><topic>/metadata/k` plus
  twice the key's UTF-8 length. **The prefix** is at most 659 bytes, so that a metadata key of 127 bytes
  (`RawdataMetadataClient.MAX_KEY_BYTES`, the limit in every provider) always fits, even with a 100-character topic.
- **Memory**: each running upload holds its window in memory, once (the SDK reads the engine's array, never a copy),
  so uploads can take up to `avro-file.upload.max-concurrency` × `avro-file.max.bytes` of heap, 1 GiB at the
  defaults.

### Examples

An S3-compatible store or an emulator:

```java
Map<String, String> configuration = Map.of(
        "rawdata.client.provider", "s3",
        "s3.bucket-name", "rawdata",
        "s3.region", "us-east-1",
        "s3.endpoint", "http://localhost:9090",
        "s3.path-style-access", "true",
        "s3.credentials", "static",
        "s3.access-key-id", "test",
        "s3.secret-access-key", "test",
        "local-temp-folder", "/tmp/rawdata-buffer");
```

Encryption with a customer-managed KMS key:

```java
configuration.put("s3.sse", "aws:kms");
configuration.put("s3.sse-kms-key-id", "alias/rawdata");
```

## Failure modes and troubleshooting

| Symptom | Cause | What to do |
|---|---|---|
| `IllegalArgumentException: Provider 's3' is missing configuration: [s3.bucket-name, local-temp-folder]` | a required key is missing (the list names the missing ones) | set it |
| `IllegalArgumentException: Missing configuration 's3.bucket-name'` (or `local-temp-folder`, `s3.profile`, `s3.access-key-id`, `s3.secret-access-key`) | a required key is blank, or a key the chosen `s3.credentials` needs is missing | set it |
| `IllegalArgumentException` naming `s3.credentials`, `s3.path-style-access`, `s3.sse`, `s3.http.version` or `s3.http.connections` | a value outside the allowed set; they are case-sensitive | use exactly the values in the table |
| `IllegalArgumentException`: `s3.http.version` is `http-3`, which needs … Java 26 or later | HTTP/3 on an older runtime | run on Java 26 or later, or use `http-1-1` |
| `IllegalArgumentException`: `s3.http.version` is `http-2`, which needs Java 17.0.17 or later | HTTP/2 on a Java 17 update with JDK-8286171 | update the runtime, or use `http-1-1` |
| `RawdataException: Starting the s3 client failed … Unable to load region` from `RawdataClient.create` | no `s3.region`, and the SDK's region chain found nothing | set `s3.region` or `AWS_REGION` |
| `Unable to load credentials from any of the providers in the chain` on the first call | the default chain found nothing | set `AWS_PROFILE` (and `aws sso login`), the `AWS_*` variables, or use a role |
| a `RawdataException` whose cause is `NoSuchBucket` | the bucket name is wrong, or the bucket is in another account | fix `s3.bucket-name`; the provider never creates a bucket |
| `AccessDenied` | the role lacks a permission in the table above, or the KMS key's | grant it |
| a TLS error with a bucket name with dots | `s3.path-style-access=false` forces virtual-hosted HTTPS | leave the key out |
| `RawdataWriterConflictException` on publish | another process wrote the topic since this client last wrote it | stop the other writer; a new client starts from the topic's end |
| "The store is unavailable: uploads of topic … are held back by the circuit breaker" on publish, flush or a producer's close | segment puts failed for the whole retry budget (or after ten 409s) three times in a row | fix the cause; the same client uploads the waiting windows once a trial succeeds, and publishes work again |
| a read fails with "is no longer the object that was opened" | a segment object was replaced or deleted by hand | do not change segment objects; the engine never does |
| messages are not visible right after `publish` | they become visible when their window is uploaded | close the producer, wait up to `avro-file.max.seconds`, or lower it |
| `IllegalArgumentException` on a metadata key | the key is over 127 bytes, the limit in every provider | use a shorter key |
| uploads slow down under load | S3 throttles (503 `SlowDown`) and the engine lowers its concurrency | expected; spread topics or raise S3's capacity for the prefix |

A failed S3 call reaches the application as a `RawdataException` (unchecked) whose cause is the store's
`IOException`; that in turn wraps the SDK's exception, so the S3 error code is in the cause chain.

## Testing

### How the module is tested

All tests are JUnit 6 and run on the class path (Testcontainers' dependencies are automatic modules with split
packages); the JPMS smoke test (`src/it/jpms/run.sh`) covers the module path against S3Mock.

| Test | What it checks |
|---|---|
| `S3ContractTest` | the provider contract (`RawdataClientContractTest`, through `AvroClientContractTest`) against [S3Mock](https://github.com/adobe/S3Mock) (`adobe/s3mock`) in Docker |
| `S3StoreContractTest` | the Avro store contract (`AvroStoreContractTest`) for `S3AvroStore` on the provider's own S3 client, including a missing bucket |
| `S3Http2StoreContractTest` | the same store contract over HTTP/2 on two connections, against [SeaweedFS](https://github.com/seaweedfs/seaweedfs) (`chrislusf/seaweedfs`) over TLS with a certificate made for the run, and that it answers in HTTP/2 |
| `S3HttpTest` | `S3Http` against a local server (`jdk.httpserver`): a put's body and length, a body without one refused, responses and their headers, a 412, a stalled response and a stalled body ended by the attempt timeout, abort, the JVM's proxy, and the `s3.http.*` settings with the runtimes they need |
| `S3ProviderTest` | the object layout and content types, `AES256` on every put, configuration checks, every credential kind |
| `S3AvroStoreTest` | failures as `IOException` (`NoSuchBucket`, unreachable endpoint), the KMS key on the put, 409 retries (a stub, as S3Mock never answers 409), ETag pinning, the size and CRC32C check before a download, throttling reports |
| `S3LiveContractTest` | the same contract against real S3, only on request |
| `S3HttpLocalBenchmarkTest` | the HTTP clients' own cost: uploads over TLS to SeaweedFS on this machine through `url-connection-client` and `S3Http`; only on request (`-Drawdata.s3.localbench=true`) |
| `S3TransportBenchmarkTest` | segment uploads at a given concurrency through the provider's own S3 client, the throttling S3 reports meanwhile, and range reads while they run; only on request (`-Drawdata.s3.bench=true`), it reports and asserts nothing |

Run them (needs Docker):

```sh
./mvnw verify -pl rawdata-client-provider-s3 -am
```

The **live tests** run only with `-Drawdata.s3.live=true`, with credentials from the SDK's default chain. CI never
runs them.

```sh
AWS_PROFILE=<profile> ./mvnw verify -pl rawdata-client-provider-s3 -am -Drawdata.s3.live=true
```

The bucket and region default to `descoped-rawdata-test` in `eu-north-1`; change them with
`-Drawdata.s3.live.bucket` and `-Drawdata.s3.live.region`. A run writes under `rawdata-client-test/<random>/` and
removes it afterwards.

The **transport benchmark** runs only with `-Drawdata.s3.bench=true`, on the same bucket and credentials, and prints
one `BENCH` line; `-Drawdata.s3.bench.concurrency` (16), `.segments` (4 times the concurrency, so the uploads run in
waves and the slowest does not decide the figure) and `.segment-mib` (4) choose the run. Raise `.segments` with
`.concurrency`: fewer segments than the concurrency run fewer at once, and the line's `in-flight` says how many did.
`.http.version` and `.http.connections` set the provider's `s3.http.*` keys, and the line's `http` names them.

`S3HttpLocalBenchmarkTest` (`-Drawdata.s3.localbench=true`, Docker) measures the HTTP clients' own cost without a
network: segment uploads over TLS to SeaweedFS on the machine, through the SDK's `url-connection-client` and
through `S3Http` on one and on four JDK clients, interleaved, one `LOCALBENCH` line each.

```sh
AWS_PROFILE=<profile> ./mvnw verify -pl rawdata-client-provider-s3 -am -Drawdata.s3.bench=true \
    -Dtest=S3TransportBenchmarkTest -Dsurefire.failIfNoSpecifiedTests=false -Drawdata.s3.bench.concurrency=8
```

S3Mock does not apply `If-None-Match` atomically when two puts race. That does not matter for one writer per topic,
and the contract's second-writer test is sequential.

### Testing your own code

- **Unit tests**: most code that uses the client does not care which provider runs. Use the `memory` provider
  (`rawdata.client.provider=memory`, in `rawdata-client-api`), which needs no Docker and no AWS. Since every
  provider passes the same TCK, behaviour carries over.
- **Integration tests against S3**: run S3Mock in Docker (for example with Testcontainers' `GenericContainer` on
  `adobe/s3mock`, port 9090), create the bucket, and use the emulator configuration above with
  `s3.endpoint` set to the container's address. Set `avro-file.max.seconds` low (the module's tests use `1`) and
  `s3.listing.min-interval-seconds` to `0`, so messages show up quickly.
- **Waiting for a publish**: close the producer, which uploads its window, or call
  `((AvroRawdataClient) client).flush(topic)`, which uploads the topic's windows and waits, without closing anything.
  `AvroRawdataClient` is in `io.descoped.rawdata.provider.avro`; on the module path your test module must
  `requires io.descoped.rawdata.provider.avro` for the cast.
- Give each client its own `local-temp-folder`: a writer holds a lock in its topic's folder, and a second client on
  the same folder fails with "in use".

## Reference

The module exports no package. The application uses the API (`RawdataClient` and friends); the provider is found by
name through `RawdataClientInitializer`, registered with `provides` in `module-info.java` and in
`META-INF/services`, so it works on the module path and the class path.

| Type | Role |
|---|---|
| [`S3RawdataClientInitializer`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3RawdataClientInitializer.java) | public, `@ProviderName("s3")`. `Set<String> configurationKeys()` returns the required keys (`s3.bucket-name`, `local-temp-folder`); `RawdataClient initialize(Map<String, String> configuration)` checks the configuration, builds the `S3Client` and returns an `AvroRawdataClient` on an `S3AvroStore`. |
| [`S3AvroStore`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3AvroStore.java) | package-private `AvroStore`: `create` (the conditional put), `open` (ETag-pinned ranges), `exists`, `metadataNames`, `readMetadata`, `writeMetadata`, `deleteMetadata`, `onThrottled`, `close` (closes the `S3Client` and the credentials provider). |
| [`S3Throttling`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3Throttling.java) | package-private SDK `ExecutionInterceptor` and `MetricPublisher` that reports each throttled or timed-out attempt of a segment put to the engine. |
| [`module-info.java`](../../rawdata-client-provider-s3/src/main/java/module-info.java) | requires the Avro engine and the SDK modules; `provides RawdataClientInitializer`. The name ends in a digit, as the SDK's `software.amazon.awssdk.services.s3` does, so the module warning is suppressed. |
| [`pom.xml`](../../rawdata-client-provider-s3/pom.xml) | the SDK dependencies, the excluded and banned HTTP clients, `-Xlint:all,-requires-automatic` (the SDK's jars are automatic modules). |

The SDK's jars are automatic modules with stable `Automatic-Module-Name`s, so an application can put the provider
on the module path or the class path.

## See also

- [Concepts](../concepts.md): topics, messages, ids, cursors and metadata.
- [Tutorial](../tutorial.md): from nothing to a running client.
- [The Avro engine](rawdata-client-provider-avro.md): segments, upload windows, recovery, throttling.
- [The `gcs` provider](rawdata-client-provider-gcs.md) and
  [the `filesystem` provider](rawdata-client-provider-filesystem.md): the same engine on other stores.
- [The API](rawdata-client-api.md) and [the TCK](rawdata-client-tck.md).
- [The copy tool](rawdata-copy-util.md): copy topics between S3 and other providers.
- [The contract](../contract.md): what every provider guarantees.
