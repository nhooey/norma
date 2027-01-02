(ns norma.defaults
  "Shipped defaults loader, closed Malli config validator, and untrusted-command firewall.

  Reads `resources/norma/defaults.yaml` from the classpath with zero code fallbacks,
  enforces the untrusted-command firewall on repository and estate layers, and validates
  configuration maps against a closed Malli schema with quoted nearest-key diagnostics."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

(def ^:const defaults-resource-path
  "Classpath resource path for the shipped defaults YAML 1.2 file."
  "norma/defaults.yaml")

(def layer-order
  "Strict configuration precedence order from lowest (`:shipped`) to highest (`:flags`)."
  [:shipped :estate :repo :user :env :flags])

(def untrusted-layers
  "Policy layers where executable command declarations are strictly forbidden."
  #{:estate :repo})

(def forbidden-command-keys
  "Key names (case-insensitive) forbidden inside untrusted policy layers."
  #{"command" "cmd" "exec" "shell" "script" "run" "argv" "bin"})

;; ---------------------------------------------------------------------------
;; Closed Malli configuration schema
;; ---------------------------------------------------------------------------

(def ^:private non-empty-string
  [:string {:min 1}])

(def ^:private alias-key
  [:re {:error/message "must be a lowercase alias matching [a-z][a-z0-9_-]*"}
   #"^[a-z][a-z0-9_-]*$"])

(def ^:private determinism-enum
  [:enum "deterministic" "bounded_nondeterministic" "probabilistic"])

(def ^:private cost-class-enum
  [:enum "instant" "fast" "medium" "slow"])

(def ^:private scope-enum
  [:enum "file" "changed_files" "package" "repo"])

(def ^:private fail-policy-enum
  [:enum "fail_open" "fail_closed"])

(def ^:private enforcement-strength-enum
  [:enum "deterministic" "bypassable_deterministic" "hybrid" "inferential" "human_gate"])

(def ^:private enforcement-bucket-enum
  [:enum "in_loop" "local_vcs" "nix_check" "forge_gate" "periodic"])

(def ^:private output-schema
  [:map {:closed true}
   ["dir" non-empty-string]
   ["format" [:enum "yaml" "json"]]
   ["report_format" [:enum "human" "yaml" "json" "sarif" "markdown-comment"]]
   ["root_projection" [:enum "none" "extend" "sync"]]])

(def ^:private policy-schema
  [:map {:closed true}
   ["default_enforcement_mode" [:enum "off" "remind" "review" "block" "error" "warn" "advisory"]]
   ["default_wiring_status" [:enum "verified" "unverified" "missing"]]
   ["default_fail_policy" fail-policy-enum]
   ["default_on_capability_gap"
    [:enum "fail" "fallback_downstream" "fallback_sibling_surface"
     "degrade_to_advisory" "degrade_to_prose_with_exception"]]
   ["security_on_capability_gap"
    [:enum "fail" "fallback_downstream" "degrade_to_prose_with_exception"]]
   ["require_non_bypassable_security_anchor" :boolean]
   ["shared_build_cache_policy" [:enum "warn" "error" "collapse"]]
   ["default_autofix" [:enum "none" "safe" "unsafe"]]
   ["default_scope" scope-enum]
   ["default_cost_class" cost-class-enum]
   ["default_allow_inline_directives" :boolean]
   ["stale_suppression_mode" [:enum "off" "remind" "review" "block" "error" "warn" "advisory"]]
   ["expired_exception_mode" [:enum "off" "remind" "review" "block" "error" "warn" "advisory"]]])

(def ^:private limits-schema
  [:map {:closed true}
   ["max_input_bytes" [:int {:min 1024}]]
   ["default_stage_timeout_ms" [:int {:min 100}]]
   ["hook_stage_timeout_ms" [:int {:min 100}]]
   ["default_turn_end_max_vetoes" [:int {:min 1}]]
   ["max_turn_end_max_vetoes" [:int {:min 1}]]
   ["max_fallback_hops" [:int {:min 1}]]
   ["max_autofix_lock_wait_ms" [:int {:min 100}]]
   ["max_parallel_tools" [:int {:min 1}]]
   ["default_inferential_token_budget" [:int {:min 256}]]
   ["max_hook_context_chars" [:int {:min 128}]]
   ["max_evidence_findings" [:int {:min 1}]]])

(def ^:private fallback-ladders-schema
  [:map {:closed true}
   ["capability_layers" [:vector {:min 1} non-empty-string]]
   ["stage_downstream" [:vector {:min 1} alias-key]]
   ["security_anchors" [:vector {:min 1} alias-key]]])

(def ^:private modality-schema
  [:map {:closed true}
   ["default_determinism" determinism-enum]
   ["allowed_determinism" [:vector {:min 1} determinism-enum]]
   ["sandbox_safe_allowed" :boolean]
   ["default_enforcement_strength" enforcement-strength-enum]
   ["fail_open_enforcement_strength" enforcement-strength-enum]])

(def ^:private compatibility-schema
  [:map {:closed true}
   ["cost_order" [:vector {:min 1} cost-class-enum]]
   ["scope_order" [:vector {:min 1} scope-enum]]
   ["modalities" [:map-of {:min 1} alias-key modality-schema]]])

(def ^:private stage-schema
  [:map {:closed true}
   ["layer" non-empty-string]
   ["enforcement_bucket" enforcement-bucket-enum]
   ["sandbox_required" :boolean]
   ["max_cost_class" cost-class-enum]
   ["allowed_modalities" [:vector {:min 1} alias-key]]
   ["allowed_determinism" [:vector {:min 1} determinism-enum]]
   ["allowed_scopes" [:vector {:min 1} scope-enum]]
   ["default_fail_policy" fail-policy-enum]
   ["non_bypassable" :boolean]
   ["requires_max_vetoes" :boolean]
   ["timeout_ms" [:int {:min 100}]]])

(def ^:private target-schema
  [:map {:closed true}
   ["modality" alias-key]
   ["config_format" [:enum "yaml" "toml" "edn" "json" "rc"]]
   ["config_file" non-empty-string]
   ["shared_build_cache" :boolean]
   ["sandbox_safe" :boolean]
   ["supports_root_projection" :boolean]
   ["default_stages" [:vector {:min 1} alias-key]]])

(def ^:private external-enforcer-schema
  [:map {:closed true}
   ["target_kind" [:enum "harness" "git_runner" "forge"]]
   ["stages" [:vector {:min 1} alias-key]]
   ["match_commands" [:vector {:min 1} non-empty-string]]
   ["tools" {:optional true} [:vector alias-key]]
   ["rules" {:optional true} [:vector non-empty-string]]])

(def config-schema
  "Closed Malli schema for `norma` configuration matching `resources/norma/defaults.yaml` 1:1."
  [:map {:closed true}
   ["schema_version" [:enum "1.0"]]
   ["output" output-schema]
   ["policy" policy-schema]
   ["limits" limits-schema]
   ["fallback_ladders" fallback-ladders-schema]
   ["compatibility" compatibility-schema]
   ["stages" [:map-of {:min 1} alias-key stage-schema]]
   ["targets" [:map-of {:min 0} alias-key target-schema]]
   ["external_enforcers" [:map-of {:min 0} alias-key external-enforcer-schema]]])

(def ^:private compiled-config-schema
  (m/schema config-schema))

;; ---------------------------------------------------------------------------
;; Edit distance and nearest-key suggestions
;; ---------------------------------------------------------------------------

(defn levenshtein-distance
  "Compute the Levenshtein edit distance between two strings."
  ^long [^String a ^String b]
  (let [len-a (.length a)
        len-b (.length b)]
    (cond
      (zero? len-a) (long len-b)
      (zero? len-b) (long len-a)
      :else
      (loop [i 0
             prev (long-array (range (inc len-b)))]
        (if (= i len-a)
          (aget prev len-b)
          (let [curr (long-array (inc len-b))
                ca (.charAt a i)]
            (aset curr 0 (long (inc i)))
            (dotimes [j len-b]
              (let [cost (if (= ca (.charAt b j)) 0 1)
                    del (inc (aget prev (inc j)))
                    ins (inc (aget curr j))
                    sub (+ (aget prev j) cost)]
                (aset curr (inc j) (min del ins sub))))
            (recur (inc i) curr)))))))

(defn nearest-match
  "Return the closest candidate string to `needle` within an edit-distance threshold, or nil."
  [needle candidates]
  (when (and (string? needle) (seq candidates))
    (let [scored (->> candidates
                      (filter string?)
                      (distinct)
                      (sort)
                      (map (fn [^String cand]
                             {:candidate cand
                              :distance (levenshtein-distance needle cand)}))
                      (sort-by (juxt :distance :candidate)))
          {:keys [candidate distance]} (first scored)
          max-len (max (count needle) (count (or candidate "")))
          threshold (max 2 (long (Math/ceil (/ (double (count needle)) 3.0))))]
      (when (and candidate
                 (<= ^long distance ^long threshold)
                 (< ^long distance ^long max-len))
        candidate))))

(defn- suggestion-suffix
  [needle candidates]
  (if-let [cand (nearest-match needle candidates)]
    (str " (did you mean '" cand "'?)")
    ""))

(defn- key->string
  [k]
  (cond
    (string? k) k
    (keyword? k) (if-let [ns-part (namespace k)]
                   (str ns-part "/" (name k))
                   (name k))
    :else (str k)))

;; ---------------------------------------------------------------------------
;; Untrusted-command firewall
;; ---------------------------------------------------------------------------

(defn- scan-untrusted-commands
  [layer source data path]
  (cond
    (map? data)
    (reduce-kv
     (fn [errs k v]
       (let [ks (key->string k)
             child-path (conj path ks)
             errs' (if (contains? forbidden-command-keys (str/lower-case ks))
                     (conj errs
                           (result/error
                            {:code :defaults/untrusted-command
                             :message (str "Untrusted executable command key '" ks
                                           "' is forbidden in " (name layer)
                                           " layer (" source ")")
                             :path child-path
                             :layer layer
                             :source source}))
                     errs)]
         (into errs' (scan-untrusted-commands layer source v child-path))))
     []
     data)

    (sequential? data)
    (into []
          (mapcat (fn [idx elem]
                    (scan-untrusted-commands layer source elem (conj path idx)))
                  (range)
                  data))

    :else []))

(defn check-untrusted-commands
  "Validate that untrusted layers (`:estate`, `:repo`) contain no executable command keys."
  [{:keys [layer source data]}]
  (if (contains? untrusted-layers layer)
    (let [errs (scan-untrusted-commands layer (or source (name layer)) data [])]
      (if (seq errs)
        (result/errors errs)
        (result/ok data)))
    (result/ok data)))

;; ---------------------------------------------------------------------------
;; Closed schema & cross-reference alias validation
;; ---------------------------------------------------------------------------

(defn- format-malli-error
  [{:keys [path in schema value type] :as err}]
  (let [err-path (vec (map key->string (or in path)))
        schema-type (m/type schema)]
    (cond
      (= :malli.core/extra-key type)
      (let [bad-key (key->string (last err-path))
            allowed (map (comp key->string first) (m/children schema))]
        (result/error :defaults/unknown-key
                      (str "Unknown key '" bad-key "'"
                           (suggestion-suffix bad-key allowed))
                      err-path))

      (= :malli.core/missing-key type)
      (let [missing-key (key->string (last err-path))]
        (result/error :defaults/missing-key
                      (str "Missing required key '" missing-key "'")
                      err-path))

      (= :enum schema-type)
      (let [candidates (map key->string (m/children schema))
            val-str (key->string value)]
        (result/error :defaults/invalid-value
                      (str "Invalid value '" val-str "'"
                           (suggestion-suffix val-str candidates)
                           "; allowed: " (str/join ", " (map #(str "'" % "'") candidates)))
                      err-path))

      :else
      (result/error :defaults/schema-error
                    (str "Invalid value '" (key->string value) "': "
                         (me/error-message err))
                    err-path))))

(defn- validate-aliases
  [config]
  (let [valid-stages (set (keys (get config "stages")))
        valid-modalities (set (keys (get-in config ["compatibility" "modalities"])))
        valid-layers (set (get-in config ["fallback_ladders" "capability_layers"]))
        check-ref (fn [kind valid-set path v]
                    (when-not (contains? valid-set v)
                      (result/error :defaults/invalid-alias
                                    (str "Unknown " kind " alias '" v "'"
                                         (suggestion-suffix v valid-set))
                                    path)))
        stage-downstream-errs
        (keep-indexed (fn [idx st]
                        (check-ref "stage" valid-stages
                                   ["fallback_ladders" "stage_downstream" idx] st))
                      (get-in config ["fallback_ladders" "stage_downstream"]))
        anchor-errs
        (keep-indexed (fn [idx st]
                        (check-ref "stage" valid-stages
                                   ["fallback_ladders" "security_anchors" idx] st))
                      (get-in config ["fallback_ladders" "security_anchors"]))
        stage-errs
        (for [[stage-name stage-def] (sort-by key (get config "stages"))
              err (concat
                   (when-let [e (check-ref "capability layer" valid-layers
                                           ["stages" stage-name "layer"]
                                           (get stage-def "layer"))]
                     [e])
                   (keep-indexed (fn [idx m-name]
                                   (check-ref "modality" valid-modalities
                                              ["stages" stage-name "allowed_modalities" idx]
                                              m-name))
                                 (get stage-def "allowed_modalities")))]
          err)
        target-errs
        (for [[target-name target-def] (sort-by key (get config "targets"))
              err (concat
                   (when-let [e (check-ref "modality" valid-modalities
                                           ["targets" target-name "modality"]
                                           (get target-def "modality"))]
                     [e])
                   (keep-indexed (fn [idx st]
                                   (check-ref "stage" valid-stages
                                              ["targets" target-name "default_stages" idx]
                                              st))
                                 (get target-def "default_stages")))]
          err)
        all-errs (vec (concat stage-downstream-errs anchor-errs stage-errs target-errs))]
    (if (seq all-errs)
      (result/errors all-errs)
      (result/ok config))))

(defn validate-config
  "Validate a complete configuration map against the closed Malli schema and alias invariants."
  [config]
  (if-let [explanation (m/explain compiled-config-schema config)]
    (result/errors (mapv format-malli-error (:errors explanation)))
    (validate-aliases config)))

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn load-shipped-defaults-raw
  "Read and parse `resources/norma/defaults.yaml` from the classpath with zero code fallbacks."
  []
  (if-let [res (io/resource defaults-resource-path)]
    (yaml/parse-string (slurp res))
    (result/err :defaults/resource-missing
                (str "Shipped defaults resource '" defaults-resource-path "' not found on classpath"))))

(defn load-shipped-defaults
  "Load and validate `resources/norma/defaults.yaml` against the closed config schema."
  []
  (result/let-ok [raw (load-shipped-defaults-raw)
                  valid (validate-config raw)]
                 (result/ok valid)))
