---
state: implemented
needs:
  - foundation-and-flake-goal
  - exchange-schemas-and-capabilities-goal
  - policy-resolver-and-staged-composers-goal
  - reconciler-runner-and-nix-module-goal
---

# Norma core implementation

Build `norma` in Clojure and YAML 1.2 as a strictly skill-agnostic check-policy composer that decouples check definitions (deterministic, hybrid, inferential, and human gates) from lifecycle placement across OS sandboxes, editors, coding-agent harnesses, local Git hooks, hermetic Nix checks, remote forges, and periodic sweeps.
`norma` resolves layered policies against pinned capability registries, emits per-`(stage, tool)` native configs behind a thin `norma run --stage <stage>` dispatch seam, and publishes objective `effective-enforcement` facts that downstream skill compilers consume to calibrate prompt prose without silent safety gaps.

| Before                                                                                                                                      | After                                                                                                                                                                                                                            |
| ------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Only repository scaffold files (`README.md`, `AGENTS.md`, `.envrc`, `.agents/skills.yaml`) with no flake, schemas, or Clojure source        | Reproducible `flake-parts` + `clj-nix` Clojure application (`default = norma-graal` on supported platforms, `norma-jvm`, `norma-leyden`, `packages.<system>.{schemas,conformance-fixtures}`) and exported `flakeModules.default` |
| Check rules are tightly coupled to flat per-tool configs, hand-wired Git hooks, CI YAML, or probabilistic skill prose                       | Pure-data `check-fragments` catalogs resolve through layered `norma.yaml` policies into per-`(stage, tool)` native configs and `check-plan.yaml`                                                                                 |
| Moving skills across harnesses or forges leaves silent enforcement gaps when hooks, handlers, or sandbox primitives differ                  | Capability resolution against pinned `agent-harness-specs` and forge/runner snapshots fails closed on security gaps, applies explicit fallback ladders, and flags bypassable-only gates                                          |
| Deterministic linters, AST checks, LLM rubric judges, agent reviewers, and holdout scenarios lack unified placement and strength accounting | All four verification modalities share one data-driven stage compatibility model and report explicit `enforcement_strength` in `effective-enforcement.yaml`                                                                      |

**Scope:** Greenfield CLI, library, and Nix flake module · Targets `nhooey/norma` (standalone, zero runtime dependency on `citena` or `agent-skills-citena`) · Hard constraints: strict offline determinism (`nix flake check` only, no hosted CI), pure functional core with thin effectful shell, zero untrusted commands in manifests, and zero private repository names or local paths in public artifacts.

## Desired state

- `norma` publishes self-contained offline Draft 2020-12 JSON Schemas (`packages.<system>.schemas`, zero remote `$id` URIs) and golden contract fixtures (`packages.<system>.conformance-fixtures`) derived from closed Malli definitions covering `check-fragments`, `norma-policy`, `capability-snapshot`, `check-plan`, `effective-enforcement`, `stage-report`, `config`, and `defs`.
- `norma resolve` merges multi-source skill and repository check catalogs (with an open-string `tool` extension surface and opaque `holdout_ref` holdout contracts) with layered `norma.yaml` policies (shipped defaults → estate/org → repo → user → env → flags with per-key provenance), validates stage × modality × cost × scope × sandbox × `shared_build_cache` compatibility against pinned `agent-harness-specs` and forge/runner snapshots, fails closed on unmitigated security or safety capability gaps, emits canonical per-`(stage, tool)` configs plus optional IDE/LSP `root_projection` configs, and publishes objective `effective-enforcement.yaml` carrying `wiring_status`, `fail_policy`, `bypass_surfaces`, and `enforcement_strength` (`deterministic | bypassable_deterministic | hybrid | inferential | human_gate`).
- `norma audit-wiring`, `norma explain`, `norma check`, `norma run --stage <stage>` (with per-file autofix locking, autofix diff injection, and `--harness-protocol canonical-v1` for OpenCode V2 plugins), `norma config show`, and `norma schema export` execute identically across JVM, Leyden, and GraalVM native-image builds with structured IR outputs (`human`, `yaml`, `json`, OASIS SARIF 2.1.0, `markdown-comment`, and harness hook envelopes).
- Root `flake.nix` exports `packages.<system>.{default,norma-jvm,norma-graal,norma-leyden,schemas,conformance-fixtures}` (with `default = norma-graal` on supported platforms for `<15 ms` hook latency, falling back to `norma-leyden` on `x86_64-darwin`) and `flakeModules.default` for hermetic `nix flake check` enforcement, real-tool config verification, self-hosting dogfood checks, and `lefthook` integration (`no_auto_install: true`, `stage_fixed: false`), while isolating dev inputs inside `partitions.dev`.

### Check

- `nix flake check` passes offline on macOS and Linux, running `clj-kondo`, `treefmt`, Kaocha unit and `test.check` property suites, offline Draft 2020-12 `check-jsonschema` validation, real-tool `target-config-verify` checks, `norma` self-hosting dogfood verification, `plans check --strict`, pinned `agent-harness-specs` `packages.<system>.registry` loader tests, and JVM/Leyden/GraalVM CLI conformance checks against golden fixtures.
- End-to-end acceptance fixtures verify all four check modalities across contrasting harnesses (`claude-code`, `antigravity-cli`, `codex`, `opencode`, `grok-build`) and delivery stacks (local `nix flake check` + `lefthook` versus GitHub/Forgejo), confirming phantom-enforcement `wiring_status` detection, `fail_open` `bypassable_deterministic` classification, opaque `holdout_ref` isolation, `turn-end` `max_vetoes` loop caps, fail-closed safety gaps, audited `os-sandbox` exceptions, and `bypassable_only_gate` diagnostics.
- Property-based tests confirm commutativity, associativity, and idempotence of fragment merges, deterministic precedence resolution, guaranteed fallback termination, and parse-serialize-parse equivalence across YAML 1.2, JSON, TOML 1.0 (validated by `org.tomlj/tomlj`), and EDN.

## Scope boundaries

### Non-Goals

- **Citation anchoring, drift detection, and observation ledgers:** Owned by `citena`.
- **Skill authoring (`skill.yaml`), model-tier profiles, and calibrated `SKILL.md` rendering:** Owned by `agent-skills-citena`; `norma` stays 100% skill-agnostic and never reads skill prose or model-tier profiles.
- **Skill packaging, distribution, and catalog aggregation:** Owned by `agent-skills-nix` and `agent-skills-nixpkgs`; agent-facing `$out/share/agent-skills/<name>/` stays strictly prose, `references/`, and `scripts/`, while compiled `check-fragments.yaml` and source-free `skill-template.ir.yaml` travel via companion outputs (`passthru.checkFragments` or aggregated sidecar catalogs) so zero-eval Stage 3 calibration never needs raw `sources.yaml` or `citena/snapshots/`.
- **Coding-agent harness capability research and live probes:** Owned by `agent-harness-specs`; `norma` consumes pinned read-only snapshots via `canonical/index.yaml`.
- **Harness plugin distribution and hook packaging:** Owned by `agent-plugins-nix` and repository-owned hook wiring.
- **Full CI workflow generation, forge API mutations, or embedded LLM SDKs:** Owned by repository workflows, infrastructure reconcilers, and external trusted runner commands.
- **Shared Nix development modules:** Owned by `nix-dev-modules` (consumed only inside `norma`'s `dev/` partition; `nix-dev-modules` may re-export `norma`'s `flakeModules.default` once shipped).

### Rabbit Holes

> [!WARNING]
> Do not turn `norma` into an M-by-N CI or hook YAML meta-compiler that overwrites `.github/workflows/*.yml`, `lefthook.yml`, or `.claude/settings.json`; keep every runner behind the thin `norma run --stage <stage>` seam.
> Do not permit `check-fragments` or `norma.yaml` to declare executable shell commands, inline scripts, or LLM CLI invocations; executables come strictly from the trusted repository toolchain or `$XDG_CONFIG_HOME/norma/runners.yaml`.
> Do not run `lefthook install` anywhere in devshells, tests, or generated scripts, because writing repo-local `core.hooksPath` shadows global Git safety hooks.
> Do not let `effective-enforcement.yaml` report `enforced_in_loop` without observed `wiring_status`, or classify `fail_open` harness hooks as unbreakable `deterministic` safety enforcement, or downstream skill compilers could strip safety prose while nothing executes.
> Do not store inline `holdout_scenario` test oracles inside agent-readable repositories; store only an opaque `holdout_ref` and attestation contract so agents cannot inspect or overfit holdouts.
> Do not introduce a runtime dependency on `citena` or `agent-skills-citena`, which would break standalone utility and create a cross-repo cycle.

## Architecture and domains

### End-to-end caller journey

```bash
# 1. Resolve layered policies + skill/repo catalogs into staged configs and objective enforcement facts
norma resolve --policy norma.yaml --out .norma/

# 2. Inspect provenance, capability fallbacks, and defense-in-depth diagnostics
norma explain --policy norma.yaml

# 3. Verify generated .norma/ artifacts and observed runner wiring without mutating disk
norma check --policy norma.yaml --dir .norma/
norma audit-wiring --policy norma.yaml --repo .

# 4. Execute one lifecycle stage through the uniform thin dispatch seam
norma run --stage pre-commit --files src/app.py
norma run --stage pr-check --changed-from origin/main --format sarif --out norma.sarif
```

```mermaid
flowchart LR
  catalogs["Skill check-fragments + repo checks/*.yaml"]
  policy["Layered norma.yaml policies + defaults.yaml"]
  caps["Pinned agent-harness-specs + forge/runner snapshots"]
  resolve["norma.resolve (pure core)"]
  compose["norma.compose (staged native tool configs)"]
  plan["check-plan.yaml"]
  eff["effective-enforcement.yaml"]
  runner["norma run --stage <stage> (thin shell)"]
  skills["agent-skills-citena --enforcement (optional)"]

  catalogs --> resolve
  policy --> resolve
  caps --> resolve
  resolve --> compose
  resolve --> plan
  resolve --> eff
  compose --> runner
  plan --> runner
  eff -.-> skills
```

| Domain                                  | Owns                                                                                                                                                                    | Overview                                                                                                    |
| --------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------- |
| 01 Foundation and flake                 | Flake layout (`partitions.dev`, `clj-nix`), `deps.edn`, result envelope, strict YAML 1.2 / JSON / TOML 1.0 / EDN codecs, shipped `defaults.yaml` with provenance        | [01 Foundation and flake](01%20Foundation%20and%20flake/_0-overview.md)                                     |
| 02 Exchange schemas and capabilities    | Authoritative Malli schemas and offline Draft 2020-12 export, multi-modality catalog ingestion, `agent-harness-specs` + forge/runner snapshot loader                    | [02 Exchange schemas and capabilities](02%20Exchange%20schemas%20and%20capabilities/_0-overview.md)         |
| 03 Policy resolver and staged composers | Policy precedence, stage × modality compatibility matrix, capability fallback engine, Explain/Plan/Enforcement IRs, staged native tool and rubric composers             | [03 Policy resolver and staged composers](03%20Policy%20resolver%20and%20staged%20composers/_0-overview.md) |
| 04 Reconciler runner and Nix module     | Declarative `.norma/` reconciler, structured reports (human/YAML/JSON/SARIF 2.1.0/harness envelopes), thin `norma run` CLI, GraalVM conformance, `flakeModules.default` | [04 Reconciler runner and Nix module](04%20Reconciler%20runner%20and%20Nix%20module/_0-overview.md)         |

- **Settled ADRs, alternatives, and reuse-ladder table:** [`_1-decisions.md`](_1-decisions.md)
