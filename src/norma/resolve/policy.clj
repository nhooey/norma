(ns norma.resolve.policy
  "Pure policy normalization, precedence evaluation, override audits, and stage
  compatibility checks for `norma.resolve`."
  (:require
   [clojure.string :as str]
   [norma.defaults :as defaults]
   [norma.result :as result]
   [norma.schema :as schema]
   [norma.suppress :as suppress]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Pure data tables & constants
;; ---------------------------------------------------------------------------

(def ^:private shipped-defaults-delay
  (delay (defaults/load-shipped-defaults)))

(def all-enforcement-buckets
  "Ordered canonical enforcement bucket names."
  ["in_loop" "local_vcs" "nix_check" "forge_gate" "periodic"])

(def security-tags
  "Rule tags identifying security or safety checks that require fail-closed anchors."
  #{"security" "safety"})

(def stage->target-kind
  "Map each lifecycle stage to its target capability domain."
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

(def ^:private policy-layer-rank
  (into {} (map-indexed (fn [idx l] [l idx]) defaults/layer-order)))

;; ---------------------------------------------------------------------------
;; Small pure utilities
;; ---------------------------------------------------------------------------

(defn non-blank-string?
  "Return true when `x` is a non-blank string."
  [x]
  (and (string? x) (not (str/blank? x))))

(defn index-of-vec
  "Return the zero-based index of `item` in vector `v`, or nil."
  [v item]
  (let [n (count v)]
    (loop [i 0]
      (cond
        (>= i n) nil
        (= (nth v i) item) i
        :else (recur (inc i))))))

(defn security-or-safety-rule?
  "Return true when `rule` carries a security or safety tag."
  [rule]
  (boolean (some security-tags (get rule "tags"))))

(defn resolve-config
  "Return `(:config input)` or load shipped `resources/norma/defaults.yaml`."
  [input]
  (if-let [cfg (:config input)]
    (result/ok cfg)
    @shipped-defaults-delay))

(defn normalize-checks
  "Extract the check vector from `:checks` or `:catalog`."
  [input]
  (cond
    (sequential? (:checks input))
    (result/ok (vec (:checks input)))

    (and (map? (:catalog input)) (sequential? (get-in input [:catalog "checks"])))
    (result/ok (vec (get-in input [:catalog "checks"])))

    :else
    (result/err :resolve/invalid-catalog
                "Resolver input must provide :catalog (with \"checks\") or :checks vector")))

(defn effective-targets-meta
  "Merge shipped target metadata with custom targets declared in `policy`."
  [config policy]
  (merge (get config "targets" {})
         (get-in policy ["targets" "custom_targets"] {})))

(defn target-meta-for-tool
  "Look up target metadata for `tool`, falling back to a conservative custom-target map."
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

(defn normalize-policy
  "Normalize `:policy` or layered `:policies` descriptors into a single merged policy map."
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
       (let [norm-v (if (= k "mode")
                      (schema/canonicalize-enforcement-mode v)
                      v)
             entry (cond-> {:value norm-v
                            :tier tier
                            :source source
                            :detail detail}
                     (and (= k "mode") (not= norm-v v))
                     (assoc :deprecated_from v))]
         (assoc a k entry))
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
                                "block")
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
        rule-fp (or (get rule "failure_policy")
                    (get-in rule ["delegate" "failure_policy"]))
        acc1 (if rule-fp
               (apply-decision-fields acc0 {"failure_policy" rule-fp}
                                      :rule_definition "check-fragments" (get rule "rule_id"))
               acc0)
        dp (get rule "default_placement")
        acc2 (if (map? dp)
               (apply-decision-fields acc1
                                      (select-keys dp ["stages" "mode" "max_vetoes" "on_capability_gap" "reporting"])
                                      :default_placement
                                      (or (get rule "provenance_ref") "check-fragments")
                                      "default_placement")
               acc1)]
    acc2))

(defn evaluate-rule-decisions
  "Evaluate policy precedence for `rule` optionally specialized for `target-id`:
  `per-target rule override > rule_id override > ordered selectors > rule default_placement`."
  [config policy targets-meta rule target-id]
  (let [rule-id (get rule "rule_id")
        acc0 (initial-rule-decisions config policy targets-meta rule)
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
        rule-override (get-in policy ["rules" rule-id])
        acc2 (if (map? rule-override)
               (apply-decision-fields acc1
                                      (dissoc rule-override ::source ::layer)
                                      :rule_id_override
                                      (or (::source rule-override) (::source policy) "norma.yaml")
                                      (str "rules." rule-id))
               acc1)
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

(defn decision-val
  "Extract the resolved `:value` for key `k` from a rule decisions map."
  [decisions k]
  (get-in decisions [k :value]))

;; ---------------------------------------------------------------------------
;; Exceptions and auditable override records
;; ---------------------------------------------------------------------------

(defn find-exception
  "Find the first policy exception record matching `rule-id`."
  [policy rule-id]
  (first (filter #(= rule-id (get % "rule_id")) (get policy "exceptions" []))))

(defn exception-audit-reason
  "Extract a trimmed non-blank audit reason from an exception record, or nil."
  [exc]
  (when (map? exc)
    (let [r (or (get exc "audit_reason") (get exc "reason"))]
      (when (non-blank-string? r)
        (str/trim r)))))

(defn validate-exceptions-syntax
  "Validate `expires_at` ISO-8601 syntax on all policy exceptions without reading the wall clock."
  [policy]
  (let [errs (vec
              (keep-indexed
               (fn [idx exc]
                 (when-let [exp (get exc "expires_at")]
                   (when-not (suppress/valid-iso-timestamp? exp)
                     (result/error :resolve/invalid-expires-at
                                   (str "Invalid ISO-8601 expires_at '" exp "' on exception[" idx "]")
                                   ["exceptions" idx "expires_at"]))))
               (get policy "exceptions" [])))]
    (if (seq errs)
      (result/errors errs)
      (result/ok nil))))

(defn validate-inline-directives-policy
  "Reject `allow_inline_directives: true` on `security`/`safety`-tagged rules
  without an explicit auditable exception record."
  [policy rule decisions]
  (let [allow-inline? (true? (decision-val decisions "allow_inline_directives"))
        rule-id (get rule "rule_id")]
    (if (and allow-inline? (security-or-safety-rule? rule))
      (let [exc (find-exception policy rule-id)
            reason (exception-audit-reason exc)
            approved-by (when (map? exc) (get exc "approved_by"))]
        (if (and reason (non-blank-string? approved-by))
          (result/ok nil)
          (result/err :resolve/forbidden-inline-security-directive
                      (str "Security/safety rule '" rule-id
                           "' forbids allow_inline_directives: true without an explicit audited exception")
                      ["rules" rule-id "allow_inline_directives"])))
      (result/ok nil))))

(defn validate-block-with-override
  "Verify that any rule with `failure_policy: \"block_with_override\"` carries an
  auditable override record with non-empty `reason` and `approved_by`."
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

(defn effective-max-vetoes
  "Return the resolved `max_vetoes` setting for `(decisions, stage)`."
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

(defn validate-turn-end-max-vetoes
  "Enforce bounded `max_vetoes` on stages with `requires_max_vetoes: true`."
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
