---
state: implemented
touches:
  - src/norma/schema.clj
  - resources/norma/defaults.yaml
  - src/norma/resolve/capability.clj
  - src/norma/resolve/project.clj
  - src/norma/report.clj
  - src/norma/shell/runner.clj
  - test/norma/resolve_test.clj
  - test/norma/report_test.clj
  - test/norma/cli_test.clj
---

# Mode fidelity honest enforcement and advisory hooks

## Observed state

`check-plan.yaml` now preserves per-rule `rule_modes` (`{rule_id -> "error" | "warn" | "advisory" | "off"}`), `effective-enforcement.yaml` aggregates `rule_summary.enforced_buckets`, `highest_strength`, `wiring_status`, `fail_policy`, and `has_non_bypassable_anchor` strictly over blocking (`mode == "error"`, `kind != "review"`) placements while reporting non-blocking placements under `advisory_buckets`, and `stage-report` accepts optional `kind` (`"fail" | "review"`) (defect G5 landed).
Deterministic runtime parsers in `src/norma/shell/runner.clj` still emit hardcoded `"error"` or raw tool severities without projecting through `rule_modes`, advisory-only runs still drop to silent `status: "pass"` / `decision: "allow"` envelopes, `warn` populates user-visible `systemMessage` instead of model-visible `additionalContext`, and `invoke-external-runner` drops non-blocking inferential verdicts (remaining defects G2 and G3).

## Desired state

- Every raw finding from built-in linters and external inferential runners passes through one pure `apply-policy-modes` projector reading `check-plan.yaml`'s `rule_modes` and pairing `severity` with OASIS SARIF 2.1.0 `result.kind` (`"fail"`, `"review"`, `"informational"`).
- `invoke-external-runner` handles `"verdict": "review" | "advisory" | "warn"` alongside `"fail" | "deny" | "block"` and `"pass"`, honoring `entry.failure_policy` and preserving per-finding `kind: "review"` even under an `error`-mode rule.
- `stage-decision-summary` and `render-harness-envelope` retain closed v`1.0` `status` (`pass | fail | warn | error | skipped`, with `summary.advisory > 0` for advisory-only runs) and inject bounded `additionalContext` (capped by `limits.max_hook_context_chars`, default `4000`) according to verified `agent-harness-specs` capabilities across `claude-code`, `codex`, `grok-build`, `antigravity-cli`, and `canonical-v1`, emitting a capability-gap diagnostic when an `advisory` rule targets only an unsupported native event and never issuing continuation vetoes on `Stop` for advisory findings.

### Check

- Runner and report tests verify `apply-policy-modes` across deterministic and inferential findings (`kind: "review"` vs. `"fail"`), bounded `additionalContext` truncation, `codex` `Stop` non-veto handling, `grok-build` length capping, `antigravity-cli` native `overwriteResult` vs. portable `additional_context`, and `canonical-v1` output parity.
- `nix flake check` passes offline with full `rule_modes` and `advisory_buckets` parity.

## Transition

1. Add `limits.max_hook_context_chars` to `resources/norma/defaults.yaml` and `config-schema`.
2. Add pure `apply-policy-modes` and non-blocking inferential verdict handling in `src/norma/shell/runner.clj`.
3. Update `src/norma/report.clj` for SARIF `kind` projection and capability-honest bounded `additionalContext` injection across all five harness protocols.
4. Add unit, property, and CLI golden tests covering G2 and G3 across all five harness protocols.
