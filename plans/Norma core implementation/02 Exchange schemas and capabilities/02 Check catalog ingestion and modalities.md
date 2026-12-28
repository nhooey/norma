---
state: implemented
needs:
  - authoritative-schemas-and-offline-export
touches:
  - src/norma/catalog.clj
  - test/norma/catalog_test.clj
  - spec/fixtures/catalogs/
observed-commit: 9f5a364
---

# Check catalog ingestion and modalities

## Observed state

No catalog loader, multi-source rule merger, or modality validator exists in the repository.

## Desired state

- `norma.catalog` ingests both YAML 1.2 and JSON `check-fragments` catalogs (from compiled skills and hand-authored repository `checks/*.yaml`), normalizes defaults from `resources/norma/defaults.yaml`, and produces one canonical catalog sorted by `rule_id`.
- Merging duplicate `rule_id` entries across catalogs is idempotent when normalized payloads are identical and fails closed with `:catalog/conflict` when any field diverges, regardless of input ordering.
- Every modality invariant is validated fail-closed: `deterministic` checks declare pure-data tool fragments; `hybrid` checks declare both a deterministic `trigger` (`path_globs` or `ast_grep` pattern) and an escalated `delegate` check; `prompt_judge` and `agent_reviewer` checks enforce `sandbox_safe: false`, `determinism: probabilistic`, a non-empty `rubric` and `verdict_schema`, `failure_policy`, and optional `consensus`/`token_budget`; `holdout_scenario` checks allow only an opaque `holdout_ref` and expected attestation contract (rejecting inline scenario oracles inside agent-readable repos); `human_gate` checks declare explicit approval criteria.
- Any untrusted command key (`cmd`, `command`, `argv`, `shell`, `script`, `exec`, `bin`) inside a fragment or catalog fails closed with `:catalog/untrusted-command`.

### Check

- Property tests prove catalog merging is commutative, associative, and idempotent over shuffled multi-catalog inputs.
- Negative unit tests verify fail-closed errors for conflicting duplicate rules, inferential checks claiming `sandbox_safe: true` or `determinism: deterministic`, inline test oracles inside `holdout_scenario`, missing rubrics, and embedded shell commands.

## Transition

1. Implement catalog loading, normalization, and untrusted-command rejection in `src/norma/catalog.clj`.
2. Add order-independent conflict detection and modality-specific invariant checks returning `norma.result` envelopes.
3. Add golden multi-modality catalog fixtures under `spec/fixtures/catalogs/` and unit plus `test.check` tests in `test/norma/catalog_test.clj`.
