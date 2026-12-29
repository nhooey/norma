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
   :disabled (sorted-set)
   :ignore (sorted-set)})

(defn combine-states
  "Associatively combine two intermediate `statix` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :disabled (into (:disabled s1) (:disabled s2))
     :ignore (into (:ignore s1) (:ignore s2))}))

(defn rules->state
  "Fold resolved `statix` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc {:keys [fragment]}]
       (combine-states
        acc
        {:empty? false
         :disabled (into (sorted-set) (map str) (get fragment "disabled" []))
         :ignore (into (sorted-set) (map str) (get fragment "ignore" []))}))
     empty-state
     active)))

(defn emit-state
  "Emit canonical `statix.toml` from an intermediate `statix` composer state."
  [{:keys [empty? disabled ignore]}]
  (if empty?
    (result/ok (sorted-map))
    (let [doc (cond-> (sorted-map)
                (seq disabled) (assoc "disabled" (vec (sort disabled)))
                (seq ignore) (assoc "ignore" (vec (sort ignore))))]
      (result/let-ok [content (toml/emit-string doc)]
                     (result/ok (sorted-map "statix.toml" content))))))

(defn compose-stage
  "Compose resolved `statix` rules for one stage into `{:ok true :value {\"statix.toml\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(def target-spec
  "Pure target specification for `statix`."
  {:id "statix"
   :shared-build-cache? false
   :compose compose-stage})
