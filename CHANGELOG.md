# Changelog

## 3.2.2

Rawdata Client 3.2.2 lets the `filesystem`, `gcs` and `s3` providers recover from a full local disk without
restarting the application, and brings the libraries it depends on up to date.

### Upgrading from 3.2.1

Nothing to change: the API and the stored data are the same.

### Fixes

- **`filesystem`, `gcs` and `s3` recover from a full disk without a restart.** A failure of the local disk under
  `local-temp-folder`, such as a full disk, fails the topic's writer, and until now every later producer of the
  topic failed with it, until the client was created again. Now the client's next producer of the topic starts a new
  writer, which uploads the windows left on disk, in order, before it returns. The producers that got the failure
  keep failing; close them. A `RawdataWriterConflictException` (another process writes the topic) still stops the
  client writing the topic.

### Dependencies

- Jackson 2.23.1, used by the Avro engine of `filesystem`, `gcs` and `s3`.
- The Python package on PyPI is now published with PyPI's trusted publishing, and its files carry PyPI's attestations,
  so you can check that this repository's release workflow built them.

## 3.2.1

Rawdata Client 3.2.1 stops passing JSpecify on to your application. The API's nullness annotations work as before,
but your build no longer needs the JSpecify jar.

### Upgrading from 3.2.0

- **Your build no longer gets JSpecify.** `org.jspecify:jspecify` is now an optional dependency, and the API module
  no longer requires it transitively, so an application compiles, runs and links (`jlink`) without it. The API's
  nullness annotations are still in its class files, and Kotlin still reads them.
- Add JSpecify yourself (`provided` or `compileOnly` is enough) if your code uses its annotations, if you run
  `jdeps` on the rawdata jars (or pass `--ignore-missing-deps`), or if a Kotlin declaration's inferred type is a
  nullable API value, such as `fun last(client: RawdataClient) = client.lastMessage(topic)`. Kotlin then reports
  "type annotation class 'org.jspecify.annotations.Nullable' of the inferred type is inaccessible"; writing the
  type (`: RawdataMessage?`) fixes it too.

## 3.2.0

Rawdata Client 3.2.0 brings the client to four more languages, removes the AWS SDK, gives every provider the same
durability guarantees, and fixes a long list of edge cases found in a full review of the code.

Documentation: https://rdc.descoped.io

### Highlights

#### Rust, Python, TypeScript and Go clients

Rawdata now works from four more languages. Each client talks to the Java client through a small bridge process and
has the same API as the others. Each passes the same conformance tests against the bridge built from the same commit.
You don't need Java installed: the runtime comes with the package or is downloaded and checked on first use.

```sh
cargo add rawdata-client                                        # Rust 1.96+
pip install rawdata-client                                      # Python 3.11+, also free-threaded
npm install @descoped/rawdata-client                            # Node.js 22+
go get github.com/descoped/rawdata-client-project/clients/go/v3 # Go 1.26+
```

The bridge (`rawdata-bridge-3.2.0.zip`) and a prebuilt runtime for linux-x64, linux-arm64, macos-arm64 and
windows-x64 are attached to this release. See [Other languages](https://rdc.descoped.io/docs/languages/).

#### S3 without the AWS SDK

The `s3` provider now talks to S3 directly over the JDK's own HTTP client. It needs 9 jars instead of 47, about
12 MB less. Uploads are as fast as before, and reads during uploads are faster. It still reads your AWS credentials
the usual way: environment, profiles, roles, web identity, containers, EC2 instances, `credential_process` and AWS
SSO (IAM Identity Center). HTTP/2 and HTTP/3 are available as options.

#### A publish that returned is never lost

Two guarantees now hold in every provider, and the test suite checks them:

- When `publish` returns, the messages survive a crash of the process.
- Once you have a producer for a topic, `lastMessage` shows everything the topic will hold, even after a crash. So
  resuming from `lastMessage` no longer writes anything twice.

#### Storage outages no longer stop your writer

On `filesystem`, `gcs` and `s3`, an upload that keeps failing no longer breaks the producer. A circuit breaker holds
uploads back while the store is down and sends the waiting data, in order, when it comes back. Nothing is lost,
however long the outage. If the outage lasts so long that too much is waiting, `publish` fails fast instead of
filling the disk.

#### PostgreSQL: a table set per topic

Each topic now has its own tables, as in 2.x, so data of different sensitivity never shares a table and can be
granted separately. Data written by 3.1 is moved once (see Upgrading).

#### Also new

- **gcs:** sign-in through your organisation's SSO (workforce identity federation), and an impersonated service
  account. The HTTP version is configurable. Opening a segment takes one request instead of two.
- **postgres:** optional settings for a lock timeout on publish, TCP keep-alive, and TLS (`ssl-mode`,
  `ssl-root-cert`).
- **Kotlin-friendly API:** nullability is marked with JSpecify, so Kotlin sees which values can be null.
  `receive(Duration)` is new, and `receiveAsync()` returns `CompletableFuture<RawdataMessage>`.
- **Limits that are the same everywhere:** the size of a position and of one publish call are configurable, and
  every provider enforces them the same way before anything is written.
- **A documentation site** at https://rdc.descoped.io, checked against the code.

### Upgrading from 3.1

Most applications only need to change the version. Read on if you use PostgreSQL, write your own provider, or
depend on the exact errors.

**PostgreSQL (action needed if you have 3.1 data).** Start one client once with `postgres.migrate-3.1=true`. It moves
each topic into its own tables, one transaction per topic, and can resume if stopped. The old tables are renamed
`rawdata_v31_*` and kept. Without the setting, a 3.2 client refuses to start on unmoved 3.1 data, so your topics
never look empty by mistake. A writer now needs `USAGE, CREATE` on the schema.

**Limits.** A position may be at most 2000 bytes (`rawdata.limits.max-position-bytes`), and one publish call at most
256 MiB (`rawdata.limits.max-publish-bytes`, up to 512 MiB). A metadata key may be at most 127 bytes. Calls over a
limit are refused with `IllegalArgumentException`, and nothing is written. Data already stored is always readable.

**Behaviour that changed:**
- On `filesystem`, `gcs` and `s3`, `producer(topic)` can now throw. That's where crash recovery runs, so errors that
  used to appear at the first `publish` appear here.
- `avro-file.max.bytes` above 1 GiB is refused when the client is created. Larger windows could never upload.
- Text containing an unpaired surrogate (half an emoji) is refused in positions, ordering groups, content keys and
  metadata keys. Before, it was silently stored as `?`.
- gcs: the default is now HTTP/1.1, which measured much faster for parallel uploads. A plain `http://` endpoint is
  refused unless credentials are off.
- `RawdataClient.create` fails the same way in every provider: `IllegalArgumentException` for bad configuration,
  `RawdataException` when the provider can't start.
- Metadata `keys()` are sorted in the same order in every provider.
- `rawdata-copy` has a new exit status, 3, for failures that running again won't fix.
- The API now brings `org.jspecify:jspecify` (annotations only) and `service-provider-api` 3.1.1.

**For provider authors:** the SPI and the TCK changed. `OrderedRawdataProducer` takes the limits, and the TCK's
store hooks are now abstract. See the changelog.

### Fixes

A full review of the code and its concurrency found and fixed these, among others:

- A cancelled or timed-out `receiveAsync` no longer loses a message.
- A failed read in `receiveUpTo` no longer drops the messages it had already taken.
- `flush` and closing a producer no longer hang under load.
- Crash recovery never deletes data that may hold returned publishes; damaged files are set aside, not removed.
- A removed or unmounted storage folder, or a missing bucket, fails loudly instead of reading as empty.
- postgres: a dropped connection during commit no longer blocks the writer; a second writer is always detected.
- s3 and gcs: a cut-off response is retried, never taken as complete, and a credential service that is down is no
  longer asked again for every request.
- A thread with its interrupt flag set can use the client normally in every provider.

Every change in detail is in [the changelog as tagged](https://github.com/descoped/rawdata-client-project/blob/v3.2.0/CHANGELOG.md).

## 3.1.0

3.1.0 makes an id unique within a topic, in every provider. Before, each provider handled a repeated id its own
way.

### What changed

- **Publishing the same message again does nothing.** A writer that repeats its last step after a failure, or a copy
  that runs again, no longer writes anything twice. "The same" means the same id, position, ordering fields and
  content.
- **A different message under an id that is taken is refused** with the new `RawdataDuplicateIdException`, and
  nothing of that publish call is written.
- `filesystem`, `gcs` and `s3` check an id you give yourself against what the topic already holds. Generated ids
  need no check and cost nothing extra.
- Builds that use rawdata can now find SNAPSHOT versions at https://maven.descoped.io/. Releases still come only from
  Maven Central.

### Upgrading from 3.0

- Before, `memory` replaced a message with a repeated id, `postgres` refused even an identical one, and `filesystem`,
  `gcs` and `s3` stored both, so readers saw the id twice. Code that relied on one of these behaviours should expect
  the new rule.
- `filesystem`, `gcs` and `s3` topics written before 3.1.0 may already hold an id twice; readers still see both.
- For provider authors: the rule is in `io.descoped.rawdata.api.spi.RawdataDuplicates`, and the TCK checks it.

## 3.0.1

3.0.1 goes back to 2.x's handling of ids you give yourself: they're accepted in any order.

### What changed

- **Ids you give are kept in any order again.** 3.0.0 refused an id that wasn't greater than the topic's last one.
  That broke applications that make their ids first and publish from several threads. Ids the client generates
  still always follow the topic's greatest id.
- **What readers can rely on:** a reader of a finished topic, starting from the beginning, gets every message once.
  A reader that follows a topic while it's still written may miss a message whose id lands behind its position.
- `filesystem`, `gcs` and `s3` keep messages in the order they were published, and cursors find messages as in 2.x.

### Upgrading from 3.0.0

- `publish` no longer throws `IllegalArgumentException` for a lower id. If you relied on that, for example to notice
  a copy that ran twice, you no longer get it.
- Repeated ids aren't checked in this version (3.1.0 adds the check).

## 3.0.0

3.0.0 is a clean break from 2.x. All modules now live in one repository and are released together, with new ids, a
simpler reading API, new storage layouts and a new S3 provider. It doesn't read data written by 2.x, and there is no
migration. It needs Java 17 or newer.

### Highlights

- **One repository, one version.** Every module is released together, and `rawdata-client-bom` keeps their versions
  in line.
- **Swap providers freely.** A new test kit, `rawdata-client-tck`, holds the contract every provider passes
  unchanged, so `memory`, `postgres`, `filesystem`, `gcs` and `s3` behave the same.
- **New `s3` provider** for Amazon S3 and S3-compatible stores, with the same layout as `gcs`.
- **`gcs` without Google's libraries.** It talks to Google Cloud Storage directly and signs in the usual ways
  (service account keys, gcloud, the metadata server, Application Default Credentials). About 56 jars fewer: the copy
  tool's zip went from 61 MB to 7 MB.
- **A copy tool**, `rawdata-copy`, copies topics between stores, keeping ids and order. Run it again and it
  continues where it stopped. It's on the GitHub release, not on Maven Central.
- **Durable uploads for `filesystem`, `gcs` and `s3`.** A producer buffers on local disk and uploads one file per
  window, as in 2.x, but fixed. Windows close on time even without new publishes. After a crash, a restarted writer
  uploads what was left. Every upload is checked with a CRC32C, and uploads adapt to throttling.
- **Large segments are read in ranges**, never downloaded whole: a seek reads only headers.
- Every module is a Java module (JPMS) and also works on the class path.
- Documentation for users and developers in `docs/`.

### Upgrading from 2.x

- **Ids are UUIDv7** (`java.util.UUID`) instead of ULIDs. `RawdataIds` makes, checks and orders them;
  `beginningOf(timestamp)` moved there, and `RawdataProducer.nextMonotonicUlid` is gone.
- **Reactive streams are gone** (`RawdataFlows`, `RawdataPublisher`, `RawdataSubscriber`). Read with `receive`, the
  new `receiveUpTo` for batches, or `receiveAsync`. `RawdataCopy.copy` copies a topic.
- **Only one process writes a topic.** A publish that finds another process wrote the topic fails with the new
  `RawdataWriterConflictException` and writes nothing.
- **Stricter input.** Topic names are 1 to 100 of `A-Z a-z 0-9 _ . -`, starting with a letter or digit. NUL is
  refused in positions, ordering groups, content names and metadata keys.
- **A store that doesn't exist fails** (a bucket, a database) instead of reading as empty.
- `RawdataMessage` is built only with its builder. After `close()`, every method throws `RawdataClosedException`.
- **postgres:** PostgreSQL 18 only. Topics share three tables (3.2.0 gives each topic its own again). Required
  settings are `postgres.driver.user`, `.password` and `.database`.
- **filesystem and gcs:** the Avro engine is its own module, `rawdata-client-provider-avro`, and the packages moved
  from `io.descoped.rawdata.avro`. The storage layout is new. The 2.x settings still work and now have defaults.
- An id you give had to be greater than the topic's last one. 3.0.1 drops that rule.

### Fixes from 2.x

- postgres: SQL built from topic names, tables dropped when a topic was missing, a commit on `close()`, messages of
  the same millisecond out of order, and races in the consumer's read-ahead.
- filesystem and gcs: files started in the same millisecond hid each other; a failed upload deadlocked the producer;
  a quiet producer never uploaded; a topic name could escape the storage folder; file handles leaked; a cursor at the
  start of a millisecond skipped it.

## 2.0.0

The last release of the separate module repositories (`rawdata-client-api`, `rawdata-client-provider-postgres`,
`rawdata-client-provider-gcs`); their history is in this repository, with tags such as `rawdata-client-api/2.0.0`.
Released by Descoped in 2024 from its fork of Statistics Norway's repositories, with the packages moved to
`io.descoped`.
