(ns norma.targets.shellcheck
  "Pure staged config composer for `shellcheck` emitting `.shellcheckrc` and `shellcheck.flags`."
  (:require
   [clojure.string :as str]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(def ^:private rc-supported-options
  #{"shell" "external-sources" "source-path"})

(defn- format-rc-value
  [v]
  (cond
    (boolean? v) (if v "true" "false")
    (keyword? v) (name v)
    :else (str v)))

(defn- render-shellcheckrc
  [enabled disabled opts-data]
  (let [rc-opts (into (sorted-map)
                      (filter (fn [[k _]] (contains? rc-supported-options k)))
                      opts-data)
        lines (cond-> []
                (seq disabled) (conj (str "disable=" (str/join "," (sort (keys disabled)))))
                (seq enabled) (conj (str "enable=" (str/join "," (sort (keys enabled)))))
                true (into (map (fn [[k v]] (str k "=" (format-rc-value v)))) rc-opts))]
    (if (seq lines)
      (str (str/join "\n" lines) "\n")
      "\n")))

(defn- render-flags
  [enabled disabled opts-data extra-flags]
  (let [derived (cond-> []
                  (contains? opts-data "shell")
                  (conj (str "--shell=" (format-rc-value (get opts-data "shell"))))

                  (contains? opts-data "severity")
                  (conj (str "--severity=" (format-rc-value (get opts-data "severity"))))

                  (true? (get opts-data "external-sources"))
                  (conj "--external-sources")

                  (contains? opts-data "source-path")
                  (conj (str "--source-path=" (format-rc-value (get opts-data "source-path"))))

                  (seq enabled)
                  (conj (str "--enable=" (str/join "," (sort (keys enabled)))))

                  (seq disabled)
                  (conj (str "--exclude=" (str/join "," (sort (keys disabled))))))
        all-flags (sort (distinct (concat derived extra-flags)))]
    (if (seq all-flags)
      (str (str/join "\n" all-flags) "\n")
      "\n")))

(def empty-state
  "Identity state for `shellcheck` composition."
  {:empty? true
   :enabled (sorted-map)
   :disabled (sorted-map)
   :opts (common/empty-tracked-map)
   :flags (sorted-set)})

(defn combine-states
  "Associatively combine two intermediate `shellcheck` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :enabled (common/combine-code-maps (:enabled s1) (:enabled s2))
     :disabled (common/combine-code-maps (:disabled s1) (:disabled s2))
     :opts (common/combine-tracked-maps (:opts s1) (:opts s2) [] "shellcheck")
     :flags (into (:flags s1) (:flags s2))}))

(defn rules->state
  "Fold resolved `shellcheck` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc {:keys [rule-id fragment]}]
       (let [opts-map (merge (or (get fragment "options") {})
                             (or (get fragment "config") {}))]
         (combine-states
          acc
          {:empty? false
           :enabled (common/record-codes (sorted-map) (get fragment "enable" []) rule-id)
           :disabled (common/record-codes (sorted-map) (get fragment "disable" []) rule-id)
           :opts (common/merge-tracked-map (common/empty-tracked-map)
                                           opts-map
                                           rule-id
                                           []
                                           "shellcheck"
                                           true)
           :flags (into (sorted-set) (map str) (get fragment "flags" []))})))
     empty-state
     active)))

(defn emit-state
  "Emit canonical `.shellcheckrc` and `shellcheck.flags` from an intermediate
  `shellcheck` composer state."
  [{:keys [empty? enabled disabled opts flags]}]
  (if empty?
    (result/ok (sorted-map))
    (let [overlap-errs (common/overlap-conflicts
                        "shellcheck"
                        ["enable"]
                        enabled
                        disabled
                        #(str "check '" % "' is both enabled and disabled"))
          all-errs (into (vec (:errors opts)) overlap-errs)]
      (if (seq all-errs)
        (result/errors all-errs)
        (let [opts-data (:data opts)]
          (result/ok (sorted-map
                      ".shellcheckrc" (render-shellcheckrc enabled disabled opts-data)
                      "shellcheck.flags" (render-flags enabled disabled opts-data flags))))))))

(defn compose-stage
  "Compose resolved `shellcheck` rules for one stage into `{:ok true :value {\".shellcheckrc\" ... \"shellcheck.flags\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(def target-spec
  "Pure target specification for `shellcheck`."
  {:id "shellcheck"
   :shared-build-cache? false
   :compose compose-stage})
