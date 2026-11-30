# Releasing

Releases are made **only by the owner, or on his explicit word**, and go only to Maven Central. A SNAPSHOT never goes
to Central: the Portal limits monthly publishing, and the `central` profile refuses a SNAPSHOT version.

SNAPSHOTs go only to Descoped's AWS CodeArtifact repository, read publicly at `https://maven.descoped.io/`, for
development across repositories. CI's `snapshot` job publishes them after a green build:

- a push to master publishes the current `X.Y.Z-SNAPSHOT`;
- a run by hand on another branch (`gh workflow run ci.yml --ref <branch>`) publishes `X.Y.Z-<branch>-SNAPSHOT`, so
  it never replaces master's;
- a pull request or a tag publishes nothing.

The POM has no `<distributionManagement>`, so `deploy` without a target fails, and a release version can never go
to maven.descoped.io. The job names the target on its command line (`-DaltSnapshotDeploymentRepository`, SNAPSHOTs
only) and adds the sources. The publishing endpoint is in no file of this repository: CI assumes the role from the
organization secret `CODEARTIFACT_SNAPSHOTS_ROLE_ARN`, looks up the endpoint, and writes a `settings.xml` with the
token bound to the endpoint's origin; the account and the endpoint are masked in the log.

A release is these things, in this order:

1. **Maven Central**: every module except the copy tool and the bridge, with sources, Javadoc and GPG signatures. Signed and
   uploaded from the owner's machine; CI never publishes to Central.
2. **The GitHub release** for the tag `v<version>`, for example `v3.0.0`: the CHANGELOG section as its notes, and
   the copy tool, `rawdata-copy-<version>.zip`, and the bridge, `rawdata-bridge-<version>.zip`, each with its SHA-256,
   and the bridge's runtimes per platform, `rawdata-bridge-runtime-<version>-<platform>.tar.gz` (`.zip` for Windows), each
   with its SHA-256.
   They are programs, not libraries, and are left out of the Central bundle (`excludeArtifacts`). The `Release` workflow publishes it once the version is on
   Central.

3. **The language clients**, from the same tag, once the GitHub release has the runtimes: the Rust crate
   `rawdata-client` on crates.io (`clients-rust-publish.yml`), the Python package `rawdata-client` on PyPI
   (`clients-python-publish.yml`), the npm package `rawdata-client` with its runtime packages
   (`clients-typescript-publish.yml`) and the Go module, by its tag `clients/go/v<version>` (`clients-go-publish.yml`). Each is run by the owner, by hand, for that release.

All modules share one version, and so do the clients. The tag is the version with a `v`: `v3.0.0`.

## Before a release

- `master` is green: CI, the smoke test and SonarCloud.
- `CHANGELOG.md` has a section `## <version>` with the release's changes; the GitHub release takes its notes from
  it.
- The checks that CI can't make are done, for example a copy against a real cloud bucket with real credentials.
- `~/.m2/settings.xml` has the server `central` with the Central Portal token and
  `<repositoryOrigins>https://central.sonatype.com</repositoryOrigins>`. Maven 3.10 only sends a server's credentials
  to the hosts it knows for that id.
- GPG signs with its default key, and the key's public part is on a key server Central checks
  (`keys.openpgp.org` or `keyserver.ubuntu.com`).

## The steps

### 1. Prepare: version, tag

```sh
./mvnw release:prepare
```

It asks for the release version (`3.0.0`), the tag (`v3.0.0`) and the next development version
(`3.0.1-SNAPSHOT`). It builds and tests, commits the release version, tags it, commits the next SNAPSHOT and pushes
both commits and the tag. The tag push runs CI on the tag.

### 2. Perform: sign and upload to Central

```sh
java -version                     # 17, as CI and the Release workflow build
./mvnw release:perform
```

Run it on JDK 17: a newer JDK writes another `Build-Jdk-Spec` into the jars, and the copy tool's jars would no longer be
the bytes on Central. It checks out the tag into `target/checkout` and runs `deploy -P central,sign`: every artifact is
signed with your GPG key (gpg-agent asks for the passphrase) and the bundle is uploaded to the Central Portal. It is not
published: `autoPublish=false`, and the upload waits until the Portal has validated it. The log ends with the
deployment id and `has been validated`.

### 3. Publish on Central

In the Central Portal, under Deployments, check the deployment (the modules, their signatures, the POMs) and press
Publish. Publishing is final: a version on Central can never be changed or removed. It is on
`repo1.maven.org` after it is synced, usually within half an hour.

### 4. Publish the GitHub release

```sh
gh workflow run release.yml -f version=3.0.0
gh run watch
```

The `Release` workflow (`.github/workflows/release.yml`):

1. checks that `3.0.0` is on Maven Central, and stops if it is not yet;
2. checks out the tag `v3.0.0` and builds the copy tool and the bridge on JDK 17. The build is reproducible, so the
   jars in the zips are the bytes on Central;
3. takes the section `## 3.0.0` of `CHANGELOG.md` as the release notes, and stops if there is none;
4. builds the bridge's runtimes from the tag on four platforms (`runtimes.yml`, called by the release);
5. publishes the GitHub release `v3.0.0` with those notes, `rawdata-copy-3.0.0.zip`, `rawdata-bridge-3.0.0.zip`,
   `rawdata-bridge-runtime-3.0.0-<platform>.tar.gz` (`.zip` for Windows) and their `.sha256` files.

If it stops because the version is not on Central yet, run it again later. The release is then on
`https://github.com/descoped/rawdata-client-project/releases/tag/v3.0.0`.

### 5. Publish the language clients

After the GitHub release has the runtimes:

```sh
gh workflow run clients-rust-publish.yml -f version=3.2.0
gh workflow run clients-python-publish.yml -f version=3.2.0
gh workflow run clients-typescript-publish.yml -f version=3.2.0
gh workflow run clients-go-publish.yml -f version=3.2.0
```

The workflow checks out the tag, sets the crate's version to the tag's (the crate's `Cargo.toml` holds the version
under development), pins each platform's runtime SHA-256 from the release's `.sha256` files into
`src/checksums.rs`, and publishes with crates.io's trusted publishing (OIDC, no secret). Once, before the first
publish: on crates.io, add this repository and `clients-rust-publish.yml` (environment `crates-io`) as a trusted
publisher of `rawdata-client`, and create the environment `crates-io` in the repository's settings.

The Python workflow sets the package's version to the tag's, builds a wheel per platform with that platform's runtime
from the release inside (checked against its `.sha256`), a wheel without a runtime and the sdist, and publishes them
with PyPI's trusted publishing. Once, before the first publish: on PyPI, add this repository and
`clients-python-publish.yml` (environment `pypi`) as a trusted publisher of `rawdata-client`, and create the
environment `pypi`.

The TypeScript workflow publishes `rawdata-client-runtime-linux-x64`, `-linux-arm64`, `-darwin-arm64` and
`-win32-x64`, each with its platform's runtime from the release (checked against its `.sha256`), then
`rawdata-client` at the tag's version, naming them as optional dependencies, all with npm's trusted publishing and
provenance. Once, before the first publish: on npm, add this repository and `clients-typescript-publish.yml`
(environment `npm`) as a trusted publisher of each of the five packages (a package must exist to get one: publish
each once by hand, or ask npm), and create the environment `npm`.

The Go workflow, from the tag `v<version>`, sets the module's `Version`, pins the release's runtime checksums in
`checksums.go`, runs the tests, commits that on top of the tag, pushes only the tag `clients/go/v<version>` and asks
the Go module proxy for it; master is not changed. Once, before the first publish: create the environment `go`.

## If something goes wrong

- **`release:prepare` fails before it pushes**: `./mvnw release:rollback`, fix, and prepare again.
- **`release:perform` fails, or the Portal rejects the deployment**: drop the deployment in the Portal, if there is one,
  fix, and run `release:perform` again. `release.properties` still points at the tag, so it builds the same tag; without
  it, name the tag: `-Dtag=v<version>`. The tag was tested by `release:prepare`, so a rerun can skip the tests:
  `-Darguments=-DskipTests`. Nothing is public until you press Publish.
- **The upload fails with `401`**: the token was not sent. Check the `central` server and its `repositoryOrigins` in
  `settings.xml`, and that the token is still valid.
- **The `Release` workflow fails**: fix the cause and run it again. A rerun updates a release that was created
  already: it uploads the assets again and replaces the notes. It reads the CHANGELOG from the tag, so if the tag has
  no section for the version, create the release by hand: `gh release create v<version>` with the notes and the zip
  built from the tag.
