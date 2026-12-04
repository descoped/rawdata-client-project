# Rawdata Client

[![CI](https://github.com/descoped/rawdata-client-project/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/descoped/rawdata-client-project/actions/workflows/ci.yml)
[![Quality Gate](https://sonarcloud.io/api/project_badges/measure?project=descoped_rawdata-client-project&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=descoped_rawdata-client-project)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

A Java library for writing and reading ordered streams of raw data messages, with one API over several stores.

A **topic** is a stream of messages, each with an id, a UUIDv7 laid out as PostgreSQL 18's `uuidv7()`. Each message has
your own position (for example a key in the source system), optional ordering fields, and named binary content. Every
topic also has a small metadata store, for example for checkpoints. Applications code against `RawdataClient` and
choose the store by configuration: PostgreSQL, Avro files in a folder, Google Cloud Storage or Amazon S3. Consumers
are pulled: the application takes one message, or a batch of the size it chooses.

| Module | What it is |
|---|---|
| [`rawdata-client-api`](docs/modules/rawdata-client-api.md) | the API, the provider service, the `spi` base classes, and the `memory` and `discard` providers |
| [`rawdata-client-bom`](docs/modules/rawdata-client-bom.md) | a BOM that aligns the versions of the rawdata modules |
| [`rawdata-client-tck`](docs/modules/rawdata-client-tck.md) | the contract every provider passes, as JUnit 6 tests to extend |
| [`rawdata-client-provider-postgres`](docs/modules/rawdata-client-provider-postgres.md) | provider `postgres`, on PostgreSQL 18 |
| [`rawdata-client-provider-avro`](docs/modules/rawdata-client-provider-avro.md) | the Avro engine that `filesystem`, `gcs` and `s3` share; not a provider |
| [`rawdata-client-provider-filesystem`](docs/modules/rawdata-client-provider-filesystem.md) | provider `filesystem`: Avro files in a local folder |
| [`rawdata-client-provider-gcs`](docs/modules/rawdata-client-provider-gcs.md) | provider `gcs`: Avro files in a Google Cloud Storage bucket |
| [`rawdata-client-provider-s3`](docs/modules/rawdata-client-provider-s3.md) | provider `s3`: Avro files in an Amazon S3 bucket |
| [`rawdata-copy-util`](docs/modules/rawdata-copy-util.md) | `rawdata-copy`, a command-line tool that copies topics between stores and clouds |
| [`rawdata-bridge`](docs/modules/rawdata-bridge.md) | `rawdata-bridge`, the client for Rust, Go, Python and TypeScript: a process on standard input and output |
| [`clients/rust`](docs/modules/rawdata-client-rust.md) | `rawdata-client`, the Rust crate on the bridge (not a Maven module) |
| [`clients/python`](docs/modules/rawdata-client-python.md) | `rawdata-client`, the Python package on the bridge (not a Maven module) |
| [`clients/typescript`](docs/modules/rawdata-client-typescript.md) | `@descoped/rawdata-client`, the npm package for TypeScript and Node.js on the bridge (not a Maven module) |
| [`clients/go`](docs/modules/rawdata-client-go.md) | the Go module `…/clients/go/v3` on the bridge (not a Maven module) |

Maven group `io.descoped.rawdata`, Java 17 or newer, every module a JPMS module.

## Features

- **One API, several stores.** Code depends on `rawdata-client-api` only; the provider is a runtime dependency,
  chosen by the `rawdata.client.provider` key and found by the service loader.
- **Ordered topics.** Every message gets a UUIDv7 id when it is published, unless the application gives one, and a
  topic whose ids were published in increasing order is read in that order (`RawdataIds.ORDER`, unsigned, as
  PostgreSQL orders `uuid`).
- **Read from anywhere.** Start a consumer at the beginning, after an id, at a position near a time, or at the last
  message; ask for the last message of a topic directly.
- **Pull consumers.** `receive` takes one message, `receiveUpTo` a batch. There is no reactive streams API.
- **Per-topic metadata.** A small key-value store next to each topic, for checkpoints and similar state.
- **One writer per topic, checked.** One process writes a topic; consumers can be anywhere. A second writing process
  is detected and fails with `RawdataWriterConflictException`, in every provider.
- **One contract.** Every provider passes the same TCK unchanged, so providers can be swapped.
- **Predictable dependencies.** One version of each library in every module's compile and runtime tree, checked by
  the build. The `gcs` provider uses the JDK's HTTP client and no Google libraries.
- **JPMS.** Every module is a named module, and works on the module path or the class path.
- **A copy tool.** `rawdata-copy` copies topics between providers and clouds, and resumes after the target's last id.
- **Other languages.** Clients for Rust, Python, TypeScript and Go run the Java client through `rawdata-bridge`, a
  process of its own with a protobuf protocol on its standard input and output; the contract tests run through it
  unchanged. See [other languages](docs/languages.md).

## Getting started

Import the [BOM](docs/modules/rawdata-client-bom.md#quick-start), then add `rawdata-client-api` and, in `runtime`
scope, the provider you use. The [API's quick start](docs/modules/rawdata-client-api.md#quick-start) publishes and
reads a topic with the `memory` provider, which needs no store; the [tutorial](docs/tutorial.md) goes on from there
to a real store. On the module path, an application module requires only the API; see
[the module path](docs/logging-and-the-module-path.md#the-module-path).

## Providers at a glance

| Provider | Artifact | Store | Required keys | A message is visible |
|---|---|---|---|---|
| `postgres` | `rawdata-client-provider-postgres` | PostgreSQL 18, tables of its own for each topic | `postgres.driver.user`, `postgres.driver.password`, `postgres.driver.database` | when `publish` returns |
| `filesystem` | `rawdata-client-provider-filesystem` | Avro files in a local folder | `filesystem.storage-folder`, `local-temp-folder` | when its upload window is uploaded |
| `gcs` | `rawdata-client-provider-gcs` | Avro files in a Google Cloud Storage bucket | `gcs.bucket-name`, `local-temp-folder`, and credentials | when its upload window is uploaded |
| `s3` | `rawdata-client-provider-s3` | Avro files in an Amazon S3 bucket | `s3.bucket-name`, `local-temp-folder` | when its upload window is uploaded |
| `memory` | `rawdata-client-api` | the client's heap | none | when `publish` returns |
| `discard` | `rawdata-client-api` | nowhere: messages are dropped | none | never |

`filesystem`, `gcs` and `s3` share the [Avro engine](docs/modules/rawdata-client-provider-avro.md): a producer buffers
messages on a local disk and uploads them as one large Avro file per window, so it closes its window on time, on
size, or on `close()`. Each provider's page lists every key and default.

## Documentation

The documentation is also published at <https://rdc.descoped.io>.

- [The documentation index](docs/README.md): every page, by what you want to do.
- [Tutorial](docs/tutorial.md): from nothing to a working producer and consumer on a real store.
- [Other languages](docs/languages.md): the Rust, Python, TypeScript and Go clients, and one program in each.
- [Concepts](docs/concepts.md): topics, messages, ids and order, producers, consumers, cursors, metadata, the one
  writer, visibility and closing, in one place.
- [Modules](docs/README.md#modules): one page per module, with its configuration, failure modes, testing and
  reference.
- [The contract](docs/contract.md): what every provider guarantees.

## Build

The build needs JDK 17 and Docker:

```sh
git clone https://github.com/descoped/rawdata-client-project.git
cd rawdata-client-project
./mvnw verify
```

The requirements, the other commands (one module, Javadoc, coverage, the copy tool's and the bridge's zips) and CI
are in [building and testing](docs/building-and-testing.md).

## Test

`./mvnw verify` runs every test suite; what each module tests, the TCK, the JPMS smoke test and the live tests
against real stores are in [building and testing](docs/building-and-testing.md#the-tests).

## Release and deploy

- Releases are made **only by the owner**, or on his explicit word: `release:prepare` tags the version, and the
  `Release` workflow signs it and publishes it to Maven Central. The language clients are published after it, to
  crates.io, PyPI, npm and the Go module proxy.
- The libraries (API, TCK, providers, BOM) go to Maven Central through the Central Portal, with sources, Javadoc
  and signatures. All modules share one version, and the tag is the version with a `v`, for example `v3.0.0`.
- **No SNAPSHOT goes to Maven Central.** SNAPSHOTs of master, and of a branch when run by hand
  (`X.Y.Z-<branch>-SNAPSHOT`), are published by CI to `https://maven.descoped.io/` after a green build, for
  development across repositories; releases never go there. Builds older than the newest are deleted after 14 days,
  and a branch SNAPSHOT 30 days after its last build, so depend on `X.Y.Z-SNAPSHOT`, never on a timestamped build. To
  use one:

  ```xml
  <repository>
      <id>descoped-snapshots-public</id>
      <url>https://maven.descoped.io/</url>
      <releases><enabled>false</enabled></releases>
  </repository>
  ```

  The id is `descoped-snapshots-public`, not `descoped-snapshots`: a server with that id holds the publishing token,
  and Maven would send it to this URL.
- After Central, the `Release` workflow publishes the GitHub release for the tag, with the copy tool
  (`rawdata-copy-<version>.zip`, the jar and `lib/`), the bridge (`rawdata-bridge-<version>.zip`) and a prebuilt
  bridge runtime per platform; none of them is on Central or in the BOM. See [releasing](RELEASING.md).

## Repository layout

```
pom.xml                              parent and aggregator: versions as properties, plugins, profiles
rawdata-client-api/                  the API module
rawdata-client-bom/                  the BOM
rawdata-client-tck/                  the provider contract tests (TCK)
rawdata-client-provider-*/           the Avro engine and one module per provider
rawdata-copy-util/                   the copy tool and its zip
rawdata-bridge/                      the bridge for other languages, its protocol and its zip
rawdata-client-coverage/             the reactor's JaCoCo report (build only, never deployed)
clients/                             the Rust, Python, TypeScript and Go clients on the bridge
src/it/jpms/                         the JPMS smoke test (an application module and run.sh)
docs/                                user and developer documentation
.github/workflows/                   CI and the pull request review
```

## Contributing

Pull requests to `master` are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) first: it covers the build on JDK 17,
the checks a pull request must pass, where tests go, and the rules for dependencies and docs. Open an issue before
you change a design.

## Security

Report vulnerabilities privately, as [SECURITY.md](SECURITY.md) describes. Do not open a public issue.

## Changelog

What changed in each release is in the [CHANGELOG](CHANGELOG.md).

## History

Ove Ranheim and Kim Christian Gaarder designed and built the rawdata client in 2018, in the
[Department for methodology and data collection](https://www.ssb.no/en/omssb/ssbs-virksomhet/organisasjon/avdeling-for-metodeutvikling-og-datainnsamling)
at Statistics Norway (SSB). It kept data collected from public registers exactly as it arrived, hence *raw* data,
and became a cheap and durable event stream for the services of SSB's modernization program (2017–2020) along the
way.

SSB published it under the Apache License 2.0 and has since removed its repositories from GitHub. Descoped
continues the project from a fork; this repository has the full history of the original module repositories.

## License

Apache License 2.0, see [LICENSE](LICENSE). The code was first written and published by Statistics Norway (SSB)
under the same license.
