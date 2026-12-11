# CLAUDE.md

Guidance for Claude Code in this repository.

## What this is

The Descoped rawdata client: `RawdataClient`, a provider based API for writing and reading ordered streams of raw
data messages (topics of messages ordered by UUIDv7 id, with binary content and per-topic metadata), its providers, and a
tool that copies topics between providers. One Maven reactor, group `io.descoped.rawdata`, owned by Descoped.

| Module | JPMS module | Role |
|---|---|---|
| `rawdata-client-project` (root) | n/a | parent and aggregator |
| `rawdata-client-bom` | n/a | BOM of the modules below |
| `rawdata-client-api` | `io.descoped.rawdata.api` | `RawdataClient`, `RawdataClientInitializer` (the provider service, on `io.descoped.spi:service-provider-api`), the `memory` and `discard` providers, `RawdataIds` (UUIDv7), `RawdataCopy`; `io.descoped.rawdata.api.spi`: `PollingRawdataConsumer` and `OrderedRawdataProducer`, the base classes of the postgres and Avro providers |
| `rawdata-client-tck` | `io.descoped.rawdata.tck` | the TCK: `RawdataClientContractTest`, the provider contract as abstract JUnit 6 tests (its own tests run it for `memory`), and `AvroStoreContractTest` (`io.descoped.rawdata.tck.avro`) for the Avro engine's stores; depends on the engine |
| `rawdata-client-provider-postgres` | `io.descoped.rawdata.provider.postgres` | provider `postgres`: PostgreSQL 18 only, HikariCP, pgjdbc; per topic its own tables `rawdata_<n>_message`, `_content`, `_metadata`, numbered by the registry `rawdata_topic` in the schema `postgres.schema` |
| `rawdata-client-provider-avro` | `io.descoped.rawdata.provider.avro` | the Avro engine (`AvroRawdataClient` on an `AvroStore`) that filesystem, gcs and s3 share; not a provider; its own tests cover the upload window's failure paths |
| `rawdata-client-provider-filesystem` | `io.descoped.rawdata.provider.filesystem` | provider `filesystem`: the Avro engine on a local folder |
| `rawdata-client-provider-gcs` | `io.descoped.rawdata.provider.gcs` | provider `gcs`: the Avro engine on a Google Cloud Storage bucket, through GCS's JSON API on `java.net.http` with Google's OAuth 2.0 done in-house (`GcsClient`, `GcsCredentials`); no Google libraries |
| `rawdata-client-provider-s3` | `io.descoped.rawdata.provider.s3` | provider `s3`: the Avro engine on an Amazon S3 bucket, through S3's REST API on the JDK's `HttpURLConnection` (HTTP/1.1) and `java.net.http` (HTTP/2, HTTP/3), with SigV4 and AWS's credential and region chains done in-house (`S3Client`, `S3Signer`, `S3Credentials`, `AwsSso` for IAM Identity Center profiles); no AWS SDK (test scope only) |
| `rawdata-copy-util` | `io.descoped.rawdata.copy` | `rawdata-copy` (`RawdataCopyTool`): a command-line tool that copies topics between providers and clouds, resuming after the target's last id; distributed as `rawdata-copy-<version>.zip` (jar and `lib/`) on GitHub releases, not on Central and not in the BOM |
| `rawdata-bridge` | `io.descoped.rawdata.bridge` | `RawdataBridge`: a process that runs a rawdata client for a host in another language (Rust, Go, Python, TypeScript), with a protobuf protocol (`src/main/proto/rawdata_bridge.proto`, a codec of its own, no protobuf library at run time) on its stdin and stdout; and the `bridge` provider, its Java client, through which the TCK runs unchanged; distributed as `rawdata-bridge-<version>.zip` on GitHub releases, not on Central and not in the BOM; its `build-runtime` command (`RuntimeBuilder`) links a jlink runtime of the chosen providers, and the releases carry one per platform (`runtimes.yml`) |
| `rawdata-client-coverage` | n/a | build only: the reactor's JaCoCo report (profile `coverage`), every module's classes with every module's tests, which SonarCloud imports once for the whole project (`sonar.coverage.jacoco.aggregateXmlReportPaths`); never deployed or released |

Next to the reactor, `clients/` holds the language clients on the bridge, each built with its own toolchain and
tested against the bridge of the same commit: `clients/rust` (crate `rawdata-client`, Rust 1.96, edition 2024),
`clients/python` (package `rawdata-client`, Python 3.11, also free-threaded, no dependencies: a protocol codec of
its own), `clients/typescript` (npm package `@descoped/rawdata-client`, Node.js 22, no dependencies; the runtime in a package
per platform) and `clients/go` (module `…/clients/go/v3`, Go 1.26, the standard library only; the runtime downloaded and
checked against a pinned SHA-256).

Until 2026-11 every module was a repository of its own; their histories were imported here with `git filter-repo`
(old tags prefixed with the module name, e.g. `rawdata-client-api/2.0.0`). 3.0.0 is the first version built from
this repository.

## Invariants (never violate)

- **Java 17 baseline** (`maven.compiler.release` 17): every class file is Java 17 whatever JDK builds it. CI builds
  and tests on JDK 17 only (`ci.yml`). Nothing above Java 17 in main or test code.
- **3.0.0 is a clean break.** No backward-compatibility shims, deprecated aliases, data-migration code or migration
  guides for 2.x (owner's decision, 2026-11-17).
- **One reactor, one version.** Every module inherits the root POM and is released with it; modules depend on each
  other with `${project.version}`. Dependency versions are properties in the root POM, not `dependencyManagement`, so
  the BOM manages the rawdata modules only.
- **Predictable transitive dependencies.** Applications add these modules next to their own libraries, so every
  module's compile and runtime tree has one version of each library (enforcer `dependencyConvergence`; test and
  provided scope, which applications never get, are excluded). When two libraries bring different versions, the module
  that first needs it declares it at the newest version (a property in the root POM) and excludes it from the others:
  slf4j-api from HikariCP and Avro, Jackson and commons-codec from Avro, JSpecify from JUnit. Build and test locally on JDK
  17, as CI does: a newer javac gives fewer warnings, and warnings fail the build.
- **JPMS.** Every module is a named module, with a `module-info` (the gcs exception ended when gcs dropped Google's
  client libraries, 2026-11-18). Applications can put every module and its dependencies on the module path, or
  everything on the class path; the JPMS smoke test runs both. A module whose exported API exposes another module's
  types `requires transitive` it. The API module declares `uses` for `RawdataClientInitializer`. Providers are
  registered both with `provides` in `module-info.java` and in `META-INF/services`, so they work on the module path
  and the class path.
- **Only one process writes a topic** (owner's principle, 2026-11-18). Several producers of that process's client may
  publish; consumers may be anywhere. Every provider detects another writer and fails with
  `RawdataWriterConflictException`: postgres records its client as the topic's writer in the registry
  (`rawdata_topic.writer`), so another writer is found whatever ids it gave; the Avro providers remember where they
  last wrote the topic (before the first write, where it ended, when their first producer is created) and find what
  was added after it. postgres throws from that `publish`, writing nothing. The Avro
  providers find it when a window opens or uploads, so a later `publish`, `flush` or `close` throws, and the windows
  not uploaded are kept as `*.invalid`, never written. Nothing supports or tests several writing processes keeping
  a common order.
- **Design and architecture are Ove's decisions** (2026-11-18). Learn how 2.x does it (old tags such as
  `rawdata-client-provider-gcs/2.0.0`) and ask him before changing a design; fix 2.x's bugs without replacing its
  design. Rawdata Client is a lightweight, cheap way to stream over object storage, not a pubsub or Kafka competitor.
- **One contract for every provider, the TCK.** Everything an application can see through the API behaves the same
  in every provider, so providers can be swapped (owner's decision, 2026-11-18), and `RawdataClientContractTest`
  checks it; a provider is compliant only if it passes it unchanged. A behaviour test goes in the TCK, never in one
  provider's tests, which only check internals (SQL, files and objects, configuration, credentials). Stores of the
  Avro engine also pass `AvroStoreContractTest`. Limits are the same in every provider for a given configuration (Ove, 2026-11-27, 2026-11-28),
  and the API checks them before anything is written (`spi.RawdataLimits`): the application configures a position's
  length and a publish call's size (`rawdata.limits.max-position-bytes`, default 2000;
  `rawdata.limits.max-publish-bytes`, default 256 MiB, at most 512 MiB, which every store holds); a metadata key is at
  most 127 bytes in UTF-8 (the filesystem's file name). No store limits a position or content key further. NUL and unpaired surrogates are refused in positions, ordering groups, content names and metadata keys by the API. A store that does not exist fails with `RawdataException`, never reads as empty. Topic names are
  validated and never spliced into SQL, file paths or object names. One exception, by the owner's decision of
  2026-11-19 to follow 2.x: given ids are kept in any order, and where a lower id published later is read (id order
  in memory and postgres, publish order in the Avro providers) and what `lastMessage` returns depend on the provider.
  The TCK checks only what is common: every message of a completed topic is read once. An id is unique within a topic
  in every provider (owner's decision, 2026-11-23): the same message again is a no-op, a different one is refused with
  `RawdataDuplicateIdException`, and the TCK checks it.
- **Ids are UUIDv7** (`RawdataIds`), laid out as PostgreSQL 18's `uuidv7()` (48-bit milliseconds, version 7, 12-bit
  sub-millisecond fraction, variant, 62 random bits) and ordered by `RawdataIds.ORDER` (unsigned, as PostgreSQL
  orders `uuid`), never by `UUID.compareTo`, which is signed. No ULID library (owner's decision, 2026-11-17).
- **Pull, not reactive streams.** Consumers are pulled (`receive`, `receiveUpTo`); there is no `Flow` API (owner's
  decision, 2026-11-17, to revisit when the JDK offers something better than `Flow`).
- **Always the latest stable version** of every library, plugin, action and engine (PostgreSQL 18). Pre-releases
  (milestones, RCs, alphas) only on request. Old and outdated code and configuration is removed, not carried along.
- **Releases only with the owner's go-ahead.** A release (`release:prepare`, the `Release` workflow and the clients'
  publish workflows) is made only on his explicit word, such as "release 3.2.0", which approves every step.
- **Publishing.** Releases only on the owner's word, to Maven Central; SNAPSHOTs only from CI to
  `https://maven.descoped.io/`. Never add `<distributionManagement>`, and no AWS account ID or CodeArtifact endpoint
  in any public file (POM, workflow, deployed POM, CI log). The language clients go only to their registries
  (crates.io, PyPI, npm; Go by the tag `clients/go/v<version>`, which only its workflow pushes), each by its
  `clients-<language>-publish.yml`, started after the GitHub release. The copy tool and the bridge are not on
  Central; their zips go on the GitHub release. How it is done: [releasing](../RELEASING.md).
- **SonarCloud**: one project, `descoped_rawdata-client-project`, for the whole reactor.

## Testing

- The API's tests are JUnit 6 in a test module of their own (`open module io.descoped.rawdata.api.test`). The
  provider contract is `RawdataClientContractTest` in `rawdata-client-tck`; a provider's test extends it with the
  provider's configuration.
- The postgres tests are JUnit 6: the shared contract and the provider's own tests, on a real PostgreSQL 18
  (`postgres:18-alpine`) through Testcontainers, so the build needs Docker. They run on the class path (Testcontainers'
  dependencies are automatic modules with split packages). `docker-compose.yml` in the postgres module starts
  PostgreSQL 18 for manual runs (port 5432, user and database `rdc`, password `rdc`).
- **IntelliJ IDEA** ignores Surefire's `useModulePath=false` and runs the avro, postgres, filesystem, gcs, s3,
  copy-util and bridge tests on the module path, patched into the main module. A profile `intellij` in those POMs, active only under
  IntelliJ's import (property `idea.maven.embedder.version`), gives its test runs the `--add-reads`/`--add-opens` they
  need through Surefire's `argLine`. Maven and CI never activate it. The root POM's empty `argLine` property keeps
  `@{argLine}` defined when JaCoCo does not set it.
- **Postgres invariants** (Ove, 2026-11-28): each topic has tables of its own, as in 2.x, so data of different
  sensitivity never shares a table; one schema per class of data (`postgres.schema`). The registry `rawdata_topic`
  numbers topics, and tables are named by the number, never by the topic, which is always a bind parameter, never SQL
  text. A topic is created at its first write, in one transaction, under an advisory lock; nothing is ever dropped;
  reading never creates. The position is stored raw and indexed by `hashtextextended(position, 0)`, computed by
  PostgreSQL in a stored generated column, `COLLATE "C"`; the client never hashes, and `rawdata_probe` stops a start
  if the server's hash changed. A publish holds the topic's advisory lock (`pg_advisory_xact_lock(TOPIC_LOCK, oid)`,
  the OID of the topic's message table, so topics of different schemas never share it) while it records its
  client as the topic's writer in the registry (`rawdata_topic.writer`, `RETURNING old.writer`; another client before
  it is another writer, whatever ids it gave), reads the last id and writes. 3.1's shared tables are moved only with `postgres.migrate-3.1=true` (Ove, 2026-11-28): fenced by renaming
  to `rawdata_v31_*`, kept, one transaction per topic, resumable; without the key a client refuses to start on 3.1
  data not moved.
- The `filesystem`, `gcs` and `s3` tests each run the TCK (client and store contract) and the provider's own tests,
  patched into the provider on the class path: `filesystem` offline, `gcs` against a fake GCS server
  (`fsouza/fake-gcs-server`) and `s3` against S3Mock (`adobe/s3mock`), both through Testcontainers. The gcs client and
  credential sources are tested against a local server (`jdk.httpserver`) playing GCS, Google's token endpoint and the
  metadata server. The s3 live tests run the same TCK against real S3 (`-Drawdata.s3.live=true`, credentials from the
  provider's default chain, never in CI).
- **Avro invariants** (Ove, 2026-11-18: the key nature of 2.x):
  - **The upload window.** A producer buffers on a local disk (`local-temp-folder`) and uploads one large Avro file
    per window. A file per publish is wrong: too expensive for buckets and consumers.
  - **The 2.x keys:** `avro-file.max.seconds`, `avro-file.max.bytes`, `avro-file.sync.interval`,
    `listing.min-interval-seconds`, `gcs.listing.min-interval-seconds`, `gcs.credential-provider`, plus
    `avro-file.max.pending-uploads` and `avro-file.close-timeout-seconds` (`close()` waits at most that long, one
    limit for the whole client). They are read with dynamic-configuration's value semantics, from a plain map.
  - **When a window closes:** on time (a timer), on size, or when a producer of the topic closes. It is then forced
    to disk, sealed (`*.sealed.avro`) and uploaded in the background as the next segment while publishes go on.
  - **Durability and visibility** (Ove, 2026-11-27, the same in every provider): a publish that returned survives a
    crash of the process (each call is one Avro block, written to the file before it returns, no disk sync per call;
    the file is forced every `avro-file.sync.interval` bytes; `local-temp-folder` must outlive the process), and once
    a client has a producer of a topic, `lastMessage` holds everything the topic will hold (the topic's writer, with
    its folder lock and recovery, starts in `producer`). A message is visible, and durable in the store, once its
    window is uploaded.
  - **Graceful shutdown** is `close()`, as in 2.x's `AutoCloseable` design. There is no shutdown hook.
  - **Segments:** a topic is segments numbered 0, 1, 2… without gaps, each created only if its number is free (a hard
    link on a file system, `ifGenerationMatch=0` on GCS, `If-None-Match: *` on S3). A number already taken means
    another writer: `RawdataWriterConflictException`. A create that finds its own bytes counts as created.
  - **Uploads:** a topic's uploads run one at a time, in order. An upload that fails after the store's retries
    (`retry.max-seconds`) never fails the writer: the client's circuit breaker counts it (Ove, 2026-11-28: one
    breaker in the engine, the same for every Avro provider). After
    `avro-file.upload.circuit-breaker.failures` in a row it opens for `…open-seconds`, then tries one upload; the
    windows stay on disk, and a publish that would exceed `avro-file.max.pending-uploads` fails fast, writing nothing.
  - **A failed writer** (a full or failed disk, an `Error`; never a conflict) is replaced by the client's next
    `producer` of the topic, whose new writer recovers what it left; the producers that had it keep failing (Ove,
    2026-12-12).
  - **Recovery:** a restarted writer (at its first `producer` of the topic) uploads leftover windows only right after the topic's end, a sealed one
    unchanged and an open one cut back to its complete blocks, through the breaker and the limiter as any upload
    (`producer` fails fast while the breaker is open). Anything else is kept as `*.invalid` and never uploaded or
    deleted.
  - **The schema** is 2.x's (`id`, `orderingGroup`, `sequenceNumber` default 0, `position`, `data` as a map), with the
    id's fixed type named `uuid`.
  - **Reads in ranges** (Ove, 2026-11-18): a segment is never read whole by a reader. Its header's summary (the
    segment's lowest id, the topic's greatest id so far, count, last-block offset; the header only, not object metadata)
    serves seek and `lastMessage`, and consumers stream it. `AvroStore.open` pins a read to the object it found
    (generation, ETag, file key) and holds no resources. The writer's unique-id check (3.1.0) streams a segment that may
    hold a given id the way a consumer does, in ranges, and keeps only its ids and digests (`AvroTakenIds`, the last
    few segments).
  - **Uploads** carry a CRC32C (GCS `X-Goog-Hash`, S3 `x-amz-checksum-crc32c`), and run at most an AIMD limit at once
    across a client's topics (`AvroUploadLimiter`: start 4, +1 per round at the limit, half on a throttled upload at
    most once a second, cap `avro-file.upload.max-concurrency`, 16; Ove, 2026-11-19). A store reports throttling of
    segment uploads only, through `AvroStore.onThrottled`.
- **JPMS smoke test** (`src/it/jpms/run.sh`, run by CI after the build): an application module that requires only the
  API must find all six providers and round-trip through filesystem, PostgreSQL 18, a fake GCS and S3Mock, both with
  everything on the module path and with everything on the class path; `jdeps --check`
  must find nothing to change in the module declarations. Needs Docker.

## Commands

```sh
./mvnw -T 1C verify              # compile with -Xlint:all -Werror, tests; modules in parallel, as CI
./mvnw verify javadoc:javadoc    # plus Javadoc with doclint, warnings fail the build
./mvnw verify -P coverage        # JaCoCo: per module in <module>/target/site/jacoco, the reactor's in rawdata-client-coverage/target/site/jacoco-aggregate
src/it/jpms/run.sh               # JPMS smoke test (Docker)
```
