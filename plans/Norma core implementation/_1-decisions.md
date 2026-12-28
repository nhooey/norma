# Decisions — Norma core implementation

## Reuse and dependency verification

| Sub-capability                                                                                      | Tier | Pinned library / tool                                                                                           | Verified public API entry point                                                                                                |
| --------------------------------------------------------------------------------------------------- | ---- | --------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------ |
| YAML 1.2 Core Schema parse and canonical block emit                                                 | 4    | `org.snakeyaml/snakeyaml-engine` `3.2` (Apache-2.0)                                                             | `Load/.loadFromString`, `Dump/.dumpToString`, `Parse/.parseString`, `CoreSchema.`                                              |
| JSON parse, canonical emit, and OASIS SARIF 2.1.0 emission                                          | 4    | `cheshire/cheshire` `6.2.1` (MIT)                                                                               | `cheshire.core/parse-string`, `cheshire.core/generate-string`                                                                  |
| TOML 1.0 parse and round-trip validation (`ruff.toml`, `clippy.toml`, `statix.toml`, `.rumdl.toml`) | 4    | `org.tomlj/tomlj` `2.2.0` (Apache-2.0)                                                                          | `Toml/parse`, `TomlParseResult/.hasErrors`, `TomlParseResult/.errors`, `TomlParseResult/.toJson`                               |
| Canonical `[section]` TOML 1.0 emission (bounded writer verified by `tomlj` round-trip)             | 5    | Bounded `norma.codec.toml` section emitter (~80 LOC; see ADR below for ruled-out Tier 4 writers)                | `norma.codec.toml/emit-string` (round-trip validated via `org.tomlj/tomlj`)                                                    |
| Shell AST parsing for `command-guard` (`parser: shell_ast`)                                         | 4    | `pkgs.shfmt` (`mvdan/sh`) invoked with `shfmt --to-json` and parsed via `cheshire`                              | `shfmt --to-json` JSON AST + `cheshire.core/parse-string`                                                                      |
| EDN read and canonical emit (`clj-kondo.edn`)                                                       | 1    | `org.clojure/clojure` `1.12.8` (EPL-1.0)                                                                        | `clojure.edn/read-string`, `clojure.pprint/pprint`                                                                             |
| Closed schema validation and Draft 2020-12 JSON Schema export                                       | 4    | `metosin/malli` `0.20.4` (EPL-2.0); test `com.networknt/json-schema-validator` `2.0.4`                          | `malli.core/{schema,validate,explain,decode}`, `malli.error/humanize`, `malli.json-schema/transform`                           |
| Recursive map deep-merge                                                                            | 4    | `dev.weavejester/medley` `1.10.0` (EPL-1.0)                                                                     | `medley.core/deep-merge`                                                                                                       |
| CLI subcommand dispatch and option parsing                                                          | 4    | `org.babashka/cli` `0.12.92` (EPL-1.0)                                                                          | `babashka.cli/dispatch`, `babashka.cli/parse-opts`                                                                             |
| Filesystem path canonicalization and containment                                                    | 4    | `babashka/fs` `0.5.35` (EPL-1.0)                                                                                | `babashka.fs/{canonicalize,starts-with?,glob}`                                                                                 |
| Subprocess execution for thin stage runner                                                          | 4    | `babashka/process` `0.6.27` (EPL-1.0)                                                                           | `babashka.process/{process,check}`                                                                                             |
| Unit and property-based testing                                                                     | 4    | `lambdaisland/kaocha` `1.91.1392`, `lambdaisland/kaocha-junit-xml` `1.17.101`, `org.clojure/test.check` `1.1.3` | `kaocha.runner`, `clojure.test.check.properties/for-all`                                                                       |
| Clojure Nix packaging (JVM, GraalVM native-image, Leyden)                                           | 4    | `jlesquembre/clj-nix` (`mkCljApp`)                                                                              | `clj-nix.lib.mkCljApp`, `deps-lock`                                                                                            |
| Harness capability registry data                                                                    | 2    | `nhooey/agent-harness-specs` (`canonical/index.yaml`, `packages.<system>.registry`)                             | Declarative YAML 1.2 registry (`traits`, `tools`, `lifecycle`, `permissions-sandbox`, `discovery`, `plugins`, `observability`) |
| Dev shell REPL, benchmarks, formatting, plans, and lefthook checks                                  | 2    | `nhooey/nix-dev-modules` (isolated in `dev/flake.nix`)                                                          | `flakeModules.{clojure-repl,dev-flake-input-shadowing,flake-lock-hygiene,lefthook,nix-perf,plans-check,treefmt-presets}`       |

## Settled decisions

### Implementation stack: Clojure with `clj-nix` (`norma-graal` default)

- **Decision:** Implement `norma` in Clojure (`deps.edn` + `deps-lock.json`) packaged via `clj-nix.lib.mkCljApp` with GraalVM native-image (`norma-graal`) as `packages.<system>.default` on supported platforms, falling back to JDK 25 Leyden (`norma-leyden`) on `x86_64-darwin`, alongside `norma-jvm`.
- **Drivers:** Immutable maps and data-driven dispatch match policy composition and config merging directly; `norma-jvm` cold-start (`~0.8–1.5 s`) threatens tight hook timeouts (such as `grok-build`'s `5 s` `PreToolUse` default), making `norma-graal`'s `<15 ms` startup a runtime requirement for hot-path `pre-tool`, `post-edit`, and `pre-commit` hooks while warm `nREPL` (`clojure-repl-nix`) keeps development instant.

#### Alternatives Considered

- **Babashka-only script:** Rejected because `norma` requires AOT-compiled native-image startup predictability, full Malli + Jackson TOML + SnakeYAML Engine dependencies pinned hermetically via `deps-lock.json`, and library reuse.
- **Rust or Go CLI:** Rejected because the requested stack is Clojure and YAML, matching sibling repositories (`citena`, `agent-skills-citena`) and keeping data transformation idioms uniform across the ecosystem.

### YAML 1.2 Core Schema via `org.snakeyaml/snakeyaml-engine`

- **Decision:** Parse and emit YAML strictly with `org.snakeyaml/snakeyaml-engine` `3.2` configured with `CoreSchema`, forbidding duplicate keys, anchors, aliases, and merge keys by default.
- **Drivers:** Preserves `on`, `off`, `yes`, `no`, and ISO-8601 dates as strings, matches `citena` and `agent-harness-specs` byte-for-byte, and compiles cleanly in GraalVM native-image.

#### Alternatives Considered

- **`clj-commons/clj-yaml` (SnakeYAML 1.1):** Rejected because YAML 1.1 implicit typing corrupts unquoted `off`/`on`/`no`/`yes` enforcement modes and timestamps.

### TOML 1.0 parsing (`org.tomlj/tomlj`) and verified `[section]` emission

- **Decision:** Parse and validate all TOML 1.0 inputs and emitted configs with `org.tomlj/tomlj` `2.2.0` (Apache-2.0, zero Jackson Databind reflection overhead in GraalVM), paired with a bounded (~80 LOC) Tier 5 canonical `[section]` TOML 1.0 writer in `norma.codec.toml` verified on every emission by `tomlj` parse-serialize-parse property tests, and exclude generated `.norma/` trees from `taplo`/`treefmt`.
- **Drivers:** Emits idiomatic `[lint]` and `[lints.clippy]` section headers matching `ruff`, `clippy`, `statix`, and `rumdl` conventions while keeping GraalVM native-image reflection minimal and avoiding Jackson minor-version skew with `cheshire` `6.2.1` (`jackson-core` `2.21.8` versus `jackson-databind` `2.18.4`).

#### Alternatives Considered

- **`com.fasterxml.jackson.dataformat/jackson-dataformat-toml` `2.18.4`:** Rejected after live API verification confirmed `TomlMapper.writeValueAsString` flattens nested maps into dotted keys (`lint.select = ['UP007']`) with single quotes and offers no flag for `[section]` headers, clashes with `Cargo.toml` `[lints.clippy]` snippets and `taplo` formatting, adds Jackson Databind reflection surface to GraalVM, and risks Jackson minor-version skew against `cheshire` `6.2.1`.
- **`com.electronwill.night-config/toml` `3.9.0`:** Rejected because it is licensed under LGPL-3.0, creating licensing friction for an MIT-licensed CLI and library.
- **`com.moandjiezana.toml/toml4j`:** Rejected because it targets TOML 0.4 and is unmaintained.

### Shell AST parsing for `command-guard`: Nix-pinned `shfmt --to-json`

- **Decision:** Execute `command-guard` (`parser: shell_ast`) by invoking Nix-pinned `pkgs.shfmt` with `shfmt --to-json` and parsing the structured JSON AST with `cheshire`, rather than writing ad-hoc regex command matchers or maintaining JNI C bindings.
- **Drivers:** Live Maven Central research confirmed no maintained pure-Java Bash AST parser exists, while `shfmt --to-json` handles full POSIX/Bash compound commands, pipelines, subshells, and quoting without reproducing `compound_shell_command` bypasses.

#### Alternatives Considered

- **Regex or string-prefix matching in Clojure:** Rejected because pipelines, subshells, `sh -c`, and quoting trivially evade regex guards.
- **`tree-sitter-bash` over JNI/FFM:** Rejected because shipping native C shared libraries complicates cross-platform `clj-nix` + GraalVM packaging when `pkgs.shfmt` is already a standalone static binary in `nixpkgs`.

### Direct adoption of `agent-harness-specs` vocabulary and discovery root

- **Decision:** Discover harness domains and leaves strictly from `agent-harness-specs`'s `canonical/index.yaml` (via `packages.<system>.registry` or `--harness-specs <dir>`), reusing `canonical/traits.yaml`'s 7-layer `fallback_layers` ladder, `canonical/tools.yaml`'s `tool.*` IDs and `argument_slots`, and `permissions-sandbox.yaml`'s `sandbox.*`, `perm.*`, and `bypass_surfaces` directly.
- **Drivers:** Eliminates parallel taxonomy translation layers, tracks empirically probed harness reality (including combined tools such as Codex `apply_patch` and Grok `search_replace`, OpenCode's lack of OS sandbox, and Antigravity CLI's exit-`0` `deny` contract), and stays resilient when `agent-harness-specs` adds new experiment domains.

#### Alternatives Considered

- **Hardcoded harness capability tables inside `norma`:** Rejected because harness capabilities drift rapidly across CLI releases and would duplicate `agent-harness-specs`'s citation-backed probes.

### Untrusted-manifest command firewall and acyclic ecosystem boundaries

- **Decision:** Keep `norma` strictly free of runtime dependencies on `citena` or `agent-skills-citena`, and reject any executable command, shell string, or LLM CLI invocation declared inside `check-fragments` or `norma.yaml`.
- **Drivers:** Guarantees standalone usability for non-AI repositories, prevents circular builds across the 5-project DAG, and enforces supply-chain safety by resolving tool binaries solely from the trusted repository toolchain and inferential runners solely from `$XDG_CONFIG_HOME/norma/runners.yaml` or explicit CLI flags.

#### Alternatives Considered

- **Importing `citena` directly as a Clojure dependency:** Rejected because `agent-skills-citena` depends on `citena` and implements `norma`'s exchange schemas, and `norma` has zero need for HTML/Markdown citation anchoring in its core.

### Dev-partition isolation for `nix-dev-modules`

- **Decision:** Import `nix-dev-modules` exclusively inside `dev/flake.nix` (`partitions.dev` with `dev-` prefixed inputs) and export `flakeModules.default` from root `flake.nix`.
- **Drivers:** Prevents a circular root `flake.lock` dependency when `nix-dev-modules` later re-exports `norma.flakeModules.default`, while keeping dev tooling out of downstream consumer lockfiles.

#### Alternatives Considered

- **Importing `nix-dev-modules` in root `flake.nix`:** Rejected because it prevents `nix-dev-modules` from consuming and re-exporting `norma` cleanly.

### Forge and Git-runner capability snapshots

- **Decision:** Ship baseline forge (`github`, `gitlab`, `forgejo`, `local-nix`) and Git-runner (`native_git`, `lefthook`, `hk`, `prek`) capability YAML leaves under `resources/norma/capabilities/` behind the exact snapshot-loader seam used for `agent-harness-specs`.
- **Drivers:** Unblocks `norma`'s policy resolver immediately with zero hardcoded forge logic while keeping future migration to a standalone forge capability flake input a zero-code-change configuration swap.

#### Alternatives Considered

- **Bootstrap a separate `forge-specs` repository first:** Rejected because no standalone forge registry repository exists yet and bootstrapping a second repository delays `norma`'s core policy resolver without improving the loader interface.
- **Hardcode forge and runner rules in Clojure `case` expressions:** Rejected because it violates data-over-control-flow and prevents external capability snapshots from overriding defaults.

### Primary exchange artifact format

- **Decision:** Use YAML 1.2 Core Schema as the primary tracked artifact format (`norma.yaml`, `check-fragments.yaml`, `check-plan.yaml`, `effective-enforcement.yaml`) with full JSON read and write parity (`--format json`, transparently ingesting both `.yaml` and `.json` catalogs) and Draft 2020-12 `*.schema.json` schemas.
- **Drivers:** Matches sibling `citena` YAML 1.2 artifacts (`provenance.yaml`, `drift-report.yaml`, `synth.lock.yaml`) for clean diffs and uniform tooling while preserving drop-in compatibility with JSON producers and consumers.

#### Alternatives Considered

- **Keep JSON as the primary exchange filename (`check-fragments.json`, `effective-enforcement.json`):** Rejected because it splits ecosystem artifact conventions between YAML 1.2 and JSON without providing any capability beyond `--format json` parity.

### Conceptual and AI-judged checks in v1

- **Decision:** Model all four check modalities (`deterministic`, `hybrid`, `inferential`, `human_gate`) first-class in v1 schemas, stage compatibility tables, `effective-enforcement.yaml` (`enforcement_strength: deterministic | bypassable_deterministic | hybrid | inferential | human_gate`), and pure-data `rubric-bundle` outputs, executing inferential checks either via native harness `prompt`/`agent` handlers (when verified in `agent-harness-specs`) or via a trusted external runner seam configured outside repository manifests (`$XDG_CONFIG_HOME/norma/runners.yaml` or CLI flags).
  Repo-tracked `holdout_scenario` entries store only an opaque `holdout_ref` and attestation contract (actual scenario suites live outside the agent's readable workspace/sandbox), every `turn-end` (`Stop`) check requires a bounded `max_vetoes` cap, and `failure_policy: block_with_override` requires an auditable override record.
- **Drivers:** Solves the full detached check-modality × lifecycle problem cleanly from v1 without embedding LLM SDKs, leaking hidden holdout oracles to coding agents, permitting unbounded `Stop`-hook token loops, or forcing a breaking v2 schema migration across `norma` and `agent-skills-citena`.

#### Alternatives Considered

- **Restrict v1 schemas strictly to deterministic checks and add hybrid/inferential checks in v2:** Rejected because `agent-skills-citena` is aligning to `norma`'s canonical v1 schema and deferring inferential/hybrid checks would require a breaking v2 migration.

### Phantom-enforcement prevention and `fail_open` safety accounting

- **Decision:** Pair static policy resolution with a read-only `norma audit-wiring` check inspecting `agent-harness-specs` `discovery.yaml` hook config files, `lefthook.yml`, `hk.pkl`, `flake.nix`, and CI workflows, emitting `wiring_status: verified | unverified | missing`, `fail_policy: fail_open | fail_closed`, `bypass_surfaces`, and `enforcement_strength: bypassable_deterministic` (for `fail_open` hooks) on every `effective-enforcement.yaml` entry.
- **Drivers:** Prevents downstream skill compilers from omitting `SKILL.md` prose when a hook is declared in `norma.yaml` but never wired, or when a `fail_open` harness hook crashes/times out on an irreversible safety rule.

#### Alternatives Considered

- **Emit `enforced_in_loop` purely from `norma.yaml` without checking observed wiring:** Rejected because unwired or `fail_open` hooks disguised as deterministic enforcement create silent zero-enforcement blackouts.

### Thin dispatch seam, IDE root projection, and `shared_build_cache`

- **Decision:** Keep `norma` on the thin dispatch seam (`norma run --stage <stage>`, speaking `--harness-protocol canonical-v1` alongside native harness translators so OpenCode V2 plugins bridge cleanly) plus `flakeModules.default` (`nix flake check` derivations, `lefthook` job fragments with `no_auto_install: true`, and clean delegation with `nix-dev-modules`'s `astGrepChecks`/`lefthook`), while adding an optional IDE/LSP `root_projection` (`extend`/include pointers or root sync) and a `shared_build_cache: true` guard on tools like `clippy` whose differing stage flags thrash compiler caches.
- **Drivers:** Avoids M-by-N CI templating churn, preserves IDE/LSP rule visibility, prevents Rust `target/` rebuild storms across stages, and avoids split-brain rules with `nix-dev-modules`.

#### Alternatives Considered

- **Generate full `.github/workflows/*.yml`, `lefthook.yml`, and `.claude/settings.json` directly from `norma resolve`:** Rejected because full pipeline generation creates merge conflicts, overlaps with `nix-dev-modules`, and breaks repositories without hosted CI.

### Skill check-catalog and zero-eval Stage 3 sidecar seam (`agent-skills-nix` and `agent-skills-nixpkgs`)

- **Decision:** Keep `$out/share/agent-skills/<name>/` strictly agent-facing (`SKILL.md`, `references/`, `scripts/`), consume skill check catalogs from companion outputs (`passthru.checkFragments`, per-flake `packages.<system>.check-fragments`, or an aggregated `agent-skills-nixpkgs` sidecar catalog), and coordinate with `agent-skills-citena` to emit a tiny source-free `skill-template.ir.yaml` beside `check-fragments.yaml` plus export `packages.<system>.conformance-fixtures` from `norma`.
- **Drivers:** Prevents raw check fragments from polluting agent directories, allows closed-loop Stage 3 enforcement folding over `agent-skills-nixpkgs` catalogs without dragging raw `sources.yaml`, `citena/snapshots/`, or JVM eval into consumer repos, and keeps cross-repo contract parity mechanically tested.

#### Alternatives Considered

- **Bundle `check-fragments.yaml` inside `$out/share/agent-skills/<name>/` or require raw skill repos for Stage 3:** Rejected because bundling violates `agent-skills-nix`'s agent-context whitelist while requiring raw skill sources breaks `agent-skills-nixpkgs`'s zero-eval `direnv` catalog.
