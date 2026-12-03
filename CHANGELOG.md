# Changelog

## 3.2.0

- api: `RawdataConsumer.receive(Duration timeout)`, so every timeout and range in the API can be a `Duration`
  (`receiveUpTo` and `cursorOf` already took one). `receive(int, TimeUnit)` stays; the new method is a default that
  calls it, so every provider has it. A negative timeout is refused with `IllegalArgumentException`, as
  `receiveUpTo` refuses one; a timeout past `Integer.MAX_VALUE` milliseconds waits that long. The TCK checks it.
- api: `RawdataConsumer.receiveAsync()` returns `CompletableFuture<RawdataMessage>` instead of
  `CompletableFuture<? extends RawdataMessage>`, so Java code can hold it as `CompletableFuture<RawdataMessage>` and
  Kotlin sees no `out` projection. A future the caller completes itself takes no message, as a cancelled or timed-out
  one does: the next receive gets it, in every provider (the TCK checks it). The erased signature is the same, so
  compiled callers run unchanged.
- api: which values may be null is marked with JSpecify annotations, so Kotlin sees nullable types where the API
  returns or takes null (`lastMessage`, `receive`, `get`, a message's id and ordering group, a consumer's starting
  point) and non-null types everywhere else. Every exported package (`api`, `api.spi`, the Avro engine and the TCK) is
  `@NullMarked`. `rawdata-client-api` depends on `org.jspecify:jspecify` 1.0.1 (annotations only, no dependencies)
  and `requires transitive org.jspecify`; the bridge's runtimes include it. Nothing changes for Java callers.
- api: `io.descoped.spi:service-provider-api` 3.1.1 (was 3.0.1), which applications get through the API. Its API is
  unchanged; its packages are `@NullMarked` too, and it depends on JSpecify only as an optional dependency.
- Documentation: every module page checked against the code and brought up to date. The four language clients have
  full pages (install, quick start, concepts, how the client works, configuration, errors, failure modes, testing,
  reference), the bridge page shows how a language client uses the bridge, and a new page, "Other languages"
  (`docs/languages.md`), puts the four clients side by side. The site's landing page describes the client as ordered
  event streams on object storage, an append-only log, for Java and the four languages.
  Each fact now has one home page (concepts for the ideas, contract for the guarantees, a module page for what is
  its own); other pages give a sentence and a link instead of repeating it.
  Code in Rust, Python, TypeScript, Go, SQL, Kotlin and properties is coloured on the site, as Java is. The bridge's
  page explains in plain words what the Java runtime is and when to build one, and builds it step by step with
  commands to copy; the gcs and s3 pages give the sign-in commands to copy.
- bridge (new module `rawdata-bridge`): the rawdata client for Rust, Go, Python and TypeScript. A host starts the
  bridge as a child process and talks to it on its standard input and output, with length-delimited protobuf
  messages (`rawdata_bridge.proto`): client, producer, consumer, cursor and metadata calls, one request per API call,
  answered in any order, the requests of one handle in order. The bridge closes its client (uploading the Avro
  providers' windows) when the host sends Close or exits. The `bridge` provider is its Java client, and the contract
  tests run through it unchanged. Protocol version 1: `Open` carries the version the host speaks and is answered with
  `Opened` (the bridge's version and its providers). The read-ahead lives in the bridge: each `Receive`
  acknowledges the batch the host delivered, and an unacknowledged one is answered again, so a host that gives up on
  an answer loses no message; a `Seek` answers a waiting `Receive` empty. `build-runtime`, a command of the bridge's jar, links a
  Java runtime for the bridge with the JDK's jlink, cut to the chosen providers' JDK modules and jars
  (`--providers`, `--jdk`, `--output`, `--target-jmods`), and checks it by starting the bridge on it. Each GitHub
  release has the prebuilt runtime of every provider per platform (linux-x64, linux-arm64, macos-arm64,
  windows-x64), linked from the latest Temurin 17. Distributed as `rawdata-bridge-<version>.zip` on the GitHub release, like the copy
  tool; not on Central.
- Rust client (new, `clients/rust`, crate `rawdata-client`): the rawdata client for Rust 1.96+ (edition 2024) on the bridge. Client,
  producers (publishes awaited or pipelined), consumers, cursors, metadata, `lastMessage`, `flush`; UUIDv7 ids in
  unsigned order; the bridge's error codes. It finds the bridge's runtime in `RAWDATA_BRIDGE_RUNTIME` or the cache,
  or downloads this version's prebuilt runtime, checked against the SHA-256 pinned at publishing (feature
  `download`); an async API on tokio (feature `tokio`) that holds no thread while it waits, with cancel-safe
  futures. No call writes to the bridge itself (a queue of 64 MiB written by a thread of its own), so a `Drop` and
  an async task never block on the bridge. Its tests run the conformance scenario against the bridge built from the
  same commit.
- Go client (new, `clients/go`, module `github.com/descoped/rawdata-client-project/clients/go/v3`): the rawdata
  client for Go on the bridge, importing only the standard library (a protocol codec of its own, checked against
  Google's protobuf). The same API as the other clients, with a `context.Context` on every call: no call blocks on
  the bridge's input (a queue of 64 MiB written by a goroutine of its own), receives lose nothing when their context
  ends, and a handle opened for a call that gave up is closed. The runtime is downloaded on first use and checked against the SHA-256 pinned
  in the module. Its tests run the conformance scenario against the bridge built from the same commit.
- TypeScript client (new, `clients/typescript`, npm package `@descoped/rawdata-client`): the rawdata client for Node.js 22+
  on the bridge, with no dependencies (a protocol codec of its own, checked against protobufjs). The same API as the
  other clients, promise based, with `await using`, `for await`, and an `AbortSignal` on every call; receives lose
  nothing when aborted, and a handle opened for a call that gave up is closed. The runtime comes in a package per platform, an optional dependency. Its tests run the
  conformance scenario against the bridge built from the same commit.
- Python client (new, `clients/python`, package `rawdata-client`): the rawdata client for Python 3.11+ on the
  bridge, also free-threaded (3.14t, without the GIL), with no dependencies (a protocol codec of its own, checked
  against Google's protobuf). The same API as the Rust client, `uuid.UUID` ids, an error class for each code, and an
  asyncio face (`rawdata_client.aio`) that never blocks the event loop or holds a thread while it waits: every call
  is cancel-safe (a cancelled receive loses nothing), receives take their deadline from `asyncio.timeout` and
  `TaskGroup` or an optional `timeout`, consumers work with `async for`, and metadata and cursors are async too. The
  platform wheels carry the bridge's runtime. Its tests run the conformance, asyncio and thread scenarios against the
  bridge built from the same commit.
- gcs: two more credentials files of gcloud, for people who sign in through their organisation:
  `external_account_authorized_user` (workforce identity federation, SSO with Okta, Entra ID and the like, without a
  Google account; the refresh token exchanged at Google's STS) and `impersonated_service_account` (a service account
  impersonated with the user's token through IAM Credentials' `generateAccessToken`, for the storage scope). Both
  are read from `GOOGLE_APPLICATION_CREDENTIALS` or gcloud's application-default file, as Google's libraries read them.
- s3: no AWS SDK. The provider talks to S3's REST API on the JDK's own HTTP clients, with SigV4 signing, AWS's
  credential sources and the region chain done in the module; it now depends on the Avro engine and Jackson only,
  38 jars (about 12 MB) fewer: 9 instead of 47. HTTP/1.1, the default and all AWS S3 speaks, runs on `HttpURLConnection`: measured from
  inside eu-north-1 with 8 MiB segments, it uploads as fast as the SDK did (101% at 16 at once, 113% at 32, with range reads during the uploads 3 to 6 times faster at p95). New keys:
  `s3.http.version` (`http-1-1`, `http-2`, `http-3`; HTTP/2 on the JDK's `HttpClient` from 17.0.17, HTTP/3 from Java
  26) and `s3.http.connections` (default 8 for `http-2`, 1 for `http-3`). The default credentials chain keeps the
  SDK's order (system properties, environment, web identity, profile, container, instance), with roles,
  `web_identity_token_file`, `credential_process` and IAM Identity Center (SSO) in profiles: the token
  `aws sso login` cached, refreshed through SSO-OIDC and written back for `sso-session` profiles. A failure's cause is now
  the client's `IOException`, whose message names the call, the status, S3's error code and the request id.
- A documentation site at https://rdc.descoped.io: a landing page and the pages of `docs/`, a krantho static site
  (`site/`) published to GitHub Pages by `.github/workflows/pages.yml`. Every page of `docs/` has front matter
  (title, description, order, section); the release procedure moved to `RELEASING.md`. The docs were checked against
  the code before publishing, and corrected: the BOM version (3.1.0), the TCK samples and their hooks, the Avro
  engine's reference, postgres's tables per topic, unique ids, the copy tool's exit statuses, the memory and discard
  providers' keys, and the test tables.
- s3: a transport benchmark (`S3TransportBenchmarkTest`, `-Drawdata.s3.bench=true`) through the provider's own S3
  client. Measured against eu-north-1, S3 throttled no upload at up to 32 at once, and throughput grew with every
  step: within the region 252, 450, 522 and 789 MiB/s at 4, 8, 16 and 32, from a client in Norway 31 to 71 MiB/s.
  The default `avro-file.upload.max-concurrency` stays 16: 32 holds twice the windows on the heap and doubles a
  client's read latency while uploads run. The s3 docs give the numbers, and no longer say the socket timeout is 5
  minutes.
- gcs docs: the HTTP versions measured from inside the bucket's region (Cloud Run, us-central1). There `http-2` on one
  connection uploads fastest (67 MiB/s against 54 for `http-1-1`) with the steadiest reads; from far away it is the
  slowest. The defaults stay: `http-1-1`, and 8 connections for `http-2`.
- gcs: opening a segment is one request, not two. It downloads the segment's first 8 KiB, which hold the header, and
  takes the generation and size from that response (`x-goog-generation`, `Content-Range`) instead of reading the
  object's metadata first. A seek costs one request per segment instead of two, `lastMessage` two instead of three.
  Every later range is still pinned to that generation.
- Avro engine: recovery's uploads go through the client's circuit breaker and upload limiter, as every other upload
  does. While the breaker is open, a writer's first `producer` fails fast and uploads nothing, its leftover windows
  waiting in the folder for the next `producer`. A failed recovery upload counts toward the breaker, and a recovery
  upload waits for a free place within the client's upload concurrency (`avro-file.upload.max-concurrency`).
- Avro engine (concurrency review): an upload that fails tells the circuit breaker before it wakes a waiting `flush`
  or `close`, so the waiter sees the breaker as that failure left it: open after the third failure in a row, not
  still closed.
- gcs (design review gcs-3): the HTTP version is configurable, `gcs.http.version` (`http-1-1`, `http-2`, `http-3`),
  and so is how many HTTP clients, each with its own connection, the provider uses in turn, `gcs.http.connections`.
  The default is now HTTP/1.1, which gives each concurrent upload a connection of its own: measured against GCS at
  16 uploads at once, the JDK's single HTTP/2 connection, the default before, carried less than half of HTTP/1.1's
  throughput. `http-2` defaults to 8 connections. `http-3` needs a Java 26 or later runtime and is refused on older
  ones; the class files stay Java 17.
- s3 (concurrency review): each attempt of a segment upload that hits its timeout is reported as throttling, also one a
  retry then saves, as gcs reports it; before, a timeout counted only when the whole put failed. The HTTP socket
  timeout is now a minute longer than the attempt timeout of the largest segment (window size plus one publish), so a
  stalled put of any size ends at its attempt timeout, which is reported; it was 5 minutes, shorter than the attempt
  timeout of a segment over 300 MiB.
- Avro engine (concurrency review): closing a producer, or `flush`, waits for the windows sealed until then, not for
  those other producers of the topic seal afterwards, so it no longer times out, or waits for ever, under load.
  Closing the client is no longer held up by a publish that waits for room among the pending uploads: once the client
  closes, the publish queues its window at once, and a flush takes the publish lock within its own time. The upload
  thread removes an uploaded window only if the writer has not failed, checked under the same lock as the failure,
  and a writer's folder lock is released once.
- Avro engine (code review): reading a segment larger than 4 MiB is right on failures. A store failure past the
  segment's first range reaches the application as `RawdataException`, not as Avro's own `AvroRuntimeException`, so
  the bridge's clients see a store error too. A consumer whose read fails twice in one segment (the reopening fails
  as well) no longer delivers the segment's start again: it goes on after the last message it gave.
- Avro engine (code review): recovery never deletes a window that may hold publishes that returned. A sealed window
  that does not read whole, or an open window whose header does not read though the file is longer than a header,
  is damaged: it is kept as `*.invalid` with every window after it, and `producer` fails with `RawdataException`.
  Before, both were deleted as if nothing had been written.
- s3 (code review): an answer whose body is cut short is a failure that is retried, never a complete answer. The
  HTTP/1.1 transport (`HttpURLConnection`) ended such a body quietly; it now checks it against `Content-Length`, as
  the JDK's client does. Comparing a taken segment with a window also checks each range's length, so a short range
  fails the create instead of reporting another writer.
- s3 (code review): temporary credentials are fetched as gcs fetches its tokens. One request fetches, outside any
  lock, and the requests waiting meanwhile take its outcome; a failure is every request's answer for a second, so a
  credential source that is down or hangs (STS, IMDS, the container endpoint, SSO, `credential_process`) is no
  longer asked once per request, each waiting behind the last one's timeout. Credentials that live less than the
  five-minute refresh margin are kept for half their life, instead of fetched for every request.
  The mechanism is the engine's `AvroSingleFetch`, which gcs's access tokens use too, instead of a copy in each
  store. A `RuntimeException` from a credential source is now a failed fetch, an `IOException` that the client
  retries and that kept credentials can cover, as in gcs; before, it went straight to the caller.
- API (code review): an unpaired surrogate in a position, an ordering group, a content key or a metadata key is
  refused with `IllegalArgumentException`, as NUL is. It has no UTF-8 form, so every store but memory wrote it as
  `?`: two different positions became one, and a metadata key changed. A surrogate pair (an emoji) is kept as before.
  On the way from the language clients the same holds: the bridge refuses a string field that is not valid UTF-8
  with `INVALID_ARGUMENT` (it decoded it as U+FFFD, so an invalid Go string was stored changed), and the TypeScript
  client refuses an unpaired surrogate with `InvalidArgumentError` (`TextEncoder` sent it as U+FFFD).
- postgres (concurrency review): a publish whose commit was stored, though the connection dropped as it committed, no
  longer fences the client: a failed commit, stored or rolled back, leaves the client as the topic's writer, so
  repeating the publish and going on works. `rawdata.postgres.publish.lock-timeout-ms` now also bounds the wait for the
  creation lock when a write creates its topic. The publish lock is the topic's own in the database: topics with the
  same number in two schemas no longer share it, so one schema's slow publish never fails another's within its lock
  timeout. The one-writer check compares writers instead of ids: each publish records its client in the registry
  (`rawdata_topic.writer`) and reads the one before it, so a second writer that gives only ids below the greatest is
  found too, as in the Avro providers (TCK `aSecondWriterThatGivesALowerIdIsFoundToo`). A writer whose registry another
  role owns needs `UPDATE` on it too, and a publish refused for want of it names the grant.
- API (concurrency review): `seek` wakes an asynchronous receive that waits at the old position, in the polling base
  class and the memory provider, so it reads at the new one at once instead of at the next poll. TCK: a seek moves a
  waiting asynchronous receive; `receiveWaitsForAMessage` publishes once the receive waits, instead of after a sleep.
- Avro engine: recovery compares a window uploaded before a crash with the stored segment in ranges, as a consumer
  reads it, instead of reading the whole segment (up to 1 GiB) into memory beside the window's own bytes.
  `AvroStore.read(topic, segment)`, a whole-segment read that nothing in the engine calls any more, is removed; stores
  are read through `open` in ranges only.
- gcs (concurrency review): requests refused together with 401 fetch one new token, not one each: only the refused
  token is dropped. A token endpoint that fails or times out is a `TokenException`, retried with the request and
  never reported as throttling of segment uploads (a timeout of the fetching request was, its waiters' not). An
  interrupted request stops at once instead of spending its retries. A token fetch completes its waiting requests on
  every path. An interrupt while looking for a metadata server is reported as one, not as missing credentials.
- `gcs` has opt-in live tests against a real bucket (`-Drawdata.gcs.live=true`, never in CI): the contract, and a
  token fetched again on expiry and on a 401. Both pass against Google.
- Two guarantees in every provider, checked by the TCK (`aReturnedPublishSurvivesACrashAndLastMessageHoldsItOnceAProducerExists`,
  with the new hook `afterCrash`):
  - **A `publish` that returned survives a crash of the process.** postgres already committed each call. `filesystem`,
    `gcs` and `s3` now end every publish call's Avro block and write it to the buffer file before `publish` returns;
    before, a crash lost the calls in Avro's in-memory block (up to `avro-file.sync.interval`, 512 KiB). The file is
    forced to disk every `avro-file.sync.interval` bytes, as before, so a crash of the machine loses the calls written
    since: about that much, more after a larger call. `local-temp-folder` must outlive the process. `memory` keeps nothing past its process, as before.
  - **Once a client has a producer of a topic, `lastMessage` holds everything the topic will hold**, crash or not.
    `filesystem`, `gcs` and `s3` now start the topic's writer in `producer(topic)`: it takes the buffer folder's lock
    and uploads what a crash left before `producer` returns. Before, that happened at the first publish, so a writer
    that read `lastMessage` to resume after a crash re-published what recovery then uploaded too.
- `producer(topic)` on `filesystem`, `gcs` and `s3` can now throw: `RawdataException` when the topic's buffer folder is
  in use by another client or the store fails, and `RawdataWriterConflictException` when a window a crash left no
  longer follows the topic's end. These came from the first `publish` before.
- Cost in `filesystem`, `gcs` and `s3`: about 20 bytes of Avro block framing per call in the segment, and no disk
  sync per call. The number of segments, requests and when consumers see a message are unchanged.
- A thread whose interrupt flag is set calls the client like any other thread, in every provider, and the flag is
  kept; the TCK checks it (`anInterruptedThreadReadsAndWritesAndKeepsTheFlag`). postgres already did. `filesystem`,
  `gcs` and `s3` failed `producer`, `lastMessage`, a consumer's seek and metadata with `RawdataException`, as a file
  channel, the GCS HTTP client and the AWS SDK fail at once on such a thread; `flush` and `close` failed and left the
  windows on disk, and `publish` skipped the wait for room among the pending uploads. The engine now clears the flag
  for each store call and wait and sets it again after. An interrupt during a call stops it as before, and `receive`
  still throws `InterruptedException`.
- `filesystem`, `gcs` and `s3`: any failure while a call is written, an upload runs or a window is sealed fails the
  topic's writer, an `Error` such as out of memory too. Before, an `Error` in an upload left `flush` and `close`
  waiting for ever (and publishes, once the pending uploads were full), and an unchecked exception while a call was
  written left the writer running, so the next call's block also wrote part of the failed one. `close()` now always
  stops the client's threads and closes the store, whatever failed before; the first failure is thrown and the others
  are suppressed in it.
- `filesystem`, `gcs` and `s3`: recovery keeps a window it rewrites (an open window cut back to its complete
  blocks) as the sealed window before it uploads it. Before, a crash between that upload and the file's removal made
  the next start set the window aside and fail with `RawdataWriterConflictException`, though no other process wrote
  the topic.
- `filesystem`, `gcs` and `s3` refuse `avro-file.max.bytes` above 1 GiB (`AvroUploadWindow.MAX_BYTES_LIMIT`) with
  `IllegalArgumentException` when the client is created. An upload reads the whole window into one array; before, a
  window of 2 GiB or more failed every upload with `OutOfMemoryError`.
- `receiveUpTo`: a read that fails after it took its first messages returns them, and the next receive reads again
  (and fails again if the store still fails), as after a close or an interrupt. Before, the messages taken were lost.
- `RawdataMessage.hashCode` no longer depends on the order of the content keys, as `equals` does not.
- `receiveAsync`, in every provider: a future that is cancelled, or times out (`orTimeout`), takes no message, and
  the TCK checks it (`aCancelledOrTimedOutAsynchronousReceiveLosesNoMessage`). Before, the receive behind it went on,
  took the next message and dropped it, and held a thread of the client until a message came (as in 2.x). The future
  is now completed while the consumer's turn is held, so a message taken for a future that is done meanwhile goes back
  to the head of the buffer; a dependent that is not async runs then too, so it must not wait for another receive of
  the same consumer. Closing a consumer fails its outstanding `receiveAsync`, also one whose task had not started
  when the client stopped its threads.
- `cursorOf` by position refuses a negative tolerance with `IllegalArgumentException` (before: not found), and a
  tolerance or `receiveUpTo` timeout as long as a `Duration` can be no longer overflows. The range is computed once,
  by `IdRange` in the spi package, for every provider; the TCK checks both.
- `RawdataClosedException(String, Throwable)`: a read that fails as its consumer closes keeps the failure as the
  cause.
- Docs: asynchronous publishes are not ordered against each other, and each call uses a thread of the client until it
  completes; a resume that overlaps the target topic is safe (the module doc said it threw).
- **Limits are the same in every provider, and the application configures them** (Ove, 2026-11-27 and 2026-11-28).
  The API checks them before anything is written, in every producer, through `spi.RawdataLimits`:
  - `rawdata.limits.max-position-bytes` (default 2000) bounds a position in UTF-8, and
    `rawdata.limits.max-publish-bytes` (default 256 MiB, at most 512 MiB) everything one publish call carries: the
    sum of `RawdataLimits.size` of its messages, the UTF-8 bytes of each message's position, ordering group and
    content keys, its values' lengths, and a fixed framing (32 bytes a message, 10 a content key). A call over a
    limit is refused with `IllegalArgumentException` when it is published, so stored messages are read whatever their
    size; limits out of range are refused when the client is created. One call is what a provider writes at once and
    a reader holds in memory, so the call is limited, not each message. Before, nothing bounded a call, and postgres
    alone failed on a position or content key of about 2.7 KB, with a raw SQL error, and only for a value that did
    not compress. A topic copies to another store if the target's limits are at least the source's:
    `RawdataCopy.copy` takes the target's limits (the copy tool reads them from `target.*`) and publishes each batch
    in as many calls as fit, so a batch of large messages no longer fails the copy.
  - A content key has no limit of its own; it counts toward the publish limit.
  - A metadata key is at most 127 bytes (`RawdataMetadataClient.MAX_KEY_BYTES`, renamed from `PORTABLE_KEY_BYTES`),
    checked by `requireValidKey`. Before, postgres took 2000, gcs and s3 about 500 and memory any length.
  - SPI: `OrderedRawdataProducer(String, RawdataLimits)` replaces `OrderedRawdataProducer(String)`, and
    `AvroRawdataClient` takes the limits too. `RawdataMessage.length(String)` gives a value's length without a copy.
  - TCK: the `metadataKeyLimit` hook is removed, so a provider declares no limits of its own. New tests:
    `theConfiguredLimitsAreTheSameInEveryProvider`, `invalidLimitsAreRefusedWhenTheClientIsCreated`,
    `aLongPositionAndContentKeyAreStoredAndFound` (64 KiB, incompressible, found by a seek),
    `metadataOfATopicNeverWrittenIsEmpty`, and `aMetadataKeyOverTheLimitIsRefused`.
- **postgres: each topic has tables of its own**, as in 2.x, so topics of different sensitivity never share a table
  and can be granted apart (Ove, 2026-11-28). The new layout, in the schema `postgres.schema` names (default `public`):
  - `rawdata_topic`, the registry: a topic and its number `n`. A topic's tables are `rawdata_<n>_message`,
    `rawdata_<n>_content` and `rawdata_<n>_metadata`, named by the number, never by the topic, which stays a bind
    parameter. They are created at the topic's first write (a publish or a metadata `put`) in one transaction, and
    never dropped; reading a topic not written yet creates nothing and needs no `CREATE`. 2.x's dangers are gone:
    no `DROP`, no race on creation, no half-created topic, no names cut to 63 bytes, no SQL from topic names.
  - The position is stored as it is, and indexed by its hash, `hashtextextended(position, 0)`, which PostgreSQL
    computes in a stored generated column; a seek compares the full position too. No position length is too long
    for the index, and it works where MD5 is disabled (FIPS). `rawdata_probe` stops a client from starting if the
    server's hash ever differs from the stored ones (after a `pg_upgrade`), naming the statements that recompute them.
  - A publish's lock is keyed by the OID of the topic's message table: no two topics wait on each other, in one
    schema or in two.
  - Requirements: a writer needs `USAGE, CREATE` on the schema; a reader `USAGE` and `SELECT` (default privileges for
    the writer's tables). A logical replica or change-data-capture feed needs each new topic's tables created too.
  - **Data written by 3.1 and earlier**, in the shared tables `rawdata_message`, `rawdata_content` and
    `rawdata_metadata`, is moved inside PostgreSQL when a client starts with `postgres.migrate-3.1=true` (Ove,
    2026-11-28). It renames the old tables to `rawdata_v31_*` (kept, never dropped), so a 3.1 writer still running
    fails, then moves each topic in a transaction of its own, keeping ids, order and content, and resumes if it
    stops. A metadata key over 127 bytes, or a topic both versions wrote, refuses the move and changes nothing.
    Without the key, a client refuses to start on 3.1 data not moved, so its topics never read as empty.
- filesystem (design review fs-1 to fs-3, fs-5 to fs-7):
  - A storage folder removed or unmounted while a client runs fails every read and write with `RawdataException`, as
    a missing bucket does. Before, it read as empty topics, and the next upload created it again, holding a topic that
    began at a later segment. The store now passes `AvroStoreContractTest.aMissingLocationFails`.
  - `exists` throws when the file system fails. Before, a failure read as a missing segment, which could make a writer
    take an earlier segment for the topic's end and report a false writer conflict.
  - Segments and metadata are forced to disk before they are reported written (the temporary file before its link or
    move, the folder after it), so an uploaded window survives a power loss, as the durability rule says. Two `fsync`
    calls per uploaded window.
  - A segment number taken by other bytes is compared on disk, never read into memory.
- gcs (design review gcs-2, gcs-7 to gcs-10): removing a metadata entry in a bucket that does not exist fails, as
  every other call does, instead of succeeding; a metadata write whose entry keeps changing under it gives up after
  10 rounds, naming the object, instead of trying forever; a taken segment is compared in 8 MiB ranges, never read
  whole into memory.
- s3 (design review s3-3, s3-6 to s3-8): a segment upload sends the window without a copy, so uploads take the heap the
  docs state (1 GiB at the defaults), not twice that; an interrupted call reaches the engine as
  `InterruptedIOException`; the docs say every role needs `s3:ListBucket`, an S3-compatible store must honour
  `If-None-Match: *`, and `http.maxConnections` bounds the idle connections.
- TCK: the missing-store tests also check metadata `put` and `remove` (`aStoreThatDoesNotExistFails`) and
  `deleteMetadata` (`AvroStoreContractTest.aMissingLocationFails`).
- rawdata-copy (design review copy-1, copy-3, copy-5 to copy-8):
  - The target's producer is opened before its last message is read, so a run after a killed one resumes after what
    that run left in the target's upload buffer, and the report's count and `after <id>` are right.
  - Each client is closed on its own, the target first; a failure to close the target is printed and exits 1, and
    never escapes `run` or keeps the source from closing.
  - The error line names the failure's causes and suppressed failures; a store that cannot be opened is reported
    without the usage text.
- Avro providers (filesystem, gcs, s3): a circuit breaker for uploads, one per client, the same in every provider on
  the engine (design review gcs-1, s3-1, s3-2):
  - An upload that fails after the store's retries no longer fails the topic's writer for good. The breaker counts
    it: after `avro-file.upload.circuit-breaker.failures` (3) in a row it opens, holds every upload back for
    `avro-file.upload.circuit-breaker.open-seconds` (30), then tries one; a success closes it and the same client
    uploads the waiting windows, in order. Nothing is lost, however long the outage.
  - While it is open, a publish that would make a topic's waiting windows more than `avro-file.max.pending-uploads`
    fails fast with `RawdataException`, writing nothing; a flush or a producer's close fails fast too.
  - A topic counts its own failures in a row too, so one whose uploads keep failing while other topics upload fails
    fast the same way instead of waiting; once held back, it no longer counts toward the client's breaker and tries
    again once per `open-seconds`.
  - `AvroUploadWindow` has two more components, `breakerFailures` and `breakerOpenSeconds`; code that calls its
    constructor passes them (providers read it with `AvroUploadWindow.of`).
  - gcs and s3 retry a request for a budget, `retry.max-seconds` (60), with the same backoff (200 ms doubling to 5 s)
    and the same count of attempts (16 at the default), instead of six attempts (3 to 6 s in gcs, about 1.6 s in s3).
  - s3: an attempt times out after 60 s, a segment put after as long as its bytes need at 1 MiB/s.
- `RawdataClient.create` fails the same way in every provider (design review gcs-5, s3-5): `IllegalArgumentException`
  for a wrong configuration, `RawdataException` with the cause when the provider cannot start. gcs threw
  `UncheckedIOException` for credentials that cannot be loaded, s3 the SDK's exceptions (no region); a malformed
  `s3.endpoint` is refused naming the key.
- gcs (design review gcs-4, gcs-6): a plain `http://` endpoint is refused unless `gcs.credential-provider` is `none`,
  so no access token goes in clear text; one token fetch runs at a time, outside the lock, and every request waiting
  for it takes its outcome, its failure too, kept for a second, instead of each fetching again in turn. A fetch whose
  own thread was interrupted is not kept as a failure: a waiting request fetches again. A credentials file whose
  `token_uri` is not https (other than this machine's loopback address) is refused, since the request carries the
  key's assertion or the client secret and refresh token.
- s3 (design review s3-4): a taken segment whose size and CRC32C match is compared in 8 MiB ranges pinned to its ETag,
  never downloaded whole.
- Metadata `keys()` is sorted in `String` order in every provider, as the contract says: `memory` returned them in
  hash order, and `postgres` in the database's collation, which orders case and `_` differently.
- TCK (design review tck-3 to tck-5, tck-7 to tck-9):
  - The store contract races eight writers in two stores for one segment (`writersRacingForASegmentCreateItOnce`):
    exactly one creates it. The TCK's own tests check that it fails a store that checks and then writes.
  - New client checks of documented rules: a start at a repeated position finds the first message with it; `cursorOf`
    refuses an id that is not a UUIDv7, and `consumer(topic, cursor)` another provider's cursor; `keys()` is a sorted,
    unmodifiable snapshot; a closed producer refuses `publishAsync`; a topic name may start with a digit, not with
    `_`; a `receive` on an interrupted thread throws `InterruptedException`.
  - The close-wakes-receive tests wait until the receiver waits instead of sleeping; `receiveWaitsForAMessage` fails
    with the publisher's cause; a crash test's close no longer hides an earlier failure; the module doc is current.
- TCK (design review tck-1, tck-2, tck-4, tck-6): `missingStoreConfiguration()`, `createMissingStore()` and a new
  hook, `holdPublishes(client, topic)`, are abstract, so a provider cannot pass by leaving them out (null still skips,
  for a provider with nothing to give). A missing store must also fail `cursorOf` (with `RawdataException`, never
  `RawdataNoSuchPositionException`) and the `receive` after a `seek`. Closing a producer or the client during a
  publish is now in the TCK, run by every provider that can hold a publish (postgres), instead of postgres's own tests.
- filesystem (design review fs-1, fs-4): a client that can write the storage folder marks it with `.rawdata-store` when
  it starts; while it runs, a folder that lost the marker (an empty mount point after a mount dropped) fails as a
  missing store instead of reading as empty. The same client checks that the folder's file system has hard links and
  atomic moves, and fails `RawdataClient.create` if not, instead of failing the first upload after publishes returned.
  A folder the process cannot write (a reader's) is neither marked nor probed.
- rawdata-copy (design review copy-2, copy-4):
  - A new exit status, 3 (`REFUSED`), for a failure that running again does not fix: a message the target refuses
    (over its limits, a different message under an id it holds) or another process writing the target topic. A store
    that does not answer at the start is now 1 (run again), not 2; a provider that does not exist or refuses its
    configuration stays 2.
  - Keys with neither `source.` nor `target.` are refused; target limits below the source's are warned about; a
    `--from-time` outside what an id holds is refused; a source topic with no messages is said so on its report line.
- Avro engine (design review avro-6): crash recovery of a topic's buffer folder is its own class, `AvroRecovery`, which
  returns the topic's end for the writer to start after; `AvroTopicWriter` keeps the window and the upload queue. No
  change in behaviour; recovery's log lines now come from the logger `io.descoped.rawdata.provider.avro.AvroRecovery`.
- Avro engine (design review avro-7): a publish that races the client's `close()` throws `RawdataClosedException` at
  once. It closed the topic's writer itself before, holding the topic's publish lock through the uploads, so `close()`
  could take about twice `avro-file.close-timeout-seconds`, and the publish got the upload's failure.
- postgres: a publish that waited for its turn while its producer closed writes nothing and throws
  `RawdataClosedException`; a publish under way when the client closes is reported as `RawdataClosedException` (it
  was a plain `RawdataException`) and writes nothing.
- postgres: an SQL failure names the operation, the topic and the SQLState (it was `PostgreSQL: <message>`).
- postgres: a publish wakes the same client's waiting consumers of the topic, as the Avro providers do after an
  upload; `rawdata.postgres.consumer.wake-on-publish` (default `true`) turns it off.
- postgres docs: given ids are kept in any order (the doc said a lower one fails); the provider tests wait on
  `pg_locks` and on the client's own connections instead of a sleep and a server-wide count.
- postgres, new optional settings, off by default (design review pg-3, pg-4):
  - `rawdata.postgres.publish.lock-timeout-ms`: a publish that waits longer for the topic lock fails (SQLState
    `55P03`) and writes nothing;
  - `postgres.driver.tcp-keep-alive`;
  - `postgres.driver.ssl-mode` (any case) and `postgres.driver.ssl-root-cert`, passed to pgjdbc's `sslmode` and
    `sslrootcert`; a root certificate is refused unless the mode is `verify-ca` or `verify-full`, where it is used.
- The POM names the organisation, Descoped (https://descoped.io).

## 3.1.0

- An id is unique within a topic, in every provider, and the TCK checks it. Publishing the same message again (the
  same id, position, ordering group, sequence number, and content keys and bytes in the same order) is a no-op, also
  within one call: a writer that recovers, such as a saga repeating its last step, or a copy run again, writes nothing
  twice. A different message under an id that is taken is refused with the new `RawdataDuplicateIdException` (a
  `RawdataException` with the topic and the id), and nothing of the call is written. Before, `memory` replaced the
  message, `postgres` refused even the same message through its primary key, and `filesystem`, `gcs` and `s3` stored
  both, so consumers read the id twice.
- `filesystem`, `gcs` and `s3` look up a given id at or below the topic's greatest id: in the windows not yet uploaded
  and in the segments that may hold it. Ids above it, and generated ids, are not looked up. A message given with its
  id is hashed (SHA-256 of its position, ordering fields and content) before the publish lock is taken; a message with
  a generated id is not hashed, as no one can repeat it before its segment is uploaded. The windows not yet uploaded
  keep their ids in memory until then.
- `io.descoped.rawdata.api.spi.RawdataDuplicates`: the rule for providers, `same` and `distinct`.
- The parent POM declares one repository, `https://maven.descoped.io/` (id `descoped-snapshots-public`), for
  SNAPSHOTs only. A build that uses rawdata also looks there for SNAPSHOT versions; releases come only from Maven
  Central.

## 3.0.1

- Given ids are kept as they are, in any order, as in 2.x. 3.0.0 refused a given id that was not greater than the
  topic's last with `IllegalArgumentException`; an application that makes its ids before it publishes, from several
  threads, can publish them as they come again. Generated ids still follow the topic's greatest id. `publish` no
  longer throws `IllegalArgumentException` for such an id: an application that relied on that refusal (to notice a
  copy run twice, for example) no longer gets it.
- A consumer of a topic that is still written gets no guarantee of arrival: it may miss a message whose id lands
  behind its position. A completed topic, read from the beginning, gives every message once. `lastMessage` is the last
  message such a reader gets.
- Duplicate ids are not checked, as in 2.x: `memory` replaces the message, `postgres` refuses it with
  `RawdataException` (its primary key), the Avro providers store both.
- `filesystem`, `gcs` and `s3`: a segment keeps the order messages were published in. Its header's `rawdata.first-id`
  is the segment's lowest id and `rawdata.last-id` the topic's greatest id up to and with it. A consumer started from
  a cursor finds the message with the cursor's id and reads everything after it in segment order, as 2.x did.
  `cursorOf(topic, position, …)` stops at the first id past its time range, as 2.x did, so it does not find a message
  published after a higher id.

## 3.0.0

A clean break from 2.x: the modules now live in one repository and are released together; ids, the reading API,
storage layouts and some configuration changed. 3.0 does not read data written by 2.x, and there is no migration
code. Java 17 or newer.

### Project

- One repository, `descoped/rawdata-client-project`, for every module, with their history; one version for all,
  managed by `rawdata-client-bom`.
- Every library, plugin and engine at its latest stable version: PostgreSQL 18, JUnit 6, Testcontainers 2,
  service-provider-api 3 (providers are named with `@ProviderName`).
- New `rawdata-client-tck`, the TCK: the provider contract as JUnit 6 tests (`RawdataClientContractTest`) and the
  contract of the Avro engine's stores (`AvroStoreContractTest`). Every provider passes it unchanged, so providers
  can be swapped; providers' own tests only check internals.
- New `io.descoped.rawdata.api.spi`: `OrderedRawdataProducer` and `PollingRawdataConsumer`, base classes for
  providers.
- One version of each library in every module's compile and runtime dependencies, checked by the build: slf4j 2,
  Jackson and commons-codec are declared at the newest version where first needed; slf4j-api is excluded from
  HikariCP, Avro and the AWS SDK, Jackson and commons-codec from Avro.
- Every module is a JPMS module. CI checks the providers on the module path and the class path.
- Documentation in `docs/`: for users, a tutorial, the concepts, one page per module, the contract, logging and the
  module path, and troubleshooting; for developers, architecture, building and testing, dependencies, writing a
  provider and releasing. The README covers what the client is, getting started, build, test and release;
  `CONTRIBUTING.md` covers contributing.

### API

- Ids are UUIDv7 (`java.util.UUID`) laid out as PostgreSQL 18's `uuidv7()`, instead of ULIDs; the ULID library is
  gone. `RawdataIds` generates, checks and orders them (`RawdataIds.ORDER`, unsigned); `beginningOf(timestamp)` moved
  there from `RawdataConsumer`, and `RawdataProducer.nextMonotonicUlid` is removed.
- Reactive streams are gone: `RawdataFlows`, `RawdataPublisher`, `RawdataSubscriber` and the reactive-streams
  dependency are removed. Consumers are pulled: `receive`, the new `receiveUpTo(max, timeout)` for batches, and
  `receiveAsync`. The new `RawdataCopy.copy` copies a topic in batches.
- A topic only grows at its end: an id the producer gives is greater than every id in the topic, and an id the caller
  gives must be, or the publish throws `IllegalArgumentException` and writes nothing.
- Only one process writes a topic. A publish that finds another process wrote since this client last did throws the
  new `RawdataWriterConflictException` and writes nothing, in every provider.
- NUL (U+0000) is refused in positions, ordering groups, content names and metadata keys, which every provider must
  store. A store that does not exist (a bucket, a database) fails with `RawdataException` instead of reading as empty.
- Topic names follow one rule in every provider (`RawdataTopics`): 1 to 100 of `A-Z a-z 0-9 _ . -`, starting with a
  letter or digit.
- `RawdataMessage` is a sealed interface built only by its builder; content is copied in and out.
- Closing is the same everywhere: after `close()` every method throws `RawdataClosedException`; closing wakes a
  waiting `receive` and fails pending asynchronous calls.

### `postgres`

- Three shared tables keyed by topic (`rawdata_message`, `rawdata_content`, `rawdata_metadata`) instead of tables
  per topic; the topic is only ever a bind parameter. Created when missing; a role without `CREATE` can use existing
  tables.
- A publish holds the topic's advisory lock while it reads the last id and writes, and fails with
  `RawdataWriterConflictException` if another process wrote the topic. Connections run at READ COMMITTED. A metadata
  key is at most 2000 bytes.
- PostgreSQL 18 only. Required configuration is `postgres.driver.user`, `.password` and `.database`; the other keys
  are unchanged and have defaults.
- Fixed: SQL built from topic names, tables dropped on a missing topic, a commit on `close()`, order flips within a
  millisecond, and the consumer's prefetch races.

### `filesystem` and `gcs`

- Split into `rawdata-client-provider-avro` (the engine, module `io.descoped.rawdata.provider.avro`),
  `rawdata-client-provider-filesystem` (module `io.descoped.rawdata.provider.filesystem`) and
  `rawdata-client-provider-gcs` (module `io.descoped.rawdata.provider.gcs`). Packages renamed from
  `io.descoped.rawdata.avro`.
- The upload window of 2.x stays, fixed. A producer buffers on a local disk and uploads one Avro file per window,
  which closes on `avro-file.max.seconds` (now also by a timer, without new publishes), on `avro-file.max.bytes`,
  or when a producer closes. Messages are visible and durable once their window is uploaded.
- Large segments are read in ranges, as 2.x read through a seekable channel. Each segment's header holds its first
  and last id, count and last-block offset, as 2.x's file name did. A seek reads only headers, `lastMessage` only the
  last block, and a consumer streams a segment 4 MiB at a time instead of downloading it whole.
- Each window is a segment, numbered without gaps and created only if its number is free (a hard link, or an upload
  with the `ifGenerationMatch=0` precondition). A number already taken means another writer
  (`RawdataWriterConflictException`).
- Durability:
  - each Avro block is forced to disk;
  - a closed window is sealed before upload;
  - a failed upload fails the writer loudly and keeps its windows on disk, with no silent close and no deadlock;
  - a restarted writer uploads the windows a crash left, a sealed one unchanged, an open one cut back to its complete
    blocks, but only right after the topic's end;
  - a leftover that no longer fits is kept as `*.invalid`;
  - a lock file keeps a buffer folder to one process;
  - reads are pinned to the object they opened (the GCS generation, the S3 ETag, the file on disk);
  - every upload carries its CRC32C, so GCS and S3 refuse bytes damaged on the way; a create that finds its segment
    taken compares the size and CRC32C before it downloads anything;
  - uploads across topics adapt to throttling (AIMD: start at 4, one more per round of uploads at the limit, half when
    an upload gets a 429 or 503 or times out) up to `avro-file.upload.max-concurrency` (default 16); each running
    upload holds its window in memory;
  - `avro-file.max.pending-uploads` (default 4) bounds the windows waiting for upload.
  - `avro-file.close-timeout-seconds` (default 30) bounds how long `close()` waits for the uploads; what is not
    uploaded by then stays on disk for the next writer.
- New layout: `<topic>/segments/<19 digits>.avro` and `<topic>/metadata/k<hex of the key>`. The Avro record is
  2.x's `RawdataMessage`; only the id's `fixed(16)` type is renamed from `ulid` to `uuid`. On a file system, topic
  folders keep topics that differ only by case apart.
- Configuration:
  - the 2.x keys stay: `local-temp-folder` (required), `avro-file.max.seconds`, `avro-file.max.bytes`,
    `avro-file.sync.interval`, `listing.min-interval-seconds`, `gcs.listing.min-interval-seconds` and
    `gcs.credential-provider` (`service-account`, the default, `compute-engine`, and now `application-default` and
    `none`);
  - they now have defaults (60 s, 64 MiB, 512 KiB, 1 s) and are read with dynamic-configuration's value rules;
  - new: `avro-file.max.pending-uploads`, `avro-file.close-timeout-seconds`, `avro-file.upload.max-concurrency`,
    `gcs.prefix`, `gcs.endpoint`, and `s3.listing.min-interval-seconds` for `s3`.
- Metadata keys are at most 127 bytes (`filesystem`) or about 500 bytes (`gcs`, `s3`).
- `gcs` no longer uses Google's client libraries: it talks to GCS's JSON API on the JDK's `java.net.http`, and does
  Google's OAuth 2.0 itself (service account keys, gcloud user credentials, the metadata server, and Application
  Default Credentials in Google's order). Its only dependency besides the Avro engine is Jackson: about 56 Google jars
  fewer, and the copy tool's zip is 7 MB instead of 61 MB. `gcs` is a named module and runs on the module path.
  `external_account` (workload identity federation) is not supported yet.
- Fixed: files that started in the same millisecond hid each other; an upload failure deadlocked the producer; a
  window closed only when the next publish came, so a quiet producer never uploaded; a later upload with an older name
  was skipped; topics could escape the storage folder; file handles leaked; a closed consumer threw
  `NullPointerException`; a cursor at the start of a millisecond skipped it.

### `s3` (new)

- `rawdata-client-provider-s3` (module `io.descoped.rawdata.provider.s3`): the Avro engine on an Amazon S3 bucket,
  with the same layout and ordering as `gcs`. A segment is created with `If-None-Match: *`.
- The AWS SDK for Java 2 with its JDK-based HTTP client; the SDK's default credentials chain (environment, web
  identity, profiles with SSO, container and instance credentials) and region chain. Path-style requests for bucket
  names with dots; optional `AES256` or `aws:kms` server-side encryption; `s3.endpoint` for S3-compatible stores.
- Tested against S3Mock, and by opt-in live tests against real S3.

### Copy tool

- New `rawdata-copy` (`rawdata-copy-util`): copies topics between stores, keeping ids and order, and continues after
  the target's last id. All its logging, including `System.Logger` and `java.util.logging`, goes through slf4j.
  Distributed as `rawdata-copy-<version>.zip` on GitHub releases, not on Maven Central.

## 2.0.0

The last release of the separate module repositories (`rawdata-client-api`, `rawdata-client-provider-postgres`,
`rawdata-client-provider-gcs`); their history is in this repository, with tags such as `rawdata-client-api/2.0.0`.
Released by Descoped in 2024 from its fork of Statistics Norway's repositories, with the packages moved to
`io.descoped`.
