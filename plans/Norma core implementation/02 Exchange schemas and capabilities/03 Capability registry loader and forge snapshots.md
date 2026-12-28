---
state: implemented
needs:
  - authoritative-schemas-and-offline-export
touches:
  - src/norma/capabilities.clj
  - resources/norma/capabilities/
  - test/norma/capabilities_test.clj
  - spec/fixtures/capabilities/
observed-commit: 9f5a364
---

# Capability registry loader and forge snapshots

## Observed state

No capability loader for `agent-harness-specs` or baseline forge/runner capability snapshots exists in the repository.

## Desired state

- `norma.capabilities` discovers coding-agent harness domains and leaves strictly from `canonical/index.yaml` inside a pinned `agent-harness-specs` directory (supporting both the Nix `packages.<system>.registry` store path and local `--harness-specs <dir>` paths), remaining unaffected when upstream adds unrelated experiment domains.
- The harness query surface reads `canonical/traits.yaml` (`fallback_layers`, `determinism_classes`, `latency_classes`, `portable_baseline`, `traits`), `tools.yaml` (`tool.*` mappings, `argument_slots`, and combined-tool notes such as `apply_patch` and `search_replace`), `lifecycle.yaml` (`execution_model.handler_types`, `wire_protocol`, `fail_policy`, `events.*`, `gaps`), `permissions-sandbox.yaml` (`rules`, `sandbox`, `bypass_surfaces`), `discovery.yaml`, `plugins.yaml` (`readonly_store`, `symlink_tolerance`, `hook_file_path`), and `observability.yaml`.
- Baseline forge (`github`, `gitlab`, `forgejo`, `local-nix`) and Git-runner (`native_git`, `lefthook`, `hk`, `prek`) capability YAML leaves ship under `resources/norma/capabilities/` conforming to `:norma/CapabilitySnapshot` and load through the exact same interface as external `--forge-specs <dir>` overrides.
- Every query preserves four-state `verification_status` (`verified | partial | unverified | unsupported`), `gaps[].severity`, and `bypass_surfaces` without silently promoting `unverified` claims.

### Check

- Fixture tests load the pinned `agent-harness-specs` `packages.<system>.registry` tree covering `claude-code`, `antigravity-cli`, `codex`, `opencode`, and `grok-build` inside `nix flake check` and assert exact lowering for `tool.shell`, `tool.file_write`, `tool.file_edit`, `handler_types`, `fail_policy`, `sandbox.os_exec`, and `bypass_surfaces`.
- Forge and runner tests verify tier-specific differences (GitHub enterprise merge queue and SARIF versus Forgejo lacking both, `local-nix` hermetic `nix-check`, and `lefthook` `no_auto_install` + `stage_fixed` traits).

## Transition

1. Author baseline forge and Git-runner capability YAML files under `resources/norma/capabilities/` validated against `:norma/CapabilitySnapshot`.
2. Implement `src/norma/capabilities.clj` with one uniform data-driven query interface over `agent-harness-specs` (`canonical/index.yaml`) and forge/runner snapshots.
3. Add multi-harness and multi-forge snapshot tests in `test/norma/capabilities_test.clj`.
