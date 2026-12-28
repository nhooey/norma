(ns norma.compose
  "Pure data-driven target registry and staged config composer.

  Dispatches per-`(stage, tool)` resolved rule buckets to pure target composers,
  returning a canonical sorted map of staged files under `<out-dir>/stages/<stage>/<file>`
  plus optional IDE/LSP `root-projections`."
  (:require
   [clojure.string :as str]
   [norma.result :as result]
   [norma.targets.ast-grep :as ast-grep]
   [norma.targets.clippy :as clippy]
   [norma.targets.clj-kondo :as clj-kondo]
   [norma.targets.command-guard :as command-guard]
   [norma.targets.custom :as custom]
   [norma.targets.golangci-lint :as golangci-lint]
   [norma.targets.rubric-bundle :as rubric-bundle]
   [norma.targets.ruff :as ruff]
   [norma.targets.rumdl :as rumdl]
   [norma.targets.shellcheck :as shellcheck]
   [norma.targets.statix :as statix]))

(set! *warn-on-reflection* true)

(def ^:private root-projection-stage-priority
  ["post-edit" "pre-commit" "nix-check" "pre-push" "pr-check" "merge-gate" "turn-end" "pre-tool" "periodic"])

(def default-registry
  "Pure immutable map of built-in `tool-id -> target-spec`."
  (into (sorted-map)
        (map (fn [spec] [(:id spec) spec]))
        [clj-kondo/target-spec
         rumdl/target-spec
         ast-grep/target-spec
         ruff/target-spec
         golangci-lint/target-spec
         clippy/target-spec
         shellcheck/target-spec
         statix/target-spec
         command-guard/target-spec
         rubric-bundle/target-spec]))

(defn register-target
  "Return a new immutable registry map with `target-spec` registered under its `:id`
  (or explicit `tool-id`)."
  ([registry target-spec]
   (register-target registry (:id target-spec) target-spec))
  ([registry tool-id target-spec]
   (when-not (and (string? tool-id) (not (str/blank? tool-id)))
     (throw (ex-info "Target spec :id must be a non-blank string" {:id tool-id})))
   (when-not (ifn? (:compose target-spec))
     (throw (ex-info "Target spec :compose must be a function" {:id tool-id})))
   (assoc (into (sorted-map) registry) tool-id (assoc target-spec :id tool-id))))

(defn- bucket->rules
  [bucket]
  (cond
    (and (map? bucket) (sequential? (:rules bucket))) (vec (:rules bucket))
    (sequential? bucket) (vec bucket)
    :else []))

(defn- active-rule?
  [entry]
  (let [mode (if (contains? entry :rule)
               (or (:mode entry) (get-in entry [:rule "default_placement" "mode"]) "error")
               (or (get-in entry ["default_placement" "mode"]) "error"))]
    (not= "off" mode)))

(defn- normalize-out-dir
  ^String [out-dir]
  (let [d (or out-dir ".norma")]
    (str/replace d #"/+$" "")))

(defn- parse-stage-from-source-config
  [out-dir source-config]
  (when (string? source-config)
    (let [prefix (str out-dir "/stages/")]
      (when (str/starts-with? source-config prefix)
        (let [rest-path (subs source-config (count prefix))
              idx (str/index-of rest-path "/")]
          (when (and idx (pos? idx))
            (subs rest-path 0 idx)))))))

(defn- preferred-stage-for-tool
  [stage-buckets tool]
  (let [tool-stages (->> stage-buckets
                         (keep (fn [[stage tools-map]]
                                 (when (and (contains? tools-map tool)
                                            (some active-rule? (bucket->rules (get tools-map tool))))
                                   stage)))
                         set)]
    (when (seq tool-stages)
      (or (first (filter tool-stages root-projection-stage-priority))
          (first (sort tool-stages))))))

(defn- derive-root-projections
  [registry stage-buckets out-dir strategy]
  (if (or (nil? strategy) (= "none" strategy))
    []
    (let [tools (->> stage-buckets
                     vals
                     (mapcat keys)
                     distinct
                     sort)]
      (->> tools
           (keep (fn [tool]
                   (let [spec (get registry tool)]
                     (when (and spec (ifn? (:root-projection spec)))
                       (when-let [stage (preferred-stage-for-tool stage-buckets tool)]
                         (let [bucket (get-in stage-buckets [stage tool])
                               cfg-file (when (map? bucket) (:config_file bucket))]
                           {"tool" tool
                            "stage" stage
                            "strategy" strategy
                            "source_config" (when cfg-file
                                              (str out-dir "/stages/" stage "/" cfg-file))}))))))
           vec))))

(defn- merge-disjoint-files
  [acc incoming label]
  (reduce-kv
   (fn [{:keys [files errors]} path content]
     (if (contains? files path)
       {:files files
        :errors (conj errors
                      (result/error :compose/path-conflict
                                    (str "Multiple composers emitted conflicting path '" path "' (" label ")")
                                    [path]))}
       {:files (assoc files path content)
        :errors errors}))
   acc
   incoming))

(defn- effective-registry
  [opts]
  (let [base (or (:registry opts) default-registry)
        custom-descs (or (:custom-targets opts)
                         (get-in opts [:policy "targets" "custom_targets"])
                         (get-in opts [:config "targets" "custom_targets"]))]
    (if (and (map? custom-descs) (seq custom-descs))
      (merge (custom/specs-from-descriptors custom-descs) base)
      base)))

(defn compose-stage-buckets
  "Compose all per-`(stage, tool)` buckets into staged native config files and optional
  IDE/LSP root projections.

  Options:
  - `:registry` — target registry map (default `default-registry`)
  - `:custom-targets` — optional map of declarative custom target descriptors
  - `:out-dir` — output root directory prefix (default `\".norma\"`)
  - `:config` — optional resolved `norma.defaults` config map passed in `stage-ctx`
  - `:root-projections` — optional vector of root projection descriptors from `norma.resolve`
  - `:root-projection-strategy` — optional `\"none\"` | `\"extend\"` | `\"sync\"` when `:root-projections` is omitted

  Returns `{:ok true :value {:files {\"<out-dir>/stages/<stage>/<file>\" \"...\"} :root-projections {\"...\" \"...\"}}}`."
  ([stage-buckets]
   (compose-stage-buckets stage-buckets {}))
  ([stage-buckets opts]
   (if-not (map? stage-buckets)
     (result/err :compose/invalid-input "stage-buckets must be a map of stage -> tool -> bucket")
     (let [registry (effective-registry opts)
           out-dir (normalize-out-dir (:out-dir opts))
           config (:config opts)
           stage-tool-pairs (for [stage (sort (keys stage-buckets))
                                  :let [tools-map (get stage-buckets stage)]
                                  tool (sort (keys tools-map))]
                              [stage tool (get tools-map tool)])
           composed-slots
           (reduce
            (fn [{:keys [files by-slot errors]} [stage tool bucket]]
              (let [active (vec (filter active-rule? (bucket->rules bucket)))]
                (if (empty? active)
                  {:files files :by-slot by-slot :errors errors}
                  (if-let [spec (get registry tool)]
                    (let [stage-ctx {:stage stage
                                     :tool tool
                                     :bucket (when (map? bucket) bucket)
                                     :config config
                                     :opts opts}
                          res ((:compose spec) stage-ctx active)]
                      (if (result/err? res)
                        {:files files
                         :by-slot by-slot
                         :errors (into errors (:errors (result/map-error-path res [stage tool])))}
                        (let [rel-files (:value res)
                              prefixed (into (sorted-map)
                                             (map (fn [[rel-path content]]
                                                    [(str out-dir "/stages/" stage "/" rel-path) content]))
                                             rel-files)
                              merged (merge-disjoint-files {:files files :errors errors}
                                                           prefixed
                                                           (str stage "/" tool))]
                          {:files (:files merged)
                           :by-slot (assoc by-slot [stage tool] rel-files)
                           :errors (:errors merged)})))
                    {:files files
                     :by-slot by-slot
                     :errors (conj errors
                                   (result/error :compose/unknown-target
                                                 (str "No target composer registered for tool '" tool
                                                      "' in stage '" stage "'")
                                                 [stage tool]))}))))
            {:files (sorted-map) :by-slot {} :errors []}
            stage-tool-pairs)]
       (if (seq (:errors composed-slots))
         (result/errors (:errors composed-slots))
         (let [proj-specs (if (contains? opts :root-projections)
                            (vec (or (:root-projections opts) []))
                            (derive-root-projections registry
                                                     stage-buckets
                                                     out-dir
                                                     (:root-projection-strategy opts)))
               proj-res
               (reduce
                (fn [{:keys [files errors] :as acc} proj]
                  (let [tool (get proj "tool")
                        strategy (get proj "strategy")
                        source-config (get proj "source_config")
                        spec (get registry tool)]
                    (if (or (= "none" strategy)
                            (nil? spec)
                            (not (ifn? (:root-projection spec))))
                      acc
                      (let [stage (or (get proj "stage")
                                      (parse-stage-from-source-config out-dir source-config)
                                      (preferred-stage-for-tool stage-buckets tool))
                            bucket (when stage (get-in stage-buckets [stage tool]))
                            active (vec (filter active-rule? (bucket->rules bucket)))
                            composed-files (get (:by-slot composed-slots) [stage tool])
                            inferred-source (or source-config
                                                (when (and stage (seq composed-files))
                                                  (str out-dir "/stages/" stage "/" (first (keys composed-files)))))]
                        (if (empty? active)
                          acc
                          (let [stage-ctx {:stage stage
                                           :tool tool
                                           :bucket (when (map? bucket) bucket)
                                           :config config
                                           :opts opts}
                                res ((:root-projection spec)
                                     stage-ctx
                                     active
                                     {:strategy strategy
                                      :source-config inferred-source
                                      :composed-files composed-files})]
                            (if (result/err? res)
                              {:files files
                               :errors (into errors (:errors (result/map-error-path res ["root-projection" tool])))}
                              (merge-disjoint-files acc (:value res) (str "root-projection/" tool)))))))))
                {:files (sorted-map) :errors []}
                proj-specs)]
           (if (seq (:errors proj-res))
             (result/errors (:errors proj-res))
             (result/ok {:files (:files composed-slots)
                         :root-projections (:files proj-res)}))))))))

(defn compose-resolution
  "Compose staged native configs and optional root projections from a `norma.resolve`
  Resolution IR (either an unwrapped map or a `norma.result` envelope)."
  ([resolution]
   (compose-resolution resolution {}))
  ([resolution opts]
   (cond
     (result/err? resolution)
     resolution

     (result/ok? resolution)
     (compose-resolution (:value resolution) opts)

     (and (map? resolution) (map? (:stage-buckets resolution)))
     (let [res-custom (or (:custom-targets resolution)
                          (get-in resolution [:policy "targets" "custom_targets"])
                          (get-in resolution [:config "targets" "custom_targets"]))
           merged-opts (cond-> opts
                         (and (not (contains? opts :root-projections))
                              (contains? resolution :root-projections))
                         (assoc :root-projections (:root-projections resolution))

                         (and (not (contains? opts :custom-targets))
                              (map? res-custom)
                              (seq res-custom))
                         (assoc :custom-targets res-custom))]
       (compose-stage-buckets (:stage-buckets resolution) merged-opts))

     :else
     (result/err :compose/invalid-resolution
                 "compose-resolution requires a Resolution IR map containing :stage-buckets"))))
