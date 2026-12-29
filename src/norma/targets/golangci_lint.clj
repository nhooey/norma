(ns norma.targets.golangci-lint
  "Pure staged config composer for `golangci-lint` v2 emitting canonical `.golangci.yaml`."
  (:require
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(def ^:const output-filename
  "Canonical v2 `golangci-lint` configuration filename."
  ".golangci.yaml")

(defn- canonical-rule-key
  "Deterministic sort key for deduplicating exclusion rule maps."
  [m]
  (pr-str (into (sorted-map) m)))

(defn- merge-exclusion-rules
  [r1 r2]
  (let [by-key (into (sorted-map)
                     (map (fn [m] [(canonical-rule-key m) m]))
                     (concat r1 r2))]
    (vec (vals by-key))))

(def empty-state
  "Identity state for `golangci-lint` v2 composition."
  {:empty? true
   :default (common/empty-tracked-map)
   :enabled (sorted-map)
   :disabled (sorted-map)
   :settings (common/empty-tracked-map)
   :exclusion-presets (sorted-set)
   :exclusion-rules []
   :formatter-enabled (sorted-set)
   :formatter-settings (common/empty-tracked-map)})

(defn combine-states
  "Associatively combine two intermediate `golangci-lint` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :default (common/combine-tracked-maps (:default s1)
                                           (:default s2)
                                           ["linters"]
                                           "golangci-lint")
     :enabled (common/combine-code-maps (:enabled s1) (:enabled s2))
     :disabled (common/combine-code-maps (:disabled s1) (:disabled s2))
     :settings (common/combine-tracked-maps (:settings s1)
                                            (:settings s2)
                                            ["linters" "settings"]
                                            "golangci-lint")
     :exclusion-presets (into (:exclusion-presets s1) (:exclusion-presets s2))
     :exclusion-rules (merge-exclusion-rules (:exclusion-rules s1) (:exclusion-rules s2))
     :formatter-enabled (into (:formatter-enabled s1) (:formatter-enabled s2))
     :formatter-settings (common/combine-tracked-maps (:formatter-settings s1)
                                                      (:formatter-settings s2)
                                                      ["formatters" "settings"]
                                                      "golangci-lint")}))

(defn rules->state
  "Fold resolved `golangci-lint` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc {:keys [rule-id fragment]}]
       (let [default-map (if (contains? fragment "default")
                           {"default" (get fragment "default")}
                           {})
             exclusions (get fragment "exclusions" {})
             formatters (get fragment "formatters" {})]
         (combine-states
          acc
          {:empty? false
           :default (common/merge-tracked-map (common/empty-tracked-map)
                                              default-map
                                              rule-id
                                              ["linters"]
                                              "golangci-lint"
                                              true)
           :enabled (common/record-codes (sorted-map) (get fragment "enable" []) rule-id)
           :disabled (common/record-codes (sorted-map) (get fragment "disable" []) rule-id)
           :settings (common/merge-tracked-map (common/empty-tracked-map)
                                               (get fragment "settings" {})
                                               rule-id
                                               ["linters" "settings"]
                                               "golangci-lint"
                                               true)
           :exclusion-presets (into (sorted-set) (get exclusions "presets" []))
           :exclusion-rules (vec (get exclusions "rules" []))
           :formatter-enabled (into (sorted-set) (get formatters "enable" []))
           :formatter-settings (common/merge-tracked-map (common/empty-tracked-map)
                                                         (get formatters "settings" {})
                                                         rule-id
                                                         ["formatters" "settings"]
                                                         "golangci-lint"
                                                         true)})))
     empty-state
     active)))

(defn emit-state
  "Emit canonical v2 `.golangci.yaml` from an intermediate `golangci-lint` composer state."
  [{:keys [empty? default enabled disabled settings
           exclusion-presets exclusion-rules
           formatter-enabled formatter-settings]}]
  (if empty?
    (result/ok (sorted-map))
    (let [overlap-errs (common/overlap-conflicts
                        "golangci-lint"
                        ["linters" "enable"]
                        enabled
                        disabled
                        #(str "linter '" % "' is both enabled and disabled"))
          all-errs (vec (concat (:errors default)
                                (:errors settings)
                                (:errors formatter-settings)
                                overlap-errs))]
      (if (seq all-errs)
        (result/errors all-errs)
        (let [default-val (or (get-in default [:data "default"]) "none")
              settings-data (:data settings)
              exclusions-sec (cond-> {}
                               (seq exclusion-presets) (assoc "presets" (vec (sort exclusion-presets)))
                               (seq exclusion-rules) (assoc "rules" exclusion-rules))
              linters-sec (cond-> {"default" default-val}
                            (seq enabled) (assoc "enable" (vec (sort (keys enabled))))
                            (seq disabled) (assoc "disable" (vec (sort (keys disabled))))
                            (seq settings-data) (assoc "settings" settings-data)
                            (seq exclusions-sec) (assoc "exclusions" exclusions-sec))
              fmt-settings-data (:data formatter-settings)
              formatters-sec (cond-> {}
                               (seq formatter-enabled) (assoc "enable" (vec (sort formatter-enabled)))
                               (seq fmt-settings-data) (assoc "settings" fmt-settings-data))
              doc (cond-> {"version" "2"
                           "linters" linters-sec}
                    (seq formatters-sec) (assoc "formatters" formatters-sec))]
          (result/let-ok [content (yaml/emit-string doc)]
                         (result/ok (sorted-map output-filename content))))))))

(defn compose-stage
  "Compose resolved `golangci-lint` v2 rules for one stage into `{:ok true :value {\".golangci.yaml\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(defn compose-root-projection
  "Emit root-synced `.golangci.yaml` for IDE/LSP visibility."
  [stage-ctx rules opts]
  (let [existing (get-in opts [:composed-files output-filename])]
    (if (string? existing)
      (result/ok (sorted-map output-filename existing))
      (result/let-ok [files (compose-stage stage-ctx rules)]
                     (if-let [content (get files output-filename)]
                       (result/ok (sorted-map output-filename content))
                       (result/ok (sorted-map)))))))

(def target-spec
  "Pure target specification for `golangci-lint` v2."
  {:id "golangci-lint"
   :shared-build-cache? false
   :compose compose-stage
   :root-projection compose-root-projection})
