---
state: implemented
needs:
  - pilot-and-self-hosting-tool-composers
touches:
  - src/norma/targets/clippy.clj
  - src/norma/targets/shellcheck.clj
  - src/norma/targets/statix.clj
  - src/norma/targets/command_guard.clj
  - test/norma/secondary_targets_test.clj
  - tools/check-target-configs
observed-commit: 9f5a364
---

# Secondary targets and command guard

## Observed state

Secondary language targets (`clippy`, `shellcheck`, `statix`) and the `shfmt --to-json`-backed `command-guard` composer are not yet implemented.

## Desired state

- `norma.targets.clippy` emits canonical `clippy-lints.toml` (`[lints.clippy]`), `clippy.flags`, and `clippy.toml` via `norma.codec.toml` while declaring `shared_build_cache: true` so `norma.resolve` guards against stage-divergent compiler flags thrashing Cargo `target/` caches.
- `norma.targets.shellcheck` emits `.shellcheckrc` and `shellcheck.flags` (failing closed on `enable`/`disable` overlap or scalar conflicts) and `norma.targets.statix` emits `statix.toml`.
- `norma.targets.command-guard` emits pure-data `command-guard.yaml` rules evaluated against structured shell ASTs produced by Nix-pinned `pkgs.shfmt` (`shfmt --to-json` parsed via `cheshire`), rejecting ad-hoc regex-only shell matching so pipelines, subshells, and quoting cannot evade guards.

### Check

- Property tests verify commutativity, associativity, idempotence, conflict detection, and `tomlj`/YAML round-trips for `clippy`, `shellcheck`, `statix`, and `command-guard`.
- `checks.<system>.target-config-verify` validates emitted configs offline with real Nix-pinned `shellcheck`, `statix`, and `shfmt --to-json` (including compound-shell pipeline, subshell, and `sh -c` evasion fixtures) inside `nix flake check`.

## Transition

1. Implement `src/norma/targets/{clippy,shellcheck,statix}.clj` and register them in `norma.compose` with `shared_build_cache: true` on `clippy`.
2. Implement `src/norma/targets/command_guard.clj` and its pure `shfmt --to-json` AST matcher over parsed JSON AST maps.
3. Add unit, compound-shell evasion, and property suites in `test/norma/secondary_targets_test.clj` and extend `tools/check-target-configs`.
