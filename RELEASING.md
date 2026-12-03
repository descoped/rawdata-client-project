# Releasing

Releases are made **only by the owner, or on his explicit word**, and go only to Maven Central. A SNAPSHOT never goes
to Central: the Portal limits monthly publishing, and the `central` profile refuses a SNAPSHOT version or a SNAPSHOT
dependency.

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
2. **The GitHub release** for the tag `v<version>`, for example `v3.2.0`: the CHANGELOG section as its notes, and
   the copy tool, `rawdata-copy-<version>.zip`, and the bridge, `rawdata-bridge-<version>.zip`, each with its SHA-256,
   and the bridge's runtimes per platform, `rawdata-bridge-runtime-<version>-<platform>.tar.gz` (`.zip` for Windows), each
   with its SHA-256.
   They are programs, not libraries, and are left out of the Central bundle (`excludeArtifacts`). The `Release` workflow publishes it once the version is on
   Central.

3. **The language clients**, from the same tag, once the GitHub release has the runtimes: the Rust crate
   `rawdata-client` on crates.io (`clients-rust-publish.yml`), the Python package `rawdata-client` on PyPI
   (`clients-python-publish.yml`), the npm package `@descoped/rawdata-client` with its runtime packages
   (`clients-typescript-publish.yml`) and the Go module, by its tag `clients/go/v<version>` (`clients-go-publish.yml`). Each is run by the owner, by hand, for that release.

All modules share one version, and so do the clients. The tag is the version with a `v`: `v3.2.0`.

## Before a release

- `master` is green: CI, the smoke test and SonarCloud.
- `CHANGELOG.md` has a section `## <version>` with the release's changes; the GitHub release takes its notes from
  it.
- The checks that CI can't make are done, for example a copy against a real cloud bucket with real credentials.
- `~/.m2/settings.xml` has the server `central` with the Central Portal token and
  `<repositoryOrigins><repositoryOrigin>https://central.sonatype.com</repositoryOrigin></repositoryOrigins>`. Maven
  3.10 only sends a server's credentials to the hosts it knows for that id. The owner's `secrets` profile
  (`-P secrets`) loads the token.
- The Portal's Usage Center (Publishing Settings) has room this month: a release costs 9 of the namespace's releases
  (the parent, the BOM, the API, the TCK, the Avro engine and the four providers) and 120 of its files (each jar
  module: the jar, sources, Javadoc and POM, each with a signature, an MD5 and a SHA-1, 16 files; each `pom` module
  4). Read the namespace's row under "Usage by Namespace": it has the namespace's raised limits, while the overview
  cards above it show the organisation's standard ones.
- GPG signs with its default key, and the key's public part is on a key server Central checks
  (`keys.openpgp.org` or `keyserver.ubuntu.com`).

## The steps

The commands below take the versions from two shell variables, so a step copied at a later release never repeats this
one; set them first, for this release, and again in any new shell before a later step (step 3 waits for the Portal,
so steps 4 and 5 often run in another terminal; there the commands stop on an unset variable instead of passing an
empty version):

```sh
version=3.2.0              # the release
next=3.2.1-SNAPSHOT        # the development version after it
```

### 1. Prepare: version, tag

```sh
./mvnw release:prepare
```

It asks for the release version (`$version`), the tag (`v$version`) and the next development version
(`$next`). It builds and tests, commits the release version, tags it, commits the next SNAPSHOT and pushes
both commits and the tag to `master` (a protected `master` needs a bypass for the owner). The tag push runs CI on the
tag. Then `./mvnw release:clean` removes the files it leaves (`release.properties`, `pom.xml.releaseBackup`).

Without prompts (from a Claude Code session, which cannot answer them):
`./mvnw -B release:prepare -DreleaseVersion="$version" -DdevelopmentVersion="$next"`.

### 2. Sign and upload to Central

```sh
java -version                     # 17, as CI and the Release workflow build
clone=$(mktemp -d)/rawdata-client-project-v$version
git clone --quiet --branch "v$version" . "$clone"
cd "$clone"
./mvnw -P central,sign,secrets deploy
cd - && rm -rf "$(dirname "$clone")"
```

A clone in a temporary directory (`mktemp -d`: `$TMPDIR` is unset on most Linux systems), never a git worktree: a
worktree is registered in this repository and shows up in IntelliJ. Run it from the repository's root, which has the
tag once `release:prepare` has made it; in another checkout (a rerun later, another machine), `git fetch --tags` first.

Never `release:perform`: for its forked build it writes the settings, with the Portal token in plain text, to a
temporary `release-settings*.xml`. A deploy from a clone of the tag does the same work and writes no settings file.
`release:prepare` writes such a file too, but it runs without `-P secrets`, so `~/.mavenrc` decrypts no token and the
file holds only the unresolved `${env.…}` references.

Run it on JDK 17: the build is reproducible (`project.build.outputTimestamp`), and another JDK writes another
`Build-Jdk-Spec` into the jars, so they, and the copy tool's and the bridge's jars that the `Release` workflow builds on
JDK 17, would no longer be the bytes on Central.

It builds the tag with the profiles `central` and `sign`: every artifact is signed with the GPG key (gpg-agent asks
for the passphrase), and the bundle is uploaded to the Central Portal. It is not published: the upload waits until
the Portal has validated it. The log ends with the deployment id and `has been validated`.

### 3. Publish on Central

In the Central Portal, under Deployments, check the deployment (120 files: for each jar module the jar, sources,
Javadoc and POM with their signatures and their MD5 and SHA-1 checksums, for the parent and the BOM their POM;
nothing else) and press Publish. Publishing is final: a version on Central can never be changed or removed. It is on
`repo1.maven.org` once it is synced, usually within a minute, at most about half an hour.

### 4. Publish the GitHub release

```sh
gh workflow run release.yml -f version="${version:?}"
gh run watch
```

The `Release` workflow (`.github/workflows/release.yml`):

1. checks that `$version` is on Maven Central, and stops if it is not yet;
2. checks out the tag `v$version` and builds the copy tool and the bridge on JDK 17. The build is reproducible, so the
   jars in the zips are the bytes on Central;
3. takes the section `## $version` of `CHANGELOG.md` as the release notes, and stops if there is none;
4. builds the bridge's runtimes from the tag on four platforms (`runtimes.yml`, called by the release);
5. publishes the GitHub release `v$version` with those notes, `rawdata-copy-$version.zip`,
   `rawdata-bridge-$version.zip`, `rawdata-bridge-runtime-$version-<platform>.tar.gz` (`.zip` for Windows) and their
   `.sha256` files.

If it stops because the version is not on Central yet, run it again later. The release is then on
`https://github.com/descoped/rawdata-client-project/releases/tag/v$version`.

### 5. Publish the language clients

After the GitHub release has the runtimes:

```sh
gh workflow run clients-rust-publish.yml -f version="${version:?}"
gh workflow run clients-python-publish.yml -f version="${version:?}"
gh workflow run clients-typescript-publish.yml -f version="${version:?}"
gh workflow run clients-go-publish.yml -f version="${version:?}"
```

Each workflow runs in a GitHub environment of its own (`crates-io`, `pypi`, `npm`, `go`): it waits for the owner's
approval, and runs only from `master` or a `v*` tag.

The Rust workflow checks out the tag, sets the crate's version to the tag's (the crate's `Cargo.toml` holds the
version under development), pins each platform's runtime SHA-256 from the release's `.sha256` files into
`src/checksums.rs`, and publishes the crate `rawdata-client`. crates.io adds a trusted publisher only to a crate that
exists, so the first publish takes a token:

1. On crates.io, create an API token with the scope `publish-new`, and store it as the secret `CRATES_IO_TOKEN` of
   the environment `crates-io`.
2. Run the workflow; it publishes with the token.
3. On crates.io, in the crate's settings, add this repository, `clients-rust-publish.yml` and the environment
   `crates-io` as a trusted publisher. Then delete the secret and the token: every later publish uses trusted
   publishing (OIDC).

The Python workflow sets the package's version to the tag's, builds a wheel per platform with that platform's runtime
from the release inside (checked against its `.sha256`), a wheel without a runtime and the sdist, and publishes
`rawdata-client` with PyPI's trusted publishing. Once, before the first publish: on PyPI, add a pending publisher
(PyPI takes one before the project exists) for `rawdata-client`: this repository, `clients-python-publish.yml` and
the environment `pypi`.

The TypeScript workflow publishes `@descoped/rawdata-client-runtime-linux-x64`, `-linux-arm64`, `-darwin-arm64` and
`-win32-x64`, each with its platform's runtime from the release (checked against its `.sha256`), then
`@descoped/rawdata-client` at the tag's version, naming them as optional dependencies, all with provenance. The
packages belong to the npm organization `descoped`. npm adds a trusted publisher only to a package that exists, so the
first publish takes a token:

1. On npm, the organization `descoped` exists, with the owner as a member who may publish.
2. Create a granular access token that may publish in the scope `@descoped`, and store it as the secret `NPM_TOKEN`
   of the environment `npm`.
3. Run the workflow; it publishes the five packages with the token.
4. For each of the five, add this repository, `clients-typescript-publish.yml` and the environment `npm` as its
   trusted publisher (`npm trust github …`, or the package's settings). Then delete the secret and the token: every
   later publish uses trusted publishing (OIDC).

The Go module has no registry: a release is the tag `clients/go/v<version>` in this repository, and `go get` reads
the module from it. The Go workflow, from the tag `v<version>`, sets the module's `Version`, pins the release's
runtime checksums in `checksums.go`, runs the tests, commits that on top of the tag, pushes only the tag
`clients/go/v<version>` and asks the Go module proxy for it; master is not changed. The runtimes it downloads are the
GitHub release's assets.

## If something goes wrong

- **`release:prepare` fails before it pushes**: `./mvnw release:rollback`, fix, and prepare again.
- **The deploy fails, or the Portal rejects the deployment**: never just run it again; every upload may count
  against the monthly file count. First look in the Portal under Deployments: is there a deployment for the version,
  and in what state? Find the cause and fix it. Drop a failed deployment, then run step 2 once more; the tag was
  tested by `release:prepare`, so it can skip the tests (`-DskipTests`). A deployment that is only validated is
  published or dropped, never uploaded again.
- **The upload fails with `401`**: the token was not sent. Check the `central` server and its `repositoryOrigins` in
  `settings.xml`, that the run had `-P secrets`, and that the token is still valid.
- **A tag was pushed but nothing is published**: fix forward, or delete the tag and revert the release commits, only
  while nothing for the version is on Central.
- **The `Release` workflow fails**: fix the cause and run it again. A rerun updates a release that was created
  already: it uploads the assets again and replaces the notes. It reads the CHANGELOG from the tag, so if the tag has
  no section for the version, create the release by hand: `gh release create v<version>` with the notes and the zip
  built from the tag.
- **The npm or PyPI publish workflow fails partway**: fix the cause and rerun it; it skips what is already published
  (npm: each package version `npm view` finds; PyPI: each file, `skip-existing`). For PyPI, "Re-run failed jobs"
  publishes the wheels built in the failed run; a new run builds them again.
