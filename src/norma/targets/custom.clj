(ns norma.targets.custom
  "Declarative data-driven custom target composer for any open-string `tool` name.

  Allows repositories to register custom targets in `norma.yaml` or `defaults.yaml`
  without editing Clojure source:
  - `format` (`yaml | json | toml | edn`, with `tomlj` round-trip validation for TOML)
  - `filename` (strictly validated safe relative path under `.norma/stages/<stage>/`)
  - `merge_strategy` (`deep_merge_strict | append_unique_sorted | conflict_on_diff`)

  Fails closed on executable command keys anywhere in descriptors or rule fragments,
  path traversal outside `.norma/stages/<stage>/`, and merge conflicts (naming both
  conflicting `rule_id`s)."
  (:require
   [clojure.string :as str]
   [norma.catalog :as catalog]
   [norma.codec.edn :as edn]
   [norma.codec.json :as json]
   [norma.codec.toml :as toml]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Pure data tables & constants
;; ---------------------------------------------------------------------------

(def supported-formats
  "Map of supported custom target format names to their emitter functions."
  {"yaml" yaml/emit-string
   "json" json/emit-string
   "toml" toml/emit-string
   "edn" edn/emit-string})

(def supported-merge-strategies
  "Supported deterministic merge strategies for custom target fragments."
  #{"deep_merge_strict" "append_unique_sorted" "conflict_on_diff"})

(def ^:const default-merge-strategy
  "Default merge strategy when omitted from a custom target descriptor."
  "deep_merge_strict")

;; ---------------------------------------------------------------------------
;; Small pure helpers
;; ---------------------------------------------------------------------------

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (if-let [ns-part (namespace k)]
                   (str ns-part "/" (name k))
                   (name k))
    :else (str k)))

(defn- non-blank-string?
  [x]
  (and (string? x) (not (str/blank? x))))

(defn- get-any
  [m ks]
  (when (map? m)
    (some (fn [k]
            (when (contains? m k)
              (get m k)))
          ks)))

(defn- stringify-keys-deep
  [x]
  (cond
    (map? x)
    (reduce-kv
     (fn [acc k v]
       (assoc acc (key->str k) (stringify-keys-deep v)))
     {}
     x)

    (vector? x)
    (mapv stringify-keys-deep x)

    (sequential? x)
    (mapv stringify-keys-deep x)

    (set? x)
    (mapv stringify-keys-deep (sort-by str compare x))

    :else x))

;; ---------------------------------------------------------------------------
;; Security firewalls: untrusted commands & safe relative filename
;; ---------------------------------------------------------------------------

(defn- scan-untrusted-commands
  [data path]
  (cond
    (map? data)
    (reduce-kv
     (fn [errs k v]
       (let [ks (key->str k)
             child-path (conj path ks)
             errs' (if (contains? catalog/forbidden-command-keys (str/lower-case ks))
                     (conj errs
                           (result/error :custom/untrusted-command
                                         (str "Executable command key '" ks
                                              "' is forbidden in custom target descriptors and fragments")
                                         child-path))
                     errs)]
         (into errs' (scan-untrusted-commands v child-path))))
     []
     data)

    (sequential? data)
    (into []
          (mapcat (fn [idx elem]
                    (scan-untrusted-commands elem (conj path idx)))
                  (range)
                  data))

    :else []))

(defn- check-untrusted-commands
  [data path]
  (let [errs (scan-untrusted-commands data path)]
    (if (seq errs)
      (result/errors errs)
      (result/ok data))))

(defn validate-safe-relative-filename
  "Validate that `filename` is a strictly safe relative path contained inside `.norma/stages/<stage>/`.

  Rejects empty/blank strings, NUL bytes, backslashes, Windows drive prefixes,
  leading `/` or `~`, trailing `/`, empty segments, `.` segments, and `..` traversal."
  [filename]
  (cond
    (not (non-blank-string? filename))
    (result/err :custom/unsafe-filename
                "Custom target filename must be a non-empty relative path"
                ["filename"])

    (str/includes? filename "\u0000")
    (result/err :custom/unsafe-filename
                "Custom target filename must not contain NUL bytes"
                ["filename"])

    (str/includes? filename "\\")
    (result/err :custom/unsafe-filename
                (str "Custom target filename '" filename "' must use forward slashes only")
                ["filename"])

    (or (str/starts-with? filename "/")
        (str/starts-with? filename "~")
        (re-find #"^[A-Za-z]:" filename))
    (result/err :custom/unsafe-filename
                (str "Custom target filename '" filename "' must be a relative path")
                ["filename"])

    (str/ends-with? filename "/")
    (result/err :custom/unsafe-filename
                (str "Custom target filename '" filename "' must not end with '/'")
                ["filename"])

    :else
    (let [segments (str/split filename #"/" -1)]
      (if (some #(or (str/blank? %) (= "." %) (= ".." %)) segments)
        (result/err :custom/unsafe-filename
                    (str "Custom target filename '" filename
                         "' must not contain '.', '..', or empty path segments")
                    ["filename"])
        (result/ok filename)))))

;; ---------------------------------------------------------------------------
;; Descriptor validation
;; ---------------------------------------------------------------------------

(defn validate-descriptor
  "Validate a declarative custom target descriptor.

  Accepts both canonical (`format`, `filename`, `merge_strategy`) and policy-schema
  (`config_format`, `config_file`) keys."
  [descriptor]
  (if-not (map? descriptor)
    (result/err :custom/invalid-descriptor "Custom target descriptor must be a map")
    (result/let-ok
     [_ (check-untrusted-commands descriptor ["descriptor"])
      fmt-raw (result/ok (get-any descriptor ["format" :format "config_format" :config_format]))
      fmt (let [fs (when (some? fmt-raw) (str/lower-case (key->str fmt-raw)))]
            (if (contains? supported-formats fs)
              (result/ok fs)
              (result/err :custom/unsupported-format
                          (str "Unsupported custom target format '" fmt-raw
                               "'; expected one of: " (str/join ", " (sort (keys supported-formats))))
                          ["format"])))
      filename (validate-safe-relative-filename
                (get-any descriptor ["filename" :filename "config_file" :config_file]))
      strategy-raw (result/ok (or (get-any descriptor ["merge_strategy" :merge_strategy :merge-strategy])
                                  default-merge-strategy))
      strategy (let [ss (key->str strategy-raw)]
                 (if (contains? supported-merge-strategies ss)
                   (result/ok ss)
                   (result/err :custom/invalid-merge-strategy
                               (str "Unsupported custom target merge_strategy '" strategy-raw
                                    "'; expected one of: " (str/join ", " (sort supported-merge-strategies)))
                               ["merge_strategy"])))
      base (let [b (get-any descriptor ["base" :base])]
             (cond
               (nil? b) (result/ok {})
               (map? b) (result/ok (stringify-keys-deep b))
               :else (result/err :custom/invalid-base
                                 "Custom target base config must be a map"
                                 ["base"])))]
     (result/ok {:format fmt
                 :filename filename
                 :merge_strategy strategy
                 :base base
                 :shared-build-cache? (boolean (get-any descriptor ["shared_build_cache" :shared_build_cache :shared-build-cache?]))}))))

;; ---------------------------------------------------------------------------
;; Deterministic merge strategies with conflict provenance
;; ---------------------------------------------------------------------------

(defn- type-rank
  [x]
  (cond
    (nil? x) 0
    (boolean? x) 1
    (number? x) 2
    (string? x) 3
    (keyword? x) 4
    :else 5))

(defn- canonical-compare
  [a b]
  (let [ra (type-rank a)
        rb (type-rank b)]
    (if (not= ra rb)
      (compare ra rb)
      (if (< ra 5)
        (compare a b)
        (compare (pr-str a) (pr-str b))))))

(defn- dedupe-sorted
  [xs]
  (->> xs
       distinct
       (sort canonical-compare)
       vec))

(defn- conflict-error
  [path rule-a rule-b detail]
  (let [[first-id second-id] (sort [(str rule-a) (str rule-b)])]
    (result/error {:code :compose/conflict
                   :message (str "Conflicting values at "
                                 (if (seq path) (str/join "." path) "<root>")
                                 " between rules '" first-id "' and '" second-id "'"
                                 (when detail (str ": " detail)))
                   :path path
                   :conflicting-rules [first-id second-id]})))

;; Track ownership per leaf/node in a parallel provenance tree:
;; {:value v :owner rule-id} for leaf/seq nodes, or {:map {k node}} for maps.

(defn- wrap-provenance
  [v owner]
  (if (map? v)
    {:kind :map
     :owner owner
     :entries (reduce-kv (fn [acc k sub-v]
                           (assoc acc k (wrap-provenance sub-v owner)))
                         {}
                         v)}
    {:kind :val
     :owner owner
     :value v}))

(defn- unwrap-provenance
  [node]
  (case (:kind node)
    :map (reduce-kv (fn [acc k sub-node]
                      (assoc acc k (unwrap-provenance sub-node)))
                    {}
                    (:entries node))
    :val (:value node)))

(defn- merge-nodes
  [strategy path left right]
  (case strategy
    "conflict_on_diff"
    (cond
      (and (= :map (:kind left)) (= :map (:kind right)) (empty? path))
      ;; At the root map, merge disjoint keys and detect conflicts on overlapping keys
      (let [all-keys (sort (into (set (keys (:entries left))) (keys (:entries right))))
            {:keys [entries errors]}
            (reduce
             (fn [acc k]
               (let [l (get-in left [:entries k])
                     r (get-in right [:entries k])]
                 (cond
                   (nil? l) (assoc-in acc [:entries k] r)
                   (nil? r) (assoc-in acc [:entries k] l)
                   (= (unwrap-provenance l) (unwrap-provenance r)) (assoc-in acc [:entries k] l)
                   :else (update acc :errors conj
                                 (conflict-error (conj path k) (:owner l) (:owner r)
                                                 "differing values under conflict_on_diff")))))
             {:entries {} :errors []}
             all-keys)]
        (if (seq errors)
          (result/errors errors)
          (result/ok {:kind :map :owner (:owner left) :entries entries})))

      (= (unwrap-provenance left) (unwrap-provenance right))
      (result/ok left)

      :else
      (result/err (conflict-error path (:owner left) (:owner right)
                                  "differing values under conflict_on_diff")))

    "deep_merge_strict"
    (cond
      (and (= :map (:kind left)) (= :map (:kind right)))
      (let [all-keys (sort (into (set (keys (:entries left))) (keys (:entries right))))
            {:keys [entries errors]}
            (reduce
             (fn [acc k]
               (let [l (get-in left [:entries k])
                     r (get-in right [:entries k])]
                 (cond
                   (nil? l) (assoc-in acc [:entries k] r)
                   (nil? r) (assoc-in acc [:entries k] l)
                   :else
                   (let [res (merge-nodes strategy (conj path k) l r)]
                     (if (result/ok? res)
                       (assoc-in acc [:entries k] (:value res))
                       (update acc :errors into (:errors res)))))))
             {:entries {} :errors []}
             all-keys)]
        (if (seq errors)
          (result/errors errors)
          (result/ok {:kind :map :owner (:owner left) :entries entries})))

      (and (= :val (:kind left)) (= :val (:kind right))
           (= (:value left) (:value right)))
      (result/ok left)

      :else
      (result/err (conflict-error path (:owner left) (:owner right)
                                  "differing values under deep_merge_strict")))

    "append_unique_sorted"
    (cond
      (and (= :map (:kind left)) (= :map (:kind right)))
      (let [all-keys (sort (into (set (keys (:entries left))) (keys (:entries right))))
            {:keys [entries errors]}
            (reduce
             (fn [acc k]
               (let [l (get-in left [:entries k])
                     r (get-in right [:entries k])]
                 (cond
                   (nil? l) (assoc-in acc [:entries k] r)
                   (nil? r) (assoc-in acc [:entries k] l)
                   :else
                   (let [res (merge-nodes strategy (conj path k) l r)]
                     (if (result/ok? res)
                       (assoc-in acc [:entries k] (:value res))
                       (update acc :errors into (:errors res)))))))
             {:entries {} :errors []}
             all-keys)]
        (if (seq errors)
          (result/errors errors)
          (result/ok {:kind :map :owner (:owner left) :entries entries})))

      (and (= :val (:kind left)) (= :val (:kind right))
           (sequential? (:value left)) (sequential? (:value right)))
      (result/ok {:kind :val
                  :owner (:owner left)
                  :value (dedupe-sorted (concat (:value left) (:value right)))})

      (and (= :val (:kind left)) (= :val (:kind right))
           (= (:value left) (:value right)))
      (result/ok left)

      :else
      (result/err (conflict-error path (:owner left) (:owner right)
                                  "differing values under append_unique_sorted")))))

(defn- normalize-sorted-seqs
  [x]
  (cond
    (map? x)
    (reduce-kv (fn [acc k v] (assoc acc k (normalize-sorted-seqs v))) {} x)

    (sequential? x)
    (dedupe-sorted (map normalize-sorted-seqs x))

    :else x))

(defn- extract-rule-entry
  [entry]
  (if-not (map? entry)
    (result/err :custom/invalid-rule "Rule entry must be a map")
    (let [inner (get-any entry ["rule" :rule])
          raw (if (map? inner) inner entry)
          rule-id (or (get-any entry ["rule_id" :rule_id])
                      (get-any raw ["rule_id" :rule_id]))
          mode (or (get-any entry ["mode" :mode])
                   (get-any raw ["mode" :mode])
                   (get-in raw ["default_placement" "mode"])
                   "error")
          frag (or (get-any entry ["fragment" :fragment])
                   (get-any raw ["fragment" :fragment]))]
      (cond
        (not (non-blank-string? rule-id))
        (result/err :custom/missing-rule-id "Custom target rule entry requires a non-empty rule_id")

        (= mode "off")
        (result/ok {:rule_id rule-id :mode "off" :fragment nil})

        (not (map? frag))
        (result/err :custom/invalid-fragment
                    (str "Custom target rule '" rule-id "' requires a map fragment")
                    ["rules" rule-id "fragment"])

        :else
        (result/ok {:rule_id rule-id
                    :mode mode
                    :fragment (stringify-keys-deep frag)})))))

;; ---------------------------------------------------------------------------
;; Public composer entry points & shared target-spec contract
;; ---------------------------------------------------------------------------

(defn compose-custom-target
  "Compose `rules` for a declarative custom target `descriptor` under `stage-ctx`.

  Returns `(result/ok {filename utf8-content})` or `(result/errors [...])`."
  [descriptor _stage-ctx rules]
  (if-not (sequential? rules)
    (result/err :custom/invalid-rules "rules must be a sequential collection")
    (result/let-ok
     [{:keys [format filename merge_strategy base]} (validate-descriptor descriptor)
      _ (check-untrusted-commands (vec rules) ["rules"])
      extracted (result/collect (map extract-rule-entry rules))
      active (result/ok (->> extracted
                             (remove #(= "off" (:mode %)))
                             (sort-by :rule_id)
                             vec))
      merged-node
      (reduce
       (fn [acc-res {:keys [rule_id fragment]}]
         (result/let-ok
          [acc-node acc-res]
          (let [frag-norm (if (= merge_strategy "append_unique_sorted")
                            (normalize-sorted-seqs fragment)
                            fragment)]
            (merge-nodes merge_strategy [] acc-node (wrap-provenance frag-norm rule_id)))))
       (result/ok (wrap-provenance (if (= merge_strategy "append_unique_sorted")
                                     (normalize-sorted-seqs base)
                                     base)
                                   "<descriptor>"))
       active)
      merged-data (result/ok (unwrap-provenance merged-node))
      _ (check-untrusted-commands merged-data ["output"])
      emitter (result/ok (get supported-formats format))
      emitted (emitter merged-data)]
     (result/ok {filename emitted}))))

(defn make-custom-target-spec
  "Build a shared target composer specification for an open-string `tool-id`
  and its declarative `descriptor` (from `norma.yaml` or `defaults.yaml`)."
  [tool-id descriptor]
  {:id (key->str tool-id)
   :shared-build-cache? (boolean (get-any descriptor ["shared_build_cache" :shared_build_cache :shared-build-cache?]))
   :descriptor descriptor
   :compose (fn [stage-ctx rules]
              (compose-custom-target descriptor stage-ctx rules))})

(defn specs-from-descriptors
  "Build a `{tool-id target-spec}` registry map from a map of declarative
  custom target descriptors (such as `targets.custom_targets` in `norma.yaml`)."
  [descriptors]
  (reduce-kv
   (fn [acc tool-id desc]
     (let [tid (key->str tool-id)]
       (assoc acc tid (make-custom-target-spec tid desc))))
   (sorted-map)
   (or descriptors {})))
