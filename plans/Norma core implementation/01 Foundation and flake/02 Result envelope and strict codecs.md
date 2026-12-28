---
state: implemented
needs:
  - flake-toolchain-and-dev-partition
touches:
  - src/norma/result.clj
  - src/norma/codec/yaml.clj
  - src/norma/codec/json.clj
  - src/norma/codec/toml.clj
  - src/norma/codec/edn.clj
  - test/norma/result_test.clj
  - test/norma/codec_test.clj
observed-commit: 9f5a364
---

# Result envelope and strict codecs

## Observed state

No Clojure source namespaces or structured-format parsers exist in the repository.

## Desired state

- `norma.result` provides pure errors-as-values envelopes (`{:ok true :value ...}` and `{:ok false :errors [{:code :message :path :span?}]}`) with `ok`, `err`, `error`, `errors`, `map-ok`, `bind`, `let-ok`, `collect`, and `map-error-path`.
- `norma.codec.yaml` parses and emits canonical sorted-key block YAML 1.2 Core Schema via `org.snakeyaml/snakeyaml-engine`, preserving `on`/`off`/`yes`/`no` and ISO-8601 values as strings and rejecting duplicate keys, anchors, aliases, merge keys, NaN/Infinity floats, and oversized inputs.
- `norma.codec.json`, `norma.codec.toml`, and `norma.codec.edn` parse and emit canonical sorted-key JSON (`cheshire`), TOML 1.0 (`org.tomlj/tomlj` strict parsing paired with a bounded canonical `[section]` emitter verified via `tomlj` round-trip), and EDN (`clojure.edn` + `clojure.pprint`) with trailing newlines and static requires only for GraalVM compatibility.

### Check

- Kaocha unit tests verify error accumulation in `norma.result/collect`, exact line/column spans on YAML 1.2 and TOML 1.0 syntax errors, and rejection of YAML anchors, aliases, merge keys, and duplicate keys.
- `clojure.test.check` property tests prove deterministic canonical emission and parse-serialize-parse round-trip equivalence for arbitrary nested maps, vectors, strings (including `on`, `off`, `yes`, `no`, quotes, newlines), integers, and booleans across YAML 1.2, JSON, TOML 1.0, and EDN.

## Transition

1. Implement `src/norma/result.clj` as the zero-dependency error-envelope foundation used by every pure namespace.
2. Implement `src/norma/codec/{yaml,json,toml,edn}.clj` with deterministic sorted-key canonicalization and zero dynamic `requiring-resolve` calls.
3. Add unit and `test.check` property suites under `test/norma/` covering edge-case scalars, escaping, and round-trip idempotence.
