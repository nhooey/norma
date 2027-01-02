---
state: implemented
needs:
  - mode-fidelity-honest-enforcement-and-advisory-hooks
  - content-fingerprints-and-offline-baseline-ratchets
touches:
  - src/norma/suppress.clj
  - src/norma/schema.clj
  - resources/norma/defaults.yaml
  - src/norma/resolve/capability.clj
  - src/norma/resolve/project.clj
  - src/norma/shell/runner.clj
  - src/norma/report.clj
  - src/norma/cli.clj
  - test/norma/suppress_test.clj
  - test/norma/resolve_test.clj
  - test/norma/cli_test.clj
---

# Scoped exceptions expiry and suppression accounting

## Observed state

`policy.exceptions` cannot express `action: relax | suppress`, `target_mode`, `paths`, line ranges, or `fingerprint` scoping, and `--as-of` is accepted on the CLI without evaluating `expires_at` (defect G6).
`effective-enforcement.yaml` has no broad-exception downgrade or stale-suppression accounting, and SARIF output omits `result.suppressions`.

## Desired state

- `policy.exceptions` and explicitly registered `exception_files` support `id`, `action` (`"relax" | "suppress"`, default `"suppress"`), `target_mode` (`"warn" | "advisory"` for relaxations), `paths` globs, single-file `lines`, and content-anchored `fingerprint`, with zero recursive auto-discovery of subdirectory sidecar files.
- Pure `src/norma/suppress.clj` evaluates `expires_at` deterministically against `--as-of <ISO-8601>` (interactive/CI stages may default to host UTC date when omitted; hermetic `nix-check` and `norma check` validate ISO-8601 syntax without reading the wall clock), drops expired exceptions while emitting `norma.exception.expired`, emits `norma.suppression.stale` for scoped exceptions matching zero findings in scanned files (skipping unscanned files), and preserves suppressed findings in `summary.suppressed` and SARIF `result.suppressions` (`kind`, `status: "accepted"`, `justification`).
- Per-rule `allow_inline_directives` defaults to `false` (and resolution rejects `true` on `security`/`safety`-tagged rules without an explicit audit exception); if inline directives are enabled via the open decision in `_1-decisions.md`, the line-leading comment scanner enforces mandatory `reason="..."`, rejects wildcard rule IDs and unclosed `region-start` blocks, and emits `norma.directive.forbidden` on disallowed rules.
- `effective-enforcement.yaml` downgrades `highest_strength` to `"bypassable_deterministic"` and removes affected buckets from `enforced_buckets` on broad exceptions (`scope: repo`, omitted `paths`, or universal globs per the recommended default), appends `"inline_suppression_enabled"` when inline directives are enabled, and records `"scoped_exception"` on narrow path/fingerprint waivers without breaking closed v`1.0` `:norma/RuleSummaryEntry` parity.

### Check

- Unit and property tests in `test/norma/suppress_test.clj` verify `relax` vs. `suppress`, `paths`/`fingerprint` matching, `--as-of` expiry transitions, `norma.suppression.stale` scoping on single-file runs, SARIF `result.suppressions` output, and fail-closed inline directive guardrails.
- Resolver tests confirm broad exceptions and `allow_inline_directives: true` downgrade `highest_strength` and populate `bypass_surfaces`, while narrow scoped exceptions preserve blocking coverage elsewhere and `security`/`safety` rules reject opt-in inline directives without audit approval.
- Determinism test confirms `norma check` and `nix-check` produce byte-identical outputs without reading ambient wall-clock time when `--as-of` is omitted.

## Transition

1. Extend `policy-exception-schema`, `policy-rule-override-schema` (`allow_inline_directives`), top-level `exception_files`, `stage-report-schema` (`suppression`, `relaxed_from`, `summary.suppressed`), and `defaults.yaml` (`default_allow_inline_directives`, `stale_suppression_mode`, `expired_exception_mode`).
2. Implement pure `src/norma/suppress.clj` for scoped overlay application, deterministic `--as-of` expiry, stale detection, and conditional line-leading `extract-directives` guardrails.
3. Propagate resolved exceptions and broad/scoped/inline classification into `src/norma/resolve/project.clj` and `src/norma/resolve/capability.clj`, wire overlay execution in `src/norma/shell/runner.clj`, emit SARIF `result.suppressions` in `src/norma/report.clj`, and plumb `--as-of` across `src/norma/cli.clj`.
4. Add unit, resolver, determinism, and CLI tests covering G6.
