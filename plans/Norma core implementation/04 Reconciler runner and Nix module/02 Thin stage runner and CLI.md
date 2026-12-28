---
state: implemented
needs:
  - declarative-reconciler-and-structured-reports
touches:
  - src/norma/shell/io.clj
  - src/norma/shell/runner.clj
  - src/norma/cli.clj
  - resources/META-INF/native-image/
  - tools/gen-graal-config.clj
  - tools/check-conformance-cli
  - test/norma/cli_test.clj
observed-commit: 9f5a364
---

# Thin stage runner and CLI

## Observed state

No effectful I/O shell, stage runner, CLI entrypoint, or GraalVM native-image metadata exists in the repository.

## Desired state

- `norma.shell.io` enforces canonical path and symlink containment via `babashka.fs`, performs atomic writes during `norma resolve`, and provides per-file advisory locking (`java.nio.channels.FileChannel/lock`) for concurrent `post-edit` autofix invocations.
- `norma.shell.runner` executes `norma run --stage <stage>` from `.norma/check-plan.yaml` via `babashka.process`, invoking only built-in/trusted tool adapters on `PATH` (`clj-kondo`, `rumdl`, `ast-grep`, `ruff`, `golangci-lint`, `cargo clippy`, `shellcheck`, `statix`, and `command-guard` via Nix-pinned `shfmt --to-json`), injecting unified autofix diffs into hook `additionalContext` / `overwriteResult` when `post-edit` `autofix_block` mutates a file, enforcing `turn-end` `max_vetoes` counters, evaluating `hybrid_gate` deterministic pre-filters before escalating, and delegating `prompt_judge`/`agent_reviewer`/`holdout_scenario` executions exclusively to trusted adapters configured in `$XDG_CONFIG_HOME/norma/runners.yaml` or explicit CLI flags (failing clearly when unconfigured).
- `norma.cli` dispatches `resolve`, `explain`, `audit-wiring`, `check`, `run` (supporting `--harness <id>` and `--harness-protocol canonical-v1`), `verify`, `config show [--defaults]`, `schema export`, and `targets list` via `org.babashka/cli` with deterministic exit codes (`0` success, `1` check/policy/drift failure, `2` usage/schema/containment error, `3` I/O or external runner error) and zero ambient wall-clock reads unless `--as-of` is explicitly provided.
- `tools/gen-graal-config.clj` generates `resources/META-INF/native-image/` reachability metadata mechanically via the GraalVM tracing agent across every subcommand, codec, and classpath resource, and `tools/check-conformance-cli` verifies identical behavior across `norma-graal` (`default`), `norma-leyden`, and `norma-jvm` while asserting `<15 ms` startup budget benchmarks via `nix-perf`.

### Check

- CLI integration tests exercise every subcommand (`resolve`, `explain`, `audit-wiring`, `check`, `run`, `verify`, `config`, `schema`, `targets`), exit codes `0`/`1`/`2`/`3`, `--format yaml|json|human|sarif|markdown`, `--harness-protocol canonical-v1` and native harness stdin/stdout modes, concurrent `post-edit` per-file locking with unified autofix diff output, `turn-end` `max_vetoes` termination, `shfmt --to-json` `command-guard` evasion tests, and untrusted-manifest rejection.
- `nix flake check` runs `conformance-jvm`, `conformance-leyden`, and (on supported platforms) `conformance-graal`, confirming identical stdout, stderr, emitted files, and exit codes across runtimes.

## Transition

1. Implement `src/norma/shell/io.clj` (with `FileChannel/lock`), `src/norma/shell/runner.clj` (with autofix diff capture, `shfmt --to-json` worker, `max_vetoes`, and trusted external judge seam), and `src/norma/cli.clj`.
2. Add `tools/gen-graal-config.clj` and `tools/check-conformance-cli`, generate native-image reachability metadata, and wire runtime conformance checks in `dev/flake-module.nix`.
3. Add CLI, concurrency-lock, and runner integration tests in `test/norma/cli_test.clj`.
