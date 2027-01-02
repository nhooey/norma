---
state: implemented
needs:
  - mode-fidelity-honest-enforcement-and-advisory-hooks
touches:
  - src/norma/sarif.clj
  - src/norma/schema.clj
  - resources/norma/defaults.yaml
  - src/norma/targets/rubric_bundle.clj
  - src/norma/shell/runner.clj
  - src/norma/report.clj
  - src/norma/cli.clj
  - nix/flake-module.nix
  - spec/fixtures/schemas/sarif-2.1.0.schema.json
  - test/norma/sarif_test.clj
  - test/norma/cli_test.clj
---

# Trusted SARIF adapter seam and two phase smart checkers

## Observed state

`src/norma/shell/runner.clj` rejects every `custom_targets` tool outside a closed 10-tool allowlist with `:runner/untrusted-tool`, and `load-runners-config` dispatches only inferential runner kinds (defect G1).
`run-stage!` iterates tools alphabetically and passes no Phase-1 findings or scalar metrics into `rubric-bundle` runners, while `hybrid_trigger` supports only `path_globs` and `ast_grep` (defect G4).

## Desired state

- Pure `src/norma/sarif.clj` parses OASIS SARIF 2.1.0 (`runs[].results[]`, preserving `ruleId`, `kind`, `level`, `message.text`, `locations`, `partialFingerprints`, `suppressions`, and optional scalar `runs[].properties.norma_metrics`) into normalized `norma` findings and top-level `stage-report.metrics` without performing I/O.
- `runners.yaml` supports a `tools:` map binding open-string tool IDs to trusted executables (`protocol: sarif-2.1.0`, `input: stdin_json | cli_args`, optional `config_flag`) invoked directly via `babashka.process` with no shell, `nix/flake-module.nix` exposes optional `norma.runnersConfig` for hermetic offline `nix-check` derivations, and `norma run` accepts `--ingest-sarif <tool>=<path>` reusing `norma.sarif/parse-sarif`.
- `run-stage!` executes Phase 1 (built-in linters and trusted SARIF adapters, followed by mode projection) before Phase 2 (`rubric-bundle` checkers), evaluating extended `hybrid_trigger` predicates (`from_rules`, `min_severity`, `baseline_states`, `metric_thresholds` with `>`, `>=`, `delta_>`, `delta_>=`) purely over Phase-1 outputs and passing bounded JSON `evidence` (`findings`, `metrics`, `baseline_summary`, capped by `limits.max_evidence_findings`, default `50`) on stdin to external runners.
- The untrusted-manifest command firewall continues rejecting executable commands inside `check-fragments.yaml` and `norma.yaml`, and offline `spec/fixtures/schemas/sarif-2.1.0.schema.json` validates all emitted SARIF properties.

### Check

- Property and unit tests in `test/norma/sarif_test.clj` validate SARIF 2.1.0 parsing, scalar `metrics` extraction, malformed input rejection, and round-trip compatibility against `spec/fixtures/schemas/sarif-2.1.0.schema.json`.
- End-to-end runner test executes a stubbed trusted SARIF adapter in `runners.yaml` `tools:` (and via `--ingest-sarif`) emitting findings plus `norma_metrics`, confirms Phase-2 `rubric-bundle` wakes only when trigger predicates match, and asserts bounded stdin `evidence` delivery.
- Negative tests confirm untrusted manifest commands still fail closed and unconfigured `custom_targets` fail clearly without executing arbitrary binaries.

## Transition

1. Expand `spec/fixtures/schemas/sarif-2.1.0.schema.json` and extend `hybrid_trigger`, `stage-report-schema` (`metrics`), and `defaults.yaml` (`limits.max_evidence_findings`).
2. Add pure `src/norma/sarif.clj` and update `src/norma/targets/rubric_bundle.clj` to normalize `from_rules`, `min_severity`, `baseline_states`, and `metric_thresholds`.
3. Update `src/norma/shell/runner.clj`, `src/norma/report.clj`, `src/norma/cli.clj`, and `nix/flake-module.nix` for `tools:`, `--ingest-sarif`, `runnersConfig`, and two-phase `run-stage!` dispatch.
4. Add unit, property, and end-to-end Phase-1 → Phase-2 tests covering G1 and G4 (with a reference external adapter validated outside `norma` core).
