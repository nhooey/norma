---
state: implemented
touches:
  - flake.nix
  - flake.lock
  - dev/flake.nix
  - dev/flake.lock
  - dev/flake-module.nix
  - nix/toolchain.nix
  - deps.edn
  - deps-lock.json
  - tests.edn
  - resources/norma/VERSION
  - .envrc
  - .agents/skills.yaml
  - .gitignore
  - .cljfmt.edn
  - .clj-kondo/config.edn
  - tools/
observed-commit: 9f5a364
---

# Flake toolchain and dev partition

## Observed state

The repository at `9f5a364` contains only `README.md`, `AGENTS.md`, `LICENSE`, `.gitignore`, `.envrc` (without `use flake`), and `.agents/skills.yaml` (`family: nix-tooling`), with no Nix flake, Clojure `deps.edn`, or checks wired.

## Desired state

- Root `flake.nix` uses `flake-parts.lib.mkFlake`, `nix-systems/default`, `partitions.dev`, and `clj-nix.lib.mkCljApp` with one pinned `jdk25` constant in `nix/toolchain.nix` shared across `norma-jvm`, `norma-leyden`, `norma-graal` (excluding `x86_64-darwin`, set as `packages.<system>.default` on supported platforms with `norma-leyden` fallback on `x86_64-darwin`), `packages.<system>.schemas`, and `packages.<system>.conformance-fixtures`.
- `dev/flake.nix` declares all dev-only inputs with `dev-` prefixed base inputs (`dev-nixpkgs`, `dev-flake-parts`, `dev-systems`) plus `nix-dev-modules`, `devshell`, `treefmt-nix`, and `document-skills`, wiring `clj-kondo`, `treefmt`, `plans-check`, `flake-lock-hygiene`, `dev-flake-input-shadowing`, `clojure-repl`, `nix-perf`, and `lefthook` (`no_auto_install: true`) into `dev/flake-module.nix`.
- `devShells.default` stays free of compiled `norma` derivations, symlinks `nix-jdk` on startup, exposes sorted categorized commands (`tests`, `lint`, `update-deps`, `update-flake`, `build-*`), and keeps all helper scripts in standalone files under `tools/`.
- `.envrc` loads `use flake` alongside `.envrc.local`, `.agents/skills.yaml` adds `clojure-skills`, and `.gitignore` anchors `/result`, `/result-*`, `/nix-jdk`, and `.cpcache`.

### Check

- `nix flake show --all-systems --no-write-lock-file` succeeds and `nix-store --query --requisites` on `devShells.<system>.default.drvPath` lists zero `norma-*` package derivations.
- `nix flake check` passes `clj-kondo`, `treefmt`, `plans-check`, `flake-lock-hygiene`, `dev-flake-input-shadowing`, `lefthook-config`, and smoke tests offline.

## Transition

1. Pin the Clojure dependency set verified in `_1-decisions.md` in `deps.edn`, add `tests.edn`, `resources/norma/VERSION`, `.cljfmt.edn`, and `.clj-kondo/config.edn`, and generate `deps-lock.json` via `clj-nix#deps-lock`.
2. Author `nix/toolchain.nix`, root `flake.nix`, `dev/flake.nix`, `dev/flake-module.nix`, and standalone check scripts under `tools/` (zero inline multi-line scripts in `.nix`).
3. Update `.envrc`, `.gitignore`, and `.agents/skills.yaml`, generate `lefthook.yml` via `sync-lefthook`, and verify `nix flake check`.
