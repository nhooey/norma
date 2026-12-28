# norma

Skill-agnostic Clojure and YAML 1.2 check-policy composer that resolves layered `norma.yaml` policies and `check-fragments.yaml` catalogs against pinned `agent-harness-specs` and forge/runner capability registries, reconciles per-`(stage, tool)` native configs under `.norma/`, runs stages via `norma run --stage <stage>`, and emits objective `effective-enforcement.yaml` facts.

## Repository layout

- **Core namespaces (`src/norma/`):** Pure core (`result`, `codec.*`, `defaults`, `schema`, `catalog`, `capabilities`, `resolve`, `compose`, `targets.*`, `reconcile`, `wiring`, `report`) separated from the thin effectful shell (`shell.io`, `shell.runner`, `cli`, `core`).
- **Shipped defaults and capabilities (`resources/norma/`):** `defaults.yaml`, `VERSION`, and shipped forge/runner capability snapshots under `resources/norma/capabilities/`.
- **Flake and module (`flake.nix`, `nix/flake-module.nix`, `dev/`):** Root `flake.nix` exports `packages.<system>.*` and `flakeModules.{default,norma}` while isolating dev-only inputs (`nix-dev-modules`, `devshell`, `treefmt-nix`, `declarative-plans`, `document-skills`) inside `partitions.dev`.
- **Self-hosting dogfood config (`norma.yaml`, `checks/self.yaml`, `.norma/`):** `norma` manages its own `clj-kondo`, `rumdl`, and `ast-grep` checks across `pre-commit` and `nix-check` via `flakeModules.default` in `dev/flake-module.nix`.
- **Tests and fixtures (`test/`, `spec/fixtures/`):** Kaocha unit and `test.check` property suites (`test/norma/`), golden schema and CLI fixtures (`spec/fixtures/`), and offline flake-module evaluation tests (`test/nix/`).
- **Plans and skills (`plans/`, `.agents/skills.yaml`):** Declarative implementation plans live under `plans/` (validated with `plans check --strict`), and project skills are declared in `.agents/skills.yaml` and reconciled into `.agents/skills/` via `agent-skills-nix`.

## Key contracts and invariants

- **Strict offline determinism:** All tests, schema checks, conformance checks, and `nix flake check` derivations run offline with zero network access.
- **Untrusted-manifest command firewall:** `check-fragments.yaml` and `norma.yaml` never declare shell commands, inline scripts, or LLM CLI invocations; executables come from the trusted toolchain or `$XDG_CONFIG_HOME/norma/runners.yaml`.
- **No phantom enforcement:** `effective-enforcement.yaml` reports observed `wiring_status`, `fail_policy`, `bypass_surfaces`, and `enforcement_strength`, classifying `fail_open` hooks as `bypassable_deterministic`.
- **No `lefthook install`:** `config.norma.lefthook` always emits `no_auto_install = true` and `stage_fixed = false` so global Git hooks are never shadowed.
- **YAML 1.2 + JSON parity and `canonical-v1`:** Primary exchange files use YAML 1.2 Core Schema with full JSON read/write parity (`--format json`), OASIS SARIF 2.1.0 reporting (`--format sarif`), and `--harness-protocol canonical-v1` alongside native harness hook envelopes.

## Common checks

- **Clojure tests:** `clojure -M:test` (or `nix build .#checks.<system>.tests`).
- **Static analysis:** `clj-kondo --lint src test` (or `nix build .#checks.<system>.clj-kondo`).
- **Formatting:** `nix fmt` / `nix build .#checks.<system>.treefmt`.
- **Full verification:** `nix flake check` and `plans check --strict`.
