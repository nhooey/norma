(ns norma.schema
  "Authoritative closed Malli schemas for all eight canonical norma artifacts.

  Defines uniform `snake_case` external keys for `defs`, `check-fragments`,
  `norma-policy`, `capability-snapshot`, `check-plan`, `effective-enforcement`,
  `stage-report`, and `config`, while remaining 100% skill-agnostic (carrying
  only opaque optional `provenance_ref` and `traces_to` references)."
  (:require
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Shared reusable definitions (`:norma.defs/*`)
;; ---------------------------------------------------------------------------

(def legacy-enforcement-mode->canonical
  "1-cascade deprecation shim mapping legacy enforcement modes to canonical modes."
  {"error" "block"
   "warn" "remind"
   "advisory" "review"})

(def canonical-enforcement-modes
  "Canonical enforcement mode values."
  #{"off" "remind" "review" "block"})

(defn canonicalize-enforcement-mode
  "Normalize an enforcement mode onto the canonical `{off, remind, review, block}` enum."
  [mode]
  (get legacy-enforcement-mode->canonical mode mode))

(defn blocking-enforcement-mode?
  "Return true when `mode` (canonical or legacy) represents blocking enforcement (`block` / `error`)."
  [mode]
  (= "block" (canonicalize-enforcement-mode mode)))

(def defs-registry
  "Shared closed primitive, enum, and composite Malli definitions exported as `defs`."
  {:norma.defs/schema_version
   [:enum "1.0"]

   :norma.defs/non_empty_string
   [:string {:min 1}]

   :norma.defs/alias_key
   [:re {:error/message "must be a lowercase alias matching [a-z][a-z0-9_-]*"}
    #"^[a-z][a-z0-9_-]*$"]

   :norma.defs/rule_id
   [:re {:error/message "must be a rule identifier matching [a-z][a-z0-9._:/-]*"}
    #"^[a-z][a-z0-9._:/-]*$"]

   :norma.defs/canonical_tool_id
   [:re {:error/message "must be a canonical agent-harness-specs tool ID matching tool.[a-z][a-z0-9_.-]*"}
    #"^tool\.[a-z][a-z0-9_.-]*$"]

   :norma.defs/modality
   [:enum "deterministic" "hybrid" "inferential" "human_gate"]

   :norma.defs/determinism
   [:enum "deterministic" "bounded_nondeterministic" "probabilistic"]

   :norma.defs/cost_class
   [:enum "instant" "fast" "medium" "slow"]

   :norma.defs/scope
   [:enum "file" "changed_files" "package" "repo"]

   :norma.defs/autofix
   [:enum "safe" "unsafe" "none"]

   :norma.defs/canonical_enforcement_mode
   [:enum "off" "remind" "review" "block"]

   :norma.defs/enforcement_mode
   [:enum "off" "remind" "review" "block" "error" "warn" "advisory"]

   :norma.defs/wiring_status
   [:enum "verified" "unverified" "missing"]

   :norma.defs/fail_policy
   [:enum "fail_open" "fail_closed"]

   :norma.defs/enforcement_strength
   [:enum "deterministic" "bypassable_deterministic" "hybrid" "inferential" "human_gate"]

   :norma.defs/enforcement_bucket
   [:enum "in_loop" "local_vcs" "nix_check" "forge_gate" "periodic"]

   :norma.defs/verification_status
   [:enum "verified" "partial" "unverified" "unsupported"]

   :norma.defs/severity
   [:enum "critical" "high" "medium" "low" "info"]

   :norma.defs/finding_severity
   [:enum "error" "warning" "advisory" "info"]

   :norma.defs/on_capability_gap
   [:enum "fail" "fallback_downstream" "fallback_sibling_surface"
    "degrade_to_advisory" "degrade_to_prose_with_exception"]

   :norma.defs/security_on_capability_gap
   [:enum "fail" "fallback_downstream" "degrade_to_prose_with_exception"]

   :norma.defs/failure_policy
   [:enum "block" "block_with_override" "warn" "advisory"]

   :norma.defs/config_format
   [:enum "yaml" "toml" "edn" "json" "rc"]

   :norma.defs/traces_to
   [:or
    [:ref :norma.defs/non_empty_string]
    [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]

   :norma.defs/capability_gap
   [:map {:closed true}
    ["code" [:ref :norma.defs/non_empty_string]]
    ["severity" [:ref :norma.defs/severity]]
    ["message" [:ref :norma.defs/non_empty_string]]
    ["stage" {:optional true} [:ref :norma.defs/alias_key]]
    ["mitigation" {:optional true} [:ref :norma.defs/non_empty_string]]]

   :norma.defs/default_placement
   [:map {:closed true}
    ["stages" {:optional true} [:vector {:min 1} [:ref :norma.defs/alias_key]]]
    ["mode" {:optional true} [:ref :norma.defs/enforcement_mode]]
    ["max_vetoes" {:optional true} [:int {:min 1}]]
    ["on_capability_gap" {:optional true} [:ref :norma.defs/on_capability_gap]]]

   :norma.defs/verdict_schema
   [:map {:closed true}
    ["allowed_verdicts" [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]
    ["require_rationale" {:optional true} :boolean]
    ["require_evidence_refs" {:optional true} :boolean]]

   :norma.defs/consensus_policy
   [:map {:closed true}
    ["min_judges" [:int {:min 1}]]
    ["quorum" [:int {:min 1}]]]

   :norma.defs/baseline_state
   [:enum "new" "unchanged" "updated" "absent"]

   :norma.defs/ratchet_mode
   [:enum "none" "fail_on_new" "fail_on_increase"]

   :norma.defs/metric_threshold
   [:map {:closed true}
    [">" {:optional true} number?]
    [">=" {:optional true} number?]
    ["delta_>" {:optional true} number?]
    ["delta_>=" {:optional true} number?]]

   :norma.defs/hybrid_trigger
   [:map {:closed true}
    ["path_globs" {:optional true} [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]
    ["ast_grep" {:optional true}
     [:map {:closed true}
      ["language" [:ref :norma.defs/non_empty_string]]
      ["pattern" [:ref :norma.defs/non_empty_string]]]]
    ["from_rules" {:optional true} [:vector {:min 1} [:ref :norma.defs/rule_id]]]
    ["min_severity" {:optional true} [:ref :norma.defs/finding_severity]]
    ["baseline_states" {:optional true} [:vector {:min 1} [:ref :norma.defs/baseline_state]]]
    ["metric_thresholds" {:optional true}
     [:map-of [:ref :norma.defs/non_empty_string] [:ref :norma.defs/metric_threshold]]]]

   :norma.defs/holdout_attestation
   [:map {:closed true}
    ["expected_issuer" [:ref :norma.defs/non_empty_string]]
    ["max_age_hours" {:optional true} [:int {:min 1}]]
    ["required_pass_rate" {:optional true} [:double {:min 0.0 :max 1.0}]]]

   :norma.defs/approval_criteria
   [:map {:closed true}
    ["min_approvals" [:int {:min 1}]]
    ["required_roles" {:optional true} [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]
    ["require_rationale" {:optional true} :boolean]
    ["failure_policy" {:optional true} [:ref :norma.defs/failure_policy]]]})

;; ---------------------------------------------------------------------------
;; Closed built-in tool fragment schemas (`check-fragments` deterministic target validation)
;; ---------------------------------------------------------------------------

(def builtin-tool-fragment-schemas
  "Closed Malli schemas for built-in deterministic target `fragment` payloads.

  Custom declarative tools outside this map are validated as open data maps."
  {"clj-kondo"
   [:map {:closed true}
    ["linters" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] :any]]
    ["config" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] :any]]]

   "rumdl"
   [:map {:closed true}
    ["enable" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["disable" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["config" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] :any]]]

   "ast-grep"
   [:map {:closed true}
    ["language" [:ref :norma.defs/non_empty_string]]
    ["rule" [:map-of [:ref :norma.defs/non_empty_string] :any]]
    ["message" [:ref :norma.defs/non_empty_string]]
    ["severity" {:optional true} [:enum "error" "warning" "info" "hint"]]
    ["fix" {:optional true} [:ref :norma.defs/non_empty_string]]
    ["note" {:optional true} [:ref :norma.defs/non_empty_string]]
    ["files" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["ignores" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]]

   "ruff"
   [:map {:closed true}
    ["select" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["ignore" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["extend_select" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["per_file_ignores" {:optional true}
     [:map-of [:ref :norma.defs/non_empty_string] [:vector [:ref :norma.defs/non_empty_string]]]]
    ["options" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] :any]]]

   "golangci-lint"
   [:map {:closed true}
    ["default" {:optional true} [:enum "standard" "all" "none" "fast"]]
    ["enable" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["disable" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["settings" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] :any]]
    ["exclusions" {:optional true}
     [:map {:closed true}
      ["presets" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
      ["rules" {:optional true} [:vector [:map-of [:ref :norma.defs/non_empty_string] :any]]]]]
    ["formatters" {:optional true}
     [:map {:closed true}
      ["enable" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
      ["settings" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] :any]]]]]

   "clippy"
   [:map {:closed true}
    ["lints" {:optional true}
     [:map-of [:ref :norma.defs/non_empty_string]
      [:or
       [:enum "allow" "warn" "deny" "forbid"]
       [:map {:closed true}
        ["level" [:enum "allow" "warn" "deny" "forbid"]]
        ["priority" {:optional true} :int]]]]]
    ["config" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] :any]]]

   "shellcheck"
   [:map {:closed true}
    ["enable" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["disable" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["severity" {:optional true} [:enum "error" "warning" "info" "style"]]
    ["dialect" {:optional true} [:enum "sh" "bash" "dash" "ksh"]]
    ["external_sources" {:optional true} :boolean]
    ["source_path" {:optional true} [:ref :norma.defs/non_empty_string]]]

   "statix"
   [:map {:closed true}
    ["disabled" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["ignore" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]]

   "command-guard"
   [:map {:closed true}
    ["parser" [:enum "shell_ast"]]
    ["action" {:optional true} [:enum "deny" "warn" "allow"]]
    ["match" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] :any]]
    ["deny_commands" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["deny_patterns" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["allow_commands" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
    ["message" [:ref :norma.defs/non_empty_string]]]

   "rubric-bundle"
   [:map {:closed true}
    ["rubric" [:ref :norma.defs/non_empty_string]]
    ["verdict_schema" {:optional true} [:ref :norma.defs/verdict_schema]]]})

;; ---------------------------------------------------------------------------
;; 1. check-fragments
;; ---------------------------------------------------------------------------

(def ^:private common-check-fields
  [["rule_id" [:ref :norma.defs/rule_id]]
   ["tool" [:ref :norma.defs/alias_key]]
   ["determinism" [:ref :norma.defs/determinism]]
   ["sandbox_safe" :boolean]
   ["cost_class" [:ref :norma.defs/cost_class]]
   ["scope" [:ref :norma.defs/scope]]
   ["supports_scopes" {:optional true} [:vector {:min 1} [:ref :norma.defs/scope]]]
   ["canonical_tools" {:optional true} [:vector {:min 1} [:ref :norma.defs/canonical_tool_id]]]
   ["autofix" {:optional true} [:ref :norma.defs/autofix]]
   ["tags" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
   ["default_placement" {:optional true} [:ref :norma.defs/default_placement]]
   ["description" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]])

(def ^:private deterministic-check-schema
  (into [:map {:closed true}
         ["modality" [:= "deterministic"]]
         ["kind" [:enum "linter_rule" "ast_pattern" "command_guard" "custom"]]
         ["fragment" [:map-of [:ref :norma.defs/non_empty_string] :any]]]
        common-check-fields))

(def ^:private hybrid-delegate-schema
  [:map {:closed true}
   ["kind" [:enum "prompt_judge" "agent_reviewer" "holdout_scenario" "human_approval"]]
   ["rubric" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["verdict_schema" {:optional true} [:ref :norma.defs/verdict_schema]]
   ["failure_policy" [:ref :norma.defs/failure_policy]]
   ["consensus" {:optional true} [:ref :norma.defs/consensus_policy]]
   ["token_budget" {:optional true} [:int {:min 256}]]
   ["holdout_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["attestation" {:optional true} [:ref :norma.defs/holdout_attestation]]
   ["approval_criteria" {:optional true} [:ref :norma.defs/approval_criteria]]])

(def ^:private hybrid-check-schema
  (into [:map {:closed true}
         ["modality" [:= "hybrid"]]
         ["kind" [:enum "hybrid_trigger"]]
         ["trigger" [:ref :norma.defs/hybrid_trigger]]
         ["delegate" hybrid-delegate-schema]]
        common-check-fields))

(def ^:private inferential-check-schema
  (into [:map {:closed true}
         ["modality" [:= "inferential"]]
         ["kind" [:enum "prompt_judge" "agent_reviewer" "holdout_scenario"]]
         ["rubric" {:optional true} [:ref :norma.defs/non_empty_string]]
         ["verdict_schema" {:optional true} [:ref :norma.defs/verdict_schema]]
         ["failure_policy" [:ref :norma.defs/failure_policy]]
         ["consensus" {:optional true} [:ref :norma.defs/consensus_policy]]
         ["token_budget" {:optional true} [:int {:min 256}]]
         ["holdout_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
         ["attestation" {:optional true} [:ref :norma.defs/holdout_attestation]]]
        common-check-fields))

(def ^:private human-gate-check-schema
  (into [:map {:closed true}
         ["modality" [:= "human_gate"]]
         ["kind" [:enum "human_approval"]]
         ["approval_criteria" [:ref :norma.defs/approval_criteria]]]
        common-check-fields))

(def ^:private check-entry-schema
  [:multi {:dispatch #(get % "modality")}
   ["deterministic" deterministic-check-schema]
   ["hybrid" hybrid-check-schema]
   ["inferential" inferential-check-schema]
   ["human_gate" human-gate-check-schema]])

(def check-fragments-schema
  "Closed Malli schema for `check-fragments` catalogs."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["catalog_id" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]
   ["checks" [:vector check-entry-schema]]])

;; ---------------------------------------------------------------------------
;; 2. norma-policy
;; ---------------------------------------------------------------------------

(def ^:private policy-catalog-ref-schema
  [:map {:closed true}
   ["id" {:optional true} [:ref :norma.defs/alias_key]]
   ["path" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["ref" {:optional true} [:ref :norma.defs/non_empty_string]]])

(def ^:private policy-stage-override-schema
  [:map {:closed true}
   ["mode" {:optional true} [:ref :norma.defs/enforcement_mode]]
   ["max_vetoes" {:optional true} [:int {:min 1}]]
   ["timeout_ms" {:optional true} [:int {:min 100}]]
   ["autofix" {:optional true} [:ref :norma.defs/autofix]]
   ["fail_policy" {:optional true} [:ref :norma.defs/fail_policy]]
   ["wiring_required" {:optional true} :boolean]
   ["baseline" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["ratchet" {:optional true} [:ref :norma.defs/ratchet_mode]]
   ["fail_on_stale_baseline" {:optional true} :boolean]])

(def ^:private policy-rule-override-schema
  [:map {:closed true}
   ["mode" {:optional true} [:ref :norma.defs/enforcement_mode]]
   ["stages" {:optional true} [:vector {:min 1} [:ref :norma.defs/alias_key]]]
   ["autofix" {:optional true} [:ref :norma.defs/autofix]]
   ["on_capability_gap" {:optional true} [:ref :norma.defs/on_capability_gap]]
   ["max_vetoes" {:optional true} [:int {:min 1}]]
   ["failure_policy" {:optional true} [:ref :norma.defs/failure_policy]]
   ["ratchet" {:optional true} [:ref :norma.defs/ratchet_mode]]
   ["allow_inline_directives" {:optional true} :boolean]])

(def ^:private policy-exception-lines-schema
  [:map {:closed true}
   ["start" [:int {:min 1}]]
   ["end" [:int {:min 1}]]])

(def ^:private policy-exception-schema
  [:map {:closed true}
   ["id" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["rule_id" [:ref :norma.defs/rule_id]]
   ["action" {:optional true} [:enum "relax" "suppress"]]
   ["target_mode" {:optional true} [:enum "remind" "review" "warn" "advisory"]]
   ["paths" {:optional true} [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]
   ["lines" {:optional true} policy-exception-lines-schema]
   ["fingerprint" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["reason" [:ref :norma.defs/non_empty_string]]
   ["audit_reason" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["mitigation" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["approved_by" [:ref :norma.defs/non_empty_string]]
   ["expires_at" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["scope" {:optional true} [:ref :norma.defs/scope]]])

(def ^:private policy-custom-target-schema
  [:map {:closed true}
   ["modality" [:ref :norma.defs/modality]]
   ["config_format" [:ref :norma.defs/config_format]]
   ["config_file" [:ref :norma.defs/non_empty_string]]
   ["shared_build_cache" {:optional true} :boolean]
   ["sandbox_safe" {:optional true} :boolean]
   ["supports_root_projection" {:optional true} :boolean]
   ["default_stages" [:vector {:min 1} [:ref :norma.defs/alias_key]]]])

(def ^:private external-enforcer-schema
  [:map {:closed true}
   ["target_kind" [:enum "harness" "git_runner" "forge"]]
   ["stages" [:vector {:min 1} [:ref :norma.defs/alias_key]]]
   ["match_commands" [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]
   ["tools" {:optional true} [:vector [:ref :norma.defs/alias_key]]]
   ["rules" {:optional true} [:vector [:ref :norma.defs/rule_id]]]])

(def norma-policy-schema
  "Closed Malli schema for `norma.yaml` policy documents."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]
   ["catalogs" {:optional true} [:vector policy-catalog-ref-schema]]
   ["targets" {:optional true}
    [:map {:closed true}
     ["harnesses" {:optional true} [:vector [:ref :norma.defs/alias_key]]]
     ["forge" {:optional true} [:ref :norma.defs/alias_key]]
     ["git_runner" {:optional true} [:ref :norma.defs/alias_key]]
     ["custom_targets" {:optional true}
      [:map-of [:ref :norma.defs/alias_key] policy-custom-target-schema]]]]
   ["defaults" {:optional true}
    [:map {:closed true}
     ["mode" {:optional true} [:ref :norma.defs/enforcement_mode]]
     ["autofix" {:optional true} [:ref :norma.defs/autofix]]
     ["on_capability_gap" {:optional true} [:ref :norma.defs/on_capability_gap]]
     ["security_on_capability_gap" {:optional true} [:ref :norma.defs/security_on_capability_gap]]
     ["root_projection" {:optional true} [:enum "none" "extend" "sync"]]
     ["shared_build_cache_policy" {:optional true} [:enum "warn" "error" "collapse"]]]]
   ["stages" {:optional true} [:map-of [:ref :norma.defs/alias_key] policy-stage-override-schema]]
   ["rules" {:optional true} [:map-of [:ref :norma.defs/rule_id] policy-rule-override-schema]]
   ["exceptions" {:optional true} [:vector policy-exception-schema]]
   ["exception_files" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
   ["external_enforcers" {:optional true} [:map-of [:ref :norma.defs/alias_key] external-enforcer-schema]]])

;; ---------------------------------------------------------------------------
;; 3. capability-snapshot
;; ---------------------------------------------------------------------------

(def capability-snapshot-schema
  "Closed Malli schema for harness, forge, and Git-runner capability snapshots."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["snapshot_kind" [:enum "harness" "forge" "git_runner"]]
   ["subject_id" [:ref :norma.defs/alias_key]]
   ["display_name" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["tier" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["verification_status" [:ref :norma.defs/verification_status]]
   ["fail_policy" {:optional true} [:ref :norma.defs/fail_policy]]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]
   ["capabilities" [:map-of [:ref :norma.defs/non_empty_string] :any]]
   ["bypass_surfaces" {:optional true} [:vector [:ref :norma.defs/non_empty_string]]]
   ["gaps" {:optional true} [:vector [:ref :norma.defs/capability_gap]]]])

;; ---------------------------------------------------------------------------
;; 4. check-plan
;; ---------------------------------------------------------------------------

(def ^:private planned-tool-schema
  [:map {:closed true}
   ["config_file" [:ref :norma.defs/non_empty_string]]
   ["config_format" [:ref :norma.defs/config_format]]
   ["rules" [:vector [:ref :norma.defs/rule_id]]]
   ["rule_modes" {:optional true} [:map-of [:ref :norma.defs/rule_id] [:ref :norma.defs/enforcement_mode]]]
   ["autofix" [:ref :norma.defs/autofix]]
   ["shared_build_cache" :boolean]])

(def ^:private planned-stage-schema
  [:map {:closed true}
   ["enforcement_bucket" [:ref :norma.defs/enforcement_bucket]]
   ["timeout_ms" [:int {:min 100}]]
   ["fail_policy" [:ref :norma.defs/fail_policy]]
   ["max_vetoes" {:optional true} [:int {:min 1}]]
   ["baseline" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["ratchet" {:optional true} [:ref :norma.defs/ratchet_mode]]
   ["fail_on_stale_baseline" {:optional true} :boolean]
   ["tools" [:map-of [:ref :norma.defs/alias_key] planned-tool-schema]]])

(def ^:private root-projection-schema
  [:map {:closed true}
   ["tool" [:ref :norma.defs/alias_key]]
   ["target_path" [:ref :norma.defs/non_empty_string]]
   ["strategy" [:enum "extend" "sync"]]
   ["source_config" [:ref :norma.defs/non_empty_string]]])

(def ^:private fallback-transition-schema
  [:map {:closed true}
   ["rule_id" [:ref :norma.defs/rule_id]]
   ["from_stage" [:ref :norma.defs/alias_key]]
   ["to_stage" {:optional true} [:ref :norma.defs/alias_key]]
   ["action" [:ref :norma.defs/on_capability_gap]]
   ["reason" [:ref :norma.defs/non_empty_string]]])

(def ^:private plan-diagnostic-schema
  [:map {:closed true}
   ["code" [:ref :norma.defs/non_empty_string]]
   ["severity" [:ref :norma.defs/finding_severity]]
   ["message" [:ref :norma.defs/non_empty_string]]
   ["rule_id" {:optional true} [:ref :norma.defs/rule_id]]
   ["stage" {:optional true} [:ref :norma.defs/alias_key]]])

(def check-plan-schema
  "Closed Malli schema for resolved `check-plan` artifacts."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["policy_digest" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]
   ["stages" [:map-of [:ref :norma.defs/alias_key] planned-stage-schema]]
   ["root_projections" {:optional true} [:vector root-projection-schema]]
   ["fallbacks" {:optional true} [:vector fallback-transition-schema]]
   ["diagnostics" {:optional true} [:vector plan-diagnostic-schema]]
   ["exceptions" {:optional true} [:vector policy-exception-schema]]])

;; ---------------------------------------------------------------------------
;; 5. effective-enforcement
;; ---------------------------------------------------------------------------

(def ^:private bucket-enforcement-entry-schema
  [:map {:closed true}
   ["rule_id" [:ref :norma.defs/rule_id]]
   ["stage" [:ref :norma.defs/alias_key]]
   ["tool" [:ref :norma.defs/alias_key]]
   ["mode" [:ref :norma.defs/enforcement_mode]]
   ["kind" {:optional true} [:enum "fail" "review" "informational"]]
   ["wiring_status" [:ref :norma.defs/wiring_status]]
   ["fail_policy" [:ref :norma.defs/fail_policy]]
   ["enforcement_strength" [:ref :norma.defs/enforcement_strength]]
   ["capability_gaps" [:vector [:ref :norma.defs/capability_gap]]]
   ["bypass_surfaces" [:vector [:ref :norma.defs/non_empty_string]]]])

(def ^:private target-enforcement-buckets-schema
  [:map {:closed true}
   ["in_loop" [:vector bucket-enforcement-entry-schema]]
   ["local_vcs" [:vector bucket-enforcement-entry-schema]]
   ["nix_check" [:vector bucket-enforcement-entry-schema]]
   ["forge_gate" [:vector bucket-enforcement-entry-schema]]
   ["periodic" [:vector bucket-enforcement-entry-schema]]])

(def ^:private rule-summary-entry-schema
  [:map {:closed true}
   ["highest_strength" [:ref :norma.defs/enforcement_strength]]
   ["enforced_buckets" [:vector [:ref :norma.defs/enforcement_bucket]]]
   ["advisory_buckets" [:vector [:ref :norma.defs/enforcement_bucket]]]
   ["wiring_status" [:ref :norma.defs/wiring_status]]
   ["fail_policy" [:ref :norma.defs/fail_policy]]
   ["has_non_bypassable_anchor" :boolean]
   ["capability_gaps" [:vector [:ref :norma.defs/capability_gap]]]
   ["bypass_surfaces" [:vector [:ref :norma.defs/non_empty_string]]]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]])

(def effective-enforcement-schema
  "Closed Malli schema for objective `effective-enforcement` facts."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]
   ["targets" [:map-of [:ref :norma.defs/alias_key] target-enforcement-buckets-schema]]
   ["rule_summary" [:map-of [:ref :norma.defs/rule_id] rule-summary-entry-schema]]
   ["capability_gaps" [:vector [:ref :norma.defs/capability_gap]]]
   ["bypass_surfaces" [:vector [:ref :norma.defs/non_empty_string]]]])

;; ---------------------------------------------------------------------------
;; 6. stage-report
;; ---------------------------------------------------------------------------

(def ^:private report-summary-schema
  [:map {:closed true}
   ["total" [:int {:min 0}]]
   ["errors" [:int {:min 0}]]
   ["warnings" [:int {:min 0}]]
   ["advisory" [:int {:min 0}]]
   ["fixed" [:int {:min 0}]]
   ["skipped" [:int {:min 0}]]
   ["resolved" {:optional true} [:int {:min 0}]]
   ["suppressed" {:optional true} [:int {:min 0}]]])

(def ^:private finding-suppression-schema
  [:map {:closed true}
   ["kind" [:enum "inSource" "external"]]
   ["status" [:enum "accepted" "underReview" "rejected"]]
   ["justification" [:ref :norma.defs/non_empty_string]]
   ["exception_id" {:optional true} [:ref :norma.defs/non_empty_string]]])

(def ^:private report-finding-schema
  [:map {:closed true}
   ["rule_id" [:ref :norma.defs/rule_id]]
   ["tool" [:ref :norma.defs/alias_key]]
   ["severity" [:ref :norma.defs/finding_severity]]
   ["kind" {:optional true} [:enum "fail" "review" "informational"]]
   ["message" [:ref :norma.defs/non_empty_string]]
   ["enforcement_strength" [:ref :norma.defs/enforcement_strength]]
   ["path" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["line" {:optional true} [:int {:min 1}]]
   ["column" {:optional true} [:int {:min 1}]]
   ["end_line" {:optional true} [:int {:min 1}]]
   ["end_column" {:optional true} [:int {:min 1}]]
   ["autofix_applied" {:optional true} :boolean]
   ["partial_fingerprints" {:optional true}
    [:map-of [:ref :norma.defs/non_empty_string] [:ref :norma.defs/non_empty_string]]]
   ["fingerprint" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["baseline_state" {:optional true} [:ref :norma.defs/baseline_state]]
   ["relaxed_from" {:optional true} [:ref :norma.defs/finding_severity]]
   ["suppression" {:optional true} finding-suppression-schema]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]])

(def stage-report-schema
  "Closed Malli schema for `stage-report` execution IR."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["stage" [:ref :norma.defs/alias_key]]
   ["status" [:enum "pass" "fail" "warn" "error" "skipped"]]
   ["wiring_status" [:ref :norma.defs/wiring_status]]
   ["fail_policy" [:ref :norma.defs/fail_policy]]
   ["duration_ms" [:int {:min 0}]]
   ["summary" report-summary-schema]
   ["findings" [:vector report-finding-schema]]
   ["metrics" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] number?]]
   ["metric_deltas" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] number?]]
   ["provenance_ref" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["traces_to" {:optional true} [:ref :norma.defs/traces_to]]])

;; ---------------------------------------------------------------------------
;; 7. config (1:1 with resources/norma/defaults.yaml)
;; ---------------------------------------------------------------------------

(def config-schema
  "Closed Malli schema for resolved `norma` configuration matching `resources/norma/defaults.yaml`."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["output"
    [:map {:closed true}
     ["dir" [:ref :norma.defs/non_empty_string]]
     ["format" [:enum "yaml" "json"]]
     ["report_format" [:enum "human" "yaml" "json" "sarif" "markdown-comment"]]
     ["root_projection" [:enum "none" "extend" "sync"]]]]
   ["policy"
    [:map {:closed true}
     ["default_enforcement_mode" [:ref :norma.defs/enforcement_mode]]
     ["default_wiring_status" [:ref :norma.defs/wiring_status]]
     ["default_fail_policy" [:ref :norma.defs/fail_policy]]
     ["default_on_capability_gap" [:ref :norma.defs/on_capability_gap]]
     ["security_on_capability_gap" [:ref :norma.defs/security_on_capability_gap]]
     ["require_non_bypassable_security_anchor" :boolean]
     ["shared_build_cache_policy" [:enum "warn" "error" "collapse"]]
     ["default_autofix" [:ref :norma.defs/autofix]]
     ["default_scope" [:ref :norma.defs/scope]]
     ["default_cost_class" [:ref :norma.defs/cost_class]]
     ["default_allow_inline_directives" :boolean]
     ["stale_suppression_mode" [:ref :norma.defs/enforcement_mode]]
     ["expired_exception_mode" [:ref :norma.defs/enforcement_mode]]]]
   ["limits"
    [:map {:closed true}
     ["max_input_bytes" [:int {:min 1024}]]
     ["default_stage_timeout_ms" [:int {:min 100}]]
     ["hook_stage_timeout_ms" [:int {:min 100}]]
     ["default_turn_end_max_vetoes" [:int {:min 1}]]
     ["max_turn_end_max_vetoes" [:int {:min 1}]]
     ["max_fallback_hops" [:int {:min 1}]]
     ["max_autofix_lock_wait_ms" [:int {:min 100}]]
     ["max_parallel_tools" [:int {:min 1}]]
     ["default_inferential_token_budget" [:int {:min 256}]]
     ["max_hook_context_chars" [:int {:min 128}]]
     ["max_evidence_findings" [:int {:min 1}]]]]
   ["fallback_ladders"
    [:map {:closed true}
     ["capability_layers" [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]
     ["stage_downstream" [:vector {:min 1} [:ref :norma.defs/alias_key]]]
     ["security_anchors" [:vector {:min 1} [:ref :norma.defs/alias_key]]]]]
   ["compatibility"
    [:map {:closed true}
     ["cost_order" [:vector {:min 1} [:ref :norma.defs/cost_class]]]
     ["scope_order" [:vector {:min 1} [:ref :norma.defs/scope]]]
     ["modalities"
      [:map-of {:min 1} [:ref :norma.defs/alias_key]
       [:map {:closed true}
        ["default_determinism" [:ref :norma.defs/determinism]]
        ["allowed_determinism" [:vector {:min 1} [:ref :norma.defs/determinism]]]
        ["sandbox_safe_allowed" :boolean]
        ["default_enforcement_strength" [:ref :norma.defs/enforcement_strength]]
        ["fail_open_enforcement_strength" [:ref :norma.defs/enforcement_strength]]]]]]]
   ["stages"
    [:map-of {:min 1} [:ref :norma.defs/alias_key]
     [:map {:closed true}
      ["layer" [:ref :norma.defs/non_empty_string]]
      ["enforcement_bucket" [:ref :norma.defs/enforcement_bucket]]
      ["sandbox_required" :boolean]
      ["max_cost_class" [:ref :norma.defs/cost_class]]
      ["allowed_modalities" [:vector {:min 1} [:ref :norma.defs/alias_key]]]
      ["allowed_determinism" [:vector {:min 1} [:ref :norma.defs/determinism]]]
      ["allowed_scopes" [:vector {:min 1} [:ref :norma.defs/scope]]]
      ["default_fail_policy" [:ref :norma.defs/fail_policy]]
      ["non_bypassable" :boolean]
      ["requires_max_vetoes" :boolean]
      ["timeout_ms" [:int {:min 100}]]]]]
   ["targets"
    [:map-of {:min 0} [:ref :norma.defs/alias_key]
     [:map {:closed true}
      ["modality" [:ref :norma.defs/alias_key]]
      ["config_format" [:ref :norma.defs/config_format]]
      ["config_file" [:ref :norma.defs/non_empty_string]]
      ["shared_build_cache" :boolean]
      ["sandbox_safe" :boolean]
      ["supports_root_projection" :boolean]
      ["default_stages" [:vector {:min 1} [:ref :norma.defs/alias_key]]]]]]
   ["external_enforcers"
    [:map-of {:min 0} [:ref :norma.defs/alias_key] external-enforcer-schema]]])

;; ---------------------------------------------------------------------------
;; 8. baseline (compact offline ratchet snapshot `.norma/baseline.yaml`)
;; ---------------------------------------------------------------------------

(def ^:private baseline-finding-schema
  [:map {:closed true}
   ["fingerprint" [:ref :norma.defs/non_empty_string]]
   ["rule_id" [:ref :norma.defs/rule_id]]
   ["tool" [:ref :norma.defs/alias_key]]
   ["path" {:optional true} [:ref :norma.defs/non_empty_string]]
   ["severity" [:ref :norma.defs/finding_severity]]])

(def baseline-schema
  "Closed Malli schema for compact offline `.norma/baseline.yaml` ratchet snapshots."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["findings" [:vector baseline-finding-schema]]
   ["metrics" {:optional true} [:map-of [:ref :norma.defs/non_empty_string] number?]]])

;; ---------------------------------------------------------------------------
;; 9. runners-config (trusted `$XDG_CONFIG_HOME/norma/runners.yaml`)
;; ---------------------------------------------------------------------------

(def ^:private trusted-runner-entry-schema
  [:or
   [:vector {:min 1} [:ref :norma.defs/non_empty_string]]
   [:map {:closed true}
    ["argv" [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]]])

(def ^:private trusted-sarif-tool-entry-schema
  [:map {:closed true}
   ["argv" [:vector {:min 1} [:ref :norma.defs/non_empty_string]]]
   ["protocol" {:optional true} [:enum "sarif-2.1.0"]]
   ["input" {:optional true} [:enum "stdin_json" "cli_args"]]
   ["config_flag" {:optional true} [:ref :norma.defs/non_empty_string]]])

(def runners-config-schema
  "Closed Malli schema for trusted `runners.yaml` external runner and SARIF 2.1.0 tool adapters."
  [:map {:closed true}
   ["runners" {:optional true} [:map-of [:ref :norma.defs/alias_key] trusted-runner-entry-schema]]
   ["tools" {:optional true} [:map-of [:ref :norma.defs/alias_key] trusted-sarif-tool-entry-schema]]])

;; ---------------------------------------------------------------------------
;; 10. telemetry-event (`:norma/TelemetryEvent` metadata-only JSONL record)
;; ---------------------------------------------------------------------------

(def ^:private utc-iso-timestamp-schema
  [:re {:error/message "must be a UTC ISO-8601 timestamp ending in Z"}
   #"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$"])

(def ^:private privacy-safe-repo-id-schema
  [:re {:error/message "must be a privacy-safe repo slug (owner/repo) or sha256:<hex> without local paths"}
   #"^(?:sha256:[0-9a-f]{16,64}|[a-zA-Z0-9][a-zA-Z0-9._-]*(?:/[a-zA-Z0-9._-]+)?)$"])

(def telemetry-event-schema
  "Closed Malli schema for privacy-clean metadata-only `:norma/TelemetryEvent` records."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]
   ["timestamp" utc-iso-timestamp-schema]
   ["rule_id" [:ref :norma.defs/rule_id]]
   ["traces_to" [:vector [:ref :norma.defs/non_empty_string]]]
   ["skill" [:maybe [:ref :norma.defs/non_empty_string]]]
   ["skill_revision" [:maybe [:ref :norma.defs/non_empty_string]]]
   ["tool" [:ref :norma.defs/alias_key]]
   ["layer" [:ref :norma.defs/alias_key]]
   ["harness" [:maybe [:ref :norma.defs/alias_key]]]
   ["model_id" [:maybe [:ref :norma.defs/non_empty_string]]]
   ["check_kind" [:enum "deterministic" "inferential"]]
   ["mode" [:ref :norma.defs/canonical_enforcement_mode]]
   ["baseline_state" [:maybe [:ref :norma.defs/baseline_state]]]
   ["repo_id" privacy-safe-repo-id-schema]])

;; ---------------------------------------------------------------------------
;; 11. defs container schema (for exporting defs.schema.json)
;; ---------------------------------------------------------------------------

(def defs-schema
  "Container schema referencing every shared definition so `defs.schema.json` exports all `$defs`."
  [:map {:closed true}
   ["schema_version" [:ref :norma.defs/schema_version]]])

;; ---------------------------------------------------------------------------
;; Registry and compiled schemas
;; ---------------------------------------------------------------------------

(def artifact-schemas
  "Map of canonical schema names to their Malli definitions."
  {"defs" defs-schema
   "check-fragments" check-fragments-schema
   "norma-policy" norma-policy-schema
   "capability-snapshot" capability-snapshot-schema
   "check-plan" check-plan-schema
   "effective-enforcement" effective-enforcement-schema
   "stage-report" stage-report-schema
   "config" config-schema
   "baseline" baseline-schema
   "runners-config" runners-config-schema
   "telemetry-event" telemetry-event-schema})

(def schema-names
  "Ordered vector of all 11 canonical schema names."
  ["defs"
   "check-fragments"
   "norma-policy"
   "capability-snapshot"
   "check-plan"
   "effective-enforcement"
   "stage-report"
   "config"
   "baseline"
   "runners-config"
   "telemetry-event"])

(def registry
  "Complete Malli registry merging default schemas with `:norma.defs/*` definitions."
  (merge (m/default-schemas) defs-registry))

(def ^:private compiled-schemas
  (into {}
        (map (fn [[k s]]
               [k (m/schema s {:registry registry})]))
        artifact-schemas))

(def ^:private compiled-tool-fragment-schemas
  (into {}
        (map (fn [[tool-name s]]
               [tool-name (m/schema s {:registry registry})]))
        builtin-tool-fragment-schemas))

(defn- normalize-schema-name
  [schema-name]
  (cond
    (string? schema-name) schema-name
    (keyword? schema-name) (name schema-name)
    :else (str schema-name)))

(defn get-schema
  "Return the compiled Malli schema for `schema-name`, or nil if unknown."
  [schema-name]
  (get compiled-schemas (normalize-schema-name schema-name)))

;; ---------------------------------------------------------------------------
;; Validation and structured error conversion
;; ---------------------------------------------------------------------------

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (name k)
    :else (str k)))

(defn- malli-error->result-error
  [{:keys [path in type value] :as err}]
  (let [err-path (mapv key->str (or in path))]
    (cond
      (= :malli.core/extra-key type)
      (result/error :schema/extra-key
                    (str "Unexpected key '" (last err-path) "'")
                    err-path)

      (= :malli.core/missing-key type)
      (result/error :schema/missing-key
                    (str "Missing required key '" (last err-path) "'")
                    err-path)

      :else
      (result/error :schema/invalid-value
                    (str "Invalid value"
                         (when (some? value) (str " '" (pr-str value) "'"))
                         ": " (or (me/error-message err) "schema validation failed"))
                    err-path))))

(defn- validate-builtin-tool-fragments
  [data]
  (let [checks (get data "checks")]
    (vec
     (mapcat
      (fn [idx check]
        (when (= "deterministic" (get check "modality"))
          (let [tool (get check "tool")
                frag (get check "fragment")]
            (when-let [frag-schema (get compiled-tool-fragment-schemas tool)]
              (when-let [expl (m/explain frag-schema frag)]
                (map (fn [e]
                       (let [re (malli-error->result-error e)]
                         (update re :path #(into ["checks" idx "fragment"] %))))
                     (:errors expl)))))))
      (range)
      checks))))

(defn explain
  "Return a raw Malli explanation for `data` against `schema-name`, or nil when valid."
  [schema-name data]
  (when-let [s (get-schema schema-name)]
    (m/explain s data)))

(defn validate
  "Validate `data` against the closed Malli schema named `schema-name`.

  Returns `(result/ok data)` on success or `(result/errors [...])` on failure.
  For `check-fragments`, additionally validates `fragment` payloads against closed
  built-in tool schemas while keeping custom tool fragments open."
  [schema-name data]
  (let [canonical-name (normalize-schema-name schema-name)]
    (if-let [s (get-schema canonical-name)]
      (if-let [expl (m/explain s data)]
        (result/errors (mapv malli-error->result-error (:errors expl)))
        (let [extra-errs (if (= "check-fragments" canonical-name)
                           (validate-builtin-tool-fragments data)
                           [])]
          (if (seq extra-errs)
            (result/errors extra-errs)
            (result/ok data))))
      (result/err :schema/unknown-schema
                  (str "Unknown schema '" canonical-name "'; expected one of: "
                       (str/join ", " schema-names))))))
