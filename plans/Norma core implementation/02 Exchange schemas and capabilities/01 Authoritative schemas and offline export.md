---
state: implemented
needs:
  - shipped-defaults-and-layered-provenance
touches:
  - src/norma/schema.clj
  - src/norma/schema/json_schema.clj
  - spec/fixtures/schemas/
  - test/norma/schema_test.clj
  - tools/check-schemas
observed-commit: 9f5a364
---

# Authoritative schemas and offline export

## Observed state

No Malli schema definitions, Draft 2020-12 JSON Schema export pipeline, or exchange fixtures exist in the repository.

## Desired state

- `norma.schema` defines closed Malli schemas using uniform `snake_case` external keys for `check-fragments`, `norma-policy`, `capability-snapshot`, `check-plan`, `effective-enforcement`, `stage-report`, `config`, and `defs`, keeping `norma` 100% skill-agnostic (carrying only opaque optional `provenance_ref` and `traces_to` strings).
- `check-fragments` models all four verification modalities (`deterministic`, `hybrid`, `inferential`, `human_gate`) with `rule_id`, open-string `tool` (closed typed validation for built-in targets plus open map support for declarative `custom` targets), `kind`, `determinism`, `sandbox_safe`, `cost_class`, `scope`, `supports_scopes`, `canonical_tools` (using `agent-harness-specs` `tool.*` IDs), `autofix` (`safe | unsafe | none`), `tags`, `default_placement`, and pure-data `fragment`, `rubric`/`trigger`, or opaque `holdout_ref` payloads.
- `effective-enforcement` emits objective enforcement facts per target/harness (`in_loop`, `local_vcs`, `nix_check`, `forge_gate`, `periodic`), observed `wiring_status` (`verified | unverified | missing`), `fail_policy` (`fail_open | fail_closed`), explicit `enforcement_strength` (`deterministic | bypassable_deterministic | hybrid | inferential | human_gate`), `capability_gaps`, `bypass_surfaces`, and a flat per-rule summary index for downstream skill compilers.
- `norma.schema.json-schema` exports deterministic sorted Draft 2020-12 JSON Schemas with `#/$defs/` references and zero remote `$id` URLs into `packages.<system>.schemas` alongside golden valid/invalid exchange fixtures in `packages.<system>.conformance-fixtures`, verified offline by `tools/check-schemas`.

### Check

- `tools/check-schemas` passes inside `nix flake check`, validating every golden valid and invalid YAML 1.2 and JSON fixture under `spec/fixtures/schemas/` with both `check-jsonschema` and `com.networknt/json-schema-validator`.
- Schema export tests fail if any exported `.schema.json` contains an `http://` or `https://` `$id` or drifts from `norma.schema` definitions.

## Transition

1. Define closed Malli schemas and invariants in `src/norma/schema.clj`, coordinating field names so `agent-skills-citena` can adopt `check-fragments` and `effective-enforcement` cleanly.
2. Implement the Draft 2020-12 JSON Schema exporter in `src/norma/schema/json_schema.clj` with deterministic deep key sorting and remote-`$id` guards.
3. Add golden valid/invalid fixtures under `spec/fixtures/schemas/`, unit tests in `test/norma/schema_test.clj`, and the offline `tools/check-schemas` flake check.
