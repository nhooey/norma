---
state: implemented
needs:
  - authoritative-schemas-and-offline-export
  - check-catalog-ingestion-and-modalities
  - capability-registry-loader-and-forge-snapshots
---

# Exchange schemas and capabilities

Defines the canonical versioned Malli and offline Draft 2020-12 JSON Schema contracts owned by `norma`, ingests multi-modality skill and repository check catalogs, and loads pinned `agent-harness-specs` and forge/runner capability registries.

## Desired state

- Closed Malli definitions in `norma.schema` act as the single source of truth exporting self-contained offline Draft 2020-12 schemas (`packages.<system>.schemas`, zero remote `$id` URIs) and golden contract fixtures (`packages.<system>.conformance-fixtures`) for `check-fragments`, `norma-policy`, `capability-snapshot`, `check-plan`, `effective-enforcement`, `stage-report`, `config`, and `defs`.
- `norma.catalog` merges skill-emitted `check-fragments` and hand-authored repository `checks/*.yaml` catalogs with an open-string `tool` extension surface across all four modalities (`deterministic`, `hybrid`, `inferential`, `human_gate`), enforcing opaque `holdout_ref` isolation, strict conflict checks, and the untrusted-manifest command firewall.
- `norma.capabilities` loads pinned `agent-harness-specs` registries via `canonical/index.yaml` (consuming `traits`, `tools`, `lifecycle`, `permissions-sandbox`, `discovery`, `plugins`, and `observability`) alongside baseline forge and Git-runner capability YAML snapshots behind one uniform read-only interface.

### Check

- `nix build .#schemas` exports every JSON Schema with sorted keys and zero `http://` or `https://` `$id` fields, validated offline by `check-jsonschema` and `com.networknt/json-schema-validator` against valid and invalid golden fixtures.
- Catalog tests verify deterministic merge order independence, cross-catalog conflict rejection, and rejection of executable shell or LLM command fields in untrusted fragments.
- Capability loader tests parse real `agent-harness-specs` snapshot fixtures across `claude-code`, `antigravity-cli`, `codex`, `opencode`, and `grok-build`, verifying `fallback_layers`, `tool.*` mappings (including combined write/edit tools), `handler_types`, `fail_policy`, and `bypass_surfaces`.

## Scope boundaries

### Non-Goals

- Policy resolution, stage placement, and tool config emission (owned by Domain `03`).
- `agent-skills-citena` prose projection rules and `SKILL.md` rendering (owned by `agent-skills-citena`).

## Leaf split

- `01 Authoritative schemas and offline export.md`: closed Malli registry, Draft 2020-12 exporter, `packages.<system>.schemas`, and golden conformance fixtures.
- `02 Check catalog ingestion and modalities.md`: multi-catalog ingestion, conflict detection, untrusted-command firewall, and four-modality rule normalization.
- `03 Capability registry loader and forge snapshots.md`: `agent-harness-specs` `canonical/index.yaml` loader and shipped baseline forge/runner capability YAML leaves.
