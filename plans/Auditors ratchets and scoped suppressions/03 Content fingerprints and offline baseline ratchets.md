---
state: implemented
needs:
  - mode-fidelity-honest-enforcement-and-advisory-hooks
  - trusted-sarif-adapter-seam-and-two-phase-smart-checkers
touches:
  - src/norma/baseline.clj
  - src/norma/schema.clj
  - src/norma/report.clj
  - src/norma/shell/runner.clj
  - src/norma/cli.clj
  - nix/flake-module.nix
  - test/norma/baseline_test.clj
  - test/norma/cli_test.clj
---

# Content fingerprints and offline baseline ratchets

## Observed state

`norma` emits stateless per-run reports with no content-anchored `partialFingerprints`, no `baselineState` comparison, and no compact baseline format for hermetic commit-to-commit regression ratchets inside offline `nix flake check`.

## Desired state

- Pure `src/norma/baseline.clj` preserves upstream `partialFingerprints.primaryLocationLineHash` when present and otherwise computes deterministic `norma/v1/location_context` SHA-256 digests from `(rule_id, tool, posix_rel_path, trim(line_text), trim(prev_line), trim(next_line))` (or normalized message when line numbers are absent).
- `norma.baseline/diff-reports` compares a `stage-report` against either a compact `.norma/baseline.yaml` or a standard SARIF 2.1.0 file, annotating findings with `baselineState` (`"new" | "unchanged" | "updated" | "absent"`), populating `summary.resolved` and `metric_deltas`, and enforcing stage/rule `ratchet: none | fail_on_new | fail_on_increase` (downgrading `"unchanged"` findings to non-blocking `"advisory"` under `fail_on_new` and supporting optional `fail_on_stale_baseline`).
- `.norma/baseline.yaml` stores canonically sorted `{schema_version, findings: [{fingerprint, rule_id, tool, path, severity}], metrics}` with zero timestamps, line numbers, host paths, or code snippets; `norma run` never mutates it and accepts `--baseline <path>` (or stage policy `baseline:`), `norma baseline update --from <report.yaml|report.sarif> --out .norma/baseline.yaml` updates it explicitly, and `nix/flake-module.nix` exposes `norma.baselineFile`.
- `norma run --stage periodic --format json` outputs deterministic summary counters and `metrics` consumable directly by `nix-perf` (`git-perf` `refs/notes/perf-v3`) with zero `git notes` logic inside `norma`.

### Check

- Unit and `test.check` property tests in `test/norma/baseline_test.clj` confirm fingerprint stability across shifted line numbers, deterministic baseline ordering, all four `baselineState` transitions, `metric_deltas` math, and `fail_on_new` / `fail_on_increase` ratchet gating.
- CLI tests verify `norma baseline update` from both YAML and SARIF reports, stateless `norma run --baseline`, SARIF emission of `partialFingerprints` and `baselineState`, and zero file mutation during `norma run`.
- `nix flake check` evaluates `norma.baselineFile` hermetically offline with zero `.git` access.

## Transition

1. Add the compact `baseline` schema, stage `baseline`/`ratchet` fields, and additive `stage-report` keys (`fingerprint`, `baseline_state`, `summary.resolved`, `metric_deltas`) in `src/norma/schema.clj`.
2. Implement pure `src/norma/baseline.clj` (~150 LOC) with content-anchored fingerprinting, baseline diffing, and canonical baseline serialization.
3. Wire `--baseline` and `baselineState`-aware Phase-2 triggering in `src/norma/shell/runner.clj`, SARIF fields in `src/norma/report.clj`, `norma baseline update` in `src/norma/cli.clj`, and `norma.baselineFile` in `nix/flake-module.nix`.
4. Add unit, property, and CLI ratchet tests in `test/norma/baseline_test.clj` and `test/norma/cli_test.clj`.
