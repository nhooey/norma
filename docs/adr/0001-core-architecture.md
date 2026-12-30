# ADR 0001: Norma Core Architecture and Packaging

- **Status:** Accepted

## Context

`norma` resolves layered `norma.yaml` policies and multi-source `check-fragments.yaml` catalogs against pinned `agent-harness-specs` and forge/runner capability registries, emits staged per-`(stage, tool)` native configs under `.norma/`, runs stages via `norma run --stage <stage>`, and emits objective `effective-enforcement.yaml` facts.

## Decisions

### 1. Implementation stack: Clojure with `clj-nix` (`norma-graal` default)

Implement `norma` in Clojure (`deps.edn` + `deps-lock.json`) packaged via `clj-nix.lib.mkCljApp` with GraalVM native-image (`norma-graal`) as `packages.<system>.default` on supported platforms, falling back to JDK 25 Leyden (`norma-leyden`) on `x86_64-darwin`, alongside `norma-jvm`.
Immutable maps and data-driven dispatch match policy composition directly while `norma-graal` provides `<15 ms` startup for hot-path `pre-tool`, `post-edit`, and `pre-commit` hooks.

### 2. Strict YAML 1.2 Core Schema and verified TOML 1.0 codecs

- Parse and emit YAML 1.2 Core Schema strictly with `org.snakeyaml/snakeyaml-engine` `3.2` (`CoreSchema` in a single parse pass), forbidding duplicate keys, anchors, aliases, and merge keys so `on`/`off`/`yes`/`no` and ISO-8601 values stay strings.
- Parse and round-trip validate TOML 1.0 with `org.tomlj/tomlj` `2.2.0` paired with a bounded canonical `[section]` emitter in `norma.codec.toml` so emitted `[lint]` and `[lints.clippy]` configs match native tool conventions without Jackson Databind reflection overhead.

### 3. Direct adoption of `agent-harness-specs` and in-tree forge/runner snapshots

Discover harness domains and leaves strictly from `agent-harness-specs` `canonical/index.yaml` (`packages.<system>.registry`), reusing `canonical/traits.yaml`, `canonical/tools.yaml`, and `permissions-sandbox.yaml` directly.
Ship baseline forge (`github`, `gitlab`, `forgejo`, `local-nix`) and Git-runner (`native_git`, `lefthook`, `hk`, `prek`) snapshots under `resources/norma/capabilities/` behind the same snapshot-loader seam.

### 4. Untrusted-manifest command firewall and acyclic ecosystem boundaries

Keep `norma` strictly free of runtime dependencies on `citena` or `agent-skills-citena`, and reject any executable command, shell string, or LLM CLI invocation declared inside `check-fragments` or `norma.yaml`.
Resolve deterministic linters solely from the trusted repository toolchain, inferential runners solely from `$XDG_CONFIG_HOME/norma/runners.yaml` or explicit CLI flags, and keep `norma.targets.command-guard` strictly as a pure declarative `command-guard.yaml` composer executed by standalone external hook binaries (`command-guard`, `cc-safety-net`).

### 5. Dev-partition isolation and thin dispatch seam

Import `nix-dev-modules` exclusively inside `dev/flake.nix` (`partitions.dev` with `dev-` prefixed inputs) and export `flakeModules.default` from root `flake.nix` (always emitting `no_auto_install = true` and `stage_fixed = false` for `lefthook`, never running `lefthook install`).
Keep `norma` on the thin `norma run --stage <stage>` dispatch seam (supporting `--harness-protocol canonical-v1` alongside native harness translators), optional IDE/LSP `root_projection`, and `shared_build_cache: true` divergence guards.

### 6. Honest enforcement accounting and external enforcer wiring

Pair static policy resolution with read-only `norma audit-wiring` inspecting observed harness, Git-runner, Nix, and CI configs (recognizing both `norma run --stage <stage>` and declarative `external_enforcers` entries).
Aggregate `rule_summary.enforced_buckets`, `highest_strength`, `wiring_status`, `fail_policy`, and `has_non_bypassable_anchor` strictly over blocking (`mode == "error"`, `kind != "review"`) placements, reporting active non-blocking (`warn`/`advisory`/`review`) placements separately in `rule_summary.advisory_buckets` and classifying `fail_open` hooks as `bypassable_deterministic`.
