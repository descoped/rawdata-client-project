---
paths:
  - "clients/python/**"
  - ".github/workflows/clients-python*.yml"
---

# Python client: tooling

The Python client (`clients/python`) is built with **uv, ruff, ty and pytest**, nothing else: no mypy, no
pyright, no other type checker (Ove, 2026-11-30). CI (`clients-python.yml`) runs them from the environment
`uv sync --locked` made, on 3.11 (the floor), the newest Python and free-threaded 3.14t.

## ty

- Configured in `clients/python/pyproject.toml` (`[tool.ty]`), strictly, for a published typed library; the
  configuration says why each setting is there. Check it against ty's own documentation
  (`https://docs.astral.sh/ty/reference/configuration/`) and changelog, never against older articles: ty is
  pre-1.0 and changes from release to release.
- Every diagnostic fails the run, warnings included (`terminal.error-on-warning`, ty's default). Never lower a
  rule's level, add an override or `respect-type-ignore-comments` to get a run green; fix the code.
- Suppress only a single line, with `# ty: ignore[<rule>]` and a comment saying why (`blanket-ignore-comment`
  enforces the rule code).
- Rules off by default are turned on when the code holds them; the ones left off are listed with the reason
  in the configuration. `ty explain rule` lists every rule with its default level.

## A ty update (Renovate)

Renovate updates ty in `uv.lock` and merges once the client's CI passes. ty renames and splits rules between
releases, and since 0.0.98 a renamed rule in the configuration is a warning, so such an update fails CI and
waits. Then:

1. Read ty's changelog for every version between the old and the new one.
2. Rename the rules in `[tool.ty.rules]` and in `# ty: ignore[...]` comments to their new names
   (`ty explain rule <name>`); a split rule may need each of its new rules set.
3. Fix new diagnostics in the code, as above.
4. Look for new rules off by default (`ty explain rule`, "Default level: ignore"); turn on those that hold,
   and note the reason for any left off.
5. Push to Renovate's branch; never pin ty or hold its update back to avoid the work.

## Versions

- `uv lock --upgrade` moves every locked version to the newest; `uv sync` only installs the lock. Renovate
  (`rangeStrategy: update-lockfile`) moves the lock only, so when the client is worked on, raise the lower
  bounds in `pyproject.toml` (`[dependency-groups]`, and `hatchling` in `[build-system]`) to the locked versions.
- The package has no dependencies, and gets none.
- `requires-python` is the oldest CPython that is not past its end of life. When it reaches it, raise the floor
  everywhere: `requires-python`, ruff's `target-version`, the CI matrix, the docs and `.claude/CLAUDE.md`.

## Tests

- pytest turns every warning into an error (`filterwarnings`), so leaked files, processes and threads fail.
  The one exception is grpcio-tools enabling the GIL on a free-threaded Python. Never add a filter to hide a
  warning; fix its cause.
- A test tool without free-threaded wheels goes in a dependency group of its own (as `codec`: protobuf,
  grpcio-tools), which the 3.14t job syncs without; its tests skip without it. On 3.14t, `test_threads.py`
  checks that the GIL stayed disabled (`RAWDATA_EXPECT_NO_GIL`).
