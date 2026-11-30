---
title: "s3"
description: "The s3 provider: topics as Avro segments in an Amazon S3 bucket, through the S3 REST API with no SDK."
order: 6
section: "Providers"
---

# rawdata-client-provider-s3

The `s3` provider keeps topics as Avro files in an Amazon S3 bucket. It is the Avro engine
([`rawdata-client-provider-avro`](rawdata-client-provider-avro.md)) on a bucket, through the S3 REST API on the JDK's
own HTTP clients, with no SDK: request signing (SigV4), AWS's credential sources and the region are done in the
module. Use it when your raw data should live in S3, or in an S3-compatible store.

| | |
|---|---|
| Maven | `io.descoped.rawdata:rawdata-client-provider-s3`, version managed by `rawdata-client-bom` |
| JPMS module | `io.descoped.rawdata.provider.s3` (exports nothing; found through the service loader) |
| Provider name | `s3` (the value of `rawdata.client.provider`) |
| Depends on | the Avro engine and Jackson's `jackson-databind` (the JSON of the credential endpoints); the JDK's `java.net.http` and `java.xml` |

## Quick start

1. Import the BOM and add the provider:

   ```xml
   <dependencyManagement>
       <dependencies>
           <dependency>
               <groupId>io.descoped.rawdata</groupId>
               <artifactId>rawdata-client-bom</artifactId>
               <version>3.1.0</version>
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

2. Make sure the provider can find credentials, as the AWS CLI and SDKs find them: for example
   `AWS_PROFILE=my-profile`, or run on AWS with a role (see [credentials and region](#credentials-and-region)).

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

The client retries a put whose response did not arrive. If the first attempt did succeed, the retry finds its own
object and S3 answers 412 Precondition Failed. The store must not mistake that for another writer, so it checks what
the key holds:

1. a `HeadObject` with checksum mode on gives the object's size and, if S3 keeps one, its CRC32C;
2. if the size differs, or the CRC32C differs, from the bytes the store tried to put, it is another writer's segment
   (one HEAD, no download);
3. otherwise the store reads the object in 8 MiB ranges pinned to the ETag the HEAD saw (`If-Match`) and compares
   each byte for byte, so the segment is never held whole in memory next to the window.

Only identical bytes count as "created". No other writer's file can be identical, because every Avro file carries a
random 16-byte sync marker. A range that comes back short, or an object that changes while it is compared, fails the
upload with `IOException`; it is never taken for another writer.

### Integrity: CRC32C on every put

Every put, of a segment or a metadata entry, carries its CRC32C in `x-amz-checksum-crc32c`. S3 computes its own
checksum of what it received and refuses the put if they differ, so bytes damaged on the way are never stored. The
client then retries.

### Reads are pinned to one object version: ETag pinning

A segment can be up to `avro-file.max.bytes` (64 MiB by default), so consumers read it in byte ranges. When the
engine opens a segment, the store sends one `HeadObject` and remembers the object's size and ETag. Every range is
then a `GetObject` with `Range: bytes=a-b` and `If-Match: <ETag>`.

The engine never replaces a segment, so in normal use the ETag never changes. If someone replaces or deletes the
object by hand while it is open, the next range fails with `IOException` ("is no longer the object that was opened")
instead of returning bytes from two different files.

### Throttling feedback

S3 answers an overloaded prefix with 503 `SlowDown`. The client retries such responses by itself, but the engine
also needs to know, so it can run fewer uploads at once. The client reports to the engine each attempt of a
**segment put** (a `PutObject` with `If-None-Match: *`) that meets one of these, even when a later attempt succeeds:

- it got a 503 or a 429;
- it hit its attempt timeout: as long as the segment's bytes need at 1 MiB a second, and at least 60 s (64 s for a
  64 MiB window, 1024 s for 1 GiB).

Reads and metadata writes are not reported: they say nothing about the bucket's upload capacity. The engine halves
its upload concurrency on a report, at most once a second, and grows it again after uploads succeed (AIMD, see
[the Avro engine](rawdata-client-provider-avro.md)).

### A missing bucket is an error, never an empty topic

S3 answers a `HeadObject` for a missing object and for a missing bucket with the same bodyless 404. A wrong bucket
name could therefore look like an empty topic. The first time the store sees a 404 on a HEAD, it lists the prefix
once (`ListObjectsV2`, one key). For a missing bucket S3 answers `NoSuchBucket`, and the call fails. Once the bucket
has been seen, the store does not check again. A `GetObject` tells the two apart by itself (`NoSuchKey` reads as
missing, `NoSuchBucket` fails).

This is the contract's rule: [a store that does not exist](../contract.md#a-store-that-does-not-exist) fails with
`RawdataException`, it never reads as empty.

### Metadata entries are plain puts

A metadata write is an ordinary `PutObject`, which S3 applies atomically. The last write wins, and a retry is
harmless. A remove is a `DeleteObject`.

### The HTTP client

The provider sends its requests with the JDK alone, as `s3.http.version` chooses:

- `http-1-1` (the default, and all AWS S3 speaks): the JDK's `HttpURLConnection`. It opens a connection per request
  running at once and keeps idle ones in the JVM's keep-alive cache (`http.keepAlive`, `http.maxConnections`, the
  application's to set). Measured from inside eu-north-1 with 8 MiB segments, it uploads as fast as the AWS SDK did
  (101% at 16 at once, 113% at 32); the JDK's `HttpClient` on HTTP/1.1 does not.
- `http-2` and `http-3`: the JDK's `HttpClient`, `s3.http.connections` of them used in turn, each with one connection
  per host (default 8 for HTTP/2, 1 for HTTP/3; 1 to 64). A body is given to them in 1 MiB slices of the engine's
  array, not copied. HTTP/2 is refused on Java 17 before 17.0.17 (JDK-8286171), HTTP/3 before Java 26. AWS S3
  answers in HTTP/1.1 all the same; an S3-compatible store may speak HTTP/2. With `http-1-1`, any
  `s3.http.connections` but `1` is refused.

Either way the connection timeout is 10 s, and each request has a deadline, from its start until its whole answer is
read: 60 s, or a segment put's attempt timeout (see [throttling feedback](#throttling-feedback)). On `http-1-1` a timer
closes the connection at the deadline, since `HttpURLConnection` bounds only each read. Redirects are not followed, the
JVM's proxy settings apply, and the `HttpClient` gets no `Authenticator` (with one, a 401 without `WWW-Authenticate`
becomes an `IOException`). A request on an interrupted thread fails at once with `InterruptedIOException`; an
`http-1-1` request already sent ends at its deadline, not on an interrupt. An answer whose body is shorter than its
`Content-Length` is a failed attempt, never an answer.

Every call is retried on an I/O error, a timeout, 408, 429, 5xx and S3's error codes `RequestTimeout`, `SlowDown`,
`Throttling`, `ThrottlingException`, `RequestThrottled`, `InternalError` and `ServiceUnavailable`, with gcs's backoff:
200 ms doubling to 5 s, a wait between half and all of that, and as many attempts as fit the retry budget
(`retry.max-seconds`, 60: 16 attempts). Retrying is safe for every call: reads and deletes are idempotent, a metadata
put is the last writer's, and a segment put is conditional (see
[telling a lost response from another writer](#telling-a-lost-response-from-another-writer)). A credential source that
cannot be reached is retried the same way; one that refuses (a 4xx other than throttling, a missing profile) fails the
call at once. Once per call, credentials S3 says expired (`ExpiredToken`, `ExpiredTokenException`,
`TokenRefreshRequired`, `RequestExpired`) are fetched again, and a clock S3 says is off (`RequestTimeTooSkewed`) is
corrected from S3's `Date`. An upload that still fails is counted by the engine's
[circuit breaker](rawdata-client-provider-avro.md#failures), the same in every provider.

Over HTTPS the payload is not signed (`UNSIGNED-PAYLOAD`); every put carries its CRC32C, which S3 checks. Over
plain HTTP (an emulator) the payload's SHA-256 is signed, as S3 requires there.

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

These figures were taken through the AWS SDK, before the provider dropped it. In a later run within the region (8 MiB
segments, three interleaved rounds), the provider's own transport uploaded 517 MiB/s at 16 at once and 810 MiB/s at
32, against the SDK's 514 and 714 MiB/s, and its range reads during the uploads had a p95 of 52 and 75 ms, against
the SDK's 202 and 434 ms. Over `http-2` (which AWS S3 answers in HTTP/1.1) it uploaded 425 MiB/s at 16.

The JVM keeps 5 idle connections per host (`http.maxConnections`), the SDK's pool 50. In the same region, raising
`http.maxConnections` to 32 or 50 changed nothing beyond the runs' own spread at 16 or 32 at once (552 and 558 MiB/s
at 16, 858 and 740 at 32), so the provider leaves it, a setting of the whole JVM, to the application. So is the JVM's
DNS cache (`networkaddress.cache.ttl`, 30 s by default), for which AWS advises a short time with S3.

S3 throttled none of these uploads. Throughput grows with every step, within the region about half again from 16 to
32, but a client's own reads wait longer while its uploads run, and each upload holds its window on the heap, so 32
at once holds twice the memory (2 GiB at the default 64 MiB windows). From the client in Norway, 32 at once ran as a
single wave, so its figure is a lower bound. One at a time, a lookup (`HeadObject`) took 23 ms from Norway and 14 ms
within the region, a small upload 42 and 34 ms.

The default stays 16. Raise `avro-file.upload.max-concurrency` where uploads must go faster, the heap holds the
windows, and reads during uploads may wait longer.

### Credentials and region

With the default `s3.credentials=default`, the provider looks for credentials where the AWS CLI and SDKs look, in
their order:

1. Java system properties (`aws.accessKeyId`, `aws.secretAccessKey` or `aws.secretKey`, `aws.sessionToken`);
2. environment variables (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`);
3. web identity (EKS IRSA or another OIDC provider: `AWS_WEB_IDENTITY_TOKEN_FILE` and `AWS_ROLE_ARN`, optionally
   `AWS_ROLE_SESSION_NAME`), exchanged with STS `AssumeRoleWithWebIdentity`;
4. the profile in `aws.profile` or `AWS_PROFILE` (or `default`) in `~/.aws/credentials` and `~/.aws/config` (or
   `AWS_SHARED_CREDENTIALS_FILE` and `AWS_CONFIG_FILE`), if it has credentials: keys (`aws_access_key_id`,
   `aws_secret_access_key`, `aws_session_token`), a role to assume, a `credential_process`, or IAM Identity Center
   (SSO, see below);
5. container credentials (ECS, EKS Pod Identity: `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI` or
   `AWS_CONTAINER_CREDENTIALS_FULL_URI`, with `AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE` or
   `AWS_CONTAINER_AUTHORIZATION_TOKEN`);
6. the EC2 instance metadata service (IMDSv2; `aws.ec2MetadataServiceEndpoint` or `AWS_EC2_METADATA_SERVICE_ENDPOINT`
   moves it), unless `aws.disableEc2Metadata`, or without it `AWS_EC2_METADATA_DISABLED`, is `true`.

A profile's role is `role_arn` with one source: `source_profile` (another profile, or the profile itself for its own
keys), `credential_source` (`Environment`, `Ec2InstanceMetadata` or `EcsContainer`) or `web_identity_token_file`;
`role_session_name`, `external_id` and `duration_seconds` are passed to STS. A `credential_process` runs through the
system's shell (`/bin/sh -c`, or `cmd.exe /C` on Windows) and must write `Version` 1 JSON, at most 64 KiB, within a
minute. Over plain HTTP, `AWS_CONTAINER_CREDENTIALS_FULL_URI` must be the loopback, `169.254.170.2`,
`169.254.170.23` or `fd00:ec2::23`.

The chain looks on the first request, takes the first source that applies, and keeps it. Temporary credentials are
kept until five minutes before they expire (or half their life, if shorter), then fetched again, by one request
while the others wait for its outcome. A failed fetch is every request's answer for a second, unless the kept
credentials are still valid beyond their last minute, which are then used. STS is called in the bucket's region, or at
`AWS_ENDPOINT_URL_STS`.

**SSO (IAM Identity Center).** A profile that signs in with SSO uses the token `aws sso login` keeps in
`~/.aws/sso/cache`, exchanged for the role's credentials with the SSO portal's `GetRoleCredentials`, as the AWS
SDKs do. Both forms of profile work:

- `sso_session = <name>` with `sso_account_id` and `sso_role_name`, and a section `[sso-session <name>]` with
  `sso_start_url` and `sso_region` (what `aws configure sso` writes; a profile that repeats either must agree with
  its session). Within five minutes of expiring, the token is refreshed with SSO-OIDC's `CreateToken` and written
  back to the cache, owner-only and on disk before it replaces the old file, so the CLI and the provider share it; a
  cache that `aws sso logout` removed meanwhile is not written back. If SSO-OIDC is down, a token still valid is
  used.
- the older form, `sso_start_url` and `sso_region` in the profile itself: its token cannot be refreshed.

Once the token cannot be had (no login yet, expired and not refreshable, or refused), the profile is refused with
the login to run, `aws sso login --sso-session <name>` or `aws sso login --profile <name>`. The portal and SSO-OIDC
are called in `sso_region`, or at `AWS_ENDPOINT_URL_SSO` and `AWS_ENDPOINT_URL_SSO_OIDC`. SSO suits a developer's
machine; on AWS, a role (container, instance, web identity) needs no login. The cache is found under the home folder
as the AWS SDKs find it (`HOME`, then on Windows `USERPROFILE` or `HOMEDRIVE` with `HOMEPATH`, then the JVM's
`user.home`), as are `~/.aws/config` and `~/.aws/credentials`. A cache file that is not JSON is refused with the
login to run. No message
quotes a cache file or a successful answer, which may hold a token; an error answer's text is cut at 300 characters.
After `aws sso logout`, role credentials already fetched are used until shortly before they expire, as in the SDKs: a
logout does not end role sessions at AWS either.

Without `s3.region`, the region is `aws.region`, `AWS_REGION`, the `region` of the profile in `aws.profile` or
`AWS_PROFILE` (or `default`), then the instance metadata's. The profile of `s3.profile` is not asked for a region, so
with `s3.credentials=profile` set `s3.region` or `AWS_REGION`. The region is found when the client is created, so a
missing region fails `RawdataClient.create`. The endpoint is `https://s3.<region>.amazonaws.com`
(`amazonaws.com.cn` in the `cn-` regions), unless `s3.endpoint` sets another.

Other kinds: `profile` (a named profile, `s3.profile`), `static` (`s3.access-key-id` and `s3.secret-access-key`, for
an emulator or a store with fixed keys) and `anonymous` (unsigned requests, for a public bucket or an emulator).
Nothing logs or shows a secret.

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
- Anything else, after the client's retries, is an `IOException`. The engine's circuit breaker counts it; the sealed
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
| `s3.region` | `aws.region`, `AWS_REGION`, the profile's, the instance's | The bucket's region, for example `eu-north-1`; see [credentials and region](#credentials-and-region). |
| `s3.credentials` | `default` | `default`, `profile`, `static` or `anonymous` (exact, lowercase). |
| `s3.profile` | | Required for `profile`: the profile in `~/.aws/config` and `~/.aws/credentials`. |
| `s3.access-key-id` | | Required for `static`. |
| `s3.secret-access-key` | | Required for `static`. |
| `s3.endpoint` | AWS's | Another endpoint, an `http` or `https` URI with a host, for an S3-compatible store or an emulator, for example `http://localhost:9090`; another value is refused, naming the key. A path in it is kept in front of the bucket and keys. The store must honour `If-None-Match: *` on `PutObject`: one that ignores it overwrites another writer's segment instead of refusing it, and the one-writer check cannot work. |
| `s3.http.version` | `http-1-1` | `http-1-1`, `http-2` or `http-3` (exact): see [the HTTP client](#the-http-client). |
| `s3.http.connections` | `8` for `http-2`, `1` for `http-3` | How many `HttpClient`s HTTP/2 and HTTP/3 use, 1 to 64; with `http-1-1` any value but `1` is refused. |
| `s3.path-style-access` | `true` if the bucket name has a dot, else `false` | `true` or `false` (exact): path-style requests. |
| `s3.sse` | the bucket's default encryption | `AES256` or `aws:kms` (exact), asked for on every put. |
| `s3.sse-kms-key-id` | the account's default KMS key | The KMS key for `aws:kms`; refused with any other `s3.sse`. |
| `s3.listing.min-interval-seconds` | `1` | How often a waiting consumer looks for new segments, in whole seconds; `0` looks as often as a receive asks (but at most every 10 ms). |
| `local-temp-folder` | | Required. Where producers buffer windows: a local disk, one folder per process. |
| `avro-file.*` | | The upload window, its uploads and the circuit breaker: see [the Avro engine's configuration](rawdata-client-provider-avro.md#configuration). |
| `retry.max-seconds` | `60` | The retry budget of a request: as many attempts as fit, with waits between them that add up to at most this; at least `1`. |
| `rawdata.limits.max-position-bytes`, `rawdata.limits.max-publish-bytes` | `2000`, 256 MiB | The limits of a publish, the same keys in every provider (see [the API's configuration](rawdata-client-api.md#configuration)). |

Numbers are strict: `60`, not `60s`. A default covers a missing key, never a malformed value, and every error is an
`IllegalArgumentException` that names the key.

### Limits

- **Object keys** are at most 1024 bytes in S3. A metadata entry's object key is `<prefix><topic>/metadata/k` plus
  twice the key's UTF-8 length. **The prefix** is at most 659 bytes, so that a metadata key of 127 bytes
  (`RawdataMetadataClient.MAX_KEY_BYTES`, the limit in every provider) always fits, even with a 100-character topic.
- **Memory**: each running upload holds its window in memory once; both transports send the engine's array, never
  a copy. The heap this takes is in
  [the Avro engine's choosing values](rawdata-client-provider-avro.md#choosing-values).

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
Map<String, String> configuration = Map.of(
        "rawdata.client.provider", "s3",
        "s3.bucket-name", "my-rawdata-bucket",
        "s3.sse", "aws:kms",
        "s3.sse-kms-key-id", "alias/rawdata",
        "local-temp-folder", "/var/lib/my-app/rawdata-buffer");
```

## Failure modes and troubleshooting

| Symptom | Cause | What to do |
|---|---|---|
| `IllegalArgumentException: Provider 's3' is missing configuration: [s3.bucket-name, local-temp-folder]` | a required key is missing (the list names the missing ones) | set it |
| `IllegalArgumentException: Missing configuration 's3.bucket-name'` (or `local-temp-folder`) | a required key is blank | set it |
| `IllegalArgumentException: Configuration 's3.profile' is required` (or `s3.access-key-id`, `s3.secret-access-key`) | a key the chosen `s3.credentials` needs is missing or blank | set it |
| `IllegalArgumentException` naming `s3.credentials`, `s3.path-style-access`, `s3.sse`, `s3.sse-kms-key-id`, `s3.endpoint`, `s3.http.version` or `s3.http.connections` | a value outside the allowed set; they are case-sensitive | use exactly the values in the table |
| `RawdataException: Starting the s3 client failed (set 's3.region'): No region: …` from `RawdataClient.create` | no `s3.region`, and the region chain found nothing | set `s3.region` or `AWS_REGION` |
| `No AWS credentials found; tried …` on the first call | the default chain found nothing | set `AWS_PROFILE`, the `AWS_*` variables, or use a role |
| `No profile '…' in …` or `Profile '…' has no credentials …` | the profile in `s3.profile`, or a `source_profile`, is missing from the shared files, or a profile has no keys, role, `credential_process` or SSO the provider can use | fix the profile or the name |
| `Profile '…' has no SSO token in …` or `…'s SSO token expired at …` | no `aws sso login` yet, or the token expired and could not be refreshed | run the `aws sso login` the message names |
| `The SSO portal refused profile '…''s token …` | the token was revoked, or the role is not assigned to you in that account | `aws sso login` again; check `sso_account_id` and `sso_role_name` |
| `IllegalArgumentException` naming `s3.http.version` and the Java version | `http-2` on Java 17 before 17.0.17, or `http-3` before Java 26 | use `http-1-1`, or a newer runtime |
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
`IOException`. Its cause is the client's failure, whose message names the call, the HTTP status, S3's error code and
message, and the request id.

## Testing

### How the module is tested

All tests are JUnit 6 and run on the class path (Testcontainers' dependencies are automatic modules with split
packages); the JPMS smoke test (`src/it/jpms/run.sh`) covers the module path against S3Mock.

| Test | What it checks |
|---|---|
| `S3ContractTest` | the provider contract (`RawdataClientContractTest`, through `AvroClientContractTest`) against [S3Mock](https://github.com/adobe/S3Mock) (`adobe/s3mock`) in Docker |
| `S3StoreContractTest` | the Avro store contract (`AvroStoreContractTest`) for `S3AvroStore`, including a missing bucket |
| `S3Http2StoreContractTest` | the Avro store contract over HTTP/2, against [SeaweedFS](https://github.com/seaweedfs/seaweedfs) (`chrislusf/seaweedfs`) over TLS with a certificate made for the run |
| `S3ProviderTest` | the object layout and content types, `AES256` on every put, configuration checks, every credential kind, each HTTP version the runtime serves |
| `S3RawdataClientInitializerTest` | the client the configuration sets up, with no store behind it: a missing region fails the start, wrong values are refused, a wrong `s3.credentials` is named before the region is looked up, `http-3` is refused before Java 26 |
| `S3AvroStoreTest` | failures as `IOException` (`NoSuchBucket`, unreachable endpoint), the KMS key on the put, metadata, 409 retries, ETag pinning, the size and CRC32C check before a download, throttling reports, attempt timeouts (a transport that answers as the test says, for what S3Mock never does) |
| `S3ClientTest` | each call's request and answers, virtual-hosted and path-style URIs, the retry budget as attempts, interrupts, expired credentials fetched again, throttling reports |
| `S3CredentialsTest` | every credential source of the chain, profiles, refreshing before expiry, against the JDK's HTTP server playing STS, the container endpoint and IMDS |
| `AwsSsoTest` | SSO profiles of both forms: the cached token, its refresh and write-back, the exchange for role credentials, and each refusal, against the JDK's HTTP server playing the SSO portal and SSO-OIDC |
| `S3HttpTest` | both transports: bodies, errors, redirects not followed, deadlines, interrupts, HTTP versions |
| `S3SignerTest` | SigV4 against AWS's S3 examples and the AWS SDK's signer |
| `S3XmlTest` | S3's errors, listings and STS answers; document types refused |
| `S3LiveContractTest` | the same contract against real S3, only on request |
| `S3TransportBenchmarkTest` | segment uploads at a given concurrency through the provider's own S3 client, the throttling S3 reports meanwhile, and range reads while they run; only on request (`-Drawdata.s3.bench=true`), it reports and asserts nothing |

The AWS SDK is a test dependency only: the tests use it to look at what the provider wrote, to clean up after the
live tests, and to check the signer. Applications never get it.

Run them (needs Docker):

```sh
./mvnw verify -pl rawdata-client-provider-s3 -am
```

The **live tests** run only with `-Drawdata.s3.live=true`, with credentials from the provider's default chain. CI never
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
`-Drawdata.s3.bench.http.version` and `.http.connections` set `s3.http.version` and `s3.http.connections`.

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
- **Integration tests against S3**: run S3Mock in Docker (the module's tests use Testcontainers' `GenericContainer`
  on `adobe/s3mock:5.2.3`, port 9090), create the bucket, and use the emulator configuration above with
  `s3.endpoint` set to the container's address. Set `avro-file.max.seconds` low (the module's tests use `1`) and
  `s3.listing.min-interval-seconds` to `0`, so messages show up quickly.
- **Waiting for a publish**: close the producer, which uploads its window, or flush the topic as
  [the Avro engine](rawdata-client-provider-avro.md#through-a-provider) shows.
- Give each client its own `local-temp-folder`: a writer holds a lock in its topic's folder, and a second client on
  the same folder fails with "in use".

## Reference

The module exports no package. The application uses the API (`RawdataClient` and friends); the provider is found by
name through `RawdataClientInitializer`, registered with `provides` in `module-info.java` and in
`META-INF/services`, so it works on the module path and the class path.

| Type | Role |
|---|---|
| [`S3RawdataClientInitializer`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3RawdataClientInitializer.java) | public, `@ProviderName("s3")`. `Set<String> configurationKeys()` returns the required keys (`s3.bucket-name`, `local-temp-folder`); `RawdataClient initialize(Map<String, String> configuration)` checks the configuration, builds the `S3Client` and returns an `AvroRawdataClient` on an `S3AvroStore`. |
| [`S3AvroStore`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3AvroStore.java) | package-private `AvroStore`: `create` (the conditional put), `open` (ETag-pinned ranges), `exists`, `metadataNames`, `readMetadata`, `writeMetadata`, `deleteMetadata`, `onThrottled`, `close` (closes the `S3Client`). |
| [`S3Client`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3Client.java) | package-private: the S3 calls the store needs (conditional and plain put, head, ranged and conditional get, listing, delete), signed, with the retries and the throttling reports. |
| [`S3Http`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3Http.java) | package-private transport: `HttpURLConnection` for HTTP/1.1, the JDK's `HttpClient` for HTTP/2 and HTTP/3. |
| [`S3Signer`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3Signer.java) | package-private SigV4 signer, for S3 and STS. |
| [`S3Credentials`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3Credentials.java) | package-private credential kinds and the default chain. |
| [`S3Endpoints`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3Endpoints.java) | package-private: the regional endpoint and the region chain. |
| [`AwsEnvironment`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/AwsEnvironment.java), [`AwsProfiles`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/AwsProfiles.java) | package-private: the AWS settings of the environment and system properties, and the shared config and credentials files with their `[sso-session]` sections, read as the AWS CLI reads them. |
| [`AwsSso`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/AwsSso.java) | package-private: an SSO profile's credentials, from the token `aws sso login` cached, refreshed through SSO-OIDC, exchanged with the portal's `GetRoleCredentials`. |
| [`S3Xml`](../../rawdata-client-provider-s3/src/main/java/io/descoped/rawdata/provider/s3/S3Xml.java) | package-private: S3's error and listing answers and STS's, read with the JDK's parser, document types refused. |
| [`module-info.java`](../../rawdata-client-provider-s3/src/main/java/module-info.java) | requires the Avro engine, `java.net.http`, `java.xml` and `com.fasterxml.jackson.databind`; `provides RawdataClientInitializer`. The name ends in a digit, as the service's name does, so the module warning is suppressed. |
| [`pom.xml`](../../rawdata-client-provider-s3/pom.xml) | the engine and Jackson; the AWS SDK at test scope; the tests compiled with `jdk.httpserver`. |

## See also

- [Concepts](../concepts.md): topics, messages, ids, cursors and metadata.
- [Tutorial](../tutorial.md): from nothing to a running client.
- [The Avro engine](rawdata-client-provider-avro.md): segments, upload windows, recovery, throttling.
- [The `gcs` provider](rawdata-client-provider-gcs.md) and
  [the `filesystem` provider](rawdata-client-provider-filesystem.md): the same engine on other stores.
- [The API](rawdata-client-api.md) and [the TCK](rawdata-client-tck.md).
- [The copy tool](rawdata-copy-util.md): copy topics between S3 and other providers.
- [The contract](../contract.md): what every provider guarantees.
