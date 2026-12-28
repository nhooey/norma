---
state: implemented
needs:
  - flake-toolchain-and-dev-partition
  - result-envelope-and-strict-codecs
  - shipped-defaults-and-layered-provenance
---

# Foundation and flake

Establishes the reproducible Clojure + `clj-nix` build, `partitions.dev` development shell, pure result envelope, strict YAML 1.2 / JSON / TOML 1.0 / EDN codecs, and shipped `defaults.yaml` configuration engine with per-key provenance.

## Desired state

- Root `flake.nix` builds `default` (`norma-graal` on supported platforms, `norma-leyden` on `x86_64-darwin`), `norma-jvm`, `norma-leyden`, `norma-graal`, `packages.<system>.schemas`, and `packages.<system>.conformance-fixtures` hermetically from `deps.edn` and `deps-lock.json`, while `dev/flake.nix` isolates dev-only inputs (`nix-dev-modules`, `devshell`, `treefmt-nix`, `document-skills`) so `devShells.default` contains zero compiled `norma` packages.
- Pure `norma.result` and `norma.codec.{yaml,json,toml,edn}` modules parse and emit canonical YAML 1.2 Core Schema, JSON, TOML 1.0 (parsed and round-trip verified by `org.tomlj/tomlj` with canonical `[section]` emission), and sorted EDN deterministically with zero ambient I/O.
- Complete commented `resources/norma/defaults.yaml` serves as the single source of truth for defaults, stage definitions, stage × modality compatibility tables, and limits, merging sparse override layers recursively with per-key provenance.

### Check

- `nix flake metadata` and `nix flake check` evaluate cleanly offline, and `nix-store --query --requisites` on `devShells.<system>.default.drvPath` contains no `norma` application derivation.
- Codec unit and property tests verify strict YAML 1.2 typing (`on`/`off`/`yes`/`no`/ISO-8601 preserved as strings), rejection of duplicate keys, anchors, aliases, and merge keys, and canonical parse-serialize-parse round-trips across YAML 1.2, JSON, TOML 1.0, and EDN.
- Defaults tests verify 1:1 schema completeness against `resources/norma/defaults.yaml`, recursive map merge, whole-list replacement, explicit `null` unsetting, unknown-key rejection with nearest-key suggestions, and per-key provenance tracking.

## Scope boundaries

### Non-Goals

- Domain check schemas, capability registry loaders, policy resolution, and tool composers (owned by domains `02` through `04`).

## Leaf split

- `01 Flake toolchain and dev partition.md`: `flake.nix`, `dev/flake.nix`, `dev/flake-module.nix`, `nix/toolchain.nix`, `deps.edn`, `deps-lock.json`, `.envrc`, `.agents/skills.yaml`, `.cljfmt.edn`, and `.clj-kondo/config.edn`.
- `02 Result envelope and strict codecs.md`: `norma.result` and `norma.codec.{yaml,json,toml,edn}` with property-based round-trip tests.
- `03 Shipped defaults and layered provenance.md`: `resources/norma/defaults.yaml` and `norma.defaults` layered merger and provenance engine.
