---
state: implemented
needs:
  - declarative-reconciler-and-structured-reports
  - thin-stage-runner-and-cli
  - composable-nix-flake-module-and-lefthook-wiring
---

# Reconciler runner and Nix module

Wires the pure core into a declarative `.norma/` reconciler, read-only observed wiring auditor, structured IR renderers (including OASIS SARIF 2.1.0 and canonical/native harness hook envelopes), thin `norma run --stage <stage>` CLI with GraalVM default conformance, and an exported `flakeModules.default` for `nix flake check`, self-hosting dogfooding, and `lefthook` integration.

## Desired state

- `norma.reconcile` implements `diff` / `plan` / `apply` / `--check` against `.norma/` (and opted-in `root_projection` targets) using canonical normal forms so a clean apply yields an empty diff and drift fails deterministically with exit `1`.
- `norma.wiring` audits repository hook configs (`agent-harness-specs` `discovery.yaml` `config_files`, `lefthook.yml`, `hk.pkl`, `flake.nix`, and CI workflows) read-only to produce observed `wiring_status: verified | unverified | missing` facts preventing phantom enforcement.
- `norma.report` renders Explain IR, Diff IR, Wiring Audit IR, and Stage Run IR through decision-free humble renderers supporting `human`, `yaml`, `json`, OASIS SARIF 2.1.0, `markdown-comment`, `--harness-protocol canonical-v1` (enabling OpenCode V2 plugins via thin `Bun.spawn` wrappers), and native harness hook envelopes (`claude-code`, `antigravity-cli`, `codex`, `grok-build`).
- `norma.cli` exposes `resolve`, `explain`, `audit-wiring`, `check`, `run`, `verify`, `config`, `schema`, and `targets` across identical GraalVM (`default`), Leyden, and JVM builds, with per-file `FileChannel.lock` locking and unified autofix diff injection on `post-edit`, Nix-pinned `shfmt --to-json` execution for `command-guard`, and trusted `$XDG_CONFIG_HOME/norma/runners.yaml` adapters for inferential checks.
- Root `flake.nix` exports `flakeModules.default` enabling repositories (including `norma` self-hosting) to wire offline `norma check` drift checks, `norma audit-wiring`, hermetic `nix-check` derivations, `norma-effective-enforcement`, and `lefthook` / `astGrepChecks` delegation into `nix flake check` cleanly.

### Check

- `nix flake check` passes all GraalVM, Leyden, and JVM conformance checks, SARIF 2.1.0 schema validation, wiring-audit tests, reconciler idempotence tests, self-hosting `norma` dogfood checks, and flake-module evaluation tests on macOS and Linux.
- End-to-end acceptance tests exercise the full pipeline (`resolve` → `audit-wiring` → `check` → `explain` → `run --stage <stage>`) across local `nix-check` + `lefthook`, parallel `post-edit` autofix locking, and multi-harness fixtures with zero network access.

## Scope boundaries

### Non-Goals

- Generating full `.github/workflows/*.yml`, `.gitlab-ci.yml`, or `.claude/settings.json` files (owned by consumer repositories).
- Publishing or mutating remote forge branch rulesets via API calls (owned by external infrastructure reconcilers consuming `required_forge_checks`).

## Leaf split

- `01 Declarative reconciler and structured reports.md`: `norma.reconcile` (`diff`/`plan`/`apply`/`--check`), `norma.wiring` (read-only observed wiring auditor), and `norma.report` (Explain/Diff/Wiring/Run IR + humble renderers including SARIF 2.1.0, `canonical-v1`, and native harness envelopes).
- `02 Thin stage runner and CLI.md`: `norma.shell.{io,runner}`, `norma.cli`, per-file autofix locking + diff injection, `shfmt --to-json` `command-guard` worker, trusted external judge runner seam, and GraalVM tracing config + conformance suite.
- `03 Composable Nix flake module and lefthook wiring.md`: `nix/flake-module.nix`, `flakeModules.default`, `nix-dev-modules` delegation, self-hosting `norma` dogfood check, and updated `README.md`/`AGENTS.md`.
