(ns norma.resolve
  "Pure-core policy resolution, capability-gap fallback, and enforcement projection engine.

  Evaluates layered `norma.yaml` policies against ingested `check-fragments` catalogs,
  pinned `agent-harness-specs` and forge/Git-runner capability snapshots, and observed
  wiring statuses. Produces one immutable Resolution IR projecting:
  - Explain IR (per-rule decisions, provenance, capability-gap actions, defense-in-depth findings)
  - `check-plan` (conforming to `:norma/CheckPlan`)
  - `effective-enforcement` (conforming to `:norma/EffectiveEnforcement`)
  - Per-`(stage, tool)` rule buckets for staged tool composers
  - Optional IDE/LSP `root_projection` configs"
  (:refer-clojure :exclude [resolve])
  (:require
   [clojure.string :as str]
   [norma.capabilities :as caps]
   [norma.defaults :as defaults]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Pure data tables & constants
;; ---------------------------------------------------------------------------

(def ^:private shipped-defaults-delay
  (delay (defaults/load-shipped-defaults)))

(def ^:private all-enforcement-buckets
  ["in_loop" "local_vcs" "nix_check" "forge_gate" "periodic"])

(def ^:private strength-rank
  {"deterministic" 0
   "bypassable_deterministic" 1
   "hybrid" 2
   "inferential" 3
   "human_gate" 4})

(def ^:private wiring-rank
  {"verified" 0
   "unverified" 1
   "missing" 2})

(def ^:private fail-policy-rank
  {"fail_closed" 0
   "fail_open" 1})

(def ^:private security-tags
  #{"security" "safety"})

(def ^:private allowed-security-gap-strategies
  #{"fail" "fallback_downstream" "degrade_to_prose_with_exception"})

(def ^:private stage->harness-event
  {"pre-tool" "tool.before_execute"
   "post-edit" "tool.after_execute"
   "turn-end" "turn.before_stop"})

(def ^:private stage->target-kind
  {"os-sandbox" :harness
   "pre-tool" :harness
   "post-edit" :harness
   "turn-end" :harness
   "pre-commit" :git_runner
   "pre-push" :git_runner
   "nix-check" :forge
   "pr-check" :forge
   "merge-gate" :forge
   "periodic" :forge})

(def ^:private ahs-layer->stages
  {"os_sandbox" ["os-sandbox"]
   "harness_permission" ["pre-tool"]
   "harness_hook" ["pre-tool" "post-edit" "turn-end"]
   "git_hook" ["pre-commit" "pre-push"]
   "build_check" ["nix-check"]
   "forge_policy" ["pr-check" "merge-gate" "periodic"]
   "skill_prose" []})

(def ^:private sibling-stage-groups
  {"pre-tool" ["post-edit" "turn-end"]
   "post-edit" ["pre-tool" "turn-end"]
   "turn-end" ["post-edit" "pre-tool"]
   "pre-commit" ["pre-push"]
   "pre-push" ["pre-commit"]
   "pr-check" ["merge-gate" "periodic"]
   "merge-gate" ["pr-check" "periodic"]
   "periodic" ["pr-check"]})

(def ^:private policy-layer-rank
  (into {} (map-indexed (fn [idx l] [l idx]) defaults/layer-order)))

(def ^:private root-projection-stage-priority
  ["post-edit" "pre-commit" "nix-check" "pre-push" "pr-check" "merge-gate" "turn-end" "pre-tool" "periodic"])

;; ---------------------------------------------------------------------------
;; Small pure utilities
;; ---------------------------------------------------------------------------

(defn- non-blank-string?
  [x]
  (and (string? x) (not (str/blank? x))))

(defn- index-of-vec
  [v item]
  (let [n (count v)]
    (loop [i 0]
      (cond
        (>= i n) nil
        (= (nth v i) item) i
        :else (recur (inc i))))))

(defn- security-or-safety-rule?
  [rule]
  (boolean (some security-tags (get rule "tags"))))

(defn- resolve-config
  [input]
  (if-let [cfg (:config input)]
    (result/ok cfg)
    @shipped-defaults-delay))

(defn- normalize-checks
  [input]
  (cond
    (sequential? (:checks input))
    (result/ok (vec (:checks input)))

    (and (map? (:catalog input)) (sequential? (get-in input [:catalog "checks"])))
    (result/ok (vec (get-in input [:catalog "checks"])))

    :else
    (result/err :resolve/invalid-catalog
                "Resolver input must provide :catalog (with \"checks\") or :checks vector")))

(defn- effective-targets-meta
  [config policy]
  (merge (get config "targets" {})
         (get-in policy ["targets" "custom_targets"] {})))

(defn- target-meta-for-tool
  [targets-meta tool]
  (or (get targets-meta tool)
      {"modality" "deterministic"
       "config_format" "yaml"
       "config_file" (str tool ".yaml")
       "shared_build_cache" false
       "sandbox_safe" false
       "supports_root_projection" false
       "default_stages" ["pre-commit"]}))

;; ---------------------------------------------------------------------------
;; Layered policy normalization and merging
;; ---------------------------------------------------------------------------

(defn- merge-two-policies
  [base over]
  (let [merge-maps (fn [k]
                     (merge (get base k {}) (get over k {})))
        merge-nested-maps (fn [k]
                            (reduce-kv
                             (fn [acc sub-k sub-v]
                               (update acc sub-k #(merge (or % {}) sub-v)))
                             (get base k {})
                             (get over k {})))]
    (cond-> (merge base over)
      (or (contains? base "targets") (contains? over "targets"))
      (assoc "targets" (merge-maps "targets"))

      (or (contains? base "defaults") (contains? over "defaults"))
      (assoc "defaults" (merge-maps "defaults"))

      (or (contains? base "stages") (contains? over "stages"))
      (assoc "stages" (merge-nested-maps "stages"))

      (or (contains? base "rules") (contains? over "rules"))
      (assoc "rules" (merge-nested-maps "rules"))

      (or (contains? base "target_overrides") (contains? over "target_overrides"))
      (assoc "target_overrides"
             (reduce-kv
              (fn [acc target-id rule-map]
                (update acc target-id
                        (fn [existing]
                          (reduce-kv
                           (fn [r-acc r-id r-over]
                             (update r-acc r-id #(merge (or % {}) r-over)))
                           (or existing {})
                           rule-map))))
              (get base "target_overrides" {})
              (get over "target_overrides" {})))

      (or (contains? base "selectors") (contains? over "selectors"))
      (assoc "selectors" (vec (concat (get base "selectors" [])
                                      (get over "selectors" []))))

      (or (contains? base "exceptions") (contains? over "exceptions"))
      (assoc "exceptions" (vec (concat (get base "exceptions" [])
                                       (get over "exceptions" [])))))))

(defn- tag-policy-source
  [policy source layer]
  (let [tag-map (fn [m]
                  (into {}
                        (map (fn [[k v]]
                               [k (if (map? v)
                                    (assoc v ::source source ::layer layer)
                                    v)]))
                        m))]
    (cond-> (assoc policy ::source source ::layer layer)
      (sequential? (get policy "selectors"))
      (update "selectors"
              (fn [sels]
                (mapv #(assoc % ::source source ::layer layer) sels)))

      (map? (get policy "rules"))
      (update "rules" tag-map)

      (map? (get policy "target_overrides"))
      (update "target_overrides"
              (fn [to]
                (into {}
                      (map (fn [[tid rmap]] [tid (tag-map rmap)]))
                      to))))))

(defn- normalize-policy
  [input]
  (cond
    (sequential? (:policies input))
    (let [indexed (map-indexed
                   (fn [idx entry]
                     (let [layer (or (:layer entry) :repo)
                           source (or (:source entry) (name layer))
                           data (or (:data entry) {})]
                       {:rank (get policy-layer-rank layer 2)
                        :order idx
                        :data (tag-policy-source data source layer)}))
                   (:policies input))
          sorted (sort-by (juxt :rank :order) indexed)]
      (result/ok (reduce merge-two-policies {} (map :data sorted))))

    (map? (:policy input))
    (result/ok (tag-policy-source (:policy input)
                                  (or (:policy-source input) "norma.yaml")
                                  :repo))

    (nil? (:policy input))
    (result/ok (tag-policy-source {} "empty-policy" :repo))

    :else
    (result/err :resolve/invalid-policy
                "Resolver input :policy must be a map or :policies must be a sequence of layer descriptors")))

;; ---------------------------------------------------------------------------
;; Precedence evaluation & per-decision provenance
;; ---------------------------------------------------------------------------

(defn- matches-value-or-set?
  [expected actual]
  (cond
    (nil? expected) true
    (sequential? expected) (boolean (some #(= % actual) expected))
    :else (= expected actual)))

(defn- matches-tags?
  [expected-tags rule-tags]
  (if (nil? expected-tags)
    true
    (let [rset (set rule-tags)
          req (if (sequential? expected-tags) expected-tags [expected-tags])]
      (every? #(contains? rset %) req))))

(defn- selector-matches?
  [selector rule]
  (let [m (or (get selector "match") selector)
        rule-id (get rule "rule_id")]
    (and (matches-tags? (or (get m "tags") (get m "tag")) (get rule "tags" []))
         (matches-value-or-set? (get m "kind") (get rule "kind"))
         (matches-value-or-set? (get m "tool") (get rule "tool"))
         (matches-value-or-set? (get m "modality") (get rule "modality"))
         (if-let [prefix (get m "rule_id_prefix")]
           (str/starts-with? rule-id prefix)
           true))))

(defn- apply-decision-fields
  [acc fields tier source detail]
  (reduce-kv
   (fn [a k v]
     (if (and (string? k) (some? v))
       (assoc a k {:value v
                   :tier tier
                   :source source
                   :detail detail})
       a))
   acc
   fields))

(defn- initial-rule-decisions
  [config policy targets-meta rule]
  (let [tool (get rule "tool")
        tmeta (target-meta-for-tool targets-meta tool)
        security? (security-or-safety-rule? rule)
        policy-cfg (get config "policy" {})
        pol-defaults (get policy "defaults" {})
        default-gap (if security?
                      (or (get pol-defaults "security_on_capability_gap")
                          (get policy-cfg "security_on_capability_gap")
                          "fail")
                      (or (get pol-defaults "on_capability_gap")
                          (get policy-cfg "default_on_capability_gap")
                          "fail"))
        base-fields {"mode" (or (get pol-defaults "mode")
                                (get policy-cfg "default_enforcement_mode")
                                "error")
                     "autofix" (or (get pol-defaults "autofix")
                                   (get rule "autofix")
                                   (get policy-cfg "default_autofix")
                                   "none")
                     "on_capability_gap" default-gap
                     "stages" (vec (or (get tmeta "default_stages") []))}
        base-source (if (seq pol-defaults)
                      (or (::source policy) "policy.defaults")
                      "resources/norma/defaults.yaml")
        base-tier (if (seq pol-defaults) :policy_defaults :shipped_defaults)
        acc0 (apply-decision-fields {} base-fields base-tier base-source "defaults")
        ;; Include failure_policy from rule or hybrid delegate if present
        rule-fp (or (get rule "failure_policy")
                    (get-in rule ["delegate" "failure_policy"]))
        acc1 (if rule-fp
               (apply-decision-fields acc0 {"failure_policy" rule-fp}
                                      :rule_definition "check-fragments" (get rule "rule_id"))
               acc0)
        ;; Tier 0: rule default_placement
        dp (get rule "default_placement")
        acc2 (if (map? dp)
               (apply-decision-fields acc1
                                      (select-keys dp ["stages" "mode" "max_vetoes" "on_capability_gap" "reporting"])
                                      :default_placement
                                      (or (get rule "provenance_ref") "check-fragments")
                                      "default_placement")
               acc1)]
    acc2))

(defn- evaluate-rule-decisions
  "Evaluate policy precedence for `rule` optionally specialized for `target-id`:
  `per-target rule override > rule_id override > ordered selectors > rule default_placement`."
  [config policy targets-meta rule target-id]
  (let [rule-id (get rule "rule_id")
        acc0 (initial-rule-decisions config policy targets-meta rule)
        ;; Tier 1: ordered tag/kind/tool selectors
        selectors (get policy "selectors" [])
        acc1 (reduce
              (fn [acc [idx sel]]
                (if (selector-matches? sel rule)
                  (let [set-map (or (get sel "set")
                                    (select-keys sel ["stages" "mode" "autofix" "on_capability_gap"
                                                      "max_vetoes" "failure_policy" "reporting"]))
                        sel-id (or (get sel "id") (str "selector[" idx "]"))
                        src (or (::source sel) (::source policy) "norma.yaml")]
                    (apply-decision-fields acc set-map :selector src sel-id))
                  acc))
              acc0
              (map-indexed vector selectors))
        ;; Tier 2: rule_id override
        rule-override (get-in policy ["rules" rule-id])
        acc2 (if (map? rule-override)
               (apply-decision-fields acc1
                                      (dissoc rule-override ::source ::layer)
                                      :rule_id_override
                                      (or (::source rule-override) (::source policy) "norma.yaml")
                                      (str "rules." rule-id))
               acc1)
        ;; Tier 3: per-target rule override
        target-override (when target-id
                          (get-in policy ["target_overrides" target-id rule-id]))
        acc3 (if (map? target-override)
               (apply-decision-fields acc2
                                      (dissoc target-override ::source ::layer)
                                      :per_target_override
                                      (or (::source target-override) (::source policy) "norma.yaml")
                                      (str "target_overrides." target-id "." rule-id))
               acc2)]
    acc3))

(defn- decision-val
  [decisions k]
  (get-in decisions [k :value]))

;; ---------------------------------------------------------------------------
;; Exceptions and auditable override records
;; ---------------------------------------------------------------------------

(defn- find-exception
  [policy rule-id]
  (first (filter #(= rule-id (get % "rule_id")) (get policy "exceptions" []))))

(defn- exception-audit-reason
  [exc]
  (when (map? exc)
    (let [r (or (get exc "audit_reason") (get exc "reason"))]
      (when (non-blank-string? r)
        (str/trim r)))))

(defn- validate-block-with-override
  [policy rule decisions]
  (let [fp (decision-val decisions "failure_policy")
        rule-id (get rule "rule_id")]
    (if (= "block_with_override" fp)
      (let [exc (or (find-exception policy rule-id)
                    (first (filter #(= rule-id (get % "rule_id"))
                                   (get policy "block_overrides" []))))
            reason (exception-audit-reason exc)
            approved-by (when (map? exc) (get exc "approved_by"))]
        (if (and reason (non-blank-string? approved-by))
          (result/ok {:rule_id rule-id
                      :reason reason
                      :approved_by approved-by
                      :expires_at (get exc "expires_at")
                      :scope (get exc "scope")})
          (result/err :resolve/missing-override-audit
                      (str "Rule '" rule-id
                           "' uses failure_policy 'block_with_override' without an auditable override record (requires non-empty reason and approved_by)")
                      ["rules" rule-id "failure_policy"])))
      (result/ok nil))))

;; ---------------------------------------------------------------------------
;; Stage x modality x determinism x cost x scope x sandbox compatibility
;; ---------------------------------------------------------------------------

(defn- effective-max-vetoes
  [policy decisions stage]
  (or (decision-val decisions "max_vetoes")
      (get-in policy ["stages" stage "max_vetoes"])))

(defn check-stage-compatibility
  "Validate `(rule, stage)` against the data-driven compatibility matrix in `config`.

  Returns `{:compatible? bool :reasons [{:code ... :message ...}]}`."
  [config _policy rule _decisions stage]
  (let [stage-def (get-in config ["stages" stage])]
    (if-not stage-def
      {:compatible? false
       :reasons [{:code :resolve/unknown-stage
                  :message (str "Unknown stage '" stage "'")}]}
      (let [rule-id (get rule "rule_id")
            modality (get rule "modality")
            determinism (get rule "determinism")
            cost-class (get rule "cost_class")
            scope (get rule "scope")
            supports-scopes (get rule "supports_scopes")
            sandbox-safe? (true? (get rule "sandbox_safe"))
            mod-cfg (get-in config ["compatibility" "modalities" modality])
            cost-order (get-in config ["compatibility" "cost_order"] [])
            rule-cost-idx (index-of-vec cost-order cost-class)
            stage-cost-idx (index-of-vec cost-order (get stage-def "max_cost_class"))
            allowed-modalities (set (get stage-def "allowed_modalities" []))
            allowed-det (set (get stage-def "allowed_determinism" []))
            allowed-scopes (set (get stage-def "allowed_scopes" []))
            candidate-scopes (if (seq supports-scopes)
                               (conj (set supports-scopes) scope)
                               #{scope})
            reasons
            (cond-> []
              (not (contains? allowed-modalities modality))
              (conj {:code :resolve/incompatible-modality
                     :message (str "Rule '" rule-id "' modality '" modality
                                   "' is not allowed in stage '" stage "'")})

              (not (contains? allowed-det determinism))
              (conj {:code :resolve/incompatible-determinism
                     :message (str "Rule '" rule-id "' determinism '" determinism
                                   "' is not allowed in stage '" stage "'")})

              (and (some? rule-cost-idx) (some? stage-cost-idx)
                   (> (long rule-cost-idx) (long stage-cost-idx)))
              (conj {:code :resolve/incompatible-cost
                     :message (str "Rule '" rule-id "' cost_class '" cost-class
                                   "' exceeds stage '" stage "' max_cost_class '"
                                   (get stage-def "max_cost_class") "'")})

              (not (some allowed-scopes candidate-scopes))
              (conj {:code :resolve/incompatible-scope
                     :message (str "Rule '" rule-id "' scope '" scope
                                   "' is not allowed in stage '" stage "'")})

              (and (true? (get stage-def "sandbox_required"))
                   (or (not sandbox-safe?)
                       (false? (get mod-cfg "sandbox_safe_allowed"))))
              (conj {:code :resolve/sandbox-unsafe
                     :message (str "Rule '" rule-id
                                   "' is not sandbox_safe and cannot run in stage '" stage "'")}))]
        {:compatible? (empty? reasons)
         :reasons reasons}))))

(defn- validate-turn-end-max-vetoes
  [config policy rule decisions stage]
  (let [stage-def (get-in config ["stages" stage])]
    (if-not (true? (get stage-def "requires_max_vetoes"))
      (result/ok nil)
      (let [rule-id (get rule "rule_id")
            mv (effective-max-vetoes policy decisions stage)
            upper (long (get-in config ["limits" "max_turn_end_max_vetoes"] 10))]
        (cond
          (nil? mv)
          (result/err :resolve/missing-max-vetoes
                      (str "Rule '" rule-id "' placed on stage '" stage
                           "' requires an explicit bounded max_vetoes (>= 1)")
                      ["rules" rule-id "max_vetoes"])

          (or (not (integer? mv))
              (< (long mv) 1)
              (> (long mv) upper))
          (result/err :resolve/invalid-max-vetoes
                      (str "Rule '" rule-id "' max_vetoes (" mv
                           ") on stage '" stage "' must be an integer between 1 and " upper)
                      ["rules" rule-id "max_vetoes"])

          :else
          (result/ok (long mv)))))))

;; ---------------------------------------------------------------------------
;; Capability lookup against pinned harness, forge, and Git-runner snapshots
;; ---------------------------------------------------------------------------

(defn- check-harness-stage-capability
  [registry config harness-id stage rule decisions]
  (let [snap (caps/get-snapshot registry "harness" harness-id)
        stage-def (get-in config ["stages" stage])]
    (if-not snap
      {:supported? false
       :status "unsupported"
       :fail-policy (get stage-def "default_fail_policy" "fail_open")
       :bypass-surfaces []
       :gap {"code" "harness.unknown"
             "severity" "high"
             "stage" stage
             "message" (str "Harness '" harness-id "' is not present in the capability registry")}}
      (let [bypass (caps/snapshot-bypass-surfaces registry "harness" harness-id)
            harness-fail (or (get (caps/fail-policy registry harness-id) "default")
                             (get snap "fail_policy")
                             (get stage-def "default_fail_policy")
                             "fail_open")
            modality (get rule "modality")
            canonical-tools (get rule "canonical_tools")]
        (case stage
          "os-sandbox"
          (let [sb (caps/sandbox-capability registry harness-id "sandbox.os_exec")
                st (caps/normalize-verification-status (get sb "verification_status"))]
            (if (caps/verified? st)
              {:supported? true
               :status st
               :fail-policy "fail_closed"
               :bypass-surfaces bypass}
              {:supported? false
               :status st
               :fail-policy "fail_closed"
               :bypass-surfaces bypass
               :gap {"code" "harness.os_sandbox_unavailable"
                     "severity" "high"
                     "stage" stage
                     "message" (str "Harness '" harness-id "' sandbox.os_exec status is '" st "' (requires 'verified')")}}))

          ("pre-tool" "post-edit" "turn-end")
          (let [event-id (get stage->harness-event stage)
                ev (caps/lifecycle-event registry harness-id event-id)
                ev-status (caps/normalize-verification-status (get ev "verification_status"))
                stop-status (when (= stage "turn-end")
                              (caps/normalize-verification-status
                               (get-in (caps/harness-traits registry harness-id)
                                       ["trait:stop_veto" "verification_status"])))
                tool-statuses (map (fn [ct]
                                     [ct (or (:verification_status (caps/lower-tool registry harness-id ct))
                                             "unverified")])
                                   canonical-tools)
                bad-tool (first (remove (fn [[_ s]] (caps/verified? s)) tool-statuses))
                req-handler (decision-val decisions "handler_type")
                avail-handlers (set (:handler_types (caps/handler-types registry harness-id)))
                handler-missing? (and (non-blank-string? req-handler)
                                      (not (contains? avail-handlers req-handler)))]
            (cond
              (not (caps/verified? ev-status))
              {:supported? false
               :status ev-status
               :fail-policy harness-fail
               :bypass-surfaces bypass
               :gap {"code" (str "harness." stage "_unsupported")
                     "severity" "high"
                     "stage" stage
                     "message" (str "Harness '" harness-id "' lifecycle event '" event-id
                                    "' status is '" ev-status "'")}}

              (and (= stage "turn-end") (not (caps/verified? stop-status)))
              {:supported? false
               :status stop-status
               :fail-policy harness-fail
               :bypass-surfaces bypass
               :gap {"code" "harness.stop_veto_unverified"
                     "severity" "high"
                     "stage" stage
                     "message" (str "Harness '" harness-id "' trait:stop_veto status is '" stop-status "'")}}

              bad-tool
              {:supported? false
               :status (second bad-tool)
               :fail-policy harness-fail
               :bypass-surfaces bypass
               :gap {"code" "harness.canonical_tool_unverified"
                     "severity" "medium"
                     "stage" stage
                     "message" (str "Harness '" harness-id "' canonical tool '" (first bad-tool)
                                    "' status is '" (second bad-tool) "'")}}

              handler-missing?
              {:supported? false
               :status "unsupported"
               :fail-policy harness-fail
               :bypass-surfaces bypass
               :gap {"code" "harness.handler_type_unsupported"
                     "severity" "medium"
                     "stage" stage
                     "message" (str "Harness '" harness-id "' does not support handler_type '"
                                    req-handler "' (available: "
                                    (str/join ", " (sort avail-handlers)) ")")}}

              (and (= modality "inferential")
                   (= "native" (decision-val decisions "inferential_runner"))
                   (not (some avail-handlers ["prompt" "agent"])))
              {:supported? false
               :status "unsupported"
               :fail-policy harness-fail
               :bypass-surfaces bypass
               :gap {"code" "harness.native_inferential_handler_unsupported"
                     "severity" "medium"
                     "stage" stage
                     "message" (str "Harness '" harness-id
                                    "' lacks native prompt/agent hook handlers for inferential checks")}}

              :else
              {:supported? true
               :status ev-status
               :fail-policy harness-fail
               :bypass-surfaces bypass}))

          {:supported? false
           :status "unsupported"
           :fail-policy harness-fail
           :bypass-surfaces bypass
           :gap {"code" "harness.stage_unsupported"
                 "severity" "medium"
                 "stage" stage
                 "message" (str "Stage '" stage "' is not a harness stage")}})))))

(defn- check-git-runner-stage-capability
  [registry config runner-id stage]
  (let [snap (caps/get-snapshot registry "git_runner" runner-id)
        stage-def (get-in config ["stages" stage])]
    (if-not snap
      {:supported? false
       :status "unsupported"
       :fail-policy (get stage-def "default_fail_policy" "fail_closed")
       :bypass-surfaces []
       :gap {"code" "git_runner.unknown"
             "severity" "high"
             "stage" stage
             "message" (str "Git runner '" runner-id "' is not present in the capability registry")}}
      (let [st (caps/verification-status registry "git_runner" runner-id)
            supported-stages (set (caps/capability registry "git_runner" runner-id "supported_stages"))
            fp (or (get snap "fail_policy") (get stage-def "default_fail_policy") "fail_closed")
            bypass (caps/snapshot-bypass-surfaces registry "git_runner" runner-id)]
        (cond
          (not (caps/verified? st))
          {:supported? false
           :status st
           :fail-policy fp
           :bypass-surfaces bypass
           :gap {"code" "git_runner.unverified"
                 "severity" "medium"
                 "stage" stage
                 "message" (str "Git runner '" runner-id "' verification_status is '" st "'")}}

          (not (contains? supported-stages stage))
          {:supported? false
           :status "unsupported"
           :fail-policy fp
           :bypass-surfaces bypass
           :gap {"code" "git_runner.stage_unsupported"
                 "severity" "medium"
                 "stage" stage
                 "message" (str "Git runner '" runner-id "' does not support stage '" stage "'")}}

          :else
          {:supported? true
           :status st
           :fail-policy fp
           :bypass-surfaces bypass})))))

(defn- forge-supports-stage?
  [caps-map stage]
  (let [supported (set (get caps-map "supported_stages" []))]
    (case stage
      "nix-check"
      (or (contains? supported "nix-check")
          (true? (get caps-map "hermetic_nix_check")))

      "merge-gate"
      (or (contains? supported "merge-gate")
          (contains? supported "merge-queue")
          (and (true? (get caps-map "protected_branches"))
               (true? (get caps-map "required_status_checks"))))

      "pr-check"
      (contains? supported "pr-check")

      "periodic"
      (contains? supported "periodic")

      (contains? supported stage))))

(defn- check-forge-stage-capability
  [registry config policy forge-id stage decisions]
  (let [snap (caps/get-snapshot registry "forge" forge-id)
        stage-def (get-in config ["stages" stage])]
    (if-not snap
      {:supported? false
       :status "unsupported"
       :fail-policy (get stage-def "default_fail_policy" "fail_closed")
       :bypass-surfaces []
       :gap {"code" "forge.unknown"
             "severity" "high"
             "stage" stage
             "message" (str "Forge '" forge-id "' is not present in the capability registry")}}
      (let [st (caps/verification-status registry "forge" forge-id)
            caps-map (get snap "capabilities" {})
            fp (or (get snap "fail_policy") (get stage-def "default_fail_policy") "fail_closed")
            bypass (caps/snapshot-bypass-surfaces registry "forge" forge-id)
            reporting (decision-val decisions "reporting")
            stage-ok? (or (forge-supports-stage? caps-map stage)
                          (and (= stage "nix-check")
                               (contains? (get policy "stages" {}) "nix-check")))]
        (cond
          (not (caps/verified? st))
          {:supported? false
           :status st
           :fail-policy fp
           :bypass-surfaces bypass
           :gap {"code" "forge.unverified"
                 "severity" "high"
                 "stage" stage
                 "message" (str "Forge '" forge-id "' verification_status is '" st "'")}}

          (not stage-ok?)
          {:supported? false
           :status "unsupported"
           :fail-policy fp
           :bypass-surfaces bypass
           :gap {"code" (str "forge.no_" (str/replace stage "-" "_"))
                 "severity" "high"
                 "stage" stage
                 "message" (str "Forge '" forge-id "' does not support stage '" stage "'")}}

          (and (= reporting "sarif")
               (contains? #{"pr-check" "merge-gate"} stage)
               (false? (get caps-map "sarif_upload")))
          {:supported? false
           :status "partial"
           :fail-policy fp
           :bypass-surfaces bypass
           :gap {"code" "forge.no_sarif_upload"
                 "severity" "low"
                 "stage" stage
                 "message" (str "Forge '" forge-id "' does not support SARIF upload for stage '" stage "'")}}

          :else
          {:supported? true
           :status st
           :fail-policy fp
           :bypass-surfaces bypass})))))

(defn- target-id-for-stage
  [target-ctx stage]
  (case (get stage->target-kind stage)
    :harness (:harness target-ctx)
    :git_runner (:git-runner target-ctx)
    :forge (:forge target-ctx)
    (:forge target-ctx)))

(defn- check-stage-capability
  [registry config policy target-ctx stage rule decisions]
  (let [kind (get stage->target-kind stage)]
    (case kind
      :harness
      (if-let [h (:harness target-ctx)]
        (check-harness-stage-capability registry config h stage rule decisions)
        {:supported? false
         :status "unsupported"
         :fail-policy (get-in config ["stages" stage "default_fail_policy"] "fail_open")
         :bypass-surfaces []
         :gap {"code" "target.no_harness"
               "severity" "medium"
               "stage" stage
               "message" (str "No harness target configured for stage '" stage "'")}})

      :git_runner
      (if-let [gr (:git-runner target-ctx)]
        (check-git-runner-stage-capability registry config gr stage)
        {:supported? false
         :status "unsupported"
         :fail-policy (get-in config ["stages" stage "default_fail_policy"] "fail_closed")
         :bypass-surfaces []
         :gap {"code" "target.no_git_runner"
               "severity" "medium"
               "stage" stage
               "message" (str "No git_runner target configured for stage '" stage "'")}})

      :forge
      (if-let [f (:forge target-ctx)]
        (check-forge-stage-capability registry config policy f stage decisions)
        {:supported? false
         :status "unsupported"
         :fail-policy (get-in config ["stages" stage "default_fail_policy"] "fail_closed")
         :bypass-surfaces []
         :gap {"code" "target.no_forge"
               "severity" "medium"
               "stage" stage
               "message" (str "No forge target configured for stage '" stage "'")}})

      {:supported? false
       :status "unsupported"
       :fail-policy "fail_open"
       :bypass-surfaces []
       :gap {"code" "stage.unknown"
             "severity" "high"
             "stage" stage
             "message" (str "Unknown target kind for stage '" stage "'")}})))

;; ---------------------------------------------------------------------------
;; Ordered fallback ladder construction & cycle-free traversal
;; ---------------------------------------------------------------------------

(defn- ordered-downstream-stages
  "Derive ordered lifecycle stages from `agent-harness-specs` `fallback_layers`
  aligned with `config.fallback_ladders.stage_downstream`."
  [registry config]
  (let [config-stages (vec (get-in config ["fallback_ladders" "stage_downstream"] []))
        config-set (set config-stages)
        ahs-layers (caps/fallback-layers registry)]
    (if (seq ahs-layers)
      (let [from-ahs (->> ahs-layers
                          (mapcat #(get ahs-layer->stages (get % "id") []))
                          (filter config-set)
                          distinct
                          vec)
            remaining (remove (set from-ahs) config-stages)]
        (into from-ahs remaining))
      config-stages)))

(defn- downstream-candidates
  [ordered-stages from-stage]
  (if-let [idx (index-of-vec ordered-stages from-stage)]
    (subvec ordered-stages (inc (long idx)))
    []))

(defn- sibling-candidates
  [config from-stage]
  (let [valid (set (keys (get config "stages" {})))]
    (vec (filter valid (get sibling-stage-groups from-stage [])))))

(defn- try-candidates
  "Traverse `candidates` without cycles, bounded by `max-hops`.
  Returns `{:stage ... :cap ... :hops ...}` or nil."
  [registry config policy target-ctx rule decisions candidates visited max-hops]
  (loop [remaining candidates
         seen visited
         hops 0]
    (if (or (empty? remaining) (>= hops (long max-hops)))
      nil
      (let [cand (first remaining)]
        (if (contains? seen cand)
          (recur (rest remaining) seen hops)
          (let [compat (check-stage-compatibility config policy rule decisions cand)
                mv-ok? (result/ok? (validate-turn-end-max-vetoes config policy rule decisions cand))
                cap (when (and (:compatible? compat) mv-ok?)
                      (check-stage-capability registry config policy target-ctx cand rule decisions))]
            (if (and (:compatible? compat) mv-ok? (:supported? cap))
              {:stage cand
               :cap cap
               :hops (inc hops)}
              (recur (rest remaining) (conj seen cand) (inc hops)))))))))

;; ---------------------------------------------------------------------------
;; Enforcement strength & observed wiring calculation
;; ---------------------------------------------------------------------------

(defn compute-enforcement-strength
  "Compute `enforcement_strength` from `config.compatibility.modalities`, `determinism`, and `fail_policy`.

  Invariants:
  - `probabilistic` checks never report `\"deterministic\"`.
  - `fail_open` hooks never report `\"deterministic\"` (mapped to `\"bypassable_deterministic\"`)."
  [config modality determinism fail-policy]
  (let [mod-cfg (get-in config ["compatibility" "modalities" modality] {})]
    (cond
      (= determinism "probabilistic")
      (case modality
        "human_gate" "human_gate"
        "hybrid" "hybrid"
        "inferential")

      (= fail-policy "fail_open")
      (let [s (or (get mod-cfg "fail_open_enforcement_strength") "bypassable_deterministic")]
        (if (= s "deterministic") "bypassable_deterministic" s))

      :else
      (or (get mod-cfg "default_enforcement_strength") "deterministic"))))

(defn- lookup-wiring-status
  [observed-wiring config target-id stage]
  (let [default-ws (get-in config ["policy" "default_wiring_status"] "unverified")
        raw (or (get-in observed-wiring [target-id stage])
                (get observed-wiring stage))]
    (if (contains? #{"verified" "unverified" "missing"} raw)
      raw
      default-ws)))

(defn- effective-fail-policy
  [policy config cap stage]
  (or (get-in policy ["stages" stage "fail_policy"])
      (:fail-policy cap)
      (get-in config ["stages" stage "default_fail_policy"])
      (get-in config ["policy" "default_fail_policy"])
      "fail_open"))

;; ---------------------------------------------------------------------------
;; Non-bypassable anchor check (`bypassable_only_gate`)
;; ---------------------------------------------------------------------------

(defn- non-bypassable-anchor-placement?
  [registry config forge-id placement]
  (let [stage (:stage placement)
        mode (:mode placement)
        fp (:fail_policy placement)
        anchors (set (get-in config ["fallback_ladders" "security_anchors"] []))]
    (and (not= mode "off")
         (not= mode "advisory")
         (= fp "fail_closed")
         (contains? anchors stage)
         (case stage
           "os-sandbox" true
           "merge-gate" true
           "nix-check" (or (= forge-id "local-nix")
                           (true? (caps/capability registry "forge" forge-id "hermetic_nix_check")))
           (true? (get-in config ["stages" stage "non_bypassable"]))))))

;; ---------------------------------------------------------------------------
;; Single (rule, stage) resolution with capability-gap handling
;; ---------------------------------------------------------------------------

(defn- resolve-rule-stage
  [registry config policy observed-wiring target-ctx rule decisions stage]
  (let [rule-id (get rule "rule_id")
        security? (security-or-safety-rule? rule)
        mode (decision-val decisions "mode")
        autofix (decision-val decisions "autofix")
        gap-strategy (decision-val decisions "on_capability_gap")
        max-hops (long (get-in config ["limits" "max_fallback_hops"] 8))
        ordered-stages (ordered-downstream-stages registry config)]
    (if (= mode "off")
      (result/ok {:placements []
                  :fallbacks []
                  :gaps []
                  :diagnostics []})
      (let [compat (check-stage-compatibility config policy rule decisions stage)
            mv-res (validate-turn-end-max-vetoes config policy rule decisions stage)
            ;; Strict rejection on nix-check for non-deterministic or sandbox-unsafe rules
            nix-strict-fail? (and (= stage "nix-check") (not (:compatible? compat)))]
        (cond
          nix-strict-fail?
          (result/errors
           (mapv (fn [r]
                   (result/error :resolve/nix-check-incompatible
                                 (:message r)
                                 ["rules" rule-id "stages" stage]))
                 (:reasons compat)))

          (result/err? mv-res)
          mv-res

          :else
          (let [cap (when (:compatible? compat)
                      (check-stage-capability registry config policy target-ctx stage rule decisions))
                ok-here? (and (:compatible? compat) (:supported? cap))]
            (if ok-here?
              (let [tid (target-id-for-stage target-ctx stage)
                    fp (effective-fail-policy policy config cap stage)
                    ws (lookup-wiring-status observed-wiring config tid stage)
                    strength (compute-enforcement-strength config
                                                           (get rule "modality")
                                                           (get rule "determinism")
                                                           fp)]
                (result/ok
                 {:placements [{:rule_id rule-id
                                :rule rule
                                :target_id tid
                                :stage stage
                                :tool (get rule "tool")
                                :mode mode
                                :autofix autofix
                                :max_vetoes (:value mv-res)
                                :wiring_status ws
                                :fail_policy fp
                                :enforcement_strength strength
                                :capability_gaps []
                                :bypass_surfaces (vec (or (:bypass-surfaces cap) []))}]
                  :fallbacks []
                  :gaps []
                  :diagnostics []}))

              ;; Capability gap or stage incompatibility -> execute on_capability_gap
              (let [failure-reason (if-not (:compatible? compat)
                                     (str/join "; " (map :message (:reasons compat)))
                                     (get-in cap [:gap "message"]
                                             (str "Capability gap on stage '" stage "'")))
                    gap-entry (or (:gap cap)
                                  {"code" (some-> (first (:reasons compat)) :code name)
                                   "severity" (if security? "high" "medium")
                                   "stage" stage
                                   "message" failure-reason})]
                (cond
                  (and security? (not (contains? allowed-security-gap-strategies gap-strategy)))
                  (result/err :resolve/forbidden-security-downgrade
                              (str "Security/safety rule '" rule-id
                                   "' forbids on_capability_gap strategy '" gap-strategy
                                   "'; allowed: fail, fallback_downstream, degrade_to_prose_with_exception")
                              ["rules" rule-id "on_capability_gap"])

                  (= gap-strategy "fail")
                  (result/err :resolve/capability-gap
                              (str "Rule '" rule-id "' failed on stage '" stage "': " failure-reason)
                              ["rules" rule-id "stages" stage])

                  (= gap-strategy "fallback_downstream")
                  (let [cands (downstream-candidates ordered-stages stage)
                        found (try-candidates registry config policy target-ctx rule decisions
                                              cands #{stage} max-hops)]
                    (if found
                      (let [to-stage (:stage found)
                            to-cap (:cap found)
                            tid (target-id-for-stage target-ctx to-stage)
                            fp (effective-fail-policy policy config to-cap to-stage)
                            ws (lookup-wiring-status observed-wiring config tid to-stage)
                            mv-to (when (true? (get-in config ["stages" to-stage "requires_max_vetoes"]))
                                    (effective-max-vetoes policy decisions to-stage))
                            strength (compute-enforcement-strength config
                                                                   (get rule "modality")
                                                                   (get rule "determinism")
                                                                   fp)]
                        (result/ok
                         {:placements [{:rule_id rule-id
                                        :rule rule
                                        :target_id tid
                                        :stage to-stage
                                        :tool (get rule "tool")
                                        :mode mode
                                        :autofix autofix
                                        :max_vetoes mv-to
                                        :wiring_status ws
                                        :fail_policy fp
                                        :enforcement_strength strength
                                        :capability_gaps [gap-entry]
                                        :bypass_surfaces (vec (or (:bypass-surfaces to-cap) []))}]
                          :fallbacks [{"rule_id" rule-id
                                       "from_stage" stage
                                       "to_stage" to-stage
                                       "action" "fallback_downstream"
                                       "reason" failure-reason}]
                          :gaps [gap-entry]
                          :diagnostics []}))
                      (result/err :resolve/fallback-exhausted
                                  (str "Rule '" rule-id "' fallback_downstream from stage '" stage
                                       "' exhausted with no compatible supported stage: " failure-reason)
                                  ["rules" rule-id "stages" stage])))

                  (= gap-strategy "fallback_sibling_surface")
                  (let [cands (sibling-candidates config stage)
                        found (try-candidates registry config policy target-ctx rule decisions
                                              cands #{stage} max-hops)]
                    (if found
                      (let [to-stage (:stage found)
                            to-cap (:cap found)
                            tid (target-id-for-stage target-ctx to-stage)
                            fp (effective-fail-policy policy config to-cap to-stage)
                            ws (lookup-wiring-status observed-wiring config tid to-stage)
                            mv-to (when (true? (get-in config ["stages" to-stage "requires_max_vetoes"]))
                                    (effective-max-vetoes policy decisions to-stage))
                            strength (compute-enforcement-strength config
                                                                   (get rule "modality")
                                                                   (get rule "determinism")
                                                                   fp)]
                        (result/ok
                         {:placements [{:rule_id rule-id
                                        :rule rule
                                        :target_id tid
                                        :stage to-stage
                                        :tool (get rule "tool")
                                        :mode mode
                                        :autofix autofix
                                        :max_vetoes mv-to
                                        :wiring_status ws
                                        :fail_policy fp
                                        :enforcement_strength strength
                                        :capability_gaps [gap-entry]
                                        :bypass_surfaces (vec (or (:bypass-surfaces to-cap) []))}]
                          :fallbacks [{"rule_id" rule-id
                                       "from_stage" stage
                                       "to_stage" to-stage
                                       "action" "fallback_sibling_surface"
                                       "reason" failure-reason}]
                          :gaps [gap-entry]
                          :diagnostics []}))
                      (result/err :resolve/fallback-exhausted
                                  (str "Rule '" rule-id "' fallback_sibling_surface from stage '" stage
                                       "' exhausted with no compatible sibling stage: " failure-reason)
                                  ["rules" rule-id "stages" stage])))

                  (= gap-strategy "degrade_to_advisory")
                  (let [tid (target-id-for-stage target-ctx stage)
                        fp (or (:fail-policy cap) "fail_open")
                        ws (lookup-wiring-status observed-wiring config tid stage)
                        strength (compute-enforcement-strength config
                                                               (get rule "modality")
                                                               (get rule "determinism")
                                                               "fail_open")]
                    (result/ok
                     {:placements [{:rule_id rule-id
                                    :rule rule
                                    :target_id tid
                                    :stage stage
                                    :tool (get rule "tool")
                                    :mode "advisory"
                                    :autofix "none"
                                    :max_vetoes nil
                                    :wiring_status ws
                                    :fail_policy fp
                                    :enforcement_strength strength
                                    :capability_gaps [gap-entry]
                                    :bypass_surfaces (vec (or (:bypass-surfaces cap) []))}]
                      :fallbacks [{"rule_id" rule-id
                                   "from_stage" stage
                                   "action" "degrade_to_advisory"
                                   "reason" failure-reason}]
                      :gaps [gap-entry]
                      :diagnostics [{"code" "degraded_to_advisory"
                                     "severity" "advisory"
                                     "message" (str "Rule '" rule-id "' degraded to advisory on stage '"
                                                    stage "': " failure-reason)
                                     "rule_id" rule-id
                                     "stage" stage}]}))

                  (= gap-strategy "degrade_to_prose_with_exception")
                  (let [exc (find-exception policy rule-id)
                        audit-reason (exception-audit-reason exc)
                        mitigation (when (map? exc) (get exc "mitigation"))]
                    (if-not audit-reason
                      (result/err :resolve/missing-audit-exception
                                  (str "Rule '" rule-id
                                       "' requested degrade_to_prose_with_exception on stage '" stage
                                       "' without a non-empty audit_reason in policy.exceptions")
                                  ["rules" rule-id "on_capability_gap"])
                      (let [gap-with-mit (cond-> gap-entry
                                           (non-blank-string? mitigation)
                                           (assoc "mitigation" mitigation))]
                        (result/ok
                         {:placements []
                          :fallbacks [{"rule_id" rule-id
                                       "from_stage" stage
                                       "action" "degrade_to_prose_with_exception"
                                       "reason" audit-reason}]
                          :gaps [gap-with-mit]
                          :exception {:rule_id rule-id
                                      :stage stage
                                      :audit_reason audit-reason
                                      :mitigation mitigation
                                      :approved_by (get exc "approved_by")
                                      :expires_at (get exc "expires_at")}
                          :diagnostics [{"code" "degraded_to_prose_with_exception"
                                         "severity" "warning"
                                         "message" (str "Rule '" rule-id
                                                        "' degraded to prose on stage '" stage
                                                        "' with audited exception: " audit-reason)
                                         "rule_id" rule-id
                                         "stage" stage}]}))))

                  :else
                  (result/err :resolve/unknown-gap-strategy
                              (str "Unknown on_capability_gap strategy '" gap-strategy
                                   "' for rule '" rule-id "'")
                              ["rules" rule-id "on_capability_gap"]))))))))))

;; ---------------------------------------------------------------------------
;; `shared_build_cache` flag divergence check
;; ---------------------------------------------------------------------------

(defn- collect-tool-stage-flags
  [stage-flags placements]
  (let [from-placements
        (reduce
         (fn [acc p]
           (let [tool (:tool p)
                 stage (:stage p)
                 frag (get-in p [:rule "fragment"])
                 frag-cfg (when (map? frag)
                            (select-keys frag ["lints" "config" "options" "flags"]))]
             (if (seq frag-cfg)
               (update-in acc [tool stage] #(merge (or % {}) frag-cfg))
               acc)))
         {}
         placements)]
    (reduce-kv
     (fn [acc tool st-map]
       (reduce-kv
        (fn [a st flags]
          (update-in a [tool st] #(merge (or % {}) flags)))
        acc
        st-map))
     from-placements
     (or stage-flags {}))))

(defn- check-shared-build-cache
  [config policy targets-meta stage-flags placements]
  (let [sbc-policy (or (get-in policy ["defaults" "shared_build_cache_policy"])
                       (get-in config ["policy" "shared_build_cache_policy"])
                       "warn")
        active-stages-by-tool (reduce
                               (fn [acc p]
                                 (update acc (:tool p) (fnil conj #{}) (:stage p)))
                               {}
                               placements)
        all-flags (collect-tool-stage-flags stage-flags placements)]
    (reduce-kv
     (fn [res tool stages]
       (let [tmeta (target-meta-for-tool targets-meta tool)]
         (if (and (true? (get tmeta "shared_build_cache"))
                  (> (count stages) 1))
           (let [sorted-stages (vec (sort stages))
                 stage->flags (into {} (map (fn [st] [st (get-in all-flags [tool st] {})]) sorted-stages))
                 distinct-flag-sets (distinct (vals stage->flags))]
             (if (> (count distinct-flag-sets) 1)
               (case sbc-policy
                 "error"
                 (update res :errors conj
                         (result/error :resolve/shared-build-cache-divergence
                                       (str "Tool '" tool
                                            "' has shared_build_cache: true with divergent flags across stages: "
                                            (str/join ", " sorted-stages))
                                       ["targets" tool]))

                 "collapse"
                 (let [collapsed (apply merge (map #(get stage->flags %) sorted-stages))]
                   (-> res
                       (assoc-in [:collapsed tool] collapsed)
                       (update :diagnostics conj
                               {"code" "shared_build_cache_flags_collapsed"
                                "severity" "info"
                                "message" (str "Collapsed divergent flags for shared_build_cache tool '"
                                               tool "' across stages: " (str/join ", " sorted-stages))})))

                 ;; default "warn"
                 (update res :diagnostics conj
                         {"code" "shared_build_cache_flag_divergence"
                          "severity" "warning"
                          "message" (str "Tool '" tool
                                         "' has shared_build_cache: true with divergent flags across stages: "
                                         (str/join ", " sorted-stages))}))
               res))
           res)))
     {:errors [] :diagnostics [] :collapsed {}}
     active-stages-by-tool)))

;; ---------------------------------------------------------------------------
;; Projections: check-plan, effective-enforcement, stage-buckets, root-projections
;; ---------------------------------------------------------------------------

(defn- dedupe-placements
  [placements]
  (let [by-key (reduce
                (fn [acc p]
                  (let [k [(:target_id p) (:stage p) (:rule_id p)]]
                    (if (contains? acc k)
                      acc
                      (assoc acc k p))))
                {}
                placements)]
    (->> (vals by-key)
         (sort-by (juxt :stage :tool :rule_id :target_id))
         vec)))

(defn- build-stage-buckets
  [_config targets-meta collapsed-flags placements]
  (let [by-stage-tool (group-by (juxt :stage :tool) placements)]
    (reduce-kv
     (fn [acc [stage tool] ps]
       (let [tmeta (target-meta-for-tool targets-meta tool)
             uniq-rules (->> ps
                             (group-by :rule_id)
                             (sort-by key)
                             (mapv (fn [[_ entries]] (first entries))))
             autofix (or (some #(when (not= "none" (:autofix %)) (:autofix %)) uniq-rules)
                         "none")]
         (assoc-in acc [stage tool]
                   (cond-> {:stage stage
                            :tool tool
                            :config_file (get tmeta "config_file")
                            :config_format (get tmeta "config_format")
                            :autofix autofix
                            :shared_build_cache (boolean (get tmeta "shared_build_cache"))
                            :rules (mapv (fn [p]
                                           {:rule_id (:rule_id p)
                                            :mode (:mode p)
                                            :autofix (:autofix p)
                                            :rule (:rule p)})
                                         uniq-rules)}
                     (contains? collapsed-flags tool)
                     (assoc :collapsed_flags (get collapsed-flags tool))))))
     {}
     (into (sorted-map) by-stage-tool))))

(defn- build-root-projections
  [config policy targets-meta stage-buckets]
  (let [strategy (or (get-in policy ["defaults" "root_projection"])
                     (get-in config ["output" "root_projection"])
                     "none")
        out-dir (get-in config ["output" "dir"] ".norma")]
    (if (= strategy "none")
      []
      (let [active-tools (->> stage-buckets
                              (mapcat (fn [[st tools-map]]
                                        (map (fn [t] [t st]) (keys tools-map))))
                              (group-by first))]
        (->> (sort (keys active-tools))
             (keep (fn [tool]
                     (let [tmeta (target-meta-for-tool targets-meta tool)]
                       (when (true? (get tmeta "supports_root_projection"))
                         (let [tool-stages (set (map second (get active-tools tool)))
                               preferred (or (first (filter tool-stages root-projection-stage-priority))
                                             (first (sort tool-stages)))
                               cfg-file (get tmeta "config_file")]
                           {"tool" tool
                            "target_path" cfg-file
                            "strategy" strategy
                            "source_config" (str out-dir "/stages/" preferred "/" cfg-file)})))))
             vec)))))

(defn- build-check-plan
  [input config policy stage-buckets placements root-projections fallbacks diagnostics]
  (let [stages-map
        (reduce-kv
         (fn [acc stage tools-map]
           (let [stage-def (get-in config ["stages" stage])
                 stage-ps (filter #(= stage (:stage %)) placements)
                 fps (map :fail_policy stage-ps)
                 ;; Worst-case fail_policy for stage reporting: fail_open if any is fail_open
                 stage-fp (if (some #(= "fail_open" %) fps)
                            "fail_open"
                            (or (first fps) (get stage-def "default_fail_policy") "fail_closed"))
                 mvs (keep :max_vetoes stage-ps)
                 timeout-ms (or (get-in policy ["stages" stage "timeout_ms"])
                                (get stage-def "timeout_ms")
                                (get-in config ["limits" "default_stage_timeout_ms"] 30000))
                 planned-tools (into (sorted-map)
                                     (map (fn [[tool bucket]]
                                            [tool {"config_file" (:config_file bucket)
                                                   "config_format" (:config_format bucket)
                                                   "rules" (mapv :rule_id (:rules bucket))
                                                   "autofix" (:autofix bucket)
                                                   "shared_build_cache" (:shared_build_cache bucket)}]))
                                     tools-map)]
             (assoc acc stage
                    (cond-> {"enforcement_bucket" (get stage-def "enforcement_bucket")
                             "timeout_ms" timeout-ms
                             "fail_policy" stage-fp
                             "tools" planned-tools}
                      (seq mvs) (assoc "max_vetoes" (apply min mvs))))))
         (sorted-map)
         stage-buckets)]
    (cond-> {"schema_version" "1.0"
             "stages" stages-map}
      (non-blank-string? (:policy-digest input))
      (assoc "policy_digest" (:policy-digest input))

      (non-blank-string? (:provenance-ref input))
      (assoc "provenance_ref" (:provenance-ref input))

      (some? (:traces-to input))
      (assoc "traces_to" (:traces-to input))

      (seq root-projections)
      (assoc "root_projections" root-projections)

      (seq fallbacks)
      (assoc "fallbacks" (vec fallbacks))

      (seq diagnostics)
      (assoc "diagnostics" (vec diagnostics)))))

(defn- empty-target-buckets
  []
  (into {} (map (fn [b] [b []])) all-enforcement-buckets))

(defn- best-by-rank
  [rank-map values default-val]
  (if (seq values)
    (first (sort-by #(get rank-map % Long/MAX_VALUE) values))
    default-val))

(defn- worst-by-rank
  [rank-map values default-val]
  (if (seq values)
    (last (sort-by #(get rank-map % -1) values))
    default-val))

(defn- build-effective-enforcement
  [input registry config target-ids checks placements all-rule-gaps anchor-by-rule]
  (let [initial-targets (into (sorted-map)
                              (map (fn [tid] [tid (empty-target-buckets)]))
                              target-ids)
        targets-filled
        (reduce
         (fn [acc p]
           (let [tid (:target_id p)
                 bucket (get-in config ["stages" (:stage p) "enforcement_bucket"])
                 entry {"rule_id" (:rule_id p)
                        "stage" (:stage p)
                        "tool" (:tool p)
                        "mode" (:mode p)
                        "wiring_status" (:wiring_status p)
                        "fail_policy" (:fail_policy p)
                        "enforcement_strength" (:enforcement_strength p)
                        "capability_gaps" (vec (:capability_gaps p))
                        "bypass_surfaces" (vec (sort (distinct (:bypass_surfaces p))))}]
             (update-in acc [tid bucket] (fnil conj []) entry)))
         initial-targets
         placements)
        placements-by-rule (group-by :rule_id placements)
        rule-summary
        (into (sorted-map)
              (map (fn [rule]
                     (let [rule-id (get rule "rule_id")
                           ps (get placements-by-rule rule-id [])
                           active-ps (remove #(= "off" (:mode %)) ps)
                           buckets (->> active-ps
                                        (map #(get-in config ["stages" (:stage %) "enforcement_bucket"]))
                                        distinct
                                        (sort-by #(index-of-vec all-enforcement-buckets %))
                                        vec)
                           default-str (if (seq active-ps)
                                         (best-by-rank strength-rank
                                                       (map :enforcement_strength active-ps)
                                                       "inferential")
                                         (compute-enforcement-strength config
                                                                       (get rule "modality")
                                                                       "probabilistic"
                                                                       "fail_open"))
                           ws (if (seq active-ps)
                                (best-by-rank wiring-rank (map :wiring_status active-ps)
                                              (get-in config ["policy" "default_wiring_status"] "unverified"))
                                "missing")
                           fp (if (seq active-ps)
                                (worst-by-rank fail-policy-rank (map :fail_policy active-ps) "fail_open")
                                "fail_open")
                           gaps (vec (distinct (concat (get all-rule-gaps rule-id [])
                                                       (mapcat :capability_gaps active-ps))))
                           bypass (->> active-ps
                                       (mapcat :bypass_surfaces)
                                       distinct
                                       sort
                                       vec)
                           entry (cond-> {"highest_strength" default-str
                                          "enforced_buckets" buckets
                                          "wiring_status" ws
                                          "fail_policy" fp
                                          "has_non_bypassable_anchor" (boolean (get anchor-by-rule rule-id false))
                                          "capability_gaps" gaps
                                          "bypass_surfaces" bypass}
                                   (non-blank-string? (get rule "provenance_ref"))
                                   (assoc "provenance_ref" (get rule "provenance_ref"))

                                   (some? (get rule "traces_to"))
                                   (assoc "traces_to" (get rule "traces_to")))]
                       [rule-id entry])))
              checks)
        all-gaps (->> (concat (mapcat val all-rule-gaps)
                              (mapcat :capability_gaps placements))
                      distinct
                      vec)
        all-bypass (->> (concat (mapcat :bypass_surfaces placements)
                                (mapcat (fn [tid]
                                          (concat
                                           (caps/snapshot-bypass-surfaces registry "harness" tid)
                                           (caps/snapshot-bypass-surfaces registry "forge" tid)
                                           (caps/snapshot-bypass-surfaces registry "git_runner" tid)))
                                        target-ids))
                        distinct
                        sort
                        vec)]
    (cond-> {"schema_version" "1.0"
             "targets" targets-filled
             "rule_summary" rule-summary
             "capability_gaps" all-gaps
             "bypass_surfaces" all-bypass}
      (non-blank-string? (:provenance-ref input))
      (assoc "provenance_ref" (:provenance-ref input))

      (some? (:traces-to input))
      (assoc "traces_to" (:traces-to input)))))

;; ---------------------------------------------------------------------------
;; Main pure resolution entry point
;; ---------------------------------------------------------------------------

(defn- resolve-target-contexts
  [policy]
  (let [harnesses (vec (or (get-in policy ["targets" "harnesses"]) []))
        forge (get-in policy ["targets" "forge"])
        git-runner (get-in policy ["targets" "git_runner"])
        contexts (if (seq harnesses)
                   (mapv (fn [h] {:harness h :forge forge :git-runner git-runner}) harnesses)
                   [{:harness nil :forge forge :git-runner git-runner}])
        target-ids (->> (concat harnesses
                                (when forge [forge])
                                (when git-runner [git-runner]))
                        distinct
                        sort
                        vec)]
    {:contexts contexts
     :harnesses harnesses
     :forge forge
     :git-runner git-runner
     :target-ids target-ids}))

(defn resolve-policy
  "Resolve layered policies against a check catalog and pinned capability registry.

  Input map keys:
  - `:catalog` — canonical `check-fragments` map (or `:checks` vector)
  - `:policy` — `norma-policy` map (or `:policies` vector of `{:layer :source :data}` descriptors)
  - `:registry` — loaded `norma.capabilities` registry
  - `:config` — optional resolved `norma.defaults` config map (defaults to shipped `defaults.yaml`)
  - `:observed-wiring` — optional map `{target-id {stage status}}` or `{stage status}`
  - `:stage-flags` — optional map `{tool {stage {flag val}}}` for `shared_build_cache` checks
  - `:policy-digest`, `:provenance-ref`, `:traces-to` — optional metadata

  Returns `(result/ok resolution-ir)` or `(result/errors [...])`."
  [input]
  (if-not (map? input)
    (result/err :resolve/invalid-input "Resolver input must be a map")
    (result/let-ok
     [config (resolve-config input)
      checks (normalize-checks input)
      policy (normalize-policy input)]
     (let [registry (or (:registry input) {:harness-specs nil :snapshots {"forge" {} "git_runner" {} "harness" {}}})
           observed-wiring (or (:observed-wiring input) (:observed_wiring input) {})
           stage-flags (or (:stage-flags input) (:stage_flags input) {})
           targets-meta (effective-targets-meta config policy)
           {:keys [contexts harnesses forge git-runner target-ids]} (resolve-target-contexts policy)
           sorted-checks (vec (sort-by #(get % "rule_id") checks))
           ;; Evaluate every rule across all target contexts
           rule-results
           (mapv
            (fn [rule]
              (let [rule-id (get rule "rule_id")
                    base-decisions (evaluate-rule-decisions config policy targets-meta rule nil)
                    target-decisions (into (sorted-map)
                                           (keep (fn [tid]
                                                   (when (contains? (get-in policy ["target_overrides" tid]) rule-id)
                                                     [tid (evaluate-rule-decisions config policy targets-meta rule tid)])))
                                           target-ids)]
                (result/let-ok
                 [override-audit (validate-block-with-override policy rule base-decisions)
                  ctx-results
                  (result/collect
                   (for [tctx contexts
                         :let [primary-tid (or (:harness tctx) (:forge tctx) (:git-runner tctx))
                               decisions (evaluate-rule-decisions config policy targets-meta rule primary-tid)
                               stages (vec (or (decision-val decisions "stages") []))]
                         stage stages
                         :let [stage-tid (target-id-for-stage tctx stage)
                               stage-decisions (if (and stage-tid (not= stage-tid primary-tid))
                                                 (evaluate-rule-decisions config policy targets-meta rule stage-tid)
                                                 decisions)]]
                     (resolve-rule-stage registry config policy observed-wiring
                                         tctx rule stage-decisions stage)))]
                 (let [placements (vec (mapcat :placements ctx-results))
                       fallbacks (vec (distinct (mapcat :fallbacks ctx-results)))
                       gaps (vec (distinct (mapcat :gaps ctx-results)))
                       exceptions (vec (keep :exception ctx-results))
                       diagnostics (vec (distinct (mapcat :diagnostics ctx-results)))]
                   (result/ok {:rule_id rule-id
                               :rule rule
                               :decisions base-decisions
                               :target_decisions target-decisions
                               :override_audit override-audit
                               :placements placements
                               :fallbacks fallbacks
                               :gaps gaps
                               :exceptions exceptions
                               :diagnostics diagnostics})))))
            sorted-checks)]
       (result/let-ok
        [resolved-rules (result/collect rule-results)]
        (let [all-placements (dedupe-placements (mapcat :placements resolved-rules))
              all-fallbacks (vec (distinct (mapcat :fallbacks resolved-rules)))
              all-rule-gaps (into {} (map (fn [r] [(:rule_id r) (:gaps r)])) resolved-rules)
              ;; Check non-bypassable anchors for security/safety rules
              require-anchor? (true? (get-in config ["policy" "require_non_bypassable_security_anchor"]))
              placements-by-rule (group-by :rule_id all-placements)
              anchor-by-rule
              (into {}
                    (map (fn [r]
                           (let [rid (:rule_id r)
                                 ps (get placements-by-rule rid [])
                                 has-anchor? (boolean (some #(non-bypassable-anchor-placement?
                                                              registry config forge %)
                                                            ps))]
                             [rid has-anchor?])))
                    resolved-rules)
              bypassable-diags
              (if require-anchor?
                (vec
                 (keep (fn [r]
                         (let [rid (:rule_id r)
                               mode (decision-val (:decisions r) "mode")]
                           (when (and (security-or-safety-rule? (:rule r))
                                      (not= mode "off")
                                      (not (get anchor-by-rule rid)))
                             {"code" "bypassable_only_gate"
                              "severity" "warning"
                              "message" (str "Security/safety rule '" rid
                                             "' has no non-bypassable anchor (os-sandbox, merge-gate, or local nix-check for local-nix repos)")
                              "rule_id" rid})))
                       resolved-rules))
                [])
              ;; Check shared_build_cache flag divergence
              sbc (check-shared-build-cache config policy targets-meta stage-flags all-placements)]
          (if (seq (:errors sbc))
            (result/errors (:errors sbc))
            (let [all-diagnostics (vec (distinct (concat (mapcat :diagnostics resolved-rules)
                                                         bypassable-diags
                                                         (:diagnostics sbc))))
                  stage-buckets (build-stage-buckets config targets-meta (:collapsed sbc) all-placements)
                  root-projections (build-root-projections config policy targets-meta stage-buckets)
                  check-plan (build-check-plan input config policy stage-buckets all-placements
                                               root-projections all-fallbacks all-diagnostics)
                  effective-enforcement (build-effective-enforcement input registry config target-ids
                                                                     sorted-checks all-placements
                                                                     all-rule-gaps anchor-by-rule)
                  explain-ir {:targets {:harnesses harnesses
                                        :forge forge
                                        :git_runner git-runner}
                              :rules (into (sorted-map)
                                           (map (fn [r]
                                                  [(:rule_id r)
                                                   {:decisions (:decisions r)
                                                    :target_decisions (:target_decisions r)
                                                    :override_audit (:override_audit r)
                                                    :placements (mapv #(dissoc % :rule)
                                                                      (get placements-by-rule (:rule_id r) []))
                                                    :fallbacks (:fallbacks r)
                                                    :gaps (:gaps r)
                                                    :exceptions (:exceptions r)
                                                    :has_non_bypassable_anchor (get anchor-by-rule (:rule_id r))}]))
                                           resolved-rules)
                              :defense_in_depth bypassable-diags
                              :shared_build_cache {:diagnostics (:diagnostics sbc)
                                                   :collapsed (:collapsed sbc)}}]
              (result/ok {:explain explain-ir
                          :check-plan check-plan
                          :effective-enforcement effective-enforcement
                          :stage-buckets stage-buckets
                          :root-projections root-projections})))))))))

(def resolve
  "Alias for `resolve-policy`."
  resolve-policy)
