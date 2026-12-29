---
state: implemented
needs:
  - thin-stage-runner-and-cli
touches:
  - nix/flake-module.nix
  - flake.nix
  - norma.yaml
  - .norma/
  - README.md
  - AGENTS.md
  - test/nix/
observed-commit: 9f5a364
---

# Composable Nix flake module and lefthook wiring

## Observed state

Root `flake.nix` does not yet exist or export a reusable `flake-parts` module for consumer repositories, `norma` does not yet dogfood itself, and `README.md` / `AGENTS.md` contain only minimal bootstrap summaries.

## Desired state

- `nix/flake-module.nix` exported as `flakeModules.default` (and `flakeModules.norma`) lets any `flake-parts` repository declare its `norma.yaml` policy, skill check catalogs (from per-flake `check-fragments`, `passthru.checkFragments`, or aggregated `agent-skills-nixpkgs` sidecar catalogs alongside `.agents/skills.yaml`), and pinned `agent-harness-specs` `packages.<system>.registry` snapshot to derive:
  - Offline `checks.<system>.norma-drift` verifying `.norma/` matches `norma check` with zero mutation and `checks.<system>.norma-wiring` running `norma audit-wiring`.
  - Hermetic `checks.<system>.norma-nix-check` running every `sandbox_safe: true` deterministic check placed in the `nix-check` stage inside `nix flake check`.
  - Pure-Nix composable attrsets delegating cleanly to `nix-dev-modules` without duplicating rules (`lefthook` `preCommitJobs` and `prePushJobs` with `no_auto_install: true` and `stage_fixed: false`, never invoking `lefthook install`, plus an `astGrepConfigPath` consumable by `nix-dev-modules`'s `astGrepChecks`).
  - A `packages.<system>.norma-effective-enforcement` derivation usable as an offline input to `agent-skills-citena`'s `--enforcement` (or zero-eval `skill-template.ir.yaml` projection).
- `norma` dogfoods its own `norma.yaml` and `flakeModules.default` inside `dev/flake-module.nix` (managing its own `clj-kondo`, `rumdl`, and `ast-grep` checks across `pre-commit` and `nix-check`).
- `README.md` and `AGENTS.md` document the canonical v1 architecture, CLI commands, YAML 1.2 + JSON parity contracts, `canonical-v1` hook protocol, and standalone versus ecosystem usage with zero private repository names or local home paths.

### Check

- Offline flake-module tests under `test/nix/` evaluate `flakeModules.default` against a synthetic consumer fixture, verifying `norma-drift`, `norma-wiring`, `norma-nix-check`, `norma-effective-enforcement`, `astGrepConfigPath`, and `lefthook` job attrsets inside `nix flake check`.
- `norma`'s own `nix flake check` passes its self-hosting `norma-drift`, `norma-wiring`, and `norma-nix-check` derivations.
- `treefmt` and `rumdl` verify `README.md`, `AGENTS.md`, and `nix/flake-module.nix` formatting and sentence-per-line hygiene.

## Transition

1. Implement `nix/flake-module.nix` and wire `flake.flakeModules.{default,norma}` in root `flake.nix` without introducing dev-only inputs into the root `flake.lock`.
2. Add hermetic flake-module tests under `test/nix/` covering `norma-drift`, `norma-wiring`, `norma-nix-check`, and `nix-dev-modules` delegation.
3. Dogfood `norma.yaml` and `.norma/` in `norma` itself, update `README.md` and `AGENTS.md` for the shipped v1 interface, and verify `nix flake check`.
