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

**`gcs` says "No Application Default Credentials".** None of the credential sources was found; see the [`gcs`
credentials](modules/rawdata-client-provider-gcs.md#application-default-credentials).

**`s3` fails with "No AWS credentials found" or "No region".** The default chains found nothing; see the [`s3`
credentials](modules/rawdata-client-provider-s3.md#credentials-and-region).

**`s3` fails with a TLS error on a bucket name with dots.** See [bucket names with
dots](modules/rawdata-client-provider-s3.md#bucket-names-with-dots-path-style).

**A metadata key, a position or a publish call is refused with `IllegalArgumentException`.** It is over a limit, or
holds NUL or an unpaired surrogate; the limits are the same in every provider and set in the
[contract](contract.md). Raise the limits, or split the call.

**A publish throws `RawdataWriterConflictException`.** Another process published to the topic since this client last
wrote it: only one process may write a topic. Find the other writer (two instances of a service, or an old one still
running after a restart) and stop one; a new client then starts from the topic's end. See
[one writer per topic](contract.md#one-writer-per-topic).

A commit whose acknowledgement was lost is not a conflict: see
[`postgres`](modules/rawdata-client-provider-postgres.md#failure-modes-and-troubleshooting) and, for `filesystem`,
`gcs` and `s3`, [recovery](modules/rawdata-client-provider-avro.md#recovery-after-a-crash).

**A publish throws "The writer of topic … failed", for example "No space left on device".** The local disk under
`local-temp-folder` is full or failed (`filesystem`, `gcs`, `s3`). Nothing returned is lost: the windows stay on
disk. Make room, close the producers that got the failure, and create a new producer of the topic: it uploads the
windows left on disk, in order, and publishing goes on. No restart is needed. See
[Avro engine: failures](modules/rawdata-client-provider-avro.md#failures).

**A publish, flush or producer close throws "The store is unavailable: … held back by the circuit breaker".** Uploads
keep failing; nothing is lost. See [Avro engine: failures](modules/rawdata-client-provider-avro.md#failures).

**A publish, flush or close throws "The writer of topic … failed".** The local disk failed, or an `Error` such as
out of memory; see [Avro engine: failures](modules/rawdata-client-provider-avro.md#failures).

**"The buffer folder … is in use by another client".** See
[Avro engine: troubleshooting](modules/rawdata-client-provider-avro.md#troubleshooting).

**`*.invalid` files in `local-temp-folder`.** See
[Avro engine: troubleshooting](modules/rawdata-client-provider-avro.md#troubleshooting).

**Messages are not visible right after `publish`.** In `filesystem`, `gcs` and `s3` they are visible once their
window is uploaded; see [Avro engine: troubleshooting](modules/rawdata-client-provider-avro.md#troubleshooting).
