(ns norma.resolve.capability
  "Pure capability lookup, fallback-ladder traversal, enforcement strength
  computation, and single `(rule, stage)` resolution for `norma.resolve`."
  (:require
   [clojure.string :as str]
   [norma.capabilities :as caps]
   [norma.resolve.policy :as rp]
   [norma.result :as result]
   [norma.schema :as schema]))

(set! *warn-on-reflection* true)

(def ^:private allowed-security-gap-strategies
  #{"fail" "fallback_downstream" "degrade_to_prose_with_exception"})

(def ^:private stage->harness-event
  {"pre-tool" "tool.before_execute"
   "post-edit" "tool.after_execute"
   "turn-end" "turn.before_stop"})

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
                req-handler (rp/decision-val decisions "handler_type")
                avail-handlers (set (:handler_types (caps/handler-types registry harness-id)))
                handler-missing? (and (rp/non-blank-string? req-handler)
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
                   (= "native" (rp/decision-val decisions "inferential_runner"))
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
            reporting (rp/decision-val decisions "reporting")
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

(defn target-id-for-stage
  "Return the active target identifier (`harness`, `git-runner`, or `forge`) for `stage`."
  [target-ctx stage]
  (case (get rp/stage->target-kind stage)
    :harness (:harness target-ctx)
    :git_runner (:git-runner target-ctx)
    :forge (:forge target-ctx)
    (:forge target-ctx)))

(defn- check-stage-capability
  [registry config policy target-ctx stage rule decisions]
  (let [kind (get rp/stage->target-kind stage)]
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
  (if-let [idx (rp/index-of-vec ordered-stages from-stage)]
    (subvec ordered-stages (inc (long idx)))
    []))

(defn- sibling-candidates
  [config from-stage]
  (let [valid (set (keys (get config "stages" {})))]
    (vec (filter valid (get sibling-stage-groups from-stage [])))))

(defn- try-candidates
  [registry config policy target-ctx rule decisions candidates visited max-hops]
  (loop [remaining candidates
         seen visited
         hops 0]
    (if (or (empty? remaining) (>= hops (long max-hops)))
      nil
      (let [cand (first remaining)]
        (if (contains? seen cand)
          (recur (rest remaining) seen hops)
          (let [compat (rp/check-stage-compatibility config policy rule decisions cand)
                mv-ok? (result/ok? (rp/validate-turn-end-max-vetoes config policy rule decisions cand))
                cap (when (and (:compatible? compat) mv-ok?)
                      (check-stage-capability registry config policy target-ctx cand rule decisions))]
            (if (and (:compatible? compat) mv-ok? (:supported? cap))
              {:stage cand
               :cap cap
               :hops (inc hops)}
              (recur (rest remaining) (conj seen cand) (inc hops)))))))))

;; ---------------------------------------------------------------------------
;; Enforcement strength, observed wiring, and non-bypassable anchors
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

(defn lookup-wiring-status
  "Look up observed wiring status (`verified`, `unverified`, or `missing`) for `(target-id, stage)`."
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

(defn non-bypassable-anchor-placement?
  "Return true when `placement` provides a blocking non-bypassable fail-closed security anchor."
  [registry config forge-id placement]
  (let [stage (:stage placement)
        mode (schema/canonicalize-enforcement-mode (:mode placement))
        kind (:kind placement)
        fp (:fail_policy placement)
        anchors (set (get-in config ["fallback_ladders" "security_anchors"] []))]
    (and (schema/blocking-enforcement-mode? mode)
         (not= kind "review")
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

(defn- fallback-placement-result
  [config policy observed-wiring target-ctx rule decisions stage action failure-reason gap-entry found]
  (let [rule-id (get rule "rule_id")
        mode (schema/canonicalize-enforcement-mode (rp/decision-val decisions "mode"))
        kind (if (= mode "review") "review" "fail")
        autofix (rp/decision-val decisions "autofix")
        to-stage (:stage found)
        to-cap (:cap found)
        tid (target-id-for-stage target-ctx to-stage)
        fp (effective-fail-policy policy config to-cap to-stage)
        ws (lookup-wiring-status observed-wiring config tid to-stage)
        mv-to (when (true? (get-in config ["stages" to-stage "requires_max_vetoes"]))
                (rp/effective-max-vetoes policy decisions to-stage))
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
                    :kind kind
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
                   "action" action
                   "reason" failure-reason}]
      :gaps [gap-entry]
      :diagnostics []})))

(defn resolve-rule-stage
  "Resolve one `(rule, stage)` against capabilities and execute `on_capability_gap`
  when incompatible or unsupported."
  [registry config policy observed-wiring target-ctx rule decisions stage]
  (let [rule-id (get rule "rule_id")
        security? (rp/security-or-safety-rule? rule)
        mode (schema/canonicalize-enforcement-mode (rp/decision-val decisions "mode"))
        kind (if (= mode "review") "review" "fail")
        autofix (rp/decision-val decisions "autofix")
        gap-strategy (rp/decision-val decisions "on_capability_gap")
        max-hops (long (get-in config ["limits" "max_fallback_hops"] 8))
        ordered-stages (ordered-downstream-stages registry config)]
    (if (= mode "off")
      (result/ok {:placements []
                  :fallbacks []
                  :gaps []
                  :diagnostics []})
      (let [compat (rp/check-stage-compatibility config policy rule decisions stage)
            mv-res (rp/validate-turn-end-max-vetoes config policy rule decisions stage)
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
                                                           fp)
                    advisory-gap-diags (when (and (= mode "review")
                                                  (= tid "antigravity-cli")
                                                  (= stage "pre-tool"))
                                         [{"code" "harness.no_inject_context"
                                           "severity" "advisory"
                                           "message" (str "Rule '" rule-id
                                                          "' in review mode on antigravity-cli pre-tool lacks native inject_context support")
                                           "rule_id" rule-id
                                           "stage" stage}])]
                (result/ok
                 {:placements [{:rule_id rule-id
                                :rule rule
                                :target_id tid
                                :stage stage
                                :tool (get rule "tool")
                                :mode mode
                                :kind kind
                                :autofix autofix
                                :max_vetoes (:value mv-res)
                                :wiring_status ws
                                :fail_policy fp
                                :enforcement_strength strength
                                :capability_gaps []
                                :bypass_surfaces (vec (or (:bypass-surfaces cap) []))}]
                  :fallbacks []
                  :gaps []
                  :diagnostics (or advisory-gap-diags [])}))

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
                  (if-let [found (try-candidates registry config policy target-ctx rule decisions
                                                 (downstream-candidates ordered-stages stage)
                                                 #{stage} max-hops)]
                    (fallback-placement-result config policy observed-wiring target-ctx rule decisions
                                               stage "fallback_downstream" failure-reason gap-entry found)
                    (result/err :resolve/fallback-exhausted
                                (str "Rule '" rule-id "' fallback_downstream from stage '" stage
                                     "' exhausted with no compatible supported stage: " failure-reason)
                                ["rules" rule-id "stages" stage]))

                  (= gap-strategy "fallback_sibling_surface")
                  (if-let [found (try-candidates registry config policy target-ctx rule decisions
                                                 (sibling-candidates config stage)
                                                 #{stage} max-hops)]
                    (fallback-placement-result config policy observed-wiring target-ctx rule decisions
                                               stage "fallback_sibling_surface" failure-reason gap-entry found)
                    (result/err :resolve/fallback-exhausted
                                (str "Rule '" rule-id "' fallback_sibling_surface from stage '" stage
                                     "' exhausted with no compatible sibling stage: " failure-reason)
                                ["rules" rule-id "stages" stage]))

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
                                    :mode "review"
                                    :kind "review"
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
                  (let [exc (rp/find-exception policy rule-id)
                        audit-reason (rp/exception-audit-reason exc)
                        mitigation (when (map? exc) (get exc "mitigation"))]
                    (if-not audit-reason
                      (result/err :resolve/missing-audit-exception
                                  (str "Rule '" rule-id
                                       "' requested degrade_to_prose_with_exception on stage '" stage
                                       "' without a non-empty audit_reason in policy.exceptions")
                                  ["rules" rule-id "on_capability_gap"])
                      (let [gap-with-mit (cond-> gap-entry
                                           (rp/non-blank-string? mitigation)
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
