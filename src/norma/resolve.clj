(ns norma.resolve
  "Pure-core policy resolution, capability-gap fallback, and enforcement projection engine.

  Orchestrates `norma.resolve.policy` (precedence, overrides, compatibility),
  `norma.resolve.capability` (capability lookup, fallback ladders, strength),
  and `norma.resolve.project` (`check-plan`, `effective-enforcement`,
  `stage-buckets`, `root-projections`, `shared_build_cache`)."
  (:refer-clojure :exclude [resolve])
  (:require
   [norma.resolve.capability :as rcap]
   [norma.resolve.policy :as rp]
   [norma.resolve.project :as rproj]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

(defn check-stage-compatibility
  "Validate `(rule, stage)` against the data-driven compatibility matrix in `config`.

  Returns `{:compatible? bool :reasons [{:code ... :message ...}]}`."
  [config policy rule decisions stage]
  (rp/check-stage-compatibility config policy rule decisions stage))

(defn compute-enforcement-strength
  "Compute `enforcement_strength` from `config.compatibility.modalities`, `determinism`, and `fail_policy`."
  [config modality determinism fail-policy]
  (rcap/compute-enforcement-strength config modality determinism fail-policy))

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

(defn resolve-placements
  "Resolve layered policies against a check catalog and pinned capability registry,
  producing `check-plan`, `stage-buckets`, `root-projections`, and placement state
  ready for `build-effective-enforcement` once observed wiring is audited.

  Input map keys:
  - `:catalog` — canonical `check-fragments` map (or `:checks` vector)
  - `:policy` — `norma-policy` map (or `:policies` vector of `{:layer :source :data}` descriptors)
  - `:registry` — loaded `norma.capabilities` registry
  - `:config` — optional resolved `norma.defaults` config map (defaults to shipped `defaults.yaml`)
  - `:stage-flags` — optional map `{tool {stage {flag val}}}` for `shared_build_cache` checks
  - `:policy-digest`, `:provenance-ref`, `:traces-to` — optional metadata

  Returns `(result/ok placement-state)` or `(result/errors [...])`."
  [input]
  (if-not (map? input)
    (result/err :resolve/invalid-input "Resolver input must be a map")
    (result/let-ok
     [config (rp/resolve-config input)
      checks (rp/normalize-checks input)
      policy (rp/normalize-policy input)
      _ (rp/validate-exceptions-syntax policy)]
     (let [registry (or (:registry input) {:harness-specs nil :snapshots {"forge" {} "git_runner" {} "harness" {}}})
           stage-flags (or (:stage-flags input) (:stage_flags input) {})
           targets-meta (rp/effective-targets-meta config policy)
           {:keys [contexts harnesses forge git-runner target-ids]} (resolve-target-contexts policy)
           sorted-checks (vec (sort-by #(get % "rule_id") checks))
           rule-results
           (mapv
            (fn [rule]
              (let [rule-id (get rule "rule_id")
                    base-decisions (rp/evaluate-rule-decisions config policy targets-meta rule nil)
                    target-decisions (into (sorted-map)
                                           (keep (fn [tid]
                                                   (when (contains? (get-in policy ["target_overrides" tid]) rule-id)
                                                     [tid (rp/evaluate-rule-decisions config policy targets-meta rule tid)])))
                                           target-ids)]
                (result/let-ok
                 [override-audit (rp/validate-block-with-override policy rule base-decisions)
                  _ (rp/validate-inline-directives-policy policy rule base-decisions)
                  ctx-results
                  (result/collect
                   (for [tctx contexts
                         :let [primary-tid (or (:harness tctx) (:forge tctx) (:git-runner tctx))
                               decisions (rp/evaluate-rule-decisions config policy targets-meta rule primary-tid)
                               stages (vec (or (rp/decision-val decisions "stages") []))]
                         stage stages
                         :let [stage-tid (rcap/target-id-for-stage tctx stage)
                               stage-decisions (if (and stage-tid (not= stage-tid primary-tid))
                                                 (rp/evaluate-rule-decisions config policy targets-meta rule stage-tid)
                                                 decisions)]]
                     (rcap/resolve-rule-stage registry config policy {}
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
        (let [all-placements (rproj/dedupe-placements (mapcat :placements resolved-rules))
              all-fallbacks (vec (distinct (mapcat :fallbacks resolved-rules)))
              all-rule-gaps (into {} (map (fn [r] [(:rule_id r) (:gaps r)])) resolved-rules)
              require-anchor? (true? (get-in config ["policy" "require_non_bypassable_security_anchor"]))
              placements-by-rule (group-by :rule_id all-placements)
              anchor-by-rule
              (into {}
                    (map (fn [r]
                           (let [rid (:rule_id r)
                                 ps (get placements-by-rule rid [])
                                 has-anchor? (boolean (some #(rcap/non-bypassable-anchor-placement?
                                                              registry config forge %)
                                                            ps))]
                             [rid has-anchor?])))
                    resolved-rules)
              bypassable-diags
              (if require-anchor?
                (vec
                 (keep (fn [r]
                         (let [rid (:rule_id r)
                               mode (rp/decision-val (:decisions r) "mode")]
                           (when (and (rp/security-or-safety-rule? (:rule r))
                                      (not= mode "off")
                                      (not (get anchor-by-rule rid)))
                             {"code" "bypassable_only_gate"
                              "severity" "warning"
                              "message" (str "Security/safety rule '" rid
                                             "' has no non-bypassable anchor (os-sandbox, merge-gate, or local nix-check for local-nix repos)")
                              "rule_id" rid})))
                       resolved-rules))
                [])
              sbc (rproj/check-shared-build-cache config policy targets-meta stage-flags all-placements)]
          (if (seq (:errors sbc))
            (result/errors (:errors sbc))
            (let [all-diagnostics (vec (distinct (concat (mapcat :diagnostics resolved-rules)
                                                         bypassable-diags
                                                         (:diagnostics sbc))))
                  stage-buckets (rproj/build-stage-buckets config targets-meta (:collapsed sbc) all-placements)
                  root-projections (rproj/build-root-projections config policy targets-meta stage-buckets)
                  check-plan (rproj/build-check-plan input config policy stage-buckets all-placements
                                                     root-projections all-fallbacks all-diagnostics)]
              (result/ok {:input input
                          :config config
                          :policy policy
                          :registry registry
                          :harnesses harnesses
                          :forge forge
                          :git-runner git-runner
                          :target-ids target-ids
                          :sorted-checks sorted-checks
                          :resolved-rules resolved-rules
                          :all-placements all-placements
                          :all-rule-gaps all-rule-gaps
                          :anchor-by-rule anchor-by-rule
                          :bypassable-diags bypassable-diags
                          :sbc sbc
                          :stage-buckets stage-buckets
                          :root-projections root-projections
                          :check-plan check-plan})))))))))

(defn build-effective-enforcement
  "Apply `observed-wiring` onto a `resolve-placements` result and project the complete
  resolution IR (`:explain`, `:check-plan`, `:effective-enforcement`, `:stage-buckets`,
  `:root-projections`)."
  ([placement-state]
   (build-effective-enforcement placement-state {}))
  ([{:keys [input config policy registry harnesses forge git-runner target-ids
            sorted-checks resolved-rules all-placements all-rule-gaps
            anchor-by-rule bypassable-diags sbc stage-buckets
            root-projections check-plan]}
    observed-wiring]
   (let [obs (or observed-wiring {})
         wired-placements (mapv (fn [p]
                                  (assoc p :wiring_status
                                         (rcap/lookup-wiring-status obs config (:target_id p) (:stage p))))
                                all-placements)
         placements-by-rule (group-by :rule_id wired-placements)
         inline-enabled-rules (set (keep (fn [r]
                                           (when (true? (rp/decision-val (:decisions r) "allow_inline_directives"))
                                             (:rule_id r)))
                                         resolved-rules))
         effective-enforcement (rproj/build-effective-enforcement input registry config target-ids
                                                                  sorted-checks wired-placements
                                                                  all-rule-gaps anchor-by-rule
                                                                  {:policy policy
                                                                   :as-of (:as-of input)
                                                                   :inline-enabled-rules inline-enabled-rules})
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
     {:explain explain-ir
      :check-plan check-plan
      :effective-enforcement effective-enforcement
      :stage-buckets stage-buckets
      :root-projections root-projections})))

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
  (result/map-ok
   (resolve-placements input)
   (fn [placement-state]
     (build-effective-enforcement placement-state
                                  (or (:observed-wiring input)
                                      (:observed_wiring input)
                                      {})))))

(def resolve
  "Alias for `resolve-policy`."
  resolve-policy)
