(ns norma.targets.common
  "Shared pure immutable helpers for staged target config composers.

  Provides rule normalization, conflict-checked recursive map merging with
  per-leaf rule provenance, and code-set overlap detection with zero mutable state."
  (:require
   [norma.result :as result]))

(set! *warn-on-reflection* true)

(defn normalize-entry
  "Normalize either a resolved stage-bucket entry (`{:rule_id :mode :rule}`) or a raw
  rule map (`{\"rule_id\" ... \"fragment\" ...}`) into `{:rule-id :mode :fragment}`."
  [entry]
  (if (contains? entry :rule)
    {:rule-id (or (:rule_id entry) (get-in entry [:rule "rule_id"]))
     :mode (or (:mode entry) (get-in entry [:rule "default_placement" "mode"]) "error")
     :fragment (or (get-in entry [:rule "fragment"]) {})}
    {:rule-id (get entry "rule_id")
     :mode (or (get-in entry ["default_placement" "mode"]) "error")
     :fragment (or (get entry "fragment") {})}))

(defn active-rules
  "Return normalized, deduplicated, deterministically sorted active rules (excluding mode \"off\")."
  [rules]
  (->> rules
       (map normalize-entry)
       (remove #(= "off" (:mode %)))
       (sort-by :rule-id)
       distinct
       vec))

(defn conflict-error
  "Construct a `:compose/conflict` error naming both conflicting rule IDs in sorted order."
  [tool path id-a id-b detail]
  (let [[r1 r2] (sort [id-a id-b])]
    (result/error {:code :compose/conflict
                   :message (str "Conflicting " tool " setting at " (pr-str path)
                                 " between rules '" r1 "' and '" r2 "': " detail)
                   :path path
                   :tool tool
                   :rule_ids [r1 r2]})))

(defn empty-tracked-map
  "Return an empty immutable tracked-map accumulator `{:data {} :prov {} :errors []}`."
  []
  {:data {}
   :prov {}
   :errors []})

(defn- normalize-key
  [k stringify-keys?]
  (if stringify-keys?
    (if (keyword? k) (name k) (str k))
    k))

(defn record-prov-leaves
  "Record `rule-id` provenance at `path` and every nested leaf path inside `v`."
  ([prov path v rule-id]
   (record-prov-leaves prov path v rule-id true))
  ([prov path v rule-id stringify-keys?]
   (if (map? v)
     (reduce-kv
      (fn [p k sub-v]
        (let [k' (normalize-key k stringify-keys?)]
          (record-prov-leaves p (conj path k') sub-v rule-id stringify-keys?)))
      (assoc prov path rule-id)
      v)
     (assoc prov path rule-id))))

(defn- normalize-map-keys-deep
  [v stringify-keys?]
  (if (and stringify-keys? (map? v))
    (reduce-kv
     (fn [acc k sub-v]
       (assoc acc (normalize-key k true) (normalize-map-keys-deep sub-v true)))
     {}
     v)
    v))

(defn merge-tracked-map
  "Purely and recursively merge `incoming` (tagged with `rule-id`) into `acc`
  (`{:data m :prov p :errors errs}`), threading `:errors` immutably on conflict."
  ([acc incoming rule-id path tool]
   (merge-tracked-map acc incoming rule-id path tool true))
  ([acc incoming rule-id path tool stringify-keys?]
   (reduce-kv
    (fn [{:keys [data prov errors] :as state} k v]
      (let [k' (normalize-key k stringify-keys?)
            v' (normalize-map-keys-deep v stringify-keys?)
            p (conj path k')
            has-k? (contains? data k')
            prev (get data k')]
        (cond
          (not has-k?)
          {:data (assoc data k' v')
           :prov (record-prov-leaves prov p v' rule-id stringify-keys?)
           :errors errors}

          (and (map? prev) (map? v'))
          (let [sub (merge-tracked-map {:data prev :prov prov :errors errors}
                                       v'
                                       rule-id
                                       p
                                       tool
                                       stringify-keys?)]
            {:data (assoc data k' (:data sub))
             :prov (:prov sub)
             :errors (:errors sub)})

          (= prev v')
          state

          :else
          (update state :errors conj
                  (conflict-error tool p (get prov p rule-id) rule-id
                                  (str (pr-str prev) " vs " (pr-str v')))))))
    acc
    (or incoming {}))))

(defn- copy-subtree-prov
  [target-prov source-prov path v]
  (if (map? v)
    (reduce-kv
     (fn [p k sub-v]
       (copy-subtree-prov p source-prov (conj path k) sub-v))
     (if (contains? source-prov path)
       (assoc target-prov path (get source-prov path))
       target-prov)
     v)
    (if (contains? source-prov path)
      (assoc target-prov path (get source-prov path))
      target-prov)))

(defn- combine-tracked-node
  [data-a prov-a data-b prov-b path tool errors]
  (reduce-kv
   (fn [{:keys [data prov errors] :as state} k v-b]
     (let [p (conj path k)
           has-k? (contains? data k)
           v-a (get data k)]
       (cond
         (not has-k?)
         {:data (assoc data k v-b)
          :prov (copy-subtree-prov prov prov-b p v-b)
          :errors errors}

         (and (map? v-a) (map? v-b))
         (let [sub (combine-tracked-node v-a prov v-b prov-b p tool errors)]
           {:data (assoc data k (:data sub))
            :prov (:prov sub)
            :errors (:errors sub)})

         (= v-a v-b)
         state

         :else
         (update state :errors conj
                 (conflict-error tool p (get prov p "unknown") (get prov-b p "unknown")
                                 (str (pr-str v-a) " vs " (pr-str v-b)))))))
   {:data data-a
    :prov prov-a
    :errors errors}
   data-b))

(defn combine-tracked-maps
  "Associatively combine two tracked-map states `{:data :prov :errors}` without mutable state."
  [state-a state-b path tool]
  (combine-tracked-node (:data state-a)
                        (:prov state-a)
                        (:data state-b)
                        (:prov state-b)
                        path
                        tool
                        (into (vec (:errors state-a)) (:errors state-b))))

(defn record-codes
  "Record `rule-id` against each code in `codes` in a sorted map of `code -> sorted-set`."
  [acc codes rule-id]
  (reduce
   (fn [m code]
     (update m code (fnil conj (sorted-set)) rule-id))
   acc
   codes))

(defn combine-code-maps
  "Associatively combine two `code -> sorted-set` provenance maps."
  [m1 m2]
  (into (sorted-map) (merge-with into m1 m2)))

(defn overlap-conflicts
  "Return a vector of `:compose/conflict` errors for codes present in both `enable-map` and `disable-map`."
  [tool base-path enable-map disable-map detail-fn]
  (into []
        (for [code (sort (keys enable-map))
              :when (contains? disable-map code)]
          (let [id-a (first (get enable-map code))
                id-b (first (get disable-map code))]
            (conflict-error tool (conj base-path code) id-a id-b (detail-fn code))))))
