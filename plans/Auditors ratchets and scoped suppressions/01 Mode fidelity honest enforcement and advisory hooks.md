---
state: proposed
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

Resolved per-rule `mode` is discarded before runtime in `check-plan.yaml`, deterministic parsers emit hardcoded `"error"` or raw tool severities, and non-blocking `warn`/`advisory` placements leak into `effective-enforcement.yaml` `rule_summary` as blocking anchors (defects G2, G3, and G5).
Advisory-only runs drop to silent `status: "pass"` / `decision: "allow"` envelopes, `warn` populates user-visible `systemMessage` instead of model-visible `additionalContext`, and `invoke-external-runner` drops non-blocking inferential verdicts.

## Desired state

- `check-plan.yaml` carries per-tool `rule_modes` (`{rule_id -> "error" | "warn" | "advisory" | "off"}`), and every raw finding from built-in linters and external inferential runners passes through one pure `apply-policy-modes` projector pairing `severity` with OASIS SARIF 2.1.0 `result.kind` (`"fail"`, `"review"`, `"informational"`).
- `invoke-external-runner` handles `"verdict": "review" | "advisory" | "warn"` alongside `"fail" | "deny" | "block"` and `"pass"`, honoring `entry.failure_policy` and preserving per-finding `kind: "review"` even under an `error`-mode rule.
- `stage-decision-summary` and `render-harness-envelope` retain closed v`1.0` `status` (`pass | fail | warn | error | skipped`, with `summary.advisory > 0` for advisory-only runs per the recommended default) and inject bounded `additionalContext` (capped by `limits.max_hook_context_chars`, default `4000`) according to verified `agent-harness-specs` capabilities across `claude-code`, `codex`, `grok-build`, `antigravity-cli`, and `canonical-v1`, emitting a capability-gap diagnostic when an `advisory` rule targets only an unsupported native event and never issuing continuation vetoes on `Stop` for advisory findings.
- `rule_summary.enforced_buckets`, `highest_strength`, `wiring_status`, and `fail_policy` aggregate strictly over blocking placements (`mode == "error"`), and `non-bypassable-anchor-placement?` requires `(= mode "error")`, preserving closed v`1.0` `:norma/RuleSummaryEntry` parity with `agent-skills-citena` while `targets.<tid>.<bucket>` retains all active `warn`/`advisory` placements.

### Check

- Resolver tests assert `warn` and `advisory` rules emit `rule_modes` in `check-plan.yaml` and are excluded from `rule_summary.enforced_buckets` and `non-bypassable-anchor-placement?`.
- Runner and report tests verify `apply-policy-modes` across deterministic and inferential findings (`kind: "review"` vs. `"fail"`), bounded `additionalContext` truncation, `codex` `Stop` non-veto handling, `grok-build` length capping, `antigravity-cli` native `overwriteResult` vs. portable `additional_context`, and `canonical-v1` output parity.
- `nix flake check` passes offline with zero breaking changes to v`1.0` `effective-enforcement` or `stage-report` schemas.

## Transition

1. Extend `planned-tool-schema`, `stage-report-schema` (optional `kind`), and `resources/norma/defaults.yaml` (`limits.max_hook_context_chars`).
2. Emit `rule_modes` in `src/norma/resolve/project.clj`, restrict `rule_summary` aggregation to `mode == "error"`, and tighten `non-bypassable-anchor-placement?` in `src/norma/resolve/capability.clj`.
3. Add pure `apply-policy-modes` and non-blocking inferential verdict handling in `src/norma/shell/runner.clj`, then update `src/norma/report.clj` for SARIF `kind` and capability-honest harness context injection.
4. Add unit, property, and CLI golden tests covering G2, G3, and G5 across all five harness protocols.
