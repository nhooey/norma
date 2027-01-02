---
state: implemented
needs:
  - mode-fidelity-honest-enforcement-and-advisory-hooks
  - trusted-sarif-adapter-seam-and-two-phase-smart-checkers
  - content-fingerprints-and-offline-baseline-ratchets
  - scoped-exceptions-expiry-and-suppression-accounting
---

# Auditors ratchets and scoped suppressions

Extend `norma` with four small, composable primitives—mode-faithful advisory projection, a trusted SARIF 2.1.0 adapter seam with two-phase smart-checker chaining, content-anchored offline baseline ratchets, and scoped expiring exceptions—without duplicating sibling estate tools or weakening security invariants.
Every capability stays strictly pure in core logic, offline-deterministic under `nix flake check`, and fail-closed inside v`1.0` `effective-enforcement.yaml` parity with `agent-skills-citena`.

| Before                                                                                                               | After                                                                                                                                                                                                               |
| -------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Resolved per-rule `mode` is dropped before runtime, and `warn`/`advisory` rules leak as blocking into `rule_summary` | `check-plan.yaml` preserves `rule_modes`, one `apply-policy-modes` pass separates SARIF `kind: fail` from `kind: review`, and `effective-enforcement.yaml` counts only blocking placements                          |
| Closed runtime tool allowlist rejects `custom_targets` and alphabetical dispatch blocks audit-to-judge chaining      | Trusted `runners.yaml` `tools:` adapters emit OASIS SARIF 2.1.0 plus scalar `metrics`, feeding Phase-1 findings and deltas into Phase-2 `rubric-bundle` triggers with bounded stdin evidence                        |
| No fingerprint-stable baseline diff exists for offline commit-to-commit regression ratchets                          | Pure `norma.baseline` computes content-anchored `partialFingerprints`, `baselineState`, and `metric_deltas` against a line-number-free `.norma/baseline.yaml` for hermetic `nix-check` runs                         |
| `policy.exceptions` and `--as-of` cannot express scoped relaxations, expiry checks, or stale-suppression audits      | Extended `policy.exceptions` and explicit `exception_files` support `action: relax \| suppress`, `paths`, `fingerprint`, deterministic `--as-of` expiry, SARIF `result.suppressions`, and broad-exception downgrade |

**Scope:** Feature extension · Targets `nhooey/norma` (plus optional companion consumer work delegated outside this plan) · Hard constraints: zero embedded LSP daemons or LLM SDKs, zero `git notes` plumbing in `norma`, preserve the untrusted-manifest command firewall, `<15 ms` GraalVM startup, offline hermetic `nix flake check` determinism, fail-closed v`1.0` `effective-enforcement.yaml` parity with `agent-skills-citena`, and zero private repository names or local home paths.

## Decisions needed

| Decision                                                                        | Recommended default                                                                                                                                                        | Blocks                                                | Details in `_1-decisions.md`                                                                                                     |
| ------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------- |
| Inline directives (`norma:relax` / `norma:region-*`) vs. policy-only exceptions | Ship policy-only `exceptions` (`paths`, `fingerprint`, `expires_at`) first; keep inline `norma:*` comments deferred unless explicitly opted in                             | `scoped-exceptions-expiry-and-suppression-accounting` | [Inline directives versus policy-only scoped exceptions](_1-decisions.md#inline-directives-versus-policy-only-scoped-exceptions) |
| Scoped vs. broad exception threshold in `effective-enforcement.yaml`            | Downgrade `highest_strength` to `bypassable_deterministic` on `scope: repo`, omitted `paths`, or universal globs (`*`, `**`, `**/*`); keep narrow scopes blocking          | `scoped-exceptions-expiry-and-suppression-accounting` | [Scoped versus broad exception threshold](_1-decisions.md#scoped-versus-broad-exception-threshold)                               |
| `stage-report` `status` enum for advisory-only runs                             | Retain closed v`1.0` `status` enum (`pass \| fail \| warn \| error \| skipped`), returning `pass` (exit `0`) with `summary.advisory > 0` and hook `additionalContext`      | `mode-fidelity-honest-enforcement-and-advisory-hooks` | [Advisory-only stage-report status enum](_1-decisions.md#advisory-only-stage-report-status-enum)                                 |
| Inline comment extraction stopgap if inline directives ship                     | Pure Clojure line-leading comment-prefix scanner (~90 LOC) behind a swappable `extract-directives` interface                                                               | `scoped-exceptions-expiry-and-suppression-accounting` | [Inline comment extraction mechanism](_1-decisions.md#inline-comment-extraction-mechanism)                                       |
| v`1.0` semantics-only fix vs. coordinated v`1.1` additive fields                | Ship v`1.0` semantics-only blocking fix in `rule_summary` first; defer `advisory_buckets` and `exception_coverage` to a coordinated v`1.1` bump with `agent-skills-citena` | `mode-fidelity-honest-enforcement-and-advisory-hooks` | [Enforcement summary contract bump strategy](_1-decisions.md#enforcement-summary-contract-bump-strategy)                         |

## Desired state

- Every finding from built-in linters, trusted SARIF adapters, and external inferential runners passes through one pure `mode × kind` projector separating blocking `kind: fail` from non-blocking `kind: review`, and live hooks surface bounded `additionalContext` only on harnesses whose `agent-harness-specs` contract supports `inject_context`.
- `effective-enforcement.yaml` aggregates `rule_summary.enforced_buckets`, `highest_strength`, `wiring_status`, and `fail_policy` strictly over blocking placements (`mode == "error"`) that are free of broad exceptions, preserving closed v`1.0` schema parity with `agent-skills-citena`.
- Trusted executables declared under `runners.yaml` `tools:` (or Nix-evaluated `norma.runnersConfig`) and pre-produced files passed via `--ingest-sarif` flow through one pure OASIS SARIF 2.1.0 ingester (`norma.sarif`) with optional scalar `metrics`, and Phase-1 outputs feed declarative Phase-2 `rubric-bundle` triggers with bounded stdin `evidence`.
- Content-anchored `partialFingerprints`, pure `--baseline` diffs (`baselineState` and `metric_deltas`), and explicit `norma baseline update` operate over a sorted, line-number-free `.norma/baseline.yaml` compatible with hermetic offline `nix flake check`.
- Scoped `policy.exceptions` and explicitly listed `exception_files` support `action: relax | suppress`, `target_mode`, `paths`, `fingerprint`, deterministic `--as-of` expiry (`norma.exception.expired`), unfulfilled suppression checks (`norma.suppression.stale`), native SARIF `result.suppressions`, and strict opt-in guardrails if inline directives are enabled.

### Check

- `nix flake check` passes offline on macOS and Linux across unit tests, `test.check` property suites, offline Draft 2020-12 JSON Schema validation (including expanded SARIF 2.1.0 fields), self-hosting checks, `plans check --strict`, and JVM/Leyden/GraalVM CLI conformance tests within the `<15 ms` native startup budget.
- Contract tests confirm `agent-skills-citena` v`1.0` `:norma/RuleSummaryEntry` compatibility, ensuring `warn`, `advisory`, and broadly suppressed rules never report as blocking anchors.
- Integration fixtures exercise an end-to-end SARIF 2.1.0 adapter into a Phase-2 `rubric-bundle` trigger, a baseline ratchet run with `new`/`unchanged`/`updated`/`absent` states and `metric_deltas`, and deterministic `--as-of` exception expiry with zero ambient clock reads in `nix-check`.

## Scope boundaries

### Non-Goals

- **Longitudinal `refs/notes/perf-v3` trends and charts:** Owned by `nix-perf` (`git-perf`), fed downstream via `norma run --stage periodic --format json` and a companion `jq` importer rather than `git notes` plumbing in `norma`.
- **Interactive symbol MCP servers (for example Serena):** Belong attached to an external `agent_reviewer` runner or interactive coding-agent session, not wrapped as deterministic batch linters in `norma`.
- **Analyzer and LSP binary packaging:** Owned by `nix-dev-modules` and external Nix derivations referenced through `runners.yaml` or `norma.runnersConfig`.
- **Skill prose calibration and `SKILL.md` rendering:** Owned by `agent-skills-citena`, consuming `effective-enforcement.yaml` read-only.
- **Native linter comment syntax parsing and hygiene:** Delegated to native tools and their meta-linters (`RUF100`, `nolintlint`, `:redundant-ignore`, Rust `#[expect]`), with volume tracked through `ast-grep` hotspot rules.

### Rabbit Holes

> [!WARNING]
> Do not recursively auto-discover `.norma-exceptions.yaml` files across subdirectories, because implicit sidecar discovery lets an agent weaken rules without touching `CODEOWNERS`-protected `norma.yaml`.
> Do not allow inline `norma:*` directives on `security`- or `safety`-tagged rules by default.
> Do not read the ambient wall clock during hermetic `nix-check` or `norma check` runs when `--as-of` is omitted, or Nix store outputs become non-deterministic.
> Do not add bespoke per-tool stdout parsers for LSPs or auditors when OASIS SARIF 2.1.0 covers the wire contract through one pure ingester.
> Do not allow `advisory` or `review` findings to trigger continuation vetoes on `Stop` hooks, especially on harnesses without non-veto `inject_context` support.

## Architecture and domains

```mermaid
flowchart LR
  subgraph producers["1. Trusted Producers (thin shell)"]
    builtin["Built-in linters"]
    sarif_adapters["runners.yaml tools: SARIF 2.1.0 adapters"]
  end

  subgraph core_pipe["2. Pure Finding-Transform Pipeline (norma core)"]
    parse["Pure SARIF 2.1.0 + native normalizer"]
    mode_proj["Per-rule mode and SARIF kind projector"]
    suppress["Scoped exceptions and stale/expired checks"]
    baseline["partialFingerprints and baseline diff"]
  end

  subgraph smart["3. Phase-2 Smart Checkers (rubric-bundle)"]
    trigger["Declarative trigger (rules / states / metrics)"]
    judge["External runner (prompt_judge / agent_reviewer)"]
  end

  subgraph sinks["4. Honest Projections and External Sinks"]
    hooks["Harness envelopes (block vs bounded additionalContext)"]
    eff["effective-enforcement.yaml (v1.0 fail-closed)"]
    ratchet["Tracked .norma/baseline.yaml (offline nix-check)"]
    gitperf["nix-perf refs/notes/perf-v3 (longitudinal trends)"]
  end

  builtin --> parse
  sarif_adapters --> parse
  parse --> mode_proj --> suppress --> baseline
  baseline --> trigger
  trigger --> judge --> mode_proj
  baseline --> hooks
  baseline --> ratchet
  baseline --> gitperf
  suppress -.-> eff
  mode_proj -.-> eff
```

| Slice | Owns                                                                                                                                                     | Leaf                                                                                                                                          |
| ----- | -------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------- |
| 1     | `rule_modes` preservation, `apply-policy-modes`, SARIF `kind: review`, capability-honest bounded `additionalContext`, and blocking-only `rule_summary`   | [01 Mode fidelity honest enforcement and advisory hooks](01%20Mode%20fidelity%20honest%20enforcement%20and%20advisory%20hooks.md)             |
| 2     | Pure `norma.sarif` ingester, `runners.yaml` `tools:`, Nix `runnersConfig`, `--ingest-sarif`, scalar `metrics`, and Phase-1 → Phase-2 smart-checker chain | [02 Trusted SARIF adapter seam and two phase smart checkers](02%20Trusted%20SARIF%20adapter%20seam%20and%20two%20phase%20smart%20checkers.md) |
| 3     | Pure `norma.baseline` module, content-anchored `partialFingerprints`, `baselineState` + `metric_deltas`, `.norma/baseline.yaml`, and `baseline update`   | [03 Content fingerprints and offline baseline ratchets](03%20Content%20fingerprints%20and%20offline%20baseline%20ratchets.md)                 |
| 4     | Pure `norma.suppress` module, extended `policy.exceptions` + `exception_files`, deterministic `--as-of` expiry, stale audits, and opt-in inline guards   | [04 Scoped exceptions expiry and suppression accounting](04%20Scoped%20exceptions%20expiry%20and%20suppression%20accounting.md)               |

- **Settled ADRs, open tradeoffs, and reuse-ladder table:** [`_1-decisions.md`](_1-decisions.md)
