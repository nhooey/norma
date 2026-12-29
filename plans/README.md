# Plans

Active multi-step engineering plans live under `plans/` as domain-first Markdown DAGs.
Run `plans status` for rollups and `plans ready` for unblocked work waves.

## Active plans

| Plan                                                                                                          | Kind                     | Essence                                                                                                                                                                                                                                            |
| ------------------------------------------------------------------------------------------------------------- | ------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Norma core implementation](Norma%20core%20implementation/_0-overview.md)                                     | Greenfield feature / app | Build the Clojure and YAML 1.2 check-policy composer, capability-aware stage resolver, staged native tool config emitters, thin stage runner, and composable Nix flake module for `norma`.                                                         |
| [Auditors ratchets and scoped suppressions](Auditors%20ratchets%20and%20scoped%20suppressions/_0-overview.md) | Feature extension        | Add trusted SARIF 2.1.0 tool adapters, two-phase audit-to-judge chaining with honest advisory hook surfacing, content-anchored offline baseline ratchets, and scoped expiring exceptions with fail-closed `effective-enforcement.yaml` accounting. |

## Boundaries & cross-plan order

- **Norma core implementation:** Owns the canonical v1 `check-fragments`, `norma-policy`, `check-plan`, `effective-enforcement`, and `stage-report` exchange schemas, pure policy resolution, staged native tool config emission, thin `norma run --stage <stage>` dispatch, and `flakeModules.default`.
- **Auditors ratchets and scoped suppressions:** Builds on the implemented `Norma core implementation` contract without modifying `plans/Norma core implementation/`, extending `norma` with SARIF 2.1.0 adapter ingestion, mode-faithful advisory reporting, offline baseline ratchets, and scoped exception accounting.
- **Sibling ecosystem boundaries:** `citena` owns skill-agnostic provenance, anchoring, drift, and ledgers; `agent-skills-citena` owns Hybrid B `skill.yaml` compilation, fragment extraction, and enforcement-calibrated `SKILL.md` rendering; `agent-harness-specs` owns verified harness capability data; `agent-plugins-nix` owns harness plugin packaging; `nix-dev-modules` owns shared Nix development modules; `nix-perf` owns longitudinal `refs/notes/perf-v3` metric trend storage and reporting.
