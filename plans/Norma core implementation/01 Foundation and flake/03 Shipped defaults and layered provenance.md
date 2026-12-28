---
state: implemented
needs:
  - result-envelope-and-strict-codecs
touches:
  - resources/norma/defaults.yaml
  - src/norma/defaults.clj
  - test/norma/defaults_test.clj
observed-commit: 9f5a364
---

# Shipped defaults and layered provenance

## Observed state

No shipped defaults file or configuration merge layer exists in the repository.

## Desired state

- `resources/norma/defaults.yaml` declares every `norma` configuration setting, canonical stage definition, stage × check-modality × determinism × sandbox compatibility table, default fallback ladder, limits, and built-in target metadata with inline comments stating purpose, allowed values, and units.
- `norma.defaults` reads `resources/norma/defaults.yaml` from the classpath with zero code fallbacks, merges sparse layers in strict order (`shipped → estate/org → repo → user → env → flags`) where maps merge recursively, lists replace whole, and explicit `null` unsets a value, and records per-key provenance (`{:value :layer :source}`).
- Closed schema validation rejects unknown keys and invalid aliases with quoted diagnostics and nearest-key suggestions, and rejects any untrusted command declarations inside repository policy layers.

### Check

- Unit tests assert `resources/norma/defaults.yaml` parses cleanly, matches the closed config schema 1:1, documents every top-level and leaf setting with a comment, and yields identical values when merged with an empty override map.
- Layer-merge tests verify recursive map merge, whole-list replacement, alias-keyed definition overrides without `enabled` booleans, explicit `null` unset, nearest-key typo suggestions, and exact provenance trails across all layers.

## Transition

1. Author `resources/norma/defaults.yaml` encoding the canonical stage table, compatibility matrix, fallback ladders, limits, and named target/stage definitions.
2. Implement `src/norma/defaults.clj` with uniform recursive merge, provenance tree tracking, and closed Malli validation with nearest-key diagnostics.
3. Add completeness and provenance tests in `test/norma/defaults_test.clj`.
