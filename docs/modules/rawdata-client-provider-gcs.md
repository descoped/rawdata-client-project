---
title: "gcs"
description: "The gcs provider: topics as Avro segments in a Google Cloud Storage bucket, on the JDK's HTTP client."
order: 5
section: "Providers"
---

# rawdata-client-provider-gcs: the `gcs` provider

The `gcs` provider keeps topics as Avro files in a Google Cloud Storage bucket. It is the Avro engine of
[`rawdata-client-provider-avro`](rawdata-client-provider-avro.md) on a bucket: the same segments, layout, order and
upload window as [`filesystem`](rawdata-client-provider-filesystem.md) and [`s3`](rawdata-client-provider-s3.md).
Use it when your raw data should live in GCS, for example for an application that runs on Google Cloud.

It talks to GCS's JSON API with the JDK's own HTTP client (`java.net.http`) and does Google's OAuth 2.0 itself. It
needs no Google libraries: its only dependencies are the Avro engine and Jackson.

## Contents

- [Coordinates](#coordinates)
- [Quick start](#quick-start)
- [Concepts](#concepts)
- [How it works](#how-it-works)
- [Configuration](#configuration)
- [Credentials](#credentials)
- [Failure modes and troubleshooting](#failure-modes-and-troubleshooting)
- [Testing](#testing)
- [Reference](#reference)
- [See also](#see-also)

## Coordinates

| | |
|---|---|
| Maven | `io.descoped.rawdata:rawdata-client-provider-gcs`, version managed by `rawdata-client-bom` |
| JPMS module | `io.descoped.rawdata.provider.gcs` |
| Provider name | `gcs` (the value of `rawdata.client.provider`) |
| Depends on | `rawdata-client-provider-avro` (and through it the API and Apache Avro), `jackson-databind` |
| Exports | nothing: the provider is found by the service loader |

Import the BOM and add the provider as a runtime dependency. Your code depends on the API only:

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
        <artifactId>rawdata-client-api</artifactId>
    </dependency>
    <dependency>
        <groupId>io.descoped.rawdata</groupId>
        <artifactId>rawdata-client-provider-gcs</artifactId>
        <scope>runtime</scope>
    </dependency>
</dependencies>
```

The module is a named module with `provides io.descoped.rawdata.api.RawdataClientInitializer`, and the jar also lists
the provider in `META-INF/services`. It works on the module path and on the class path. On the module path, an
application module needs only `requires io.descoped.rawdata.api;`.

## Quick start

You need a bucket, an account that may create, read, list and delete objects in it (for example the role
`roles/storage.objectUser`), and a local folder for the upload window. On a workstation, log in with gcloud first:

```sh
gcloud auth application-default login
```

Then write and read a topic:

```java
import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataProducer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

Map<String, String> configuration = Map.of(
        RawdataClient.PROVIDER_KEY, "gcs",                     // "rawdata.client.provider"
        "gcs.bucket-name", "my-rawdata-bucket",
        "gcs.prefix", "rawdata/",                              // optional: a folder in the bucket
        "gcs.credential-provider", "application-default",      // gcloud login, a key file or the metadata server
        "local-temp-folder", "/var/lib/my-app/rawdata-buffer"); // where producers buffer before they upload

try (RawdataClient client = RawdataClient.create(configuration)) {
    try (RawdataProducer producer = client.producer("invoices")) {
        producer.publish(RawdataMessage.builder()
                .position("invoice-1001")
                .put("document", "<invoice/>".getBytes(StandardCharsets.UTF_8))
                .build());
    } // closing the producer uploads its window: the message is now in the bucket

    try (RawdataConsumer consumer = client.consumer("invoices")) {
        List<RawdataMessage> batch = consumer.receiveUpTo(100, Duration.ofSeconds(5));
        for (RawdataMessage message : batch) {
            System.out.println(message.id() + " " + message.position());
        }
    }
}
```

After this the bucket holds `rawdata/invoices/segments/0000000000000000000.avro`, an Avro file with the message.

On Google Cloud (GCE, GKE, Cloud Run) the same code works with `gcs.credential-provider=compute-engine`, or with
`application-default`, which finds the runtime's metadata server when nothing else is set. With a service account
key file, leave `gcs.credential-provider` out (the default is `service-account`) and set
`gcs.service-account.key-file`.

## Concepts

The provider adds GCS-specific concepts to those of the [API](rawdata-client-api.md) (topics, messages, UUIDv7
ids, consumers, metadata) and of the [Avro engine](rawdata-client-provider-avro.md) (segments, the upload window).
[Concepts](../concepts.md) explains the shared ones from the start.

### A topic is objects under a prefix

A topic is a set of objects whose names start with `<prefix><topic>/`:

```
gs://<bucket>/<prefix><topic>/segments/0000000000000000000.avro    segment 0
gs://<bucket>/<prefix><topic>/segments/0000000000000000001.avro    segment 1, and so on without gaps
gs://<bucket>/<prefix><topic>/metadata/k<hex of the key in UTF-8>  one object per metadata entry
```

- A **segment** is one Avro file with the messages of one upload window. Its number has 19 digits, so names sort
  in segment order. Segments are uploaded with content type `avro/binary`.
- A **metadata entry** is one object, named `k` and the key's UTF-8 bytes in lowercase hexadecimal, so any key,
  `/` and `..` included, is a safe object name. Its content type is `application/octet-stream`.
- The **prefix** (`gcs.prefix`) is a folder in the bucket. Several applications, or test runs, can share one bucket
  with a prefix each. A prefix without a trailing `/` gets one.

The topic name is validated by the API (1 to 100 of `A-Z a-z 0-9 _ . -`, starting with a letter or digit) before it
reaches the store, so it is never anything but a plain path segment.

### Generations and preconditions

GCS gives every version of an object a **generation**, a number that changes each time the object is written. A
request can carry a **precondition** on it: `ifGenerationMatch=0` means "only if there is no such object", and
`ifGenerationMatch=<n>` means "only if the object is still generation `n`". When the precondition fails, GCS
answers 412 and writes nothing.

The provider uses preconditions for every upload:

| Upload | Precondition | Why |
|---|---|---|
| a segment | `ifGenerationMatch=0` | only one writer ever creates segment `n`; a second writer finds it taken, which is how another writer is detected |
| a metadata entry | the generation it replaces, or `0` if there is none | a retry of a write that succeeded fails its precondition instead of writing twice |

This is why every request can be retried safely: a retried upload never overwrites what the first attempt wrote.

### Generation pinning

When a consumer opens a segment, the store downloads its first 8 KiB, which hold the header, and learns the object's
generation and size from that response (`x-goog-generation`, and the total in `Content-Range`). It reads every later
range from that generation (`generation=<n>` on each download). A read within the first 8 KiB costs no request, and one
that starts in them downloads only the rest. A segment is large (up to `avro-file.max.bytes`), so it is read in ranges:
a seek reads only its header, which is the open itself, one request; `lastMessage` adds its last block. Pinning makes
sure all those ranges come from the same object. The engine never replaces a segment, but if one is replaced by hand,
reads beyond the first 8 KiB fail with an `IOException` ("Generation … is gone") instead of mixing the bytes of two
objects.

### The CRC32C upload hash

Every upload, segment or metadata, carries an `X-Goog-Hash: crc32c=<base64>` header with the CRC32C of its bytes.
GCS computes the CRC32C of what it received and refuses the upload with 400 if the two differ, so bytes damaged on
the way are never stored. GCS also returns an object's CRC32C in its metadata, which the provider uses to recognise
its own segment after a lost response (below).

### One writer per topic, and the lost response

Only one process writes a topic ([concepts](../concepts.md)). In GCS, a second writer shows as a segment number that
is already taken: its `ifGenerationMatch=0` upload fails with 412, and the engine fails that writer with
`RawdataWriterConflictException`.

A 412 can also mean that this client's own upload succeeded but its response was lost, so the retry found the
object it had just created. The store tells the two apart:

1. It reads the object's size and CRC32C (one small metadata request).
2. If either differs from its own bytes (only the size, if GCS gives no CRC32C), or the object is gone, the segment is
   another writer's: `create` returns false, without downloading anything.
3. If they match, it reads that generation in 8 MiB ranges and compares each byte for byte, so the segment is never held
   whole in memory a second time. Equal bytes mean the segment is its own and counts as created. An Avro file carries a
   random sync marker, so another writer's file is never equal.

### Throttling report

GCS slows a client down with 429 (too many requests) and 503 (service unavailable). When a **segment upload** gets
one of these, or times out, on any attempt (also one that a retry then completes), the store tells the engine. A
timeout of the token endpoint or the metadata server is not reported, nor are reads, listings and metadata writes:
they say nothing about the bucket's upload capacity. The engine then lowers how many uploads the client runs at once;
see its [upload concurrency](rawdata-client-provider-avro.md#upload-concurrency-aimd).

### A missing bucket is not an empty topic

GCS answers 404 both for a missing object and for a missing bucket. The first time the store gets a 404 on a read or
on the delete of a metadata entry, it lists the bucket once (`maxResults=1` under the prefix). If the bucket does not
exist, that listing fails, and the client fails with `RawdataException` instead of reporting an empty topic or a
removal that succeeded. Once the bucket has been seen, the store does not ask again.

## How it works

### The request path

```
RawdataClient (AvroRawdataClient, the engine)
   │  segments and metadata entries
   ▼
GcsAvroStore     object names, preconditions, the lost-response check, the bucket check
   │  upload, download, downloadRange, info, generation, list, checkBucket, delete
   ▼
GcsClient        GCS JSON API v1: retries, backoff, 401 refresh, CRC32C header
   │  each request on the next of the client's java.net.http clients (GcsHttp)
   │  Authorization: Bearer <token>
   ▼
GcsCredentials   service account JWT, gcloud or workforce refresh token, impersonation, metadata server, or none
```

Token requests go on the first of the HTTP clients.

The JSON API calls it makes:

| Call | Request |
|---|---|
| upload | `POST /upload/storage/v1/b/<bucket>/o?uploadType=media&name=<object>&ifGenerationMatch=<n>`, one request with the whole object |
| download | `GET /storage/v1/b/<bucket>/o/<object>?alt=media` |
| open a segment | the same with a `Range: bytes=0-8191` header; the generation from `x-goog-generation`, the size from `Content-Range` (a smaller object comes whole with 200; an empty one is 416, then object info) |
| download a range | the same with `&generation=<n>` and a `Range: bytes=<from>-<to>` header; expects 206 |
| object info | `GET /storage/v1/b/<bucket>/o/<object>?fields=generation,size,crc32c` |
| list | `GET /storage/v1/b/<bucket>/o?prefix=<folder>&delimiter=/&fields=items(name),nextPageToken`, following `nextPageToken` |
| bucket check | `GET /storage/v1/b/<bucket>/o?prefix=<prefix>&maxResults=1&fields=nextPageToken` |
| delete | `DELETE /storage/v1/b/<bucket>/o/<object>`; a 404 counts as deleted once the bucket check passed |

Object names and query values are percent-encoded byte by byte, everything but the unreserved characters of RFC
3986, so `/` in an object name is sent as `%2F` as GCS requires.

### HTTP versions

The JDK's HTTP client keeps one connection per host for HTTP/2 and HTTP/3, and carries every request of the client
as a stream on it; for HTTP/1.1 it opens a connection per concurrent request, from a pool it keeps. So the HTTP
version decides how many connections the uploads share. `gcs.http.version` chooses it, and `gcs.http.connections`
how many HTTP clients the provider keeps, used in turn, each with its own connection. The clients follow the JVM's
proxy settings (`https.proxyHost`, `http.nonProxyHosts` and the rest), as the JDK's client does by itself; on Google
Cloud, list `metadata.google.internal` in `http.nonProxyHosts` when a proxy is set. A proxy that asks for credentials
is not supported: the client is given no `Authenticator`, because with one the JDK turns a 401 without
`WWW-Authenticate` into an `IOException`.

Measured against a real bucket (us-central1, from a client in Europe; 32 segments of 4 MiB at 16 uploads at once,
the upload limiter's cap):

| `gcs.http.version` | Connections | Upload throughput |
|---|---|---|
| `http-1-1` (the default) | 1 client, a connection per upload | 36 MiB/s |
| `http-2` | 1 | 14 MiB/s |
| `http-2` | 4 | 22 MiB/s |
| `http-2` (its default) | 8 | 26 MiB/s |
| `http-3` (Java 27) | 1 (its default) | 27 MiB/s |
| `http-3` (Java 27) | 4 | 28 MiB/s |

Measured again from inside GCP, a Cloud Run job in the bucket's region (us-central1; 2 vCPU; 32 segments of 8 MiB
at 16 uploads at once; each setting three times, interleaved; the range in brackets):

| `gcs.http.version` | Connections | Upload throughput | Range reads during the uploads, median and 95th percentile |
|---|---|---|---|
| `http-1-1` (the default) | 1 client, a connection per upload | 54 MiB/s (52–59) | 38 ms, 231 ms |
| `http-2` | 1 | 67 MiB/s (63–73) | 41 ms, 73 ms |
| `http-2` (its default) | 8 | 62 MiB/s (62–63) | 93 ms, 223 ms |

Near the bucket, one HTTP/2 connection carries the most and keeps reads steadiest while uploads run; far from it, the
same connection carries least. (The Europe run used 4 MiB segments, the region's 8 MiB; a first single run in the region
at 4 MiB gave the same order: `http-2` on one connection 68 MiB/s, on eight 64, `http-1-1` 40.) A lost packet costs a
connection a round trip to recover from, and a long round trip shrinks what one connection carries, so the distance to
the bucket decides. The defaults suit any distance: within the region `http-1-1` gives up about a fifth of the best
throughput, from far away `http-2` on one connection gives up more than half.

Requests one after another (a consumer reading, a producer that closes after each publish) take the same time on every
version, since each is one round trip on a connection kept open: about 155 ms for a small call from Europe, about 26 ms
for a metadata read and 73 ms for a small upload within the region (the median of the nine runs). The version matters
only when requests run at once.

On one HTTP/2 connection, all uploads share one TCP congestion window, and one lost packet stalls every stream;
more connections take that back. HTTP/3 runs on QUIC, whose streams do not hold each other up, so it needs one.

- **`http-1-1`** is the default: it was the fastest from far away and about a fifth behind near the bucket, and it
  works on every Java runtime and every emulator.
- **`http-2` with `gcs.http.connections=1`** is the fastest in the bucket's region (an application on GCP in the same
  region), with the steadiest reads while uploads run.
- **`http-2`** is for an environment that wants it, for example a proxy that speaks only HTTP/2, or fewer TLS
  connections. Its default is 8 connections. Over a plain `http://` endpoint (an emulator) the JDK asks to upgrade
  (h2c), and a server that does not answers in HTTP/1.1.
- **`http-3`** needs a Java runtime whose HTTP client has it: Java 26 and later. The provider's class files stay Java
  17, so the same jar runs on 17; on a runtime before 26, `http-3` is refused when the client starts, naming the
  key. The JDK's client starts on HTTP/2 and moves to HTTP/3 once GCS advertises it (`Alt-Svc`), after the first
  request. CI builds and tests on Java 17, so `http-3` is tested only by hand, with the live tests on a newer
  runtime; on Java 26 and later the provider's tests round-trip it over the fake's `http://` (in HTTP/1.1).

Closing the client shuts its HTTP clients down on Java 21 and later (`HttpClient.shutdown()`, without waiting for
requests in flight), so their connections and selector threads end; on Java 17 to 20 they end when collected.

The benchmark is `GcsTransportBenchmarkTest`, run by hand (see [testing](#testing)); measure in the environment the
client runs in, since a Compute Engine VM next to the bucket has far more bandwidth than the numbers above.

### Publishing

A `publish` does not talk to GCS. It appends to the topic's upload window in `local-temp-folder`. When the window
closes (after `avro-file.max.seconds`, past `avro-file.max.bytes`, or when the producer closes), the engine uploads
it in the background as the topic's next segment:

```mermaid
sequenceDiagram
    participant E as Engine
    participant S as GcsAvroStore
    participant G as GCS
    E->>S: create(topic, n, bytes)
    S->>G: POST upload, ifGenerationMatch=0, X-Goog-Hash crc32c
    alt 200
        G-->>S: created
        S-->>E: true (visible and durable)
    else 412: the name is taken
        S->>G: GET info (size, crc32c)
        alt gone, or size or CRC32C differ
            S-->>E: false (another writer: RawdataWriterConflictException)
        else they match
            S->>G: GET ranges of that generation (8 MiB each)
            S-->>E: true if the bytes are equal (our own upload, its response lost)
        end
    end
```

- **Visibility and durability.** A message is visible to consumers, and durable in the bucket, once its segment
  upload returned. GCS shows an object whole or not at all, so a reader never sees half a segment.
- **Order.** A topic's segments are uploaded one at a time, in order, and each only after the last. Consumers
  therefore never see a gap, a duplicate or messages out of order.
- **Memory.** An upload holds its whole window in memory and sends it in one request: up to
  `avro-file.upload.max-concurrency` × `avro-file.max.bytes` of heap at once (1 GiB at the defaults).

### Reading

A consumer looks for the topic's next segment and opens it, [pinned to its generation](#generation-pinning). It
reads the segment in ranges. A consumer that is waiting for new messages looks again every
`gcs.listing.min-interval-seconds` seconds (1 by default); `0` looks as often as `receive` asks, but no more often
than every 10 ms. Each look is one request, so a low interval costs requests on a quiet topic.

### Metadata

- `put` reads the entry's current generation, then uploads with that generation as the precondition (or `0` when
  there is none). If another writer changed the entry in between (412), it reads the generation again and writes
  again: the last write wins. After 10 rounds that each lost, it gives up with an error naming the object
  (`RawdataException` to the application). A reader sees the old value or the new, never a mix.
- `get` downloads the entry; a 404 is no entry (after the bucket check).
- `keys` lists `<prefix><topic>/metadata/` with `/` as delimiter, following every page.
- `remove` deletes the entry; a missing entry is fine, in a bucket that exists (after the bucket check).

GCS limits writes to one object name to about one per second. A metadata entry written more often gets 429, which
the client retries with backoff, so a tight loop of `put` on one key is slow rather than failing.

### Retries

Every request, reads, uploads, listings and deletes alike, is retried on an I/O error, a timeout, and on HTTP 408,
429 and 5xx:

| | Value |
|---|---|
| attempts | as many as the longest waits between them fit in the retry budget, `retry.max-seconds` (60): 16 attempts at the default |
| backoff | exponential from 200 ms, at most 5 s, with jitter (a random wait between half the ceiling and the ceiling) |
| connect timeout | 10 s |
| request timeout | 5 minutes per attempt; 30 s for a token request |

Other statuses are not retried and fail with an `IOException` that carries GCS's own error message, for example
`Deleting … failed: HTTP 403 …`. The engine turns it into a `RawdataException`. Retrying is safe because reads and
deletes are idempotent and every upload has a [precondition](#generations-and-preconditions).

An upload that still fails is counted by the client's [circuit breaker](rawdata-client-provider-avro.md#failures),
which holds every upload back after `avro-file.upload.circuit-breaker.failures` (3) such failures in a row and tries
again later; nothing is lost.

A 401 from GCS drops the kept token if it is the one the request carried (it may have been revoked, or the clock may
be off) and sends the request once more, with a new token and its own retries. A second 401 fails. Requests refused
together with the same token share one new fetch; one refused with a token already replaced keeps the new one. An
interrupted request (a client closing) stops at once instead of spending its retries.

None of these values are configurable.

## Configuration

Pass the keys to `RawdataClient.create(Map<String, String>)`. The provider's own keys:

| Key | Default | Meaning |
|---|---|---|
| `rawdata.client.provider` | | `gcs` |
| `gcs.bucket-name` | | required: the bucket |
| `gcs.prefix` | none | a folder in the bucket for the topics, for example `rawdata/`; a `/` is added if missing; must not start with `/`; at most 659 bytes in UTF-8 with the `/` |
| `gcs.credential-provider` | `service-account` | `service-account`, `compute-engine`, `application-default` or `none`; see [credentials](#credentials) |
| `gcs.service-account.key-file` | | the service account's JSON key file; required with `service-account` |
| `gcs.endpoint` | `https://storage.googleapis.com` | another API root, for example an emulator's `http://localhost:4443`; a trailing `/` is removed. A plain `http://` endpoint is refused unless `gcs.credential-provider` is `none`: it would carry an access token in clear text |
| `gcs.http.version` | `http-1-1` | `http-1-1`, `http-2`, or `http-3` (Java 26 and later); see [HTTP versions](#http-versions) |
| `gcs.http.connections` | `8` with `http-2`, else `1` | how many HTTP clients the provider keeps, used in turn, each with a connection of its own for HTTP/2 and HTTP/3; 1 to 64 |
| `gcs.listing.min-interval-seconds` | `1` | how often a waiting consumer looks for new messages, in whole seconds; `0` as often as it asks (at least 10 ms apart) |
| `retry.max-seconds` | `60` | the retry budget of a request: it is retried until its waits between attempts would pass this; 1 or more; see [retries](#retries) |
| `local-temp-folder` | | required: the local disk where producers buffer the upload window |

The other keys of the upload window (`avro-file.max.seconds`, `avro-file.max.bytes`, `avro-file.sync.interval`,
`avro-file.max.pending-uploads`, `avro-file.close-timeout-seconds`, `avro-file.upload.max-concurrency` and
`avro-file.upload.circuit-breaker.*`) are the Avro engine's, the same in `filesystem`, `gcs` and `s3`: see
[its configuration](rawdata-client-provider-avro.md#configuration). The API's limits (`rawdata.limits.*`) are in the
[API's configuration](rawdata-client-api.md#configuration).

### How values are read

Values follow [the value rules](../concepts.md#the-value-rules) of dynamic-configuration. In this provider:

- **Enums** are `gcs.credential-provider` and `gcs.http.version`: `compute-engine`, `COMPUTE_ENGINE` and
  `Compute_Engine` are the same. Any other value, blank included, fails with an `IllegalArgumentException` that lists
  the allowed values.
- **Numbers** (`gcs.http.connections`, `gcs.listing.min-interval-seconds`, `retry.max-seconds`) are strict:
  `gcs.listing.min-interval-seconds=` (blank) is an error, not `1`.
- **Strings** are trimmed. A blank optional value (`gcs.prefix`, `gcs.endpoint`) is the default; a blank required
  value is missing: `Missing configuration 'gcs.bucket-name'`.

### Name limits

GCS object names are at most 1024 bytes in UTF-8, and a metadata entry's name is `<prefix><topic>/metadata/k` and the
key in hexadecimal. The prefix is limited so that every topic (at most 100 characters) holds a key of 127 bytes, the
limit in every provider (`RawdataMetadataClient.MAX_KEY_BYTES`): 1024 − (100 + 11) − 2 × 127 = 659 bytes, including
the trailing `/`. A longer prefix fails when the client is created; a longer key is refused by the API.

## Credentials

`gcs.credential-provider` chooses where tokens come from. Every token has the scope
`https://www.googleapis.com/auth/devstorage.read_write`.

| Value | Source | When it is read |
|---|---|---|
| `service-account` (default) | the JSON key in `gcs.service-account.key-file` | the file when the client is created; a token on the first request |
| `compute-engine` | the metadata server of a Google Cloud runtime (GCE, GKE, Cloud Run) | on the first request |
| `application-default` | Application Default Credentials, in Google's order (below) | when the client is created |
| `none` | no `Authorization` header | never; for an emulator |

The default is `service-account`, as in 2.x, so a configuration without `gcs.credential-provider` needs
`gcs.service-account.key-file`.

### Application Default Credentials

`application-default` takes the first of these that is there:

1. the file named by `GOOGLE_APPLICATION_CREDENTIALS`: a service account key, or one of the files gcloud writes
   (below);
2. gcloud's `application_default_credentials.json`, written by `gcloud auth application-default login`, in
   `$CLOUDSDK_CONFIG`, else `%APPDATA%\gcloud` on Windows, else `~/.config/gcloud`;
3. the metadata server of a Google Cloud runtime, if it answers within 2 seconds with `Metadata-Flavor: Google`.
   `GCE_METADATA_HOST` overrides its address (default `metadata.google.internal`), for both `application-default`
   and `compute-engine`.

If none is there, creating the client fails with `RawdataException` ("Cannot load the application-default
credentials"), whose cause says what to do: set `GOOGLE_APPLICATION_CREDENTIALS`, run `gcloud auth
application-default login`, or run on Google Cloud.

### How a token is obtained

- **Service account key** (`"type": "service_account"`): a JWT with the key's `client_email` as issuer, the scope,
  and the key's `token_uri` as audience (default `https://oauth2.googleapis.com/token`), valid for an hour and
  signed with the key (RS256, the key's `private_key_id` as `kid`), is exchanged for an access token at `token_uri`.
  The private key must be RSA in PKCS#8 PEM, as Google issues it.
- **gcloud user** (`"type": "authorized_user"`): the refresh token, client id and client secret are exchanged for an
  access token at `token_uri`.
- **Workforce identity federation user** (`"type": "external_account_authorized_user"`, written by
  `gcloud auth application-default login --login-config=…`): someone who signs in through the organisation's
  identity provider (SSO with Okta, Entra ID and the like) without a Google account. The refresh token is exchanged
  at `token_url` (default `https://sts.googleapis.com/v1/oauthtoken`), with the client id and secret in HTTP Basic;
  the file must have all three, as Google's libraries require. GCS accepts the federated token. A new refresh token
  in the answer is used from then on, in memory.
- **Impersonated service account** (`"type": "impersonated_service_account"`, written by `gcloud auth
  application-default login --impersonate-service-account=…`): the token of the file's `source_credentials` (a
  gcloud user, a workforce user or a key) asks IAM Credentials' `generateAccessToken` at
  `service_account_impersonation_url` for the account's token, for the storage scope, for an hour, through the
  file's `delegates`. A key as the source asks for the `cloud-platform` scope, which `generateAccessToken` needs, as
  Google's libraries do. If IAM refuses the source's token (401), the source fetches a new one and the call is tried
  once more. The user needs `roles/iam.serviceAccountTokenCreator` on the account.
- A user who signs in to Google through the organisation's SSO (Google Workspace or Cloud Identity with a SAML
  identity provider) gets an ordinary `authorized_user` file from `gcloud auth application-default login`.
- A `token_uri`, `token_url` or `service_account_impersonation_url` must be https, or this machine's loopback address
  (`localhost`, `127.0.0.1`, `[::1]`, for a local test server): a file with another `http://` one, or one without a
  host, is refused when the client starts, since the request carries the signed assertion, or the client secret and
  refresh token. Google's libraries no longer check these URLs at all, and leave checking a file from elsewhere to the
  application: only use credentials files you trust.
- A file whose `universe_domain` is not `googleapis.com` is refused: its tokens are not for Google's public
  endpoints.
- **Metadata server**: `GET /computeMetadata/v1/instance/service-accounts/default/token` with
  `Metadata-Flavor: Google` gives a token for the runtime's service account.

Every token request times out after 30 seconds.

A token is used until five minutes before it expires, or until half its lifetime is over if that is later (a token of 8
minutes is used for 4), and shared by all requests of the client. An answer without a positive `expires_in`, or an
`expireTime` already past, is a failure, as in Google's libraries, not a token fetched again on every request. If a
fetch fails while the held token is still good for more than three minutes (Google's libraries' expiration margin), the
held token is used and the fetch tried again a second later. One fetch runs at a time, outside any lock, and every
request that needs a token meanwhile takes its outcome: the token, or its failure, which stays the answer for a second,
so that while Google's token endpoint is down or hangs the waiting requests do not each ask it again, one after another.
If the thread that fetches is interrupted (a client closing), that is not the endpoint's failure: nothing is kept, and a
waiting request fetches again. A failed token request (an I/O error, a 5xx, a response without a token, or anything else
the fetch throws) is retried with the request that needed it, and is never reported as throttling. A refusal from Google
(any status but 200, 408, 429 and 5xx, such as 400 `invalid_grant`) fails at once and is not retried: retrying cannot
help. No credential's `toString` shows a secret.

### What is not supported

Workload identity federation for workloads (`"type": "external_account"`, a token from AWS, Azure or another OIDC
provider exchanged at STS) and any other file type are refused with `IllegalArgumentException` naming the type and
the supported ones. On GKE, Workload Identity works through the metadata server (`compute-engine` or
`application-default`).

The account needs to create, read, list and delete objects in the bucket; `roles/storage.objectUser` covers that.
Overwriting a metadata entry replaces an object, which GCS counts as a delete too.

## Failure modes and troubleshooting

| Symptom | Cause and fix |
|---|---|
| `IllegalArgumentException: Provider 'gcs' is missing configuration: [gcs.bucket-name, local-temp-folder]` | a required key is missing (the list names the missing ones); add it |
| `IllegalArgumentException: Missing configuration 'gcs.bucket-name'` (or `local-temp-folder`) | a required key is blank; give it a value |
| `IllegalArgumentException: Missing configuration 'gcs.service-account.key-file'` | `gcs.credential-provider` is `service-account`, the default, and no key file is set; set it, or choose another credential provider |
| `RawdataException: Cannot load the service-account credentials (gcs.credential-provider)` | the key file cannot be read; check the path and permissions |
| `IllegalArgumentException: Configuration 'gcs.endpoint' is plain http` | an `http://` endpoint with credentials would send the token in clear text; use https, or `gcs.credential-provider=none` for an emulator |
| `IllegalArgumentException: Configuration 'gcs.http.version' is http-3, which needs a Java runtime whose HTTP client has it` | the runtime is older than Java 26; run on 26 or later, or choose `http-1-1` or `http-2` |
| `IllegalArgumentException: Configuration 'gcs.http.connections' is at most 64` | choose 1 to 64 |
| `IllegalArgumentException: Credentials file … has type 'external_account'` | workload identity federation files for workloads are not supported; use a key, gcloud, or the metadata server |
| `Getting an access token for … failed: HTTP 400 … invalid_grant` | Google refused the credentials, at once and without retries: a revoked key, an expired or revoked sign-in, or a clock far off; run `gcloud auth application-default login` again (with `--login-config` for a workforce pool) or issue a new key |
| `Getting an access token for service account … impersonated by … failed: HTTP 403` | the user lacks `roles/iam.serviceAccountTokenCreator` on the account, or a delegate on the next |
| `IllegalArgumentException: … has no RSA private key in PKCS#8 PEM` | the key file is damaged or not a Google service account key |
| `RawdataException: Cannot load the application-default credentials` | none of the three sources was found; see [Application Default Credentials](#application-default-credentials) |
| `IllegalArgumentException` naming `gcs.prefix` | the prefix starts with `/`, or is longer than 659 bytes |
| `RawdataException … Listing the bucket … failed: HTTP 404` (or `Uploading … failed: HTTP 404`) | the bucket does not exist, or the name is wrong |
| `RawdataException … HTTP 403 …` | the account may not do that in the bucket; grant `roles/storage.objectUser` or equivalent |
| `RawdataException … HTTP 401` | the token was refused twice; check the account, its key, and the machine's clock |
| `RawdataWriterConflictException` | another process wrote the topic; only one process may write a topic. Stop one of them; a new client starts from the topic's end |
| "The store is unavailable: uploads of topic … are held back by the circuit breaker" on `publish`, `flush` or a producer's `close` | uploads failed for the whole retry budget `avro-file.upload.circuit-breaker.failures` (3) times in a row, for example during an outage; the windows stay sealed in `local-temp-folder`, and the same client uploads them in order once a trial upload succeeds |
| messages are not visible right after `publish` | they are visible once their window is uploaded: after `avro-file.max.seconds`, past `avro-file.max.bytes`, or when the producer closes |
| `IllegalArgumentException: A metadata key is at most 127 bytes in UTF-8` | the key is over the limit of every provider; see [name limits](#name-limits) |
| `IOException: Generation … of … is gone` | a segment was replaced or deleted by hand while a consumer read it; segments are written once and must not be changed |
| uploads slow down under load | GCS is throttling (429, 503); the client lowers its concurrent uploads by itself. Large windows on a slow link may also time out (5 minutes per attempt), which counts as throttling; lower `avro-file.max.bytes` |

Things to keep in mind:

- **The upload window** has its own rules: one process per `local-temp-folder`, a close timeout below the
  platform's grace period, and heap for the uploads; see the Avro engine's
  [graceful shutdown](rawdata-client-provider-avro.md#graceful-shutdown) and
  [choosing values](rawdata-client-provider-avro.md#choosing-values).
- **The bucket is checked once.** A bucket deleted while a client runs then reads as missing objects for that
  client.
- **Do not change objects under the prefix by hand.** The engine relies on segments numbered without gaps and never
  replaced.

## Testing

### How the module is tested

| Test | What it checks | Against |
|---|---|---|
| `GcsContractTest` | the provider contract (`AvroClientContractTest`, which extends `RawdataClientContractTest`), unchanged, with a missing bucket declared | `fsouza/fake-gcs-server` in Docker (Testcontainers) |
| `GcsStoreContractTest` | the Avro store contract (`AvroStoreContractTest`), and generation pinning beyond the start that open read | the fake GCS server |
| `GcsProviderTest` | the objects in the bucket, the HTTP version and connections, and the configuration checks | the fake GCS server |
| `GcsClientTest` | retries, statuses, the CRC32C header, name encoding, paging, token retries and the 401 refresh, and the start of an object (its generation and size from the headers, a missing, empty or undescribed one) | a local `jdk.httpserver` playing GCS |
| `GcsIntegrityTest` | the lost-response check by size and CRC32C, timeouts reported as throttling, a token endpoint's timeout not reported, an interrupted request not retried, a metadata write that keeps losing gives up | a local server, and an HTTP client that always times out |
| `GcsCredentialsTest` | the JWT, refresh tokens, the metadata server, token lifetimes, one fetch for requests refused together, a fetch that fails or is interrupted, Application Default Credentials in Google's order, refused file types | a local server playing Google's token endpoint and the metadata server |
| `GcsFederatedCredentialsTest` | workforce identity federation users (STS, HTTP Basic, a rotated refresh token) and impersonated service accounts (`generateAccessToken`, delegates, the expire time), their refusals and failures | a local server playing Google's STS, token endpoint and IAM Credentials |
| `GcsHttpTest` | requests spread over the HTTP clients in turn; closing shuts down only the clients it made | nothing |
| `GcsLiveContractTest` | the provider contract, unchanged but with 5 minutes per test instead of 60 seconds (every request crosses the internet), on the default HTTP version or `-Drawdata.gcs.live.http-version` | a real bucket, only with `-Drawdata.gcs.live=true` |
| `GcsTransportBenchmarkTest` | upload throughput and range-read latency of an HTTP version and number of connections; reports, asserts nothing | a real bucket, only with `-Drawdata.gcs.bench=true` |
| `GcsLiveCredentialsTest` | a token fetched again when GCS refuses it (401), for the credentials file of the run (a gcloud user or a service account key); a gcloud user's token fetched again when it expires | Google, only with `-Drawdata.gcs.live=true` |

The tests run on the class path, because Testcontainers' dependencies are automatic modules with split packages; the
JPMS smoke test (`src/it/jpms/run.sh`) covers the module path against a fake GCS. They need Docker. Run them with:

```sh
./mvnw -pl rawdata-client-provider-gcs -am verify
```

The **live tests** run the contract against a real bucket, only with `-Drawdata.gcs.live=true`; CI never runs them.
The bucket is `-Drawdata.gcs.live.bucket` (required). Credentials are `application-default` by default, from the
file in `GOOGLE_APPLICATION_CREDENTIALS`; with a service account key that can reach only the test bucket, choose
`service-account`:

```sh
./mvnw verify -pl rawdata-client-provider-gcs -am -Drawdata.gcs.live=true -Drawdata.gcs.live.bucket=<bucket> \
    -Drawdata.gcs.live.credential-provider=service-account -Drawdata.gcs.live.key-file=<key file>

GOOGLE_APPLICATION_CREDENTIALS=<file> ./mvnw verify -pl rawdata-client-provider-gcs -am \
    -Drawdata.gcs.live=true -Drawdata.gcs.live.bucket=<bucket>
```

A run writes under `rawdata-client-test/<random>/` and removes it afterwards. To run the contract on another HTTP
version, add `-Drawdata.gcs.live.http-version=http-2`; for `http-3`, also run the tests on a Java 26 or later
runtime, keeping the build on 17: `-Djvm=<path to java>`.

The **benchmark** prints one line per run. It takes the live tests' bucket and key file (without a key file, the
metadata server's account), and
`-Drawdata.gcs.bench.version` (`HTTP_1_1`, `HTTP_2`, `HTTP_3`), `.clients`, `.segments`, `.segment-mib` and
`.concurrency`:

```sh
./mvnw test -pl rawdata-client-provider-gcs -Dtest=GcsTransportBenchmarkTest -Drawdata.gcs.bench=true \
    -Drawdata.gcs.live.bucket=<bucket> -Drawdata.gcs.live.key-file=<key file> \
    -Drawdata.gcs.bench.version=HTTP_2 -Drawdata.gcs.bench.clients=8 -Drawdata.gcs.bench.segments=32
```

### Testing code that uses the provider

- **Unit tests**: code written against the API needs no GCS. Use the `memory` provider; every provider passes the
  same contract, so behaviour is the same.
- **Integration tests against an emulator**: run `fsouza/fake-gcs-server` and point the provider at it with
  `gcs.credential-provider=none` and `gcs.endpoint`. Create the bucket first; the emulator does not create it for
  you.

```java
GenericContainer<?> gcs = new GenericContainer<>("fsouza/fake-gcs-server:1.56.1")
        .withExposedPorts(4443)
        .withCommand("-scheme", "http", "-port", "4443", "-backend", "memory")
        .waitingFor(Wait.forHttp("/storage/v1/b").forPort(4443));
gcs.start();
String endpoint = "http://" + gcs.getHost() + ":" + gcs.getMappedPort(4443);
// create the bucket: POST {endpoint}/storage/v1/b?project=test with body {"name":"rawdata"}

Map<String, String> configuration = Map.of(
        RawdataClient.PROVIDER_KEY, "gcs",
        "gcs.bucket-name", "rawdata",
        "gcs.credential-provider", "none",
        "gcs.endpoint", endpoint,
        "gcs.listing.min-interval-seconds", "0",   // consumers look for new messages at once
        "local-temp-folder", Files.createTempDirectory("rawdata-buffer").toString(),
        "avro-file.max.seconds", "1");             // windows upload after a second
```

Messages become visible when their window is uploaded. In a test, close the producer before you read, or keep
`avro-file.max.seconds` low and let the consumer wait with `receive` or `receiveUpTo`.

- **Against a real bucket**: use `gcs.credential-provider=application-default` after `gcloud auth
  application-default login`, and a prefix per run so runs do not see each other's topics.

## Reference

The module exports no package. Its one public type is the provider, which the service loader finds; applications
use it through `RawdataClient.create`.

| Type | Visibility | Role |
|---|---|---|
| [`GcsRawdataClientInitializer`](../../rawdata-client-provider-gcs/src/main/java/io/descoped/rawdata/provider/gcs/GcsRawdataClientInitializer.java) | public, `@ProviderName("gcs")` | the provider: `Set<String> configurationKeys()` returns the required keys (`gcs.bucket-name`, `local-temp-folder`); `RawdataClient initialize(Map<String, String> configuration)` reads the configuration and returns an `AvroRawdataClient` on a `GcsAvroStore` |
| [`GcsAvroStore`](../../rawdata-client-provider-gcs/src/main/java/io/descoped/rawdata/provider/gcs/GcsAvroStore.java) | package-private | the `AvroStore` on a bucket: object names, preconditions, the lost-response check, generation pinning, the bucket check |
| [`GcsClient`](../../rawdata-client-provider-gcs/src/main/java/io/descoped/rawdata/provider/gcs/GcsClient.java) | package-private | the JSON API calls on `java.net.http`, with retries, backoff, the 401 refresh and the throttling report |
| [`GcsHttp`](../../rawdata-client-provider-gcs/src/main/java/io/descoped/rawdata/provider/gcs/GcsHttp.java) | package-private | the HTTP clients of `gcs.http.version` and `gcs.http.connections`, used in turn, shut down on close (Java 21 and later) |
| [`GcsCredentials`](../../rawdata-client-provider-gcs/src/main/java/io/descoped/rawdata/provider/gcs/GcsCredentials.java) | package-private | tokens: `ServiceAccount`, `AuthorizedUser`, `WorkforceUser`, `Impersonated`, `MetadataServer`, and `NONE`; a fetch at a time through the engine's `AvroSingleFetch` |
| [`module-info.java`](../../rawdata-client-provider-gcs/src/main/java/module-info.java) | | requires `io.descoped.rawdata.provider.avro`, `java.net.http`, `com.fasterxml.jackson.databind`; provides `RawdataClientInitializer` |

Types from other modules that you meet with this provider: `RawdataClient`, `RawdataProducer`, `RawdataConsumer`,
`RawdataMetadataClient`, `RawdataException` and `RawdataWriterConflictException` in the
[API](rawdata-client-api.md); `AvroRawdataClient` (with `flush(String topic)`) and `AvroUploadWindow` in the
[Avro engine](rawdata-client-provider-avro.md).

## See also

- [Concepts](../concepts.md): topics, messages, ids, order, one writer per topic.
- [Tutorial](../tutorial.md): from nothing to a producer and a consumer.
- [rawdata-client-api](rawdata-client-api.md): the API every provider implements.
- [rawdata-client-provider-avro](rawdata-client-provider-avro.md): the engine, the upload window, closing and
  recovery after a crash.
- [rawdata-client-provider-filesystem](rawdata-client-provider-filesystem.md) and
  [rawdata-client-provider-s3](rawdata-client-provider-s3.md): the same engine on a folder and on S3.
- [rawdata-client-tck](rawdata-client-tck.md): the contract this provider passes.
- [rawdata-copy-util](rawdata-copy-util.md): copy topics to and from GCS.
