---
state: implemented
needs:
  - pilot-and-self-hosting-tool-composers
  - conceptual-rubric-bundles-and-custom-targets
  - secondary-targets-and-command-guard
touches:
  - src/norma/reconcile.clj
  - src/norma/wiring.clj
  - src/norma/report.clj
  - test/norma/reconcile_test.clj
  - test/norma/wiring_test.clj
  - test/norma/report_test.clj
observed-commit: 9f5a364
---

# Declarative reconciler and structured reports

## Observed state

No declarative `.norma/` filesystem diff/reconcile planner, observed wiring auditor, or structured output renderer exists in the repository.

## Desired state

- `norma.reconcile` computes a pure typed Diff IR (`create | update | delete | unchanged`) comparing desired canonical `.norma/` files (`check-plan.yaml`, `effective-enforcement.yaml`, `stages/**`) and opted-in `root_projection` files against observed disk state, producing an idempotent apply plan that prunes stale generated files inside `.norma/` while refusing to mutate unmanaged paths outside declared targets.
- `norma.wiring` parses observed repository runner configurations read-only—harness hook files discovered via `agent-harness-specs` `discovery.yaml` (`config_files`), `lefthook.yml`, `hk.pkl`, `flake.nix`, and CI workflows—to classify every planned `(target, stage)` binding as `wiring_status: verified | unverified | missing` and feed verified wiring facts into `effective-enforcement.yaml`.
- `norma.report` builds pure structured IRs for `explain`, `diff`, `audit-wiring`, `config show`, and `stage-run` results and projects them through decision-free humble renderers for `human`, `yaml`, `json`, OASIS SARIF 2.1.0 (`version: "2.1.0"`, `runs[].tool.driver.name`, `results[].{ruleId,level,message,locations}`), `markdown-comment`, `--harness-protocol canonical-v1` (stdin/stdout JSON protocol enabling OpenCode V2 plugins via thin `Bun.spawn` wrappers), and native harness hook envelopes (`claude-code`, `antigravity-cli`, `codex`, `grok-build`).
- All behavioral tests assert typed IR structures directly, reserving small golden checks strictly for wire schemas (SARIF 2.1.0, `canonical-v1`, native harness hook JSON) and renderer framing.

### Check

- Reconciler tests verify idempotent apply (second diff is empty), stale-file pruning inside `.norma/`, path-containment rejection of `..` and symlink escapes, and `--check` drift exit `1`.
- Wiring audit tests verify `verified`, `unverified`, and `missing` classifications across `.claude/settings.json`, `.agents/hooks.json`, `.codex/hooks.json`, `.opencode/plugins/`, `lefthook.yml`, and `flake.nix` fixtures, confirming unwired rules never emit `wiring_status: verified`.
- Report tests validate emitted SARIF 2.1.0 payloads against the offline OASIS SARIF 2.1.0 schema and verify `canonical-v1` plus native hook envelope encoding for `claude-code`, `antigravity-cli`, `codex`, and `grok-build`.

## Transition

1. Implement pure diff/plan computation and containment checks in `src/norma/reconcile.clj`.
2. Implement the pure observed-config wiring auditor in `src/norma/wiring.clj` consuming `agent-harness-specs` `discovery.yaml` paths and real JSON/YAML/TOML parsers.
3. Implement structured IR builders and humble renderers (`human`, `yaml`, `json`, SARIF 2.1.0, `markdown-comment`, `canonical-v1`, native harness envelopes) in `src/norma/report.clj`.
4. Add IR-first unit tests and minimal wire-contract snapshots in `test/norma/{reconcile,wiring,report}_test.clj`.
