---
state: implemented
needs:
  - check-catalog-ingestion-and-modalities
  - capability-registry-loader-and-forge-snapshots
touches:
  - src/norma/resolve.clj
  - test/norma/resolve_test.clj
  - spec/fixtures/resolve/
observed-commit: 9f5a364
---

# Policy resolution and capability fallback engine

## Observed state

No policy resolution, capability-gap fallback, or effective-enforcement projection engine exists in the repository.

## Desired state

- `norma.resolve` evaluates layered policies using explicit precedence (`per-target rule override > rule_id override > ordered tag/kind/tool selectors > rule default_placement`), carrying per-decision provenance into Explain IR.
- Every `(rule, stage, mode, reporting)` binding is validated against the data-driven stage × modality × determinism × cost × scope × sandbox compatibility matrix from `resources/norma/defaults.yaml` and against pinned harness/forge/runner capabilities (`verified | partial | unverified | unsupported`, `handler_types`, `fail_policy`, `sandbox.*`, `bypass_surfaces`).
- Missing or incompatible capabilities execute the rule's `on_capability_gap` strategy (`fail`, `fallback_downstream`, `fallback_sibling_surface`, `degrade_to_advisory`, or `degrade_to_prose_with_exception` requiring non-empty `audit_reason` and optional verified `mitigation`) along `agent-harness-specs`'s ordered `fallback_layers` without cycles.
- `norma.resolve` enforces four cross-cutting safety and operational invariants:
  - `bypassable_only_gate` for `security`/`safety` checks lacking a non-bypassable anchor (`merge-gate`, `os-sandbox`, or local `nix-check` for `local-nix` repos).
  - Strict rejection of non-deterministic or non-sandbox-safe checks on `nix-check`, mandatory bounded `max_vetoes` (`>= 1`) on every `turn-end` (`Stop`) check, and an explicit auditable override schema for `failure_policy: block_with_override`.
  - `shared_build_cache` checking for tools (such as `clippy`) whose differing compiler flags across stages invalidate shared build caches, warning or collapsing divergent flags per policy.
  - Propagating observed `wiring_status` (`verified | unverified | missing`, defaulting `unverified`), `fail_policy` (`fail_open | fail_closed`), `bypass_surfaces`, and `enforcement_strength` (`deterministic | bypassable_deterministic | hybrid | inferential | human_gate` — mapping `fail_open` hooks to `bypassable_deterministic`) into `effective-enforcement.yaml` so downstream skill compilers never strip prose for phantom or fail-open hooks.
- One Resolution IR projects Explain IR, `check-plan.yaml`, `effective-enforcement.yaml`, per-`(stage, tool)` rule buckets, and optional IDE/LSP `root_projection` configs.

### Check

- Unit tests cover all five `on_capability_gap` strategies, `wiring_status` defaulting and verified propagation, `fail_open` → `bypassable_deterministic` classification, `turn-end` `max_vetoes` validation, `shared_build_cache` flag-divergence diagnostics, and contrasting harnesses (`claude-code`, `antigravity-cli`, `codex`, `opencode`, `grok-build`) and forges (`github` enterprise, `forgejo`, `local-nix`).
- `clojure.test.check` property tests prove fallback termination, precedence monotonicity, zero silent downgrade of `security`/`safety` checks, and invariants that `probabilistic` checks never report `deterministic` and `fail_open` hooks never report `deterministic`.

## Transition

1. Implement ordered selector matching, per-key provenance capture, stage × modality compatibility checks, and `turn-end` / `shared_build_cache` validation in `src/norma/resolve.clj`.
2. Implement capability lookup, `fallback_layers` traversal, defense-in-depth `bypassable_only_gate` checks, `wiring_status`/`fail_policy` strength tagging, and Resolution IR projections (`explain`, `check-plan`, `effective-enforcement`, `stage-buckets`, `root-projection`).
3. Add multi-repo and multi-harness golden fixtures under `spec/fixtures/resolve/` and unit plus property tests in `test/norma/resolve_test.clj`.
