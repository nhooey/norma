---
state: implemented
needs:
  - policy-resolution-and-capability-fallback-engine
touches:
  - src/norma/targets/rubric_bundle.clj
  - src/norma/targets/custom.clj
  - test/norma/rubric_bundle_test.clj
observed-commit: 9f5a364
---

# Conceptual rubric bundles and custom targets

## Observed state

No composer exists for conceptual/inferential checks (`prompt_judge`, `agent_reviewer`, `holdout_scenario`), hybrid trigger gates, human gates, or declarative custom targets.

## Desired state

- `norma.targets.rubric-bundle` composes resolved `prompt_judge`, `agent_reviewer`, `holdout_scenario`, `hybrid_gate`, and `human_gate` rules per stage into pure-data `.norma/stages/<stage>/rubrics.yaml` bundles carrying `rubric`, `verdict_schema`, `model_tier`, `consensus`, `token_budget`, `max_vetoes` (required on `turn-end`), `failure_policy`, audited `override_contract` (required when `failure_policy: block_with_override`), read-only sandbox expectations for `agent_reviewer`, and optional deterministic `trigger` descriptors (`path_globs` or companion `ast-grep` rule references).
- `holdout_scenario` entries emit only opaque `holdout_ref` identifiers and expected attestation contracts—never inline test oracles or fixtures readable by coding agents inside the repository.
- When a target harness verifies native `prompt` or `agent` hook handlers in `agent-harness-specs`, `rubric-bundle` emits pure-data prompt payload projections aligned to that harness's event contract.
- `norma.targets.custom` supports declarative data-driven target descriptors registered in `norma.yaml` or `defaults.yaml` for any open-string `tool` name (format `yaml | json | toml | edn`, output filename, merge strategy `deep_merge_strict | append_unique_sorted | conflict_on_diff`) without editing Clojure source, failing closed on executable commands or path traversal outside `.norma/stages/<stage>/`.

### Check

- Unit tests verify canonical `rubrics.yaml` generation for `prompt_judge`, `agent_reviewer`, `holdout_scenario` (rejecting inline oracles), `hybrid_gate`, and `human_gate`, confirming `max_vetoes` enforcement, `override_contract` presence, zero executable command leakage, and preserved `enforcement_strength` metadata.
- Custom target tests verify YAML/JSON/TOML/EDN emission (including `tomlj` round-trip), strict conflict detection, open-string tool dispatch, and path-traversal rejection.

## Transition

1. Implement `src/norma/targets/rubric_bundle.clj` with holdout-oracle rejection, `max_vetoes`, and override-contract checks, and register it in `norma.compose`.
2. Implement `src/norma/targets/custom.clj` supporting declarative open-string target descriptors and safe relative output paths.
3. Add unit and negative security tests in `test/norma/rubric_bundle_test.clj`.
