# Decisions — Auditors ratchets and scoped suppressions

## Reuse and dependency verification

| Sub-capability                                                        | Tier | Pinned library / tool                                                                                               | Verified public API entry point                                                                                        |
| --------------------------------------------------------------------- | ---- | ------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| Universal finding, suppression, and baseline-delta wire format        | 1, 4 | OASIS SARIF 2.1.0 with `cheshire/cheshire` `6.2.1` (MIT) and offline schema validation                              | `cheshire.core/parse-string`, `cheshire.core/generate-string`, `spec/fixtures/schemas/sarif-2.1.0.schema.json`         |
| LSP, dead-code, complexity, and SBOM analyzer packaging               | 2    | `nhooey/nix-dev-modules` analyzer packages (wired via `runners.yaml` `tools:` and Nix `runnersConfig`)              | `clojure-lsp`, `deadnix`, `nixf-diagnose`, `pmd`, `scc`, `tokei`, `cargo-audit`, `cargo-deny`, `cargo-machete`, `syft` |
| Longitudinal commit metrics and trend auditing                        | 2    | `nhooey/nix-perf` wrapping `kaihowl/git-perf` (`refs/notes/perf-v3`)                                                | `perf-record`, `perf-audit`, `perf-report`, `perf-sync` fed from `norma run --stage periodic --format json`            |
| Native inline suppression hygiene and stale detection                 | 1    | Native linter meta-linters declared in `check-fragments.yaml`                                                       | `ruff` `RUF100` (`unused-noqa`), `golangci-lint` `nolintlint`, `clj-kondo` `:redundant-ignore`, Rust `#[expect]`       |
| Harness hook context injection contracts                              | 2    | `nhooey/agent-harness-specs` pinned lifecycle registry                                                              | `lifecycle.yaml` `decision_encodings.inject_context` across `claude-code`, `codex`, `grok-build`, `antigravity-cli`    |
| Offline SARIF ratchet diff and content-anchored `partialFingerprints` | 5    | Bounded pure Clojure `norma.baseline` (~150 LOC); rejects Python `microsoft/sarif-tools` and .NET `Sarif.Multitool` | `norma.baseline/compute-fingerprint`, `norma.baseline/diff-reports`                                                    |
| Opt-in `norma:relax` / `norma:region-*` inline directive extraction   | 5    | Conditional bounded pure Clojure scanner (~90 LOC) if inline directives ship (see open decision below)              | `norma.suppress/extract-directives` (line-leading `#`, `//`, `--`, `;`, `<!--`, `/*` comment prefixes only)            |

## Settled decisions

### Trusted SARIF 2.1.0 adapter seam over embedded LSP daemons

- **Decision:** Keep `norma` free of embedded LSP JSON-RPC clients, daemon managers, and bespoke per-tool stdout parsers; dispatch custom deterministic and auditor tools exclusively through trusted `runners.yaml` `tools:` entries (or Nix-evaluated `norma.runnersConfig`) speaking OASIS SARIF 2.1.0 on stdout with optional scalar `runs[].properties.norma_metrics`.
- **Drivers:** Preserves the untrusted-manifest command firewall, keeps `norma-graal` startup under `15 ms`, leverages native SARIF output from tools such as `ruff`, `golangci-lint`, `trivy`, `osv-scanner`, `gitleaks`, `semgrep`, and `govulncheck`, and isolates EDN/JSON/XML-only analyzers behind tiny standalone Nix-packaged shims.

#### Alternatives Considered

- **Embed an LSP client inside `norma`:** Rejected because daemon lifecycle management, workspace warm-up, and protocol state bloat core and break stateless hermetic `nix flake check` runs.
- **Add per-tool Clojure stdout parsers in `norma.shell.runner`:** Rejected because every analyzer adds ongoing parser maintenance and expands the core runtime surface unnecessarily.

### Delegate longitudinal trends to `nix-perf` (`refs/notes/perf-v3`)

- **Decision:** Keep `norma` free of `git notes` plumbing and time-series databases; emit deterministic summary counters and scalar `metrics` from `norma run --stage periodic --format json`, and delegate longitudinal metric storage, anomaly auditing, and HTML trend charts to `nix-perf` (`git-perf` on `refs/notes/perf-v3`) via a small companion `jq` importer.
- **Drivers:** Nix flake source copies strip `.git`, so `refs/notes/*` cannot drive hermetic offline `nix-check` ratchets anyway, while `nix-perf` already owns statistical auditing and `refs/notes/perf-v3` sync in the estate.

#### Alternatives Considered

- **Store full SARIF snapshots in custom `refs/notes/norma-reports`:** Rejected because custom note merge/push refspecs add operational complexity, bloat `.git` objects, and fail offline in the Nix sandbox.
- **Embed SQLite or a local time-series store in `norma`:** Rejected because it breaks reproducibility and duplicates `nix-perf`.

### Reject `microsoft/sarif-tools` and `Sarif.Multitool` as runtime dependencies

- **Decision:** Implement content-anchored `partialFingerprints`, `baselineState` diffing, and metric-delta evaluation in a bounded pure Clojure module (`norma.baseline`, ~150 LOC) while keeping emitted SARIF 2.1.0 files 100% compatible with external `sarif-tools` dashboards.
- **Drivers:** `microsoft/sarif-tools` requires a Python runtime and `Sarif.Multitool` requires .NET; neither fits a `<15 ms` GraalVM native binary or offline Nix-sandboxed check runner, and neither evaluates `norma`'s scalar metric ratchets.

#### Alternatives Considered

- **Shell out to Python `microsoft/sarif-tools` (`sarif diff --check`):** Rejected because spawning Python on hot hook paths violates the `<15 ms` startup budget and introduces an extra runtime dependency.
- **Shell out to .NET `Sarif.Multitool`:** Rejected for heavy runtime footprint and missing `norma` metric-ratchet semantics.

### Explicit `exception_files` over recursive sidecar auto-discovery

- **Decision:** Split large exception lists only via explicit top-level `exception_files` globs in `norma.yaml` (matching `catalogs:`), never by recursively scanning arbitrary subdirectories for `.norma-exceptions.yaml`.
- **Drivers:** Centralizes exception governance in `CODEOWNERS`-protected `norma.yaml` and prevents a coding agent from silently weakening rules by writing a sidecar file inside `src/`.

#### Alternatives Considered

- **Recursive `.norma-exceptions.yaml` auto-discovery:** Rejected because implicit directory cascading creates a silent agent bypass vector outside policy review.

### Attach Serena MCP to external `agent_reviewer` runners

- **Decision:** Place interactive semantic navigation servers such as Serena (`oraios/serena`) on external `agent_reviewer` runners (or interactive agent sessions) rather than wrapping them as deterministic `norma` tools.
- **Drivers:** Serena is an interactive MCP server for exploratory symbol navigation, not a stateless batch linter emitting reproducible diagnostics.

#### Alternatives Considered

- **Wrap Serena as a deterministic `custom_targets` check:** Rejected because MCP session state and exploratory lookup flows break deterministic batch execution and offline `nix-check` caching.

### Native suppression delegation without comment re-parsing

- **Decision:** Delegate `# noqa`, `//nolint`, `#_:clj-kondo/ignore`, and `#[allow]`/`#[expect]` parsing strictly to each tool's native meta-linter (`RUF100`, `nolintlint`, `:redundant-ignore`, `unfulfilled_lint_expectations`), track native suppression volume with `ast-grep` hotspot rules, and apply `norma` relaxations and expirations strictly as a post-parse overlay preserving Cargo `shared_build_cache`.
- **Drivers:** Avoids brittle cross-language comment re-parsers and keeps Cargo build flags identical across stages.

#### Alternatives Considered

- **Re-parse native linter comments inside `norma`:** Rejected because duplicating language-specific AST/comment syntax introduces drift and false positives against the authoritative linter.
- **Synthesize native comments from `norma:relax`:** Rejected because native ignore syntax cannot represent `error → advisory` relaxation or `expires_at` metadata.

### Capability-honest harness context injection

- **Decision:** Gate non-blocking `additionalContext` emission on verified `agent-harness-specs` `decision_encodings.inject_context` capabilities: emit `hookSpecificOutput.additionalContext` for `claude-code` (`PreToolUse`, `PostToolUse`, `Stop`), `codex` (`PreToolUse`, `PostToolUse`; `systemMessage` only on `Stop`), and `grok-build` (bounded below 10,000 characters), support portable `additional_context` vs. native `overwriteResult` on `antigravity-cli` `PostToolUse` (emitting a capability-gap diagnostic for `advisory` rules placed only on native `PreToolUse`), and emit bounded `additional_context` plus structured `findings` for `canonical-v1`.
- **Drivers:** Prevents silent advisory drops and prevents `advisory` rules on `codex` `Stop` hooks from triggering continuation veto loops.

#### Alternatives Considered

- **Emit `hookSpecificOutput.additionalContext` identically on every harness:** Rejected because `antigravity-cli` native `PostToolUse` ignores `additionalContext`, native `PreToolUse` lacks `inject_context`, and `codex` `Stop` lacks non-veto `inject_context`.

## Inline directives versus policy-only scoped exceptions

- **Status:** Open (blocks `scoped-exceptions-expiry-and-suppression-accounting`).
- **Recommended default:** Ship policy-only `policy.exceptions` (`paths`, `fingerprint`, `expires_at`) plus explicit `exception_files` first, and defer opt-in inline `norma:relax` / `norma:region-*` directives until a concrete workflow requires co-located annotations.

### Alternatives Considered

- **Ship both policy `exceptions` and opt-in line-leading inline `norma:relax` / `norma:region-*` directives:** Rejected as default because inline directives introduce comment-scanning edge cases and an opt-in bypass surface (`inline_suppression_enabled`) that must stay blocked on `security`/`safety` rules; still supported as an opt-in design if chosen.

## Scoped versus broad exception threshold

- **Status:** Open (blocks `scoped-exceptions-expiry-and-suppression-accounting`).
- **Recommended default:** Classify `scope: repo`, omitted `paths`, or universal globs (`*`, `**`, `**/*`) as broad exceptions that downgrade `highest_strength` to `bypassable_deterministic` and remove affected buckets from `enforced_buckets`; treat literal paths, narrow subtrees (for example `test/fixtures/**`), and explicit `fingerprint` entries as scoped exceptions that keep blocking enforcement across the rest of the repository while recording `"scoped_exception"` in `bypass_surfaces`.

### Alternatives Considered

- **Strict zero-exception rule (any active exception downgrades `highest_strength`):** Rejected as default because a single legacy fixture or narrow `fingerprint` waiver would disable prose compression in `agent-skills-citena` for the entire repository.

## Advisory-only stage-report status enum

- **Status:** Open (blocks `mode-fidelity-honest-enforcement-and-advisory-hooks`).
- **Recommended default:** Retain the closed v`1.0` `status` enum (`pass | fail | warn | error | skipped`), returning `status: "pass"` and exit `0` for advisory-only runs while populating `summary.advisory > 0` and injecting bounded `additionalContext` into capable harness hooks.

### Alternatives Considered

- **Add `"advisory"` to `stage-report` `status` enum (schema v`1.1`):** Rejected as default because changing the closed enum breaks existing v`1.0` fixtures and exhaustive downstream consumers before advisory surfacing lands.

## Inline comment extraction mechanism

- **Status:** Open (blocks `scoped-exceptions-expiry-and-suppression-accounting`, relevant only if inline directives ship).
- **Recommended default:** Use a bounded pure Clojure line-leading comment-prefix scanner (~90 LOC, prefixes `#`, `//`, `--`, `;`, `<!--`, `/*`) behind a pure `extract-directives` interface as an ephemeral stopgap preserving `<15 ms` startup and zero extra subprocesses on `post-edit` hooks.

### Alternatives Considered

- **Invoke `ast-grep` / tree-sitter comment extraction per file:** Rejected as default because spawning an external process solely to scan `norma:` pragmas adds latency to hot `post-edit` hooks and couples `norma.suppress` to `ast-grep` on `PATH`.

## Enforcement summary contract bump strategy

- **Status:** Open (blocks `mode-fidelity-honest-enforcement-and-advisory-hooks`).
- **Recommended default:** Land the v`1.0`-compatible semantics fix first (blocking-only `rule_summary.enforced_buckets` and tightened `non-bypassable-anchor-placement?`, plus `bypass_surfaces` markers), then coordinate optional additive `advisory_buckets` and `exception_coverage` fields in a later v`1.1` bump with `agent-skills-citena`.

### Alternatives Considered

- **Bump `effective-enforcement.yaml` to `schema_version: "1.1"` up front across both repos:** Rejected as default because coupling both repositories' schema bumps delays fixing the live blocking-classification bug in `agent-skills-citena`.
