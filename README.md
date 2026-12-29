# norma

Skill-agnostic check-policy composer in Clojure and YAML 1.2 that decouples check definitions (`deterministic`, `hybrid`, `inferential`, and `human_gate`) from lifecycle placement across OS sandboxes, coding-agent harnesses, local Git hooks, hermetic Nix checks, remote forges, and periodic sweeps.

`norma` resolves layered `norma.yaml` policies and multi-source `check-fragments.yaml` catalogs against pinned `agent-harness-specs` and forge/runner capability registries, reconciles canonical per-`(stage, tool)` native configs under `.norma/`, runs stages through a thin `norma run --stage <stage>` dispatch seam, and emits objective `effective-enforcement.yaml` facts.

## Architecture

1. **Catalog ingestion and layered policy resolution:** Merges skill and repository `check-fragments.yaml` (or `.json`) catalogs with layered `norma.yaml` policies and shipped `defaults.yaml` precedence while rejecting untrusted shell commands and inline holdout oracles.
2. **Capability-aware placement:** Validates stage, modality, determinism, cost, scope, sandbox, and `shared_build_cache` compatibility against pinned `agent-harness-specs` `canonical/index.yaml` registries and forge/runner snapshots, failing closed on unmitigated security gaps.
3. **Staged native config composition:** Emits deterministic per-`(stage, tool)` native tool configs (`clj-kondo.edn`, `.rumdl.toml`, `sgconfig.yml`, `ruff.toml`, `.golangci.yaml`, `clippy.toml`, `.shellcheckrc`, `statix.toml`, `command-guard.yaml`, `rubric-bundle.yaml`) plus optional IDE/LSP `root_projection` configs.
4. **Declarative reconciliation and observed wiring audit:** Reconciles `.norma/` atomically with `norma resolve`, checks drift read-only with `norma check`, and inspects observed harness/Git/Nix/CI configs via `norma audit-wiring` so `effective-enforcement.yaml` never reports phantom enforcement.
5. **Thin stage runner:** Executes one lifecycle stage via `norma run --stage <stage>` with per-file `FileChannel` autofix locking and unified diff capture on `post-edit`, `shfmt --to-json` AST evaluation for `command-guard`, bounded `turn-end` `max_vetoes` caps, and external inferential runners configured outside repository manifests (`$XDG_CONFIG_HOME/norma/runners.yaml`).

## CLI commands

| Command                                           | Purpose                                                                                                                                              |
| ------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------- |
| `norma resolve --policy norma.yaml --out .norma`  | Resolve policy and catalogs, reconcile `.norma/` atomically, and emit `check-plan.yaml` and `effective-enforcement.yaml`.                            |
| `norma explain --policy norma.yaml`               | Inspect rule precedence, stage placements, capability fallbacks, and defense-in-depth diagnostics.                                                   |
| `norma audit-wiring --policy norma.yaml --repo .` | Audit observed harness, Git runner, Nix, and CI configs read-only to verify `wiring_status`.                                                         |
| `norma check --policy norma.yaml --dir .norma`    | Verify `.norma/` matches the resolved desired state without mutating disk (exit `1` on drift).                                                       |
| `norma verify --policy norma.yaml --dir .norma`   | Run both drift checking and observed wiring verification in one pass.                                                                                |
| `norma run --stage <stage>`                       | Execute one lifecycle stage from `.norma/check-plan.yaml` (`--files`, `--changed-from`, `--command`, `--format`, `--harness`, `--harness-protocol`). |
| `norma config show --defaults`                    | Print shipped configuration defaults and provenance (`yaml`, `json`, or `human`).                                                                    |
| `norma schema export --out <dir>`                 | Export self-contained offline Draft 2020-12 JSON Schemas (`*.schema.json`).                                                                          |
| `norma targets list`                              | List built-in staged tool config composers and metadata.                                                                                             |

## Contracts and protocols

- **YAML 1.2 Core Schema with JSON parity:** Primary exchange artifacts use YAML 1.2 Core Schema (`norma.yaml`, `check-fragments.yaml`, `check-plan.yaml`, `effective-enforcement.yaml`) with strict JSON read and write parity (`--format json`) and offline Draft 2020-12 JSON Schemas (`packages.<system>.schemas`).
- **Report formats:** `norma run` renders `human`, `yaml`, `json`, OASIS SARIF 2.1.0 (`--format sarif`), and `markdown-comment`.
- **Harness hook envelopes:** `norma run --harness-protocol canonical-v1` emits a uniform hook verdict envelope (used by OpenCode V2 plugins and custom wrappers), while `--harness <id>` emits native hook envelopes for `claude-code`, `antigravity-cli`, `codex`, and `grok-build`.
- **Exit codes:** `0` for clean pass/warn/skipped, `1` for check/policy/drift/wiring failure, `2` for usage/schema/containment/untrusted-manifest errors (and blocking harness hook envelopes where native semantics expect exit `2`), and `3` for I/O or external runner errors.

## Nix flake module (`flakeModules.default`)

Root `flake.nix` exports `packages.<system>.{default,norma,norma-graal,norma-leyden,norma-jvm,schemas,conformance-fixtures}` (with `default = norma-graal` on supported platforms, falling back to `norma-leyden` on `x86_64-darwin`) and `flakeModules.default` (aliased as `flakeModules.norma`).

```nix
{
  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    flake-parts.url = "github:hercules-ci/flake-parts";
    norma.url = "github:nhooey/norma";
  };

  outputs =
    inputs@{ flake-parts, norma, ... }:
    flake-parts.lib.mkFlake { inherit inputs; } {
      systems = [ "aarch64-darwin" "x86_64-linux" ];
      imports = [ norma.flakeModules.default ];

      perSystem =
        { pkgs, ... }:
        {
          norma = {
            enable = true;
            policyFile = "norma.yaml";
            catalogs = [ "checks/self.yaml" ];
            repoRoot = ./.;
            extraTools = [
              pkgs.ast-grep
              pkgs.clj-kondo
              pkgs.rumdl
            ];
          };
        };
    };
}
```

Enabling `norma` derives:

- **`checks.<system>.norma-drift`:** Offline `norma check` verifying `.norma/` matches policy and catalogs with zero mutation.
- **`checks.<system>.norma-wiring`:** Offline `norma audit-wiring` verifying observed hook, `lefthook`, and Nix wiring.
- **`checks.<system>.norma-nix-check`:** Hermetic `norma run --stage nix-check` running every `sandbox_safe: true` deterministic check placed in `nix-check`.
- **`packages.<system>.norma-effective-enforcement`:** Derivation emitting `effective-enforcement.yaml` for offline downstream consumers.
- **Composable pure-Nix outputs:** `config.norma.lefthook.preCommitJobs`, `config.norma.lefthook.prePushJobs` (always `no_auto_install = true` and `stage_fixed = false`, never running `lefthook install`), and `config.norma.astGrepConfigPath` consumable by `nix-dev-modules`'s `astGrepChecks`.

## Standalone and ecosystem usage

| Mode           | How `norma` is used                                                                                                                                                                                                                                                                                                                                        |
| -------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Standalone** | Any repository declares `norma.yaml` and repo-local `checks/*.yaml` catalogs with zero runtime dependency on skill compilers or citation tools.                                                                                                                                                                                                            |
| **Ecosystem**  | Consumes compiled `check-fragments.yaml` catalogs from `agent-skills-citena` / `agent-skills-nix` / `agent-skills-nixpkgs` (`passthru.checkFragments` or sidecar catalogs) and pinned `agent-harness-specs` registries, exporting `effective-enforcement.yaml` back to `agent-skills-citena --enforcement` and `conformance-fixtures` for contract parity. |
