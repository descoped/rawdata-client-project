---
paths:
  - "clients/rust/**"
  - ".github/workflows/clients-rust*.yml"
---

# Rust client: lints and tests

- **Lints**: clippy's pedantic group is on in `Cargo.toml` (`[lints.clippy]`), and CI runs clippy with
  `RUSTFLAGS=-D warnings`, with and without features. Fix the code; an `#[allow]` is for one item, with
  `reason = "…"`. Words of the docs that are names, not code, go in `clippy.toml` (`doc-valid-idents`).
- **Advisories**: `cargo deny check advisories` (`deny.toml`) checks `Cargo.lock` against RustSec in CI.
- **Dependencies**: `cargo update` moves the lock to the newest versions that fit `rust-version`; when the
  client is worked on, run it. The floor rule is in `clients.md`.
- **The connection's design**: no call writes to the bridge itself. Requests go through the queue, written by
  the connection's thread, in the order of the line (`connection.rs`). The line holds the waiting requests, and
  whoever makes room queues them: admission never depends on a waiter being polled. A `Drop` posts without
  waiting; an answer is a `Pending` a thread waits for or a task awaits. Keep the async API free of `spawn_blocking`
  except where the work blocks by nature (`open`, `close`).
- **Tests**: `tests/connection.rs` (`harness = false`) is the fake bridge and its tests, with no runtime: put a
  test of the client's own concurrency, cancellation or framing there, and see it fail without its fix.
  `tests/conformance.rs` runs the scenario every client runs, against the bridge of the same commit
  (`RAWDATA_BRIDGE_RUNTIME`).
