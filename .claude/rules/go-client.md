---
paths:
  - "clients/go/**"
  - ".github/workflows/clients-go*.yml"
---

# Go client: tooling and tests

- **The package imports only the standard library**, and gets no dependency. Test dependencies (protobuf,
  protocompile) check the codec only.
- **Checks**, all in CI on oldstable and stable (`clients-go.yml`), all clean before a merge: gofmt, `go vet`,
  `go fix -diff` (apply every modernization the `go` directive allows, with `go fix ./...`), staticcheck,
  govulncheck, `go mod tidy -diff`, and `go test -race`. Never silence a check with a `//lint:ignore` or
  `//nolint` to get a run green; fix the code.
- **staticcheck and govulncheck** are `tool` directives in their own module, `clients/go/tools`, run with
  `go tool -modfile=tools/go.mod <tool> ./...` from `clients/go`, so the client's `go.mod` carries none of
  their dependencies. Renovate updates them (a rule in `renovate.json` enables the indirect requires that
  `go mod tidy` makes of them).
- **Tests**: `connection_test.go` tests the connection against a fake bridge, the test binary itself
  (`-fake-bridge <mode>`), with no runtime: put a test of the client's own concurrency, cancellation or
  framing there, and see it fail without its fix. `conformance_test.go` runs the scenario every client runs,
  against the bridge of the same commit (`RAWDATA_BRIDGE_RUNTIME`).
