---
title: "Dependencies"
description: "The rules that keep the modules' dependencies predictable: latest versions, one version of each library, exclusions and bans."
order: 8
section: "Developing"
---

# Dependencies

Applications add these modules next to their own libraries, so what the modules bring must be predictable. The
rules, and how the build keeps them.

## The rules

1. **The latest stable version** of every library, plugin, action and engine; no milestones or release candidates.
   Renovate opens the updates and merges them when CI passes (the site's npm packages, in `site/`, when the site's
   build and link check pass). A new PostgreSQL major stays a pull request for the
   owner.
2. **One version of each library** in every module's compile and runtime dependencies.
3. **Versions are properties in the root POM** (`slf4j.version`, `jackson.version`, …), not `dependencyManagement`.
   The BOM (`rawdata-client-bom`) manages the rawdata modules only.
4. **Few dependencies.** The JDK first: `gcs` talks to GCS on `java.net.http` instead of Google's client libraries,
   and `s3` talks to S3 on `HttpURLConnection` and `java.net.http` instead of the AWS SDK.
5. **SNAPSHOT dependencies only from maven.descoped.io**, the root POM's only declared repository, and never in a
   release (the `central` profile's enforcer refuses one). Modules depend on each other with `${project.version}`.
   The repository is published with the parent POM, so an application that uses rawdata also looks there for
   SNAPSHOT versions; releases still come only from Maven Central, as releases are disabled for it.

## How the build keeps them

### Convergence

The root POM's enforcer runs `dependencyConvergence` for compile and runtime scope. Test and provided scope are
excluded, since applications never get them.

When two libraries bring different versions of a third, Maven would pick the one nearest to the root of the tree,
not the newer. So:
- the module that first needs the library declares it at the newest version, through a root POM property;
- the module excludes it from the libraries that bring it.

| Library | Declared in | Excluded from |
|---|---|---|
| `slf4j-api` | postgres, avro | HikariCP, Avro |
| `jackson-core`, `jackson-databind` | avro (and gcs and s3, which use it) | Avro |
| `commons-codec` | avro | Avro (through commons-compress) |
| `jspecify` | api, avro, tck: optional, so applications never get it | JUnit (`junit-jupiter-api` and `-params`, in the TCK) |

To see what a module resolves: `./mvnw dependency:tree -pl <module>`.

## Adding a library

1. Ask first whether the JDK or a library already in the tree does the job.
2. Add the version as a property in the root POM, at the latest stable release, and use it in the module.
3. `./mvnw verify` on JDK 17. If convergence fails, follow the rule above: declare the newest version once and
   exclude it elsewhere.
4. For a module-path dependency, check that it is a module or has an `Automatic-Module-Name`, and run
   `src/it/jpms/run.sh`.
5. Mention it in the CHANGELOG if applications see it.
