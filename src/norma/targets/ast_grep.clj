(ns norma.targets.ast-grep
  "Pure staged config composer for `ast-grep` emitting `sgconfig.yml` and `ast-grep-rules/<id>.yml`."
  (:require
   [clojure.string :as str]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(def ^:private mode->severity
  {"block" "error"
   "remind" "warning"
   "review" "info"
   "error" "error"
   "warn" "warning"
   "advisory" "info"})

(defn- sanitize-rule-id
  ^String [^String rule-id]
  (-> rule-id
      (str/replace #"[^A-Za-z0-9._-]+" "-")
      (str/replace #"-+" "-")
      (str/replace #"^-|-$" "")))

(defn- rule-doc
  [slug {:keys [mode fragment]}]
  (let [sev (or (get fragment "severity") (get mode->severity mode "error"))]
    (cond-> {"id" slug
             "language" (get fragment "language")
             "message" (get fragment "message")
             "rule" (get fragment "rule")
             "severity" sev}
      (some? (get fragment "fix")) (assoc "fix" (get fragment "fix"))
      (some? (get fragment "note")) (assoc "note" (get fragment "note"))
      (seq (get fragment "files")) (assoc "files" (vec (sort (distinct (get fragment "files")))))
      (seq (get fragment "ignores")) (assoc "ignores" (vec (sort (distinct (get fragment "ignores"))))))))

(def empty-state
  "Identity state for `ast-grep` composition."
  {:empty? true
   :by-slug (sorted-map)
   :errors []})

(defn combine-states
  "Associatively combine two intermediate `ast-grep` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    (reduce-kv
     (fn [acc slug {:keys [rule-id doc] :as entry}]
       (if-let [prev (get-in acc [:by-slug slug])]
         (if (and (= (:rule-id prev) rule-id) (= (:doc prev) doc))
           acc
           (update acc :errors conj
                   (common/conflict-error
                    "ast-grep"
                    ["ast-grep-rules" (str slug ".yml")]
                    (:rule-id prev)
                    rule-id
                    (if (= (:rule-id prev) rule-id)
                      "duplicate rule_id with incompatible ast-grep definitions"
                      (str "rule IDs collide on sanitized slug '" slug "'")))))
         (assoc-in acc [:by-slug slug] entry)))
     {:empty? false
      :by-slug (:by-slug s1)
      :errors (into (vec (:errors s1)) (:errors s2))}
     (:by-slug s2))))

(defn rules->state
  "Fold resolved `ast-grep` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc entry]
       (let [rid (:rule-id entry)
             slug (sanitize-rule-id rid)
             doc (rule-doc slug entry)]
         (combine-states
          acc
          {:empty? false
           :by-slug (sorted-map slug {:rule-id rid :doc doc})
           :errors []})))
     empty-state
     active)))

(defn emit-state
  "Emit `sgconfig.yml` and `ast-grep-rules/<slug>.yml` from an intermediate `ast-grep` state."
  [{:keys [empty? by-slug errors]}]
  (cond
    empty?
    (result/ok (sorted-map))

    (seq errors)
    (result/errors errors)

    :else
    (result/let-ok
     [sgconfig-str (yaml/emit-string {"ruleDirs" ["ast-grep-rules"]})
      rule-files
      (result/collect
       (map (fn [[slug {:keys [doc]}]]
              (result/map-ok (yaml/emit-string doc)
                             (fn [s] [(str "ast-grep-rules/" slug ".yml") s])))
            by-slug))]
     (result/ok (into (sorted-map "sgconfig.yml" sgconfig-str) rule-files)))))

(defn compose-stage
  "Compose resolved `ast-grep` rules for one stage into `sgconfig.yml` and `ast-grep-rules/<slug>.yml`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(def target-spec
  "Pure target specification for `ast-grep`."
  {:id "ast-grep"
   :shared-build-cache? false
   :compose compose-stage})
