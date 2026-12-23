# Releasing

Releases are made **only by the owner, or on his explicit word**, and go only to Maven Central. A SNAPSHOT never goes
to Central: the Portal limits monthly publishing, and the `central` profile refuses a SNAPSHOT version or a SNAPSHOT
dependency.

Everything is published from `master` only. SNAPSHOTs go only to Descoped's AWS CodeArtifact repository, read
publicly at `https://maven.descoped.io/`, for development across repositories. CI's `snapshot` job publishes them
after a green build on master:

- a push to master publishes the current `X.Y.Z-SNAPSHOT`, and so does a run by hand on master
  (`gh workflow run ci.yml --ref master`, after a release, whose commits start no CI);
- another branch, a pull request or a tag publishes nothing.

The POM has no `<distributionManagement>`, so `deploy` without a target fails, and a release version can never go
to maven.descoped.io. The job names the target on its command line (`-DaltSnapshotDeploymentRepository`, SNAPSHOTs
only) and adds the sources. The publishing endpoint is in no file of this repository: CI assumes the role from the
organization secret `CODEARTIFACT_SNAPSHOTS_ROLE_ARN`, looks up the endpoint, and writes a `settings.xml` with the
token bound to the endpoint's origin; the account and the endpoint are masked in the log.

A release is these things, in this order:

1. **Maven Central**: every module except the copy tool and the bridge, with sources, Javadoc and GPG signatures.
   The `Release` workflow signs them with the release signing subkey, uploads them and lets the Portal publish them.
2. **The GitHub release** for the tag `v<version>`, for example `v3.2.0`: the CHANGELOG section as its notes, and
   the copy tool, `rawdata-copy-<version>.zip`, and the bridge, `rawdata-bridge-<version>.zip`, each with its SHA-256,
   and the bridge's runtimes per platform, `rawdata-bridge-runtime-<version>-<platform>.tar.gz` (`.zip` for Windows), each
   with its SHA-256.
   They are programs, not libraries, and are left out of the Central bundle (`excludeArtifacts`). A second run of
   the `Release` workflow (step `github-release`) publishes it once the version is on Central.

3. **The language clients**, from the same tag, once the GitHub release has the runtimes: the Rust crate
   `rawdata-client` on crates.io (`clients-rust-publish.yml`), the Python package `rawdata-client` on PyPI
   (`clients-python-publish.yml`), the npm package `@descoped/rawdata-client` with its runtime packages
   (`clients-typescript-publish.yml`) and the Go module, by its tag `clients/go/v<version>` (`clients-go-publish.yml`),
   each started for that release once the GitHub release is out.

All modules share one version, and so do the clients. The tag is the version with a `v`: `v3.2.0`.

## Before a release

- `master` is green: CI, the smoke test, SonarCloud, Bridge runtimes and the four client workflows
  (`gh run list --branch master --limit 10`). The release runs no tests after `release:prepare`, and the client
  publishes rely on master's client runs.
- `CHANGELOG.md` has a section `## <version>`, which becomes the GitHub release's notes. Write it for the people who
  use the client: a sentence on what the release brings, the highlights and why they matter, what to do when
  upgrading from the last version, and the main fixes in a line each. Leave out internals (review ids, test names,
  class names a user never sees); the commits and the docs hold the detail.
- The docs' install examples name the release: `src/release/set-doc-versions.sh <version>` sets it in them, and
  lists any other doc that still names the last release, to check by hand. Commit them with the CHANGELOG section,
  so that the tag, the site and the client packages (whose READMEs are in the tag) show the version they install.
- The checks that CI can't make are done, for example a copy against a real cloud bucket with real credentials.
- The organization secrets the `Release` workflow uses reach this repository: `GPG_SIGNING_KEY` and `GPG_PASSPHRASE`
  (a signing subkey of the owner's key, whose public key with the subkey and the owner's user ID, the email verified
  there, is on `keys.openpgp.org`),
  `CENTRAL_TOKEN_USER` and `CENTRAL_TOKEN_PASSWORD` (the Central Portal token). Every run of the workflow, dry or not,
  refuses any ref but `master`; the `central` step stops before signing if the tag is not in master's history or
  `CHANGELOG.md` has no section for the version. A dry run checks the signing secrets and the bundle without
  uploading (it never reads the Portal token), at a version with a CHANGELOG section:
  `gh workflow run release.yml --ref master -f version=<version> -f dry_run=true`.
- The Portal's Usage Center (Publishing Settings) has room this month: a release costs 9 of the namespace's releases
  (the parent, the BOM, the API, the TCK, the Avro engine and the four providers) and 120 of its files (each jar
  module: the jar, sources, Javadoc and POM, each with a signature, an MD5 and a SHA-1, 16 files; each `pom` module
  4). Read the namespace's row under "Usage by Namespace": it has the namespace's raised limits, while the overview
  cards above it show the organisation's standard ones.

## The steps

The commands below take the versions from two shell variables, so a step copied at a later release never repeats this
one; set them first, for this release, and again in any new shell before a later step (there the commands stop on an
unset variable instead of passing an empty version):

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
both commits and the tag to `master` (a protected `master` needs a bypass for the owner). This is the release's only
test run. Its commits carry `[skip ci]`, and CI doesn't run on tags, so the pushes start no workflow; the Release
workflow and the publish workflows build without tests. The next SNAPSHOT goes to maven.descoped.io with a run of CI
by hand once the release is done (step 3). Then `./mvnw release:clean` removes the files it leaves (`release.properties`,
`pom.xml.releaseBackup`).

Without prompts (from a Claude Code session, which cannot answer them):
`./mvnw -B release:prepare -DreleaseVersion="$version" -DdevelopmentVersion="$next"`.

### 2. Maven Central

```sh
gh workflow run release.yml -f version="${version:?}"
gh run watch
```

The `Release` workflow (`.github/workflows/release.yml`) checks out the tag `v$version`, checks that it is in master's
history and that `CHANGELOG.md` has its section, and builds it on JDK 17 with the profiles `central` and `sign`,
without tests: every artifact is signed with the release signing subkey. It checks the bundle with
`.github/scripts/check-central-bundle.sh`: exactly the nine published modules at the version (for each jar module the
jar, sources, Javadoc and POM, for the parent and the BOM their POM), each file with its MD5, SHA-1 and signature, 120
files and nothing else, so a module or a file more never reaches Central. It verifies a signature against the owner's
public key, then uploads that very bundle with the Portal's publisher API (`publishingType=AUTOMATIC`); Maven never
gets the Portal token. The job waits until the Portal has validated it, a few minutes, so a rejected bundle fails the
run. The Portal then publishes it by itself, in 10 to 60 minutes, with no runner waiting. Publishing is final: a version on Central can never be changed or removed. A
version already on Central is not uploaded again.

### 3. The GitHub release

Once the version is on Maven Central:

```sh
curl -sfI "https://repo1.maven.org/maven2/io/descoped/rawdata/rawdata-client-api/$version/rawdata-client-api-$version.pom"
gh workflow run release.yml -f version="${version:?}" -f step=github-release
gh run watch
```

The step `github-release` checks that `$version` is on `repo1.maven.org` and fails at once if not (run it again
later). It builds the copy tool and the bridge from the tag on JDK 17 (the build is reproducible, so the jars in the
zips are the bytes on Central) and the bridge's runtimes on four platforms (`runtimes.yml`), and publishes the GitHub
release `v$version` with the section `## $version` of `CHANGELOG.md` as its notes, `rawdata-copy-$version.zip`,
`rawdata-bridge-$version.zip`, `rawdata-bridge-runtime-$version-<platform>.tar.gz` (`.zip` for Windows) and their
`.sha256` files.

The release is then on `https://github.com/descoped/rawdata-client-project/releases/tag/v$version`.

Then publish the next SNAPSHOT: the release's commits start no CI on `master`.

```sh
gh workflow run ci.yml --ref master
```

### 4. Publish the language clients

After the GitHub release has the runtimes:

```sh
gh workflow run clients-rust-publish.yml -f version="${version:?}"
gh workflow run clients-python-publish.yml -f version="${version:?}"
gh workflow run clients-typescript-publish.yml -f version="${version:?}"
gh workflow run clients-go-publish.yml -f version="${version:?}"
```

Each workflow runs in a GitHub environment of its own (`crates-io`, `pypi`, `npm`, `go`), which lets it run only from
`master` or a `v*` tag; the owner's word for the release is its approval. The organization secrets
`GPG_SIGNING_KEY`, `GPG_PASSPHRASE`, `CENTRAL_TOKEN_USER` and `CENTRAL_TOKEN_PASSWORD` are not limited to
environments: any workflow of this repository that names them can read them, so only the release and publish
workflows name them.

The Rust workflow checks out the tag, sets the crate's version to the tag's (the crate's `Cargo.toml` holds the
version under development), pins each platform's runtime SHA-256 from the release's `.sha256` files into
`src/checksums.rs`, and publishes the crate `rawdata-client` with crates.io's trusted publishing: the crate's
settings on crates.io name this repository, `clients-rust-publish.yml` and the environment `crates-io` as its trusted
publisher, and the run gets a short-lived token through OIDC. No crates.io token is stored.

The Python workflow sets the package's version to the tag's, builds a wheel per platform with that platform's runtime
from the release inside (checked against its `.sha256`), a wheel without a runtime and the sdist, and publishes
`rawdata-client` with PyPI's trusted publishing: the project's settings on PyPI name this repository,
`clients-python-publish.yml` and the environment `pypi` as its trusted publisher, and the run gets a short-lived token
through OIDC. No PyPI token is stored.

The TypeScript workflow publishes `@descoped/rawdata-client-runtime-linux-x64`, `-linux-arm64`, `-darwin-arm64` and
`-win32-x64`, each with its platform's runtime from the release (checked against its `.sha256`), then
`@descoped/rawdata-client` at the tag's version, naming them as optional dependencies, all with provenance. The
packages belong to the npm organization `descoped`, and the workflow publishes them with npm's trusted publishing,
no token: each package trusts this repository's `clients-typescript-publish.yml` in the environment `npm`, with
`npm publish` allowed. A new package (a new platform) needs that trust before its first release; the owner adds it
with `npm trust github <package> --repo descoped/rawdata-client-project --file clients-typescript-publish.yml
--env npm --allow-publish`.

The Go module has no registry: a release is the tag `clients/go/v<version>` in this repository, and `go get` reads
the module from it. The Go workflow, from the tag `v<version>`, sets the module's `Version`, pins the release's runtime checksums in `checksums.go`, checks that the pinned runtime downloads
and starts, commits that on top of the tag with master's `.github/workflows` (GitHub refuses the job's token a ref
whose workflow files differ from master's), pushes only the tag `clients/go/v<version>` and asks the Go module proxy
for it; master is not changed. The runtimes it downloads are the
GitHub release's assets.

## If something goes wrong

- **`release:prepare` fails before it pushes**: `./mvnw release:rollback`, fix, and prepare again.
- **The upload fails, or the Portal rejects the deployment**: never just run it again; every upload may count
  against the monthly file count. First look in the Portal under Deployments: is there a deployment for the version,
  and in what state? Find the cause and fix it, drop a failed deployment, then run the workflow again. A `401` means
  the Portal token in `CENTRAL_TOKEN_USER` and `CENTRAL_TOKEN_PASSWORD` was not sent or is no longer valid; a
  signature Central rejects, that `keys.openpgp.org` does not serve the subkey (or the owner's user ID).
- **The bundle check fails**: a module or a file differs from the list in `check-central-bundle.sh`. A module added
  to or removed from that list changes what a release costs: the owner's decision. Nothing was uploaded.
- **A tag was pushed but nothing is published**: fix forward, or delete the tag and revert the release commits, only
  while nothing for the version is on Central.
- **The version is not on Central an hour after the step `central`**: never run that step again before looking in
  the Portal under Deployments. A deployment still publishing finishes by itself; a second upload would count against
  the monthly file count. Once the version is on Central, the step `central` skips the upload.
- **The GitHub release fails**: fix the cause and run the step `github-release` again. A rerun updates a release that was created already: it uploads the assets again and replaces the notes. It
  reads the CHANGELOG from the tag, so if the tag has no section for the version, create the release by hand:
  `gh release create v<version>` with the notes and the zip built from the tag.
- **The npm or PyPI publish workflow fails partway**: fix the cause and rerun it; it skips what is already published
  (npm: each package version `npm view` finds; PyPI: each file, `skip-existing`). For PyPI, "Re-run failed jobs"
  publishes the wheels built in the failed run; a new run builds them again.
