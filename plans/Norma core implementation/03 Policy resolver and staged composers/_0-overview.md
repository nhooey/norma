---
state: implemented
needs:
  - policy-resolution-and-capability-fallback-engine
  - pilot-and-self-hosting-tool-composers
  - conceptual-rubric-bundles-and-custom-targets
  - secondary-targets-and-command-guard
---

# Policy resolver and staged composers

Implements the pure policy resolution and capability fallback engine plus data-driven composers emitting per-`(stage, tool)` native tool configs, optional IDE/LSP root projections, conceptual rubric bundles, `check-plan.yaml`, and objective `effective-enforcement.yaml`.

## Desired state

- `norma.resolve` resolves layered `norma.yaml` policies against catalogs, observed wiring state, and pinned capability registries into one immutable Resolution IR carrying provenance, capability-gap actions, `wiring_status`, `fail_policy`, `bypass_surfaces`, `shared_build_cache` checks, `turn-end` `max_vetoes` bounds, defense-in-depth findings, `check-plan.yaml`, and `effective-enforcement.yaml`.
- `norma.compose` and its data-driven `norma.targets.*` registry merge active rules per `(stage, tool)` slot into deterministic, sorted native configs across two slices—an MVP pilot and self-hosting slice (`clj-kondo`, `rumdl`, `ast-grep`, `ruff`, `golangci-lint` v2) and a secondary slice (`clippy` with `shared_build_cache`, `shellcheck`, `statix`, and `command-guard` backed by Nix-pinned `shfmt --to-json`)—plus optional IDE/LSP `root_projection` configs (`extend`/include pointers or root sync) and conceptual `rubrics.yaml` bundles.
- Extensible declarative custom targets plug into the same pure registry with an open-string `tool` surface so adding new tools never requires closed enum edits.

### Check

- Policy resolver tests verify precedence order (`rule_id` override > per-harness/per-forge override > ordered selectors > `default_placement`), `wiring_status` propagation, `fail_open` `bypassable_deterministic` classification, `turn-end` `max_vetoes` validation, `shared_build_cache` flag-divergence checks, fail-closed security gaps, audited `os-sandbox` exceptions, `bypassable_only_gate` diagnostics, and `nix-check` sandbox-safety rejection.
- Property-based tests confirm commutativity, associativity, idempotence, and fallback-ladder termination across randomized rule sets, stage assignments, and target capability matrices.
- `checks.<system>.target-config-verify` validates emitted native configs offline against real Nix-pinned binaries (`ruff`, `golangci-lint config verify`, `clj-kondo`, `ast-grep`, `rumdl`, `shellcheck`, `statix`, and `shfmt --to-json`) in addition to `norma.codec.*` round-trip checks.

## Scope boundaries

### Non-Goals

- Filesystem reconciliation, observed wiring file parsing, subprocess execution, CLI framing, and Nix flake-module exports (owned by Domain `04`).

## Leaf split

- `01 Policy resolution and capability fallback engine.md`: `norma.resolve`, precedence, stage × modality compatibility, fallback ladders, `wiring_status`/`fail_policy`, `shared_build_cache`, `root_projection`, and Explain/Plan/Enforcement IRs.
- `02 Pilot and self-hosting tool composers.md`: `norma.compose` and MVP pilot/self-hosting deterministic composers (`clj-kondo`, `rumdl`, `ast-grep`, `ruff`, `golangci-lint` v2) with offline real-tool `target-config-verify`.
- `03 Conceptual rubric bundles and custom targets.md`: `rubric-bundle` composer (with opaque `holdout_ref`, `max_vetoes`, and audited override records) and declarative custom target extensions.
- `04 Secondary targets and command guard.md`: `clippy` (with `shared_build_cache`), `shellcheck`, `statix`, and `command-guard` backed by Nix-pinned `shfmt --to-json`.
