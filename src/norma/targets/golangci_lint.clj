(ns norma.targets.golangci-lint
  "Pure staged config composer for `golangci-lint` v2 emitting canonical `.golangci.yml`."
  (:require
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(def empty-state
  "Identity state for `golangci-lint` composition."
  {:empty? true
   :linters (sorted-set)
   :settings (common/empty-tracked-map)})

(defn combine-states
  "Associatively combine two intermediate `golangci-lint` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :linters (into (:linters s1) (:linters s2))
     :settings (common/combine-tracked-maps (:settings s1)
                                            (:settings s2)
                                            ["linters" "settings"]
                                            "golangci-lint")}))

(defn rules->state
  "Fold resolved `golangci-lint` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc {:keys [rule-id fragment]}]
       (combine-states
        acc
        {:empty? false
         :linters (into (sorted-set) (get fragment "linters" []))
         :settings (common/merge-tracked-map (common/empty-tracked-map)
                                             (get fragment "settings" {})
                                             rule-id
                                             ["linters" "settings"]
                                             "golangci-lint"
                                             true)}))
     empty-state
     active)))

(defn emit-state
  "Emit canonical v2 `.golangci.yml` from an intermediate `golangci-lint` composer state."
  [{:keys [empty? linters settings]}]
  (cond
    empty?
    (result/ok (sorted-map))

    (seq (:errors settings))
    (result/errors (:errors settings))

    :else
    (let [settings-data (:data settings)
          linters-sec (cond-> {"default" "none"
                               "enable" (vec (sort linters))}
                        (seq settings-data) (assoc "settings" settings-data))
          doc {"version" "2"
               "linters" linters-sec}]
      (result/let-ok [content (yaml/emit-string doc)]
                     (result/ok (sorted-map ".golangci.yml" content))))))

(defn compose-stage
  "Compose resolved `golangci-lint` v2 rules for one stage into `{:ok true :value {\".golangci.yml\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(defn compose-root-projection
  "Emit root-synced `.golangci.yml` for IDE/LSP visibility."
  [stage-ctx rules opts]
  (let [existing (get-in opts [:composed-files ".golangci.yml"])]
    (if (string? existing)
      (result/ok (sorted-map ".golangci.yml" existing))
      (result/let-ok [files (compose-stage stage-ctx rules)]
                     (if-let [content (get files ".golangci.yml")]
                       (result/ok (sorted-map ".golangci.yml" content))
                       (result/ok (sorted-map)))))))

(def target-spec
  "Pure target specification for `golangci-lint` v2."
  {:id "golangci-lint"
   :shared-build-cache? false
   :compose compose-stage
   :root-projection compose-root-projection})
