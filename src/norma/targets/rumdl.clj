(ns norma.targets.rumdl
  "Pure staged config composer for `rumdl` emitting canonical `.rumdl.toml`."
  (:require
   [norma.codec.toml :as toml]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(defn- normalize-config-map
  "Split fragment `config` into top-level TOML sections (`global` and rule/table sections)."
  [cfg]
  (reduce-kv
   (fn [acc k v]
     (let [ks (if (keyword? k) (name k) (str k))]
       (cond
         (= ks "global")
         (update acc "global" #(merge (or % {}) v))

         (map? v)
         (update acc ks #(merge (or % {}) v))

         :else
         (assoc-in acc ["global" ks] v))))
   {}
   (or cfg {})))

(def empty-state
  "Identity state for `rumdl` composition."
  {:empty? true
   :enabled (sorted-map)
   :disabled (sorted-map)
   :cfg (common/empty-tracked-map)})

(defn combine-states
  "Associatively combine two intermediate `rumdl` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :enabled (common/combine-code-maps (:enabled s1) (:enabled s2))
     :disabled (common/combine-code-maps (:disabled s1) (:disabled s2))
     :cfg (common/combine-tracked-maps (:cfg s1) (:cfg s2) [] "rumdl")}))

(defn rules->state
  "Fold resolved `rumdl` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc {:keys [rule-id fragment]}]
       (combine-states
        acc
        {:empty? false
         :enabled (common/record-codes (sorted-map) (get fragment "enable" []) rule-id)
         :disabled (common/record-codes (sorted-map) (get fragment "disable" []) rule-id)
         :cfg (common/merge-tracked-map (common/empty-tracked-map)
                                        (normalize-config-map (get fragment "config"))
                                        rule-id
                                        []
                                        "rumdl"
                                        true)}))
     empty-state
     active)))

(defn emit-state
  "Emit canonical `.rumdl.toml` from an intermediate `rumdl` composer state."
  [{:keys [empty? enabled disabled cfg]}]
  (if empty?
    (result/ok (sorted-map))
    (let [overlap-errs (common/overlap-conflicts
                        "rumdl"
                        ["global" "enable"]
                        enabled
                        disabled
                        #(str "rule code '" % "' is both enabled and disabled"))
          all-errs (into (vec (:errors cfg)) overlap-errs)]
      (if (seq all-errs)
        (result/errors all-errs)
        (let [base (:data cfg)
              global-sec (cond-> (get base "global" {})
                           (seq enabled) (assoc "enable" (vec (sort (keys enabled))))
                           (seq disabled) (assoc "disable" (vec (sort (keys disabled)))))
              doc (cond-> (dissoc base "global")
                    (seq global-sec) (assoc "global" global-sec))]
          (result/let-ok [content (toml/emit-string doc)]
                         (result/ok (sorted-map ".rumdl.toml" content))))))))

(defn compose-stage
  "Compose resolved `rumdl` rules for one stage into `{:ok true :value {\".rumdl.toml\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(defn compose-root-projection
  "Emit root-synced `.rumdl.toml` for IDE/LSP visibility."
  [stage-ctx rules opts]
  (let [existing (get-in opts [:composed-files ".rumdl.toml"])]
    (if (string? existing)
      (result/ok (sorted-map ".rumdl.toml" existing))
      (result/let-ok [files (compose-stage stage-ctx rules)]
                     (if-let [content (get files ".rumdl.toml")]
                       (result/ok (sorted-map ".rumdl.toml" content))
                       (result/ok (sorted-map)))))))

(def target-spec
  "Pure target specification for `rumdl`."
  {:id "rumdl"
   :shared-build-cache? false
   :compose compose-stage
   :root-projection compose-root-projection})
