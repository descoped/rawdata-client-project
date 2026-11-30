---
paths:
  - "clients/**"
  - ".github/workflows/clients-*.yml"
---

# Language clients: the oldest toolchain each supports

Each client supports the oldest toolchain its language still supports, no older (Ove, 2026-11-30). It is the
floor its manifest declares and the oldest version its CI builds and tests on; CI also runs the newest. The last
column is a snapshot: the rule decides, checked again whenever a client is worked on.

| Client | Floor | Rule | As of 2026-11-30 |
|---|---|---|---|
| Rust | `rust-version` in `Cargo.toml` (the MSRV) | Rust has no LTS: the newest release at least six months old | 1.96 (2026-05-28) |
| Python | `requires-python` in `pyproject.toml` | the oldest CPython not past its end of life | 3.11 (to 2027-10) |
| TypeScript | `engines.node` in `package.json` | the oldest Node.js LTS still supported | 22 (to 2027-04) |
| Go | the `go` directive in `go.mod` | the older of the two Go releases supported (oldstable) | 1.26 |

- **When the client is worked on**, check its floor against the rule and raise it if it fell behind; never lower
  it.
- **When a dependency needs a newer toolchain** than the floor (Renovate's update fails the floor's CI job, as
  zip 9.9 needed Rust 1.89), raise the floor to what it needs, even past the rule; never hold the dependency back.
- **Raise it everywhere at once**: the manifest, the CI matrix where it names the version, the client's lint
  target (ruff's `target-version`), its module page in `docs/modules/` and `.claude/CLAUDE.md`; for TypeScript also `@types/node`'s major and its
  `allowedVersions` in `.github/renovate.json`.
- **Rust**: the CI job "Minimum Rust version" builds with exactly `rust-version`; Cargo's resolver (edition 2024)
  prefers dependency versions that fit it, and Renovate may still propose newer ones, which the job then checks.
