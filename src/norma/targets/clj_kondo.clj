(ns norma.targets.clj-kondo
  "Pure staged config composer for `clj-kondo` emitting canonical `clj-kondo.edn`."
  (:require
   [norma.codec.edn :as edn]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(def ^:private mode->level
  {"block" :error
   "remind" :warning
   "review" :warning
   "error" :error
   "warn" :warning
   "advisory" :warning})

(def ^:private level-str->kw
  {"error" :error
   "warning" :warning
   "warn" :warning
   "off" :off})

(defn- keywordize-keys-deep
  [x]
  (cond
    (map? x)
    (reduce-kv
     (fn [acc k v]
       (let [k' (if (string? k) (keyword k) k)]
         (assoc acc k' (keywordize-keys-deep v))))
     {}
     x)

    (vector? x)
    (mapv keywordize-keys-deep x)

    (set? x)
    (into #{} (map keywordize-keys-deep) x)

    :else x))

(defn- normalize-lint-as
  [lint-as-map]
  (reduce-kv
   (fn [acc k v]
     (let [ks (if (symbol? k) k (symbol (name k)))
           vs (if (symbol? v) v (symbol (name v)))]
       (assoc acc ks vs)))
   {}
   lint-as-map))

(defn- normalize-linter-entry
  [v default-level]
  (let [m (if (map? v) (keywordize-keys-deep v) {:level (get level-str->kw v v)})
        lvl (get m :level)]
    (cond-> m
      (string? lvl) (assoc :level (get level-str->kw lvl (keyword lvl)))
      (nil? lvl) (assoc :level default-level))))

(defn- normalize-fragment
  [{:keys [mode fragment]}]
  (let [default-level (get mode->level mode :error)
        raw-cfg (get fragment "config" {})
        cfg (reduce-kv
             (fn [acc k v]
               (let [kw (if (string? k) (keyword k) k)]
                 (assoc acc kw
                        (if (= kw :lint-as)
                          (normalize-lint-as v)
                          (keywordize-keys-deep v)))))
             {}
             raw-cfg)
        raw-linters (get fragment "linters" {})
        linters (reduce-kv
                 (fn [acc k v]
                   (let [kw (if (string? k) (keyword k) k)]
                     (assoc acc kw (normalize-linter-entry v default-level))))
                 {}
                 raw-linters)]
    (cond-> cfg
      (seq linters) (assoc :linters linters))))

(def empty-state
  "Identity state for `clj-kondo` composition."
  {:empty? true
   :tracked (common/empty-tracked-map)})

(defn combine-states
  "Associatively combine two intermediate `clj-kondo` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :tracked (common/combine-tracked-maps (:tracked s1) (:tracked s2) [] "clj-kondo")}))

(defn rules->state
  "Fold resolved `clj-kondo` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc entry]
       (combine-states
        acc
        {:empty? false
         :tracked (common/merge-tracked-map (common/empty-tracked-map)
                                            (normalize-fragment entry)
                                            (:rule-id entry)
                                            []
                                            "clj-kondo"
                                            false)}))
     empty-state
     active)))

(defn emit-state
  "Emit canonical `clj-kondo.edn` from an intermediate `clj-kondo` composer state."
  [{:keys [empty? tracked]}]
  (cond
    empty?
    (result/ok (sorted-map))

    (seq (:errors tracked))
    (result/errors (:errors tracked))

    :else
    (result/let-ok [content (edn/emit-string (:data tracked))]
                   (result/ok (sorted-map "clj-kondo.edn" content)))))

(defn compose-stage
  "Compose resolved `clj-kondo` rules for one stage into `{:ok true :value {\"clj-kondo.edn\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(defn compose-root-projection
  "Emit root-synced `.clj-kondo/config.edn` for IDE/LSP visibility."
  [stage-ctx rules opts]
  (let [existing (get-in opts [:composed-files "clj-kondo.edn"])]
    (if (string? existing)
      (result/ok (sorted-map ".clj-kondo/config.edn" existing))
      (result/let-ok [files (compose-stage stage-ctx rules)]
                     (if-let [content (get files "clj-kondo.edn")]
                       (result/ok (sorted-map ".clj-kondo/config.edn" content))
                       (result/ok (sorted-map)))))))

(def target-spec
  "Pure target specification for `clj-kondo`."
  {:id "clj-kondo"
   :shared-build-cache? false
   :compose compose-stage
   :root-projection compose-root-projection})
