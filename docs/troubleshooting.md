---
title: "Troubleshooting"
description: "Build, test and usage problems of the rawdata client, and what to do about them."
order: 5
section: "Reference"
---

# Troubleshooting

## The build

**"warnings found and -Werror specified", in CI but not locally.** You are building on a newer JDK than 17. Its
`javac` gives fewer warnings: JDK 17's warns, for example, about annotation classes missing from the class path.
Build on JDK 17 (`./mvnw -v` should say 17); see [building and testing](building-and-testing.md#requirements).

**"Dependency convergence error for …".** A module now has two versions of a library, usually after a dependency
update. Declare the newest version once and exclude it from the other path; see
[dependencies](dependencies.md#convergence).

**The Maven wrapper fails its checksum.** `distributionSha256Sum` in `.mvn/wrapper/maven-wrapper.properties` doesn't
match the Maven version, usually after a Maven update. Set it to the SHA-256 of the new
`apache-maven-<version>-bin.zip`, after checking that zip against the `.sha512` Maven publishes next to it.

## The tests

**Postgres, gcs, s3 or copy-util tests fail with "Could not find a valid Docker environment".** Testcontainers needs
Docker. Start Docker Desktop (or another Docker host), and check with `docker info`.

**Tests in IntelliJ fail with `InaccessibleObjectException` or `IllegalAccessError`.** IntelliJ runs them on the
module path. Reload the Maven project, so IntelliJ picks up the `intellij` profile; see
[building and testing](building-and-testing.md#the-ide).

**The smoke test says "PostgreSQL did not come up within 60 s".** It prints the container's log. A slow first image
pull is the usual cause; run it again.

## Using the library

**`RawdataClient.create` says a provider is unknown.** The provider's jar isn't on the path, or another provider on
the class path fails to load and stops the service loader. Check that the provider's artifact is a runtime
dependency.

**"SLF4J(W): No SLF4J providers were found".** Nothing in your application binds slf4j, so HikariCP's and Avro's log
messages are dropped. Add a backend such as logback. To route the providers' `System.Logger` and the PostgreSQL
driver's `java.util.logging` there too, see [logging](logging-and-the-module-path.md#logging).

**`gcs` says "No Application Default Credentials".** None of the three sources was found: set
`GOOGLE_APPLICATION_CREDENTIALS` to a key file, run `gcloud auth application-default login`, or run on Google Cloud.
See the [`gcs` credentials](modules/rawdata-client-provider-gcs.md#credentials).

**`s3` fails with "No AWS credentials found" or "No region".** The default chains found nothing: set `AWS_PROFILE`,
or the `AWS_*` environment variables, or `s3.region`. An SSO profile is refused; give it
`credential_process = aws configure export-credentials --profile <name> --format process`. See the [`s3`
credentials](modules/rawdata-client-provider-s3.md#credentials-and-region).

**`s3` fails with a TLS error on a bucket name with dots.** Virtual-hosted HTTPS cannot serve such names; don't set
`s3.path-style-access=false` for them. See [bucket names with
dots](modules/rawdata-client-provider-s3.md#bucket-names-with-dots-path-style).

**A metadata key, a position or a publish call is refused with `IllegalArgumentException`.** The limits are the same
in every provider: a metadata key is at most 127 bytes in UTF-8 (`RawdataMetadataClient.MAX_KEY_BYTES`); a position
and a publish call are at most what `rawdata.limits.max-position-bytes` (default 2000) and
`rawdata.limits.max-publish-bytes` (default 256 MiB) allow, checked when the call is published. Raise the limits, or
split the call. NUL is refused in positions, keys and ordering groups. See the [contract](contract.md).

**A publish throws `RawdataWriterConflictException`.** Another process published to the topic since this client last
wrote it: only one process may write a topic. Find the other writer (two instances of a service, or an old one still
running after a restart) and stop one; a new client then starts from the topic's end. See
[one writer per topic](contract.md#one-writer-per-topic).

A commit whose acknowledgement was lost is not a conflict. In `postgres` the transaction recorded this client as the
topic's writer, so its next publish goes on; repeating the lost publish is a no-op if the message was stored. In
`filesystem`, `gcs` and `s3` the window stays on disk, sealed, and the next writer recognises it in the store by its
bytes.

**A publish, flush or producer close throws "The store is unavailable: … held back by the circuit breaker".** Uploads
failed after the store's retries three times in a row (`avro-file.upload.circuit-breaker.failures`), for example
during an outage or after a permission was removed; the log has each failure. Nothing is lost: the windows wait in
`local-temp-folder`, sealed, and the same client uploads them, in order, once a trial upload succeeds (every
`avro-file.upload.circuit-breaker.open-seconds`). Fix the cause and publish again. See
[Avro engine: failures](modules/rawdata-client-provider-avro.md#failures).

**A publish, flush or close throws "The writer of topic … failed".** The local disk failed, or an `Error` such as
out of memory. The windows not uploaded stay in `local-temp-folder`, sealed. Fix the cause, then create a client
again: its first producer of the topic uploads them, in order.

**"The buffer folder … is in use by another client".** Two clients, in one process or two, use the same
`local-temp-folder` for a topic. Give each process its own folder; only one process writes a topic anyway.

**`*.invalid` files in `local-temp-folder`.** A window that could not be uploaded where it belongs, because another
process wrote the topic. It is kept for you to look at, never uploaded; delete it when you no longer need it. See
[recovery](modules/rawdata-client-provider-avro.md#recovery-after-a-crash).

**Messages are not visible right after `publish`.** In `filesystem`, `gcs` and `s3` they become visible once their
window is uploaded: after `avro-file.max.seconds` or `avro-file.max.bytes`, or when the producer closes.
