(ns norma.targets.ruff
  "Pure staged config composer for `ruff` emitting canonical `ruff.toml`."
  (:require
   [norma.codec.toml :as toml]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(defn- merge-per-file-ignores
  [acc pfi]
  (reduce-kv
   (fn [m glob codes]
     (update m glob #(into (or % (sorted-set)) codes)))
   acc
   (or pfi {})))

(def empty-state
  "Identity state for `ruff` composition."
  {:empty? true
   :selected (sorted-map)
   :ext-selected (sorted-map)
   :ignored (sorted-map)
   :pfi (sorted-map)
   :opts (common/empty-tracked-map)})

(defn combine-states
  "Associatively combine two intermediate `ruff` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :selected (common/combine-code-maps (:selected s1) (:selected s2))
     :ext-selected (common/combine-code-maps (:ext-selected s1) (:ext-selected s2))
     :ignored (common/combine-code-maps (:ignored s1) (:ignored s2))
     :pfi (common/combine-code-maps (:pfi s1) (:pfi s2))
     :opts (common/combine-tracked-maps (:opts s1) (:opts s2) [] "ruff")}))

(defn rules->state
  "Fold resolved `ruff` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc {:keys [rule-id fragment]}]
       (combine-states
        acc
        {:empty? false
         :selected (common/record-codes (sorted-map) (get fragment "select" []) rule-id)
         :ext-selected (common/record-codes (sorted-map) (get fragment "extend_select" []) rule-id)
         :ignored (common/record-codes (sorted-map) (get fragment "ignore" []) rule-id)
         :pfi (merge-per-file-ignores (sorted-map) (get fragment "per_file_ignores"))
         :opts (common/merge-tracked-map (common/empty-tracked-map)
                                         (get fragment "options" {})
                                         rule-id
                                         []
                                         "ruff"
                                         true)}))
     empty-state
     active)))

(defn emit-state
  "Emit canonical `ruff.toml` from an intermediate `ruff` composer state."
  [{:keys [empty? selected ext-selected ignored pfi opts]}]
  (if empty?
    (result/ok (sorted-map))
    (let [all-selected (common/combine-code-maps selected ext-selected)
          overlap-errs (common/overlap-conflicts
                        "ruff"
                        ["lint" "select"]
                        all-selected
                        ignored
                        #(str "rule code '" % "' is both selected and ignored"))
          all-errs (into (vec (:errors opts)) overlap-errs)]
      (if (seq all-errs)
        (result/errors all-errs)
        (let [base-opts (:data opts)
              lint-from-opts (if (map? (get base-opts "lint")) (get base-opts "lint") {})
              pfi-doc (when (seq pfi)
                        (into (sorted-map)
                              (map (fn [[glob codes]] [glob (vec (sort codes))]))
                              pfi))
              lint-sec (cond-> lint-from-opts
                         (seq selected) (assoc "select" (vec (sort (keys selected))))
                         (seq ext-selected) (assoc "extend-select" (vec (sort (keys ext-selected))))
                         (seq ignored) (assoc "ignore" (vec (sort (keys ignored))))
                         (seq pfi-doc) (assoc "per-file-ignores" pfi-doc))
              doc (cond-> (dissoc base-opts "lint")
                    (seq lint-sec) (assoc "lint" lint-sec))]
          (result/let-ok [content (toml/emit-string doc)]
                         (result/ok (sorted-map "ruff.toml" content))))))))

(defn compose-stage
  "Compose resolved `ruff` rules for one stage into `{:ok true :value {\"ruff.toml\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(defn compose-root-projection
  "Emit root `ruff.toml` projection (`extend = \"...\"` pointer or root-synced config)."
  [stage-ctx rules {:keys [strategy source-config composed-files]}]
  (if (and (= "extend" strategy) (string? source-config))
    (result/let-ok [content (toml/emit-string {"extend" source-config})]
                   (result/ok (sorted-map "ruff.toml" content)))
    (let [existing (get composed-files "ruff.toml")]
      (if (string? existing)
        (result/ok (sorted-map "ruff.toml" existing))
        (result/let-ok [files (compose-stage stage-ctx rules)]
                       (if-let [content (get files "ruff.toml")]
                         (result/ok (sorted-map "ruff.toml" content))
                         (result/ok (sorted-map))))))))

(def target-spec
  "Pure target specification for `ruff`."
  {:id "ruff"
   :shared-build-cache? false
   :compose compose-stage
   :root-projection compose-root-projection})
