(ns norma.resolve.project
  "Pure Resolution IR projections (`check-plan`, `effective-enforcement`,
  `stage-buckets`, `root-projections`) and `shared_build_cache` divergence checks."
  (:require
   [clojure.string :as str]
   [norma.capabilities :as caps]
   [norma.resolve.capability :as rcap]
   [norma.resolve.policy :as rp]
   [norma.result :as result]
   [norma.schema :as schema]
   [norma.suppress :as suppress]))

(set! *warn-on-reflection* true)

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

(def ^:private root-projection-stage-priority
  ["post-edit" "pre-commit" "nix-check" "pre-push" "pr-check" "merge-gate" "turn-end" "pre-tool" "periodic"])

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
                            (select-keys frag ["lints" "config" "options"]))]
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

(defn check-shared-build-cache
  "Detect divergent flags across stages for tools with `shared_build_cache: true`."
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
       (let [tmeta (rp/target-meta-for-tool targets-meta tool)]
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
;; Projections: stage-buckets, root-projections, check-plan, effective-enforcement
;; ---------------------------------------------------------------------------

(defn dedupe-placements
  "Deduplicate placements by `[target_id stage rule_id]` in deterministic sort order."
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

(defn build-stage-buckets
  "Group deduplicated placements into sorted per-`(stage, tool)` composer buckets."
  [_config targets-meta collapsed-flags placements]
  (let [by-stage-tool (group-by (juxt :stage :tool) placements)]
    (reduce-kv
     (fn [acc [stage tool] ps]
       (let [tmeta (rp/target-meta-for-tool targets-meta tool)
             uniq-rules (->> ps
                             (group-by :rule_id)
                             (sort-by key)
                             (mapv (fn [[_ entries]] (first entries))))
             autofix (or (some #(when (not= "none" (:autofix %)) (:autofix %)) uniq-rules)
                         "none")
             rule-modes (into (sorted-map)
                              (map (fn [p] [(:rule_id p) (schema/canonicalize-enforcement-mode (:mode p))]))
                              uniq-rules)]
         (assoc-in acc [stage tool]
                   (cond-> {:stage stage
                            :tool tool
                            :config_file (get tmeta "config_file")
                            :config_format (get tmeta "config_format")
                            :autofix autofix
                            :shared_build_cache (boolean (get tmeta "shared_build_cache"))
                            :rule_modes rule-modes
                            :rules (mapv (fn [p]
                                           (let [cmode (schema/canonicalize-enforcement-mode (:mode p))]
                                             {:rule_id (:rule_id p)
                                              :mode cmode
                                              :kind (or (:kind p) (if (= "review" cmode) "review" "fail"))
                                              :autofix (:autofix p)
                                              :rule (:rule p)}))
                                         uniq-rules)}
                     (contains? collapsed-flags tool)
                     (assoc :collapsed_flags (get collapsed-flags tool))))))
     {}
     (into (sorted-map) by-stage-tool))))

(defn build-root-projections
  "Compute optional IDE/LSP root config projections for tools supporting root projection."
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
                     (let [tmeta (rp/target-meta-for-tool targets-meta tool)]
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

(defn build-check-plan
  "Project resolved placements and stage buckets into a canonical `check-plan` map."
  [input config policy stage-buckets placements root-projections fallbacks diagnostics]
  (let [stages-map
        (reduce-kv
         (fn [acc stage tools-map]
           (let [stage-def (get-in config ["stages" stage])
                 stage-ps (filter #(= stage (:stage %)) placements)
                 fps (map :fail_policy stage-ps)
                 stage-fp (if (some #(= "fail_open" %) fps)
                            "fail_open"
                            (or (first fps) (get stage-def "default_fail_policy") "fail_closed"))
                 mvs (keep :max_vetoes stage-ps)
                 timeout-ms (or (get-in policy ["stages" stage "timeout_ms"])
                                (get stage-def "timeout_ms")
                                (get-in config ["limits" "default_stage_timeout_ms"] 30000))
                 stage-pol (get-in policy ["stages" stage] {})
                 planned-tools (into (sorted-map)
                                     (map (fn [[tool bucket]]
                                            [tool {"config_file" (:config_file bucket)
                                                   "config_format" (:config_format bucket)
                                                   "rules" (mapv :rule_id (:rules bucket))
                                                   "rule_modes" (into (sorted-map) (:rule_modes bucket))
                                                   "autofix" (:autofix bucket)
                                                   "shared_build_cache" (:shared_build_cache bucket)}]))
                                     tools-map)]
             (assoc acc stage
                    (cond-> {"enforcement_bucket" (get stage-def "enforcement_bucket")
                             "timeout_ms" timeout-ms
                             "fail_policy" stage-fp
                             "tools" planned-tools}
                      (seq mvs) (assoc "max_vetoes" (apply min mvs))
                      (rp/non-blank-string? (get stage-pol "baseline"))
                      (assoc "baseline" (get stage-pol "baseline"))
                      (rp/non-blank-string? (get stage-pol "ratchet"))
                      (assoc "ratchet" (get stage-pol "ratchet"))
                      (boolean? (get stage-pol "fail_on_stale_baseline"))
                      (assoc "fail_on_stale_baseline" (get stage-pol "fail_on_stale_baseline"))))))
         (sorted-map)
         stage-buckets)]
    (cond-> {"schema_version" "1.0"
             "stages" stages-map}
      (rp/non-blank-string? (:policy-digest input))
      (assoc "policy_digest" (:policy-digest input))

      (rp/non-blank-string? (:provenance-ref input))
      (assoc "provenance_ref" (:provenance-ref input))

      (some? (:traces-to input))
      (assoc "traces_to" (:traces-to input))

      (seq root-projections)
      (assoc "root_projections" root-projections)

      (seq fallbacks)
      (assoc "fallbacks" (vec fallbacks))

      (seq diagnostics)
      (assoc "diagnostics" (vec diagnostics))

      (seq (get policy "exceptions"))
      (assoc "exceptions" (vec (get policy "exceptions"))))))

(defn- empty-target-buckets
  []
  (into {} (map (fn [b] [b []])) rp/all-enforcement-buckets))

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

(defn build-effective-enforcement
  "Project resolved placements and gaps into a canonical `effective-enforcement` map."
  ([input registry config target-ids checks placements all-rule-gaps anchor-by-rule]
   (build-effective-enforcement input registry config target-ids checks placements all-rule-gaps anchor-by-rule {}))
  ([input registry config target-ids checks placements all-rule-gaps anchor-by-rule
    {:keys [policy as-of inline-enabled-rules]}]
   (let [initial-targets (into (sorted-map)
                               (map (fn [tid] [tid (empty-target-buckets)]))
                               target-ids)
         active-exceptions (remove #(suppress/exception-expired? % as-of)
                                   (get policy "exceptions" []))
         exceptions-by-rule (group-by #(get % "rule_id") active-exceptions)
         inline-set (set (or inline-enabled-rules #{}))
         targets-filled
         (reduce
          (fn [acc p]
            (let [tid (:target_id p)
                  bucket (get-in config ["stages" (:stage p) "enforcement_bucket"])
                  cmode (schema/canonicalize-enforcement-mode (:mode p))
                  kind (or (:kind p) (if (= "review" cmode) "review" "fail"))
                  entry {"rule_id" (:rule_id p)
                         "stage" (:stage p)
                         "tool" (:tool p)
                         "mode" cmode
                         "kind" kind
                         "wiring_status" (:wiring_status p)
                         "fail_policy" (:fail_policy p)
                         "enforcement_strength" (:enforcement_strength p)
                         "capability_gaps" (vec (:capability_gaps p))
                         "bypass_surfaces" (vec (sort (distinct (:bypass_surfaces p))))}]
              (update-in acc [tid bucket] (fnil conj []) entry)))
          initial-targets
          placements)
         placements-by-rule (group-by :rule_id placements)
         blocking-placement? (fn [p]
                               (and (schema/blocking-enforcement-mode? (:mode p))
                                    (not= "review" (:kind p))))
         sorted-buckets (fn [ps]
                          (->> ps
                               (map #(get-in config ["stages" (:stage %) "enforcement_bucket"]))
                               distinct
                               (sort-by #(rp/index-of-vec rp/all-enforcement-buckets %))
                               vec))
         rule-summary
         (into (sorted-map)
               (map (fn [rule]
                      (let [rule-id (get rule "rule_id")
                            ps (get placements-by-rule rule-id [])
                            active-ps (remove #(= "off" (:mode %)) ps)
                            blocking-ps (filter blocking-placement? active-ps)
                            advisory-ps (remove blocking-placement? active-ps)
                            rule-excs (get exceptions-by-rule rule-id [])
                            has-broad-exc? (boolean (some suppress/broad-exception? rule-excs))
                            has-scoped-exc? (boolean (some suppress/scoped-exception? rule-excs))
                            inline-enabled? (contains? inline-set rule-id)
                            enforced-buckets (if has-broad-exc?
                                               []
                                               (sorted-buckets blocking-ps))
                            advisory-buckets (if has-broad-exc?
                                               (sorted-buckets active-ps)
                                               (sorted-buckets advisory-ps))
                            raw-strength (if (seq blocking-ps)
                                           (best-by-rank strength-rank
                                                         (map :enforcement_strength blocking-ps)
                                                         "inferential")
                                           (rcap/compute-enforcement-strength config
                                                                              (get rule "modality")
                                                                              "probabilistic"
                                                                              "fail_open"))
                            default-str (if (and (or has-broad-exc? inline-enabled?)
                                                 (= raw-strength "deterministic"))
                                          "bypassable_deterministic"
                                          raw-strength)
                            ws (if (seq enforced-buckets)
                                 (best-by-rank wiring-rank (map :wiring_status blocking-ps)
                                               (get-in config ["policy" "default_wiring_status"] "unverified"))
                                 "missing")
                            fp (if (seq enforced-buckets)
                                 (worst-by-rank fail-policy-rank (map :fail_policy blocking-ps) "fail_open")
                                 "fail_open")
                            gaps (vec (distinct (concat (get all-rule-gaps rule-id [])
                                                        (mapcat :capability_gaps active-ps))))
                            extra-bypass (cond-> []
                                           has-broad-exc? (conj "broad_exception")
                                           has-scoped-exc? (conj "scoped_exception")
                                           inline-enabled? (conj "inline_suppression_enabled"))
                            bypass (->> (concat (mapcat :bypass_surfaces active-ps) extra-bypass)
                                        distinct
                                        sort
                                        vec)
                            has-anchor? (and (boolean (get anchor-by-rule rule-id false))
                                             (not has-broad-exc?)
                                             (not inline-enabled?))
                            entry (cond-> {"highest_strength" default-str
                                           "enforced_buckets" enforced-buckets
                                           "advisory_buckets" advisory-buckets
                                           "wiring_status" ws
                                           "fail_policy" fp
                                           "has_non_bypassable_anchor" has-anchor?
                                           "capability_gaps" gaps
                                           "bypass_surfaces" bypass}
                                    (rp/non-blank-string? (get rule "provenance_ref"))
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
                                 (mapcat #(get (val %) "bypass_surfaces" []) rule-summary)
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
       (rp/non-blank-string? (:provenance-ref input))
       (assoc "provenance_ref" (:provenance-ref input))

       (some? (:traces-to input))
       (assoc "traces_to" (:traces-to input))))))
