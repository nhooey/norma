(ns norma.targets.rubric-bundle
  "Pure-core composer emitting canonical `rubrics.yaml` bundles for conceptual,
  inferential, hybrid, and human-gate checks.

  Composes resolved `prompt_judge`, `agent_reviewer`, `holdout_scenario`,
  `hybrid_gate`, and `human_gate` rules per lifecycle stage into deterministic
  pure-data YAML 1.2 bundles while enforcing:
  - Opaque `holdout_ref` isolation (rejecting any inline test oracles or fixtures)
  - Bounded `max_vetoes` on `turn-end` stages
  - Audited `override_contract` when `failure_policy` is `block_with_override`
  - Read-only sandbox expectations on `agent_reviewer` checks
  - Untrusted-command firewall (zero executable command keys anywhere)
  - Verified native harness `prompt`/`agent` payload projections from `agent-harness-specs`"
  (:require
   [clojure.string :as str]
   [norma.capabilities :as caps]
   [norma.catalog :as catalog]
   [norma.codec.yaml :as yaml]
   [norma.resolve :as resolve]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Pure data tables & constants
;; ---------------------------------------------------------------------------

(def ^:const output-filename
  "Canonical output filename under `.norma/stages/<stage>/`."
  "rubrics.yaml")

(def ^:private stage->harness-event
  {"pre-tool" "tool.before_execute"
   "post-edit" "tool.after_execute"
   "turn-end" "turn.before_stop"})

(def ^:private default-agent-reviewer-sandbox
  {"read_only" true
   "allow_writes" false
   "allow_network" false
   "allow_shell_exec" false})

(def ^:private valid-failure-policies
  #{"block" "block_with_override" "warn" "advisory"})

(def ^:private native-inferential-handlers
  #{"prompt" "agent"})

(def ^:private default-token-budget
  4096)

(def ^:private default-max-turn-end-vetoes
  10)

;; ---------------------------------------------------------------------------
;; Small pure helpers
;; ---------------------------------------------------------------------------

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (if-let [ns-part (namespace k)]
                   (str ns-part "/" (name k))
                   (name k))
    :else (str k)))

(defn- non-blank-string?
  [x]
  (and (string? x) (not (str/blank? x))))

(defn- get-field
  [m str-k kw-k]
  (when (map? m)
    (if (contains? m str-k)
      (get m str-k)
      (get m kw-k))))

(defn- stringify-keys-deep
  [x]
  (cond
    (map? x)
    (reduce-kv
     (fn [acc k v]
       (assoc acc (key->str k) (stringify-keys-deep v)))
     {}
     x)

    (vector? x)
    (mapv stringify-keys-deep x)

    (sequential? x)
    (mapv stringify-keys-deep x)

    (set? x)
    (mapv stringify-keys-deep (sort-by str compare x))

    :else x))

;; ---------------------------------------------------------------------------
;; Security firewalls (untrusted commands & inline holdout oracles)
;; ---------------------------------------------------------------------------

(defn- scan-untrusted-commands
  [data path]
  (cond
    (map? data)
    (reduce-kv
     (fn [errs k v]
       (let [ks (key->str k)
             child-path (conj path ks)
             errs' (if (contains? catalog/forbidden-command-keys (str/lower-case ks))
                     (conj errs
                           (result/error :rubric/untrusted-command
                                         (str "Executable command key '" ks
                                              "' is forbidden in rubric bundles")
                                         child-path))
                     errs)]
         (into errs' (scan-untrusted-commands v child-path))))
     []
     data)

    (sequential? data)
    (into []
          (mapcat (fn [idx elem]
                    (scan-untrusted-commands elem (conj path idx)))
                  (range)
                  data))

    :else []))

(defn- check-untrusted-commands
  [data path]
  (let [errs (scan-untrusted-commands data path)]
    (if (seq errs)
      (result/errors errs)
      (result/ok data))))

(defn- scan-holdout-oracles
  [data path]
  (cond
    (map? data)
    (reduce-kv
     (fn [errs k v]
       (let [ks (key->str k)
             child-path (conj path ks)
             errs' (if (contains? catalog/forbidden-holdout-oracle-keys (str/lower-case ks))
                     (conj errs
                           (result/error :rubric/inline-holdout-oracle
                                         (str "Inline holdout oracle key '" ks
                                              "' is forbidden in holdout_scenario; emit only opaque holdout_ref and attestation")
                                         child-path))
                     errs)]
         (into errs' (scan-holdout-oracles v child-path))))
     []
     data)

    (sequential? data)
    (into []
          (mapcat (fn [idx elem]
                    (scan-holdout-oracles elem (conj path idx)))
                  (range)
                  data))

    :else []))

(defn- check-holdout-oracles
  [data path]
  (let [errs (scan-holdout-oracles data path)]
    (if (seq errs)
      (result/errors errs)
      (result/ok data))))

;; ---------------------------------------------------------------------------
;; Rule extraction and invariant validation
;; ---------------------------------------------------------------------------

(defn- unwrap-rule
  [entry]
  (if (and (map? entry) (map? (get-field entry "rule" :rule)))
    (let [raw (stringify-keys-deep (get-field entry "rule" :rule))
          meta-overrides (stringify-keys-deep (dissoc entry :rule "rule"))]
      {:raw raw
       :meta meta-overrides
       :rule-id (or (get meta-overrides "rule_id") (get raw "rule_id"))})
    (let [raw (if (map? entry) (stringify-keys-deep entry) {})]
      {:raw raw
       :meta {}
       :rule-id (get raw "rule_id")})))

(defn- canonical-kind
  [raw]
  (let [modality (get raw "modality")
        kind (get raw "kind")]
    (cond
      (or (= modality "hybrid")
          (= kind "hybrid_trigger")
          (= kind "hybrid_gate"))
      "hybrid_gate"

      (or (= modality "human_gate")
          (= kind "human_approval")
          (= kind "human_gate"))
      "human_gate"

      (contains? #{"prompt_judge" "agent_reviewer" "holdout_scenario"} kind)
      kind

      :else nil)))

(defn- canonical-modality
  [raw ckind]
  (or (get raw "modality")
      (case ckind
        "hybrid_gate" "hybrid"
        "human_gate" "human_gate"
        "inferential")))

(defn- resolve-failure-policy
  [meta-overrides raw ckind]
  (let [fp (or (get meta-overrides "failure_policy")
               (get raw "failure_policy")
               (get-in raw ["delegate" "failure_policy"])
               (get-in raw ["approval_criteria" "failure_policy"])
               (when (= ckind "human_gate") "block"))]
    (cond
      (nil? fp)
      (result/err :rubric/missing-failure-policy
                  (str "Rule '" (get raw "rule_id") "' requires failure_policy")
                  ["rules" (get raw "rule_id") "failure_policy"])

      (not (contains? valid-failure-policies fp))
      (result/err :rubric/invalid-failure-policy
                  (str "Rule '" (get raw "rule_id") "' has unsupported failure_policy '" fp "'")
                  ["rules" (get raw "rule_id") "failure_policy"])

      :else
      (result/ok fp))))

(defn- stage-requires-max-vetoes?
  [stage-ctx stage]
  (or (= stage "turn-end")
      (true? (get-in stage-ctx [:config "stages" stage "requires_max_vetoes"]))))

(defn- resolve-max-vetoes
  [stage-ctx stage meta-overrides raw rule-id]
  (let [requires? (stage-requires-max-vetoes? stage-ctx stage)
        mv (or (get meta-overrides "max_vetoes")
               (get raw "max_vetoes")
               (get-in raw ["default_placement" "max_vetoes"])
               (get-field stage-ctx "max_vetoes" :max-vetoes)
               (get-field (:opts stage-ctx) "max_vetoes" :max-vetoes)
               (get-in stage-ctx [:config "stages" stage "max_vetoes"]))
        upper (long (or (get-in stage-ctx [:config "limits" "max_turn_end_max_vetoes"])
                        default-max-turn-end-vetoes))]
    (cond
      (and requires? (nil? mv))
      (result/err :rubric/missing-max-vetoes
                  (str "Rule '" rule-id "' on stage '" stage
                       "' requires an explicit bounded max_vetoes (>= 1)")
                  ["rules" rule-id "max_vetoes"])

      (nil? mv)
      (result/ok nil)

      (or (not (integer? mv)) (< (long mv) 1) (> (long mv) upper))
      (result/err :rubric/invalid-max-vetoes
                  (str "Rule '" rule-id "' max_vetoes (" mv
                       ") must be an integer between 1 and " upper)
                  ["rules" rule-id "max_vetoes"])

      :else
      (result/ok (long mv)))))

(defn- normalize-override-contract
  [oc]
  (when (map? oc)
    (let [m (stringify-keys-deep oc)
          reason (or (get m "reason") (get m "audit_reason"))
          approved-by (get m "approved_by")]
      (when (and (non-blank-string? reason) (non-blank-string? approved-by))
        (cond-> {"reason" (str/trim reason)
                 "approved_by" (str/trim approved-by)}
          (non-blank-string? (get m "expires_at"))
          (assoc "expires_at" (get m "expires_at"))

          (non-blank-string? (get m "scope"))
          (assoc "scope" (get m "scope"))

          (some? (get m "audit_log"))
          (assoc "audit_log" (get m "audit_log"))

          (sequential? (get m "required_approvers"))
          (assoc "required_approvers" (vec (get m "required_approvers"))))))))

(defn- lookup-override-contract
  [stage-ctx meta-overrides raw rule-id]
  (or (get meta-overrides "override_contract")
      (get meta-overrides "override_audit")
      (get raw "override_contract")
      (get-in raw ["delegate" "override_contract"])
      (get-in stage-ctx [:override-contracts rule-id])
      (get-in stage-ctx [:override-audits rule-id])
      (get-in stage-ctx [:opts :override-contracts rule-id])
      (get-in stage-ctx [:opts :override-audits rule-id])))

(defn- resolve-override-contract
  [stage-ctx meta-overrides raw rule-id failure-policy]
  (let [raw-oc (lookup-override-contract stage-ctx meta-overrides raw rule-id)
        normalized (normalize-override-contract raw-oc)]
    (if (= failure-policy "block_with_override")
      (if normalized
        (result/ok normalized)
        (result/err :rubric/missing-override-contract
                    (str "Rule '" rule-id
                         "' uses failure_policy 'block_with_override' without an audited override_contract (requires non-empty reason and approved_by)")
                    ["rules" rule-id "override_contract"]))
      (result/ok normalized))))

(defn- resolve-enforcement-strength
  [stage-ctx meta-overrides raw modality]
  (let [explicit (or (get meta-overrides "enforcement_strength")
                     (get raw "enforcement_strength"))
        determinism (or (get raw "determinism")
                        (case modality
                          "hybrid" "bounded_nondeterministic"
                          "probabilistic"))
        fail-policy (or (get meta-overrides "fail_policy")
                        (get-in stage-ctx [:config "stages" (get-field stage-ctx "stage" :stage) "default_fail_policy"])
                        "fail_open")]
    (if (and (non-blank-string? explicit) (not= explicit "deterministic"))
      explicit
      (resolve/compute-enforcement-strength (or (:config stage-ctx) {})
                                            modality
                                            determinism
                                            fail-policy))))

(defn- validate-consensus
  [consensus path]
  (if (nil? consensus)
    (result/ok nil)
    (if-not (map? consensus)
      (result/err :rubric/invalid-consensus "Consensus must be a map with min_judges and quorum" path)
      (let [min-judges (get consensus "min_judges")
            quorum (get consensus "quorum")]
        (cond
          (or (not (integer? min-judges)) (< (long min-judges) 1))
          (result/err :rubric/invalid-consensus "consensus.min_judges must be an integer >= 1" (conj path "min_judges"))

          (or (not (integer? quorum)) (< (long quorum) 1))
          (result/err :rubric/invalid-consensus "consensus.quorum must be an integer >= 1" (conj path "quorum"))

          (> (long quorum) (long min-judges))
          (result/err :rubric/invalid-consensus
                      (str "consensus.quorum (" quorum ") cannot exceed min_judges (" min-judges ")")
                      (conj path "quorum"))

          :else
          (result/ok {"min_judges" (long min-judges)
                      "quorum" (long quorum)}))))))

(defn- resolve-agent-sandbox
  [source path]
  (let [raw-sb (or (get source "sandbox") (get source "sandbox_expectations"))
        merged (if (map? raw-sb)
                 (merge default-agent-reviewer-sandbox raw-sb)
                 default-agent-reviewer-sandbox)]
    (cond
      (false? (get merged "read_only"))
      (result/err :rubric/unsafe-agent-sandbox
                  "agent_reviewer requires read_only: true sandbox expectations"
                  (conj path "sandbox" "read_only"))

      (true? (get merged "allow_writes"))
      (result/err :rubric/unsafe-agent-sandbox
                  "agent_reviewer forbids allow_writes: true in sandbox expectations"
                  (conj path "sandbox" "allow_writes"))

      :else
      (result/ok merged))))

(defn- resolve-trigger
  [raw required? path]
  (let [trigger (get raw "trigger")]
    (if (nil? trigger)
      (if required?
        (result/err :rubric/missing-trigger
                    "hybrid_gate requires a deterministic trigger (path_globs or ast_grep)"
                    (conj path "trigger"))
        (result/ok nil))
      (if-not (map? trigger)
        (result/err :rubric/invalid-trigger "trigger must be a map" (conj path "trigger"))
        (let [globs (get trigger "path_globs")
              ast-grep (get trigger "ast_grep")
              ast-ref (or (get trigger "ast_grep_rule_ref") (get trigger "ast_grep_rules"))
              from-rules (get trigger "from_rules")
              min-sev (get trigger "min_severity")
              baseline-states (get trigger "baseline_states")
              metric-thresholds (get trigger "metric_thresholds")
              has-globs? (and (sequential? globs) (seq globs))
              has-ast? (and (map? ast-grep)
                            (non-blank-string? (get ast-grep "language"))
                            (non-blank-string? (get ast-grep "pattern")))
              has-ast-ref? (or (non-blank-string? ast-ref)
                               (and (sequential? ast-ref) (seq ast-ref)))
              has-from-rules? (and (sequential? from-rules) (seq from-rules))
              has-min-sev? (non-blank-string? min-sev)
              has-bstate? (and (sequential? baseline-states) (seq baseline-states))
              has-metrics? (and (map? metric-thresholds) (seq metric-thresholds))]
          (if-not (or has-globs? has-ast? has-ast-ref?
                      has-from-rules? has-min-sev? has-bstate? has-metrics?)
            (result/err :rubric/invalid-trigger
                        "trigger must declare at least one of path_globs, ast_grep, ast_grep_rule_ref, from_rules, min_severity, baseline_states, or metric_thresholds"
                        (conj path "trigger"))
            (result/ok
             (cond-> {}
               has-globs? (assoc "path_globs" (vec (sort (distinct globs))))
               has-ast? (assoc "ast_grep" ast-grep)
               (non-blank-string? (get trigger "ast_grep_rule_ref"))
               (assoc "ast_grep_rule_ref" (get trigger "ast_grep_rule_ref"))
               (and (sequential? (get trigger "ast_grep_rules"))
                    (seq (get trigger "ast_grep_rules")))
               (assoc "ast_grep_rules" (vec (sort (distinct (get trigger "ast_grep_rules")))))
               has-from-rules? (assoc "from_rules" (vec (sort (distinct from-rules))))
               has-min-sev? (assoc "min_severity" min-sev)
               has-bstate? (assoc "baseline_states" (vec (sort (distinct baseline-states))))
               has-metrics? (assoc "metric_thresholds" (into (sorted-map) metric-thresholds))))))))))

(defn- compose-judge-fields
  [stage-ctx source meta-overrides is-agent? path]
  (let [rubric (get source "rubric")
        verdict-schema (get source "verdict_schema")
        allowed-verdicts (when (map? verdict-schema) (get verdict-schema "allowed_verdicts"))
        model-tier (or (get meta-overrides "model_tier")
                       (get source "model_tier")
                       (get-in stage-ctx [:opts :default-model-tier]))
        budget (or (get meta-overrides "token_budget")
                   (get source "token_budget")
                   (get-in stage-ctx [:config "limits" "default_inferential_token_budget"])
                   default-token-budget)]
    (cond
      (not (non-blank-string? rubric))
      (result/err :rubric/missing-rubric "Inferential judge/reviewer requires a non-empty rubric" (conj path "rubric"))

      (not (and (map? verdict-schema) (sequential? allowed-verdicts) (seq allowed-verdicts)))
      (result/err :rubric/missing-verdict-schema
                  "Inferential judge/reviewer requires a verdict_schema with non-empty allowed_verdicts"
                  (conj path "verdict_schema"))

      (or (not (integer? budget)) (< (long budget) 256))
      (result/err :rubric/invalid-token-budget
                  (str "token_budget (" budget ") must be an integer >= 256")
                  (conj path "token_budget"))

      :else
      (result/let-ok
       [consensus (validate-consensus (or (get meta-overrides "consensus")
                                          (get source "consensus"))
                                      (conj path "consensus"))
        sandbox (if is-agent?
                  (resolve-agent-sandbox source path)
                  (result/ok nil))]
       (result/ok
        (cond-> {"rubric" rubric
                 "verdict_schema" verdict-schema
                 "token_budget" (long budget)}
          (non-blank-string? model-tier) (assoc "model_tier" model-tier)
          consensus (assoc "consensus" consensus)
          sandbox (assoc "sandbox" sandbox)))))))

(defn- compose-holdout-fields
  [source path]
  (result/let-ok
   [_ (check-holdout-oracles source path)]
   (let [holdout-ref (get source "holdout_ref")
         attestation (get source "attestation")
         issuer (when (map? attestation) (get attestation "expected_issuer"))]
     (cond
       (not (and (non-blank-string? holdout-ref)
                 (not (str/includes? holdout-ref "\n"))))
       (result/err :rubric/missing-holdout-ref
                   "holdout_scenario requires a single-line opaque holdout_ref"
                   (conj path "holdout_ref"))

       (not (and (map? attestation) (non-blank-string? issuer)))
       (result/err :rubric/missing-attestation
                   "holdout_scenario requires an attestation contract with expected_issuer"
                   (conj path "attestation"))

       :else
       (result/ok {"holdout_ref" holdout-ref
                   "attestation" attestation})))))

(defn- compose-human-gate-fields
  [source path]
  (let [criteria (get source "approval_criteria")
        min-approvals (when (map? criteria) (get criteria "min_approvals"))]
    (if-not (and (map? criteria) (integer? min-approvals) (pos? (long min-approvals)))
      (result/err :rubric/missing-approval-criteria
                  "human_gate requires approval_criteria with min_approvals >= 1"
                  (conj path "approval_criteria"))
      (result/ok {"approval_criteria" criteria}))))

(defn- compose-entry
  [stage-ctx stage entry]
  (let [{:keys [raw meta rule-id]} (unwrap-rule entry)
        path ["rules" (or rule-id "<unknown>")]]
    (if-not (non-blank-string? rule-id)
      (result/err :rubric/missing-rule-id "Rubric rule entry requires a non-empty rule_id" path)
      (let [ckind (canonical-kind raw)]
        (if-not ckind
          (result/err :rubric/unsupported-kind
                      (str "Rule '" rule-id "' kind '" (get raw "kind")
                           "' is not a supported rubric-bundle kind")
                      (conj path "kind"))
          (let [modality (canonical-modality raw ckind)
                mode (or (get meta "mode")
                         (get raw "mode")
                         (get-in raw ["default_placement" "mode"])
                         "error")
                strength (resolve-enforcement-strength stage-ctx meta raw modality)]
            (result/let-ok
             [failure-policy (resolve-failure-policy meta raw ckind)
              max-vetoes (resolve-max-vetoes stage-ctx stage meta raw rule-id)
              override-contract (resolve-override-contract stage-ctx meta raw rule-id failure-policy)
              trigger (resolve-trigger raw (= ckind "hybrid_gate") path)
              specific
              (case ckind
                "prompt_judge"
                (compose-judge-fields stage-ctx raw meta false path)

                "agent_reviewer"
                (compose-judge-fields stage-ctx raw meta true path)

                "holdout_scenario"
                (result/let-ok
                 [_ (check-holdout-oracles meta path)]
                 (compose-holdout-fields raw path))

                "human_gate"
                (compose-human-gate-fields raw path)

                "hybrid_gate"
                (let [delegate (get raw "delegate")
                      del-kind (when (map? delegate) (get delegate "kind"))
                      del-path (conj path "delegate")]
                  (if-not (map? delegate)
                    (result/err :rubric/missing-delegate
                                (str "hybrid_gate rule '" rule-id "' requires a delegate map")
                                del-path)
                    (result/let-ok
                     [del-fields
                      (case del-kind
                        "prompt_judge" (compose-judge-fields stage-ctx delegate meta false del-path)
                        "agent_reviewer" (compose-judge-fields stage-ctx delegate meta true del-path)
                        "holdout_scenario" (compose-holdout-fields delegate del-path)
                        "human_approval" (compose-human-gate-fields delegate del-path)
                        (result/err :rubric/unsupported-delegate-kind
                                    (str "Unsupported hybrid_gate delegate kind '" del-kind "'")
                                    (conj del-path "kind")))]
                     (result/ok (assoc del-fields "delegate_kind" del-kind))))))]
             (let [base (cond-> (merge {"rule_id" rule-id
                                        "kind" ckind
                                        "modality" modality
                                        "mode" mode
                                        "failure_policy" failure-policy
                                        "enforcement_strength" strength}
                                       specific)
                          (some? max-vetoes) (assoc "max_vetoes" max-vetoes)
                          (some? override-contract) (assoc "override_contract" override-contract)
                          (some? trigger) (assoc "trigger" trigger)
                          (non-blank-string? (get raw "provenance_ref"))
                          (assoc "provenance_ref" (get raw "provenance_ref"))
                          (some? (get raw "traces_to"))
                          (assoc "traces_to" (get raw "traces_to")))]
               (result/ok base)))))))))

;; ---------------------------------------------------------------------------
;; Verified native harness `prompt`/`agent` payload projections
;; ---------------------------------------------------------------------------

(defn- effective-inferential-kind
  [entry]
  (let [k (get entry "kind")]
    (if (= k "hybrid_gate")
      (get entry "delegate_kind")
      k)))

(defn- select-handler-type
  [entry verified-handlers]
  (case (effective-inferential-kind entry)
    "prompt_judge" (cond
                     (contains? verified-handlers "prompt") "prompt"
                     (contains? verified-handlers "agent") "agent"
                     :else nil)
    "agent_reviewer" (when (contains? verified-handlers "agent") "agent")
    nil))

(defn- project-entry-for-harness
  [entry handler-type event-id native-event]
  (cond-> {"rule_id" (get entry "rule_id")
           "handler_type" handler-type
           "event" event-id
           "prompt" (get entry "rubric")
           "verdict_schema" (get entry "verdict_schema")
           "failure_policy" (get entry "failure_policy")
           "enforcement_strength" (get entry "enforcement_strength")}
    (non-blank-string? native-event) (assoc "native_event" native-event)
    (some? (get entry "model_tier")) (assoc "model_tier" (get entry "model_tier"))
    (some? (get entry "token_budget")) (assoc "token_budget" (get entry "token_budget"))
    (some? (get entry "max_vetoes")) (assoc "max_vetoes" (get entry "max_vetoes"))
    (some? (get entry "consensus")) (assoc "consensus" (get entry "consensus"))
    (some? (get entry "trigger")) (assoc "trigger" (get entry "trigger"))
    (some? (get entry "sandbox")) (assoc "sandbox" (get entry "sandbox"))
    (some? (get entry "override_contract")) (assoc "override_contract" (get entry "override_contract"))))

(defn- build-harness-projections
  [stage-ctx stage entries]
  (let [registry (or (:capabilities stage-ctx) (:registry stage-ctx))
        event-id (get stage->harness-event stage)]
    (when (and (map? registry) event-id)
      (let [target-harnesses (or (:harnesses stage-ctx)
                                 (get-in stage-ctx [:opts :harnesses])
                                 (get-in stage-ctx [:policy "targets" "harnesses"])
                                 (caps/list-harnesses registry))]
        (reduce
         (fn [acc harness-id]
           (let [ht-info (caps/handler-types registry harness-id)
                 ev-info (caps/lifecycle-event registry harness-id event-id)]
             (if (and (caps/verified? (:verification_status ht-info))
                      (caps/verified? (get ev-info "verification_status")))
               (let [verified-handlers (into #{}
                                             (filter native-inferential-handlers)
                                             (:handler_types ht-info))]
                 (if (empty? verified-handlers)
                   acc
                   (let [native-event (get ev-info "native_name")
                         payloads (vec
                                   (keep (fn [entry]
                                           (when-let [ht (select-handler-type entry verified-handlers)]
                                             (project-entry-for-harness entry ht event-id native-event)))
                                         entries))]
                     (if (seq payloads)
                       (assoc acc harness-id
                              (cond-> {"event" event-id
                                       "handler_types" (vec (sort verified-handlers))
                                       "payloads" payloads}
                                (non-blank-string? native-event)
                                (assoc "native_event" native-event)

                                (map? (get ev-info "input_paths"))
                                (assoc "input_paths" (get ev-info "input_paths"))

                                (map? (get ev-info "decision_encodings"))
                                (assoc "decision_encodings" (get ev-info "decision_encodings"))))
                       acc))))
               acc)))
         (sorted-map)
         (sort (distinct target-harnesses)))))))

;; ---------------------------------------------------------------------------
;; Public composer entry point & shared target-spec contract
;; ---------------------------------------------------------------------------

(defn compose
  "Compose resolved conceptual/inferential/hybrid/human-gate `rules` for `stage-ctx`
  into a canonical `rubrics.yaml` pure-data bundle.

  Returns `(result/ok {\"rubrics.yaml\" yaml-str})` or `(result/errors [...])`."
  [stage-ctx rules]
  (let [stage (get-field stage-ctx "stage" :stage)]
    (cond
      (not (non-blank-string? stage))
      (result/err :rubric/missing-stage "stage-ctx must specify a non-empty :stage")

      (not (sequential? rules))
      (result/err :rubric/invalid-rules "rules must be a sequential collection")

      :else
      (result/let-ok
       [_ (check-untrusted-commands (vec rules) ["rules"])
        active-rules (result/ok
                      (->> rules
                           (remove (fn [r]
                                     (let [{:keys [raw meta]} (unwrap-rule r)]
                                       (= "off" (or (get meta "mode")
                                                    (get raw "mode")
                                                    (get-in raw ["default_placement" "mode"]))))))
                           (sort-by (comp str :rule-id unwrap-rule))
                           vec))
        entries (result/collect (map #(compose-entry stage-ctx stage %) active-rules))
        projections (result/ok (build-harness-projections stage-ctx stage entries))
        bundle (result/ok (cond-> {"schema_version" "1.0"
                                   "stage" stage
                                   "rubrics" entries}
                            (seq projections) (assoc "harness_projections" projections)))
        _ (check-untrusted-commands bundle ["bundle"])
        emitted (yaml/emit-string bundle)]
       (result/ok {output-filename emitted})))))

(def target-spec
  "Shared target composer specification for `norma.compose` registration."
  {:id "rubric-bundle"
   :shared-build-cache? false
   :compose compose})
