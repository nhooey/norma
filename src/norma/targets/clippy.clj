(ns norma.targets.clippy
  "Pure staged config composer for Rust `clippy`.

  Emits canonical `clippy-lints.toml` (`[lints.clippy]`), `clippy.flags`, and
  `clippy.toml` via `norma.codec.toml` (round-trip validated by `tomlj`), while
  declaring `:shared-build-cache? true` so `norma.resolve` guards against
  stage-divergent compiler flags thrashing Cargo `target/` caches."
  (:require
   [clojure.string :as str]
   [norma.codec.toml :as toml]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(def ^:private valid-levels
  #{"allow" "warn" "deny" "forbid"})

(def ^:private mode->level
  {"error" "deny"
   "warn" "warn"
   "advisory" "warn"})

(def ^:private level->flag
  {"allow" "-A"
   "warn" "-W"
   "deny" "-D"
   "forbid" "-F"})

(defn- normalize-lint-entry
  [lint-name spec mode]
  (let [default-lvl (get mode->level mode "deny")
        normalized (cond
                     (string? spec) spec
                     (keyword? spec) (name spec)
                     (map? spec) (let [lvl (or (get spec "level") (get spec :level) default-lvl)
                                       prio (or (get spec "priority") (get spec :priority))]
                                   (if (some? prio)
                                     {"level" (if (keyword? lvl) (name lvl) (str lvl))
                                      "priority" (long prio)}
                                     (if (keyword? lvl) (name lvl) (str lvl))))
                     (nil? spec) default-lvl
                     :else (str spec))]
    [lint-name normalized]))

(defn- extract-lints-map
  [fragment mode]
  (let [from-lints (reduce-kv
                    (fn [acc k v]
                      (let [lname (if (keyword? k) (name k) (str k))
                            [k' v'] (normalize-lint-entry lname v mode)]
                        (assoc acc k' v')))
                    {}
                    (or (get fragment "lints") {}))
        from-shorthand (reduce
                        (fn [acc lvl]
                          (reduce (fn [m lint-name]
                                    (assoc m (str lint-name) lvl))
                                  acc
                                  (get fragment lvl [])))
                        {}
                        ["allow" "warn" "deny" "forbid"])]
    (merge from-shorthand from-lints)))

(defn- lint-level
  [spec]
  (if (map? spec)
    (get spec "level")
    spec))

(defn- validate-lint-levels
  [lints-data]
  (let [bad (keep (fn [[lint-name spec]]
                    (let [lvl (lint-level spec)]
                      (when-not (contains? valid-levels lvl)
                        (result/error :clippy/invalid-lint-level
                                      (str "Invalid clippy lint level '" lvl "' for lint '" lint-name "'")
                                      ["lints" "clippy" lint-name]))))
                  (sort-by key lints-data))]
    (if (seq bad)
      (result/errors (vec bad))
      (result/ok lints-data))))

(defn- render-flags
  [lints-data extra-flags]
  (let [lint-flags (map (fn [[lint-name spec]]
                          (let [flag (get level->flag (lint-level spec) "-D")]
                            (str flag " clippy::" lint-name)))
                        (sort-by key lints-data))
        all-flags (concat (sort extra-flags) lint-flags)]
    (if (seq all-flags)
      (str (str/join "\n" all-flags) "\n")
      "\n")))

(def empty-state
  "Identity state for `clippy` composition."
  {:empty? true
   :lints (common/empty-tracked-map)
   :flags (sorted-set)
   :cfg (common/empty-tracked-map)})

(defn combine-states
  "Associatively combine two intermediate `clippy` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :lints (common/combine-tracked-maps (:lints s1) (:lints s2) ["lints" "clippy"] "clippy")
     :flags (into (:flags s1) (:flags s2))
     :cfg (common/combine-tracked-maps (:cfg s1) (:cfg s2) [] "clippy")}))

(defn rules->state
  "Fold resolved `clippy` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc {:keys [rule-id mode fragment]}]
       (let [lints-map (extract-lints-map fragment mode)
             cfg-map (merge (or (get fragment "options") {})
                            (or (get fragment "config") {}))
             flags-set (into (sorted-set) (map str) (get fragment "flags" []))]
         (combine-states
          acc
          {:empty? false
           :lints (common/merge-tracked-map (common/empty-tracked-map)
                                            lints-map
                                            rule-id
                                            ["lints" "clippy"]
                                            "clippy"
                                            true)
           :flags flags-set
           :cfg (common/merge-tracked-map (common/empty-tracked-map)
                                          cfg-map
                                          rule-id
                                          []
                                          "clippy"
                                          true)})))
     empty-state
     active)))

(defn emit-state
  "Emit canonical `clippy-lints.toml`, `clippy.flags`, and `clippy.toml` from
  an intermediate `clippy` composer state."
  [{:keys [empty? lints flags cfg]}]
  (if empty?
    (result/ok (sorted-map))
    (let [all-errs (into (vec (:errors lints)) (:errors cfg))]
      (if (seq all-errs)
        (result/errors all-errs)
        (result/let-ok
         [valid-lints (validate-lint-levels (:data lints))
          lints-doc (result/ok (if (seq valid-lints)
                                 {"lints" {"clippy" (into (sorted-map) valid-lints)}}
                                 {"lints" {"clippy" {}}}))
          lints-toml (toml/emit-string lints-doc)
          cfg-toml (toml/emit-string (into (sorted-map) (:data cfg)))
          flags-str (result/ok (render-flags valid-lints flags))]
         (result/ok (sorted-map
                     "clippy-lints.toml" lints-toml
                     "clippy.flags" flags-str
                     "clippy.toml" cfg-toml)))))))

(defn compose-stage
  "Compose resolved `clippy` rules for one stage into canonical TOML and flag files."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(def target-spec
  "Pure target specification for `clippy` with `:shared-build-cache? true`."
  {:id "clippy"
   :shared-build-cache? true
   :compose compose-stage})
