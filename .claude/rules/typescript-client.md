---
paths:
  - "clients/typescript/**"
  - ".github/workflows/clients-typescript*.yml"
---

# TypeScript client: lints and tests

- **Type check**: `tsconfig.json` is strict, with `exactOptionalPropertyTypes`, `noUncheckedIndexedAccess`,
  `noPropertyAccessFromIndexSignature`, unused locals and parameters, and `verbatimModuleSyntax`. Fix the code;
  never loosen a flag to get a run green.
- **Biome** lints and formats (`biome.json`, the recommended rules); `npm run lint` runs `tsc` and `biome ci`,
  `npm run format` fixes. No `!` assertions in `src/` (tests may use them); `useLiteralKeys` is off because
  `noPropertyAccessFromIndexSignature` asks for `data["key"]`.
- **Node.js types**: `@types/node` is the major of the floor (`engines.node`), so an API newer than the oldest
  supported Node.js fails to compile; Renovate keeps it there (`.github/renovate.json`). It follows the floor
  (Ove, 2026-11-30, `clients.md`), so it is no exception to "always the latest stable version": the latest of
  the floor's major.
- **The connection's design**: Node never blocks, so a call writes its request to the bridge's input at once, and
  publishes keep the order they were called in. Every call takes an `AbortSignal` (`CallOptions`); one that gives up
  lets its answer go, and a handle the answer opens is closed (`forget`).
- **Tests**: `test/connection.test.ts` runs the client against `test/fake-bridge.ts`, with no runtime: put a test
  of the client's own cancellation, ordering or framing there, and see it fail without its fix.
  `test/conformance.test.ts` runs the scenario every client runs, against the bridge of the same commit
  (`RAWDATA_BRIDGE_RUNTIME`).
