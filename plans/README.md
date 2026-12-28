# Plans

Active multi-step engineering plans live under `plans/` as domain-first Markdown DAGs.
Run `plans status` for rollups and `plans ready` for unblocked work waves.

## Active plans

| Plan                                                                      | Kind                     | Essence                                                                                                                                                                                    |
| ------------------------------------------------------------------------- | ------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| [Norma core implementation](Norma%20core%20implementation/_0-overview.md) | Greenfield feature / app | Build the Clojure and YAML 1.2 check-policy composer, capability-aware stage resolver, staged native tool config emitters, thin stage runner, and composable Nix flake module for `norma`. |

## Boundaries & cross-plan order

- **Norma core implementation:** Owns the canonical v1 `check-fragments`, `norma-policy`, `check-plan`, `effective-enforcement`, and `stage-report` exchange schemas, pure policy resolution, staged native tool config emission, thin `norma run --stage <stage>` dispatch, and `flakeModules.default`.
- **Sibling ecosystem boundaries:** `citena` owns skill-agnostic provenance, anchoring, drift, and ledgers; `agent-skills-citena` owns Hybrid B `skill.yaml` compilation, fragment extraction, and enforcement-calibrated `SKILL.md` rendering; `agent-harness-specs` owns verified harness capability data; `agent-plugins-nix` owns harness plugin packaging; `nix-dev-modules` owns shared Nix development modules.
