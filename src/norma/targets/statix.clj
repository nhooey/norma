(ns norma.targets.statix
  "Pure staged config composer for Nix `statix` emitting canonical `statix.toml`."
  (:require
   [norma.codec.toml :as toml]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(def empty-state
  "Identity state for `statix` composition."
  {:empty? true
   :enabled (sorted-map)
   :disabled (sorted-map)
   :ignore (sorted-set)
   :opts (common/empty-tracked-map)})

(defn combine-states
  "Associatively combine two intermediate `statix` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :enabled (common/combine-code-maps (:enabled s1) (:enabled s2))
     :disabled (common/combine-code-maps (:disabled s1) (:disabled s2))
     :ignore (into (:ignore s1) (:ignore s2))
     :opts (common/combine-tracked-maps (:opts s1) (:opts s2) [] "statix")}))

(defn rules->state
  "Fold resolved `statix` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc {:keys [rule-id fragment]}]
       (let [disabled-codes (concat (get fragment "disabled" [])
                                    (get fragment "disable" []))
             opts-map (merge (or (get fragment "options") {})
                             (or (get fragment "config") {}))]
         (combine-states
          acc
          {:empty? false
           :enabled (common/record-codes (sorted-map) (get fragment "enable" []) rule-id)
           :disabled (common/record-codes (sorted-map) disabled-codes rule-id)
           :ignore (into (sorted-set) (map str) (get fragment "ignore" []))
           :opts (common/merge-tracked-map (common/empty-tracked-map)
                                           opts-map
                                           rule-id
                                           []
                                           "statix"
                                           true)})))
     empty-state
     active)))

(defn emit-state
  "Emit canonical `statix.toml` from an intermediate `statix` composer state."
  [{:keys [empty? enabled disabled ignore opts]}]
  (if empty?
    (result/ok (sorted-map))
    (let [overlap-errs (common/overlap-conflicts
                        "statix"
                        ["disabled"]
                        enabled
                        disabled
                        #(str "lint '" % "' is both enabled and disabled"))
          all-errs (into (vec (:errors opts)) overlap-errs)]
      (if (seq all-errs)
        (result/errors all-errs)
        (let [doc (cond-> (into (sorted-map) (:data opts))
                    (seq disabled) (assoc "disabled" (vec (sort (keys disabled))))
                    (seq ignore) (assoc "ignore" (vec (sort ignore))))]
          (result/let-ok [content (toml/emit-string doc)]
                         (result/ok (sorted-map "statix.toml" content))))))))

(defn compose-stage
  "Compose resolved `statix` rules for one stage into `{:ok true :value {\"statix.toml\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(def target-spec
  "Pure target specification for `statix`."
  {:id "statix"
   :shared-build-cache? false
   :compose compose-stage})
