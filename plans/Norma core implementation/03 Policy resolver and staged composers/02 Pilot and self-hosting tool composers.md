---
state: implemented
needs:
  - policy-resolution-and-capability-fallback-engine
touches:
  - src/norma/compose.clj
  - src/norma/targets/clj_kondo.clj
  - src/norma/targets/rumdl.clj
  - src/norma/targets/ast_grep.clj
  - src/norma/targets/ruff.clj
  - src/norma/targets/golangci_lint.clj
  - test/norma/compose_test.clj
  - tools/check-target-configs
observed-commit: 9f5a364
---

# Pilot and self-hosting tool composers

## Observed state

No per-`(stage, tool)` native linter or structural AST config composers exist in the repository.

## Desired state

- `norma.compose` dispatches over a pure immutable target registry map, invoking each target's conflict-checked merger on the rules resolved for each `(stage, tool)` slot and returning a canonical sorted map `{".norma/stages/<stage>/<file>" -> utf8-content}` plus optional IDE/LSP `root_projection` entries (such as Ruff `extend = ".norma/stages/pre-commit/ruff.toml"` or root-synced `.clj-kondo/config.edn`, `.golangci.yml`, and `.rumdl.toml` pointers).
- The MVP pilot and self-hosting composers emit valid, parser-serialized native configs covering `norma` itself, `golang-skills`, and Python pilots: `clj-kondo` (`clj-kondo.edn`), `rumdl` (`.rumdl.toml`), `ast-grep` (`sgconfig.yml` + `ast-grep-rules/<id>.yml`), `ruff` (`ruff.toml`), and `golangci-lint` v2 (`.golangci.yml`).
- Conflicting rule settings inside a stage (such as overlapping Ruff `select`/`ignore` or mismatched scalar options) fail closed with structured `:compose/conflict` errors naming both conflicting rule IDs.
- Fast file-scoped rules placed in `post-edit` or `pre-commit` emit lean per-stage configs separate from heavier `pre-push`, `nix-check`, `pr-check`, and `periodic` configs.

### Check

- Property tests verify commutativity, associativity, and idempotence of all five pilot composers across shuffled rule sequences and verify every emitted TOML/YAML/EDN file round-trips through `norma.codec.*` (`org.tomlj/tomlj` for TOML).
- `checks.<system>.target-config-verify` (`tools/check-target-configs`) validates emitted golden configs offline using real Nix-pinned binaries (`clj-kondo`, `rumdl`, `ast-grep`, `ruff`, and `golangci-lint config verify`) inside `nix flake check`.

## Transition

1. Implement the pure target dispatch registry, staged path layout, and optional `root_projection` emitter in `src/norma/compose.clj`.
2. Implement the five MVP target namespaces (`clj_kondo`, `rumdl`, `ast_grep`, `ruff`, `golangci_lint`) under `src/norma/targets/` using `norma.codec.{toml,yaml,edn}`.
3. Add unit, conflict, and `test.check` property suites in `test/norma/compose_test.clj`, plus `tools/check-target-configs` wired into `dev/flake-module.nix`.
