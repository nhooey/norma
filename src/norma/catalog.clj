(ns norma.catalog
  "Multi-source check-fragments catalog ingestion, normalization, modality validation, and merging.

  Ingests YAML 1.2 and JSON `check-fragments` catalogs (from compiled skills and
  hand-authored repository `checks/*.yaml`), enforces the untrusted-command firewall
  and opaque `holdout_ref` isolation, normalizes defaults from `resources/norma/defaults.yaml`,
  validates closed schemas and modality-specific invariants fail-closed, and merges
  multiple catalogs deterministically sorted by `rule_id`."
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.result :as result]
   [norma.schema :as schema])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(def forbidden-command-keys
  "Key names (case-insensitive) forbidden anywhere inside untrusted check catalogs."
  #{"cmd" "command" "argv" "shell" "script" "exec" "bin"})

(def forbidden-holdout-oracle-keys
  "Key names (case-insensitive) indicating inline scenario oracles forbidden in `holdout_scenario`."
  #{"oracle" "oracles" "scenario" "scenarios" "inline_scenarios"
    "test_cases" "cases" "eval_cases" "expected_output" "expected_outputs"
    "assertions" "prompts" "fixtures" "dataset" "rubric" "verdict_schema"})

(def ^:private shipped-defaults-delay
  (delay (defaults/load-shipped-defaults)))

(defn- resolve-defaults-config
  [opts]
  (if-let [cfg (:defaults opts)]
    (result/ok cfg)
    @shipped-defaults-delay))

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

;; ---------------------------------------------------------------------------
;; Untrusted-command firewall
;; ---------------------------------------------------------------------------

(defn- scan-untrusted-commands
  [data path]
  (cond
    (map? data)
    (reduce-kv
     (fn [errs k v]
       (let [ks (key->str k)
             child-path (conj path ks)
             errs' (if (contains? forbidden-command-keys (str/lower-case ks))
                     (conj errs
                           (result/error :catalog/untrusted-command
                                         (str "Untrusted command key '" ks
                                              "' is forbidden inside check catalogs and fragments")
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

(defn check-untrusted-commands
  "Verify that `data` contains no forbidden executable command keys at any depth."
  [data]
  (let [errs (scan-untrusted-commands data [])]
    (if (seq errs)
      (result/errors errs)
      (result/ok data))))

;; ---------------------------------------------------------------------------
;; Inline holdout oracle firewall (runs before closed schema validation)
;; ---------------------------------------------------------------------------

(defn- scan-holdout-oracle-keys
  [m path]
  (if-not (map? m)
    []
    (reduce-kv
     (fn [errs k _]
       (let [ks (key->str k)]
         (if (contains? forbidden-holdout-oracle-keys (str/lower-case ks))
           (conj errs
                 (result/error :catalog/inline-holdout-oracle
                               (str "Inline holdout oracle key '" ks
                                    "' is forbidden in holdout_scenario; use an opaque holdout_ref and attestation contract")
                               (conj path ks)))
           errs)))
     []
     m)))

(defn- check-holdout-oracles
  [catalog]
  (let [checks (when (map? catalog) (get catalog "checks"))
        errs (if (sequential? checks)
               (vec
                (mapcat
                 (fn [idx check]
                   (when (map? check)
                     (let [base ["checks" idx]
                           top-errs (when (= "holdout_scenario" (get check "kind"))
                                      (scan-holdout-oracle-keys check base))
                           delegate (get check "delegate")
                           del-errs (when (and (map? delegate)
                                               (= "holdout_scenario" (get delegate "kind")))
                                      (scan-holdout-oracle-keys delegate (conj base "delegate")))]
                       (concat top-errs del-errs))))
                 (range)
                 checks))
               [])]
    (if (seq errs)
      (result/errors errs)
      (result/ok catalog))))

;; ---------------------------------------------------------------------------
;; Default normalization from resources/norma/defaults.yaml
;; ---------------------------------------------------------------------------

(defn- assoc-default
  [m k default-val]
  (if (or (contains? m k) (nil? default-val))
    m
    (assoc m k default-val)))

(defn- default-sandbox-safe
  [defaults-cfg modality tool]
  (let [mod-cfg (get-in defaults-cfg ["compatibility" "modalities" modality])
        allowed? (get mod-cfg "sandbox_safe_allowed")]
    (cond
      (false? allowed?) false
      (some? (get-in defaults-cfg ["targets" tool "sandbox_safe"]))
      (get-in defaults-cfg ["targets" tool "sandbox_safe"])
      :else false)))

(defn- compatible-default-stages
  [defaults-cfg modality tool]
  (let [stages (get-in defaults-cfg ["targets" tool "default_stages"])]
    (when (seq stages)
      (let [compat (vec (filter (fn [st]
                                  (let [allowed (get-in defaults-cfg ["stages" st "allowed_modalities"])]
                                    (or (nil? allowed)
                                        (contains? (set allowed) modality))))
                                stages))]
        (when (seq compat)
          compat)))))

(defn- normalize-default-placement
  [defaults-cfg modality tool placement]
  (let [default-mode (get-in defaults-cfg ["policy" "default_enforcement_mode"])
        default-stages (compatible-default-stages defaults-cfg modality tool)]
    (cond
      (nil? placement)
      (cond-> {"mode" default-mode}
        (seq default-stages) (assoc "stages" default-stages))

      (map? placement)
      (-> placement
          (assoc-default "mode" default-mode)
          (update "mode" schema/canonicalize-enforcement-mode)
          (assoc-default "stages" default-stages))

      :else placement)))

(defn- normalize-inferential-fields
  [defaults-cfg m]
  (let [kind (get m "kind")
        default-budget (get-in defaults-cfg ["limits" "default_inferential_token_budget"])]
    (if (contains? #{"prompt_judge" "agent_reviewer"} kind)
      (assoc-default m "token_budget" default-budget)
      m)))

(defn- normalize-check
  [defaults-cfg check]
  (if-not (map? check)
    check
    (let [modality (get check "modality")
          tool (get check "tool")
          default-det (get-in defaults-cfg ["compatibility" "modalities" modality "default_determinism"])
          default-cost (get-in defaults-cfg ["policy" "default_cost_class"])
          default-scope (get-in defaults-cfg ["policy" "default_scope"])
          default-autofix (get-in defaults-cfg ["policy" "default_autofix"])
          default-ss (when (some? modality)
                       (default-sandbox-safe defaults-cfg modality tool))
          normalized (-> check
                         (assoc-default "determinism" default-det)
                         (assoc-default "sandbox_safe" default-ss)
                         (assoc-default "cost_class" default-cost)
                         (assoc-default "scope" default-scope)
                         (assoc-default "autofix" default-autofix)
                         (update "default_placement"
                                 #(normalize-default-placement defaults-cfg modality tool %)))]
      (cond
        (= "inferential" modality)
        (normalize-inferential-fields defaults-cfg normalized)

        (and (= "hybrid" modality) (map? (get normalized "delegate")))
        (update normalized "delegate" #(normalize-inferential-fields defaults-cfg %))

        :else normalized))))

(defn normalize-catalog
  "Normalize missing check defaults in `catalog` using `defaults-cfg` (from `resources/norma/defaults.yaml`)."
  [defaults-cfg catalog]
  (if (and (map? catalog) (sequential? (get catalog "checks")))
    (update catalog "checks" #(mapv (partial normalize-check defaults-cfg) %))
    catalog))

;; ---------------------------------------------------------------------------
;; Modality-specific fail-closed invariant validation
;; ---------------------------------------------------------------------------

(defn- validate-consensus
  [consensus path]
  (when (map? consensus)
    (let [min-judges (get consensus "min_judges")
          quorum (get consensus "quorum")]
      (when (and (integer? min-judges) (integer? quorum) (> (long quorum) (long min-judges)))
        [(result/error :catalog/invalid-modality
                       (str "Consensus quorum (" quorum ") cannot exceed min_judges (" min-judges ")")
                       (conj path "consensus" "quorum"))]))))

(defn- validate-judge-or-reviewer-fields
  [m path]
  (let [rubric (get m "rubric")
        verdict-schema (get m "verdict_schema")
        allowed-verdicts (when (map? verdict-schema) (get verdict-schema "allowed_verdicts"))
        failure-policy (get m "failure_policy")]
    (vec
     (concat
      (when-not (non-blank-string? rubric)
        [(result/error :catalog/invalid-modality
                       (str (get m "kind") " check requires a non-empty rubric")
                       (conj path "rubric"))])
      (when-not (and (map? verdict-schema) (seq allowed-verdicts))
        [(result/error :catalog/invalid-modality
                       (str (get m "kind") " check requires a non-empty verdict_schema with allowed_verdicts")
                       (conj path "verdict_schema"))])
      (when-not (non-blank-string? failure-policy)
        [(result/error :catalog/invalid-modality
                       (str (get m "kind") " check requires failure_policy")
                       (conj path "failure_policy"))])
      (when (contains? m "holdout_ref")
        [(result/error :catalog/invalid-modality
                       (str (get m "kind") " check must not declare holdout_ref")
                       (conj path "holdout_ref"))])
      (when (contains? m "attestation")
        [(result/error :catalog/invalid-modality
                       (str (get m "kind") " check must not declare attestation")
                       (conj path "attestation"))])
      (when (contains? m "approval_criteria")
        [(result/error :catalog/invalid-modality
                       (str (get m "kind") " check must not declare approval_criteria")
                       (conj path "approval_criteria"))])
      (validate-consensus (get m "consensus") path)))))

(defn- validate-holdout-fields
  [m path]
  (let [holdout-ref (get m "holdout_ref")
        attestation (get m "attestation")
        issuer (when (map? attestation) (get attestation "expected_issuer"))]
    (vec
     (concat
      (when-not (and (non-blank-string? holdout-ref)
                     (not (str/includes? holdout-ref "\n")))
        [(result/error :catalog/invalid-modality
                       "holdout_scenario check requires a single-line opaque holdout_ref"
                       (conj path "holdout_ref"))])
      (when-not (and (map? attestation) (non-blank-string? issuer))
        [(result/error :catalog/invalid-modality
                       "holdout_scenario check requires an attestation contract with expected_issuer"
                       (conj path "attestation"))])
      (when (contains? m "approval_criteria")
        [(result/error :catalog/invalid-modality
                       "holdout_scenario check must not declare approval_criteria"
                       (conj path "approval_criteria"))])))))

(defn- validate-approval-criteria
  [criteria path]
  (if-not (and (map? criteria)
               (integer? (get criteria "min_approvals"))
               (pos? (long (get criteria "min_approvals"))))
    [(result/error :catalog/invalid-modality
                   "human_gate check requires explicit approval_criteria with min_approvals >= 1"
                   (conj path "approval_criteria"))]
    []))

(defn- validate-modality-compatibility
  [defaults-cfg check path]
  (let [modality (get check "modality")
        determinism (get check "determinism")
        sandbox-safe (get check "sandbox_safe")
        mod-cfg (get-in defaults-cfg ["compatibility" "modalities" modality])
        allowed-det (set (get mod-cfg "allowed_determinism"))
        sandbox-allowed? (get mod-cfg "sandbox_safe_allowed")]
    (vec
     (concat
      (when (and (seq allowed-det) (not (contains? allowed-det determinism)))
        [(result/error :catalog/invalid-modality
                       (str "Modality '" modality "' does not allow determinism '" determinism
                            "'; allowed: " (str/join ", " (sort allowed-det)))
                       (conj path "determinism"))])
      (when (and (false? sandbox-allowed?) (true? sandbox-safe))
        [(result/error :catalog/invalid-modality
                       (str "Modality '" modality "' must declare sandbox_safe: false")
                       (conj path "sandbox_safe"))])))))

(defn- validate-deterministic-check
  [check path]
  (let [frag (get check "fragment")]
    (if-not (and (map? frag) (seq frag))
      [(result/error :catalog/invalid-modality
                     "deterministic check requires a non-empty pure-data fragment"
                     (conj path "fragment"))]
      [])))

(defn- validate-hybrid-check
  [check path]
  (let [trigger (get check "trigger")
        has-globs? (and (sequential? (get trigger "path_globs"))
                        (seq (get trigger "path_globs")))
        ast-grep (get trigger "ast_grep")
        has-ast? (and (map? ast-grep)
                      (non-blank-string? (get ast-grep "language"))
                      (non-blank-string? (get ast-grep "pattern")))
        has-from-rules? (and (sequential? (get trigger "from_rules"))
                             (seq (get trigger "from_rules")))
        has-min-sev? (non-blank-string? (get trigger "min_severity"))
        has-bstate? (and (sequential? (get trigger "baseline_states"))
                         (seq (get trigger "baseline_states")))
        has-metrics? (and (map? (get trigger "metric_thresholds"))
                          (seq (get trigger "metric_thresholds")))
        trigger-errs (when-not (or has-globs? has-ast? has-from-rules?
                                   has-min-sev? has-bstate? has-metrics?)
                       [(result/error :catalog/invalid-modality
                                      "hybrid check trigger must declare at least one of path_globs, ast_grep, from_rules, min_severity, baseline_states, or metric_thresholds"
                                      (conj path "trigger"))])
        delegate (get check "delegate")
        del-path (conj path "delegate")
        del-errs (case (get delegate "kind")
                   ("prompt_judge" "agent_reviewer")
                   (validate-judge-or-reviewer-fields delegate del-path)

                   "holdout_scenario"
                   (validate-holdout-fields delegate del-path)

                   "human_approval"
                   (concat
                    (validate-approval-criteria (get delegate "approval_criteria") del-path)
                    (when (or (contains? delegate "rubric")
                              (contains? delegate "verdict_schema")
                              (contains? delegate "holdout_ref")
                              (contains? delegate "attestation"))
                      [(result/error :catalog/invalid-modality
                                     "human_approval delegate must declare only approval_criteria and failure_policy"
                                     del-path)]))

                   [(result/error :catalog/invalid-modality
                                  (str "Unsupported hybrid delegate kind '" (get delegate "kind") "'")
                                  (conj del-path "kind"))])]
    (vec (concat trigger-errs del-errs))))

(defn- validate-inferential-check
  [check path]
  (case (get check "kind")
    ("prompt_judge" "agent_reviewer")
    (validate-judge-or-reviewer-fields check path)

    "holdout_scenario"
    (validate-holdout-fields check path)

    [(result/error :catalog/invalid-modality
                   (str "Unsupported inferential kind '" (get check "kind") "'")
                   (conj path "kind"))]))

(defn- validate-human-gate-check
  [check path]
  (validate-approval-criteria (get check "approval_criteria") path))

(defn- validate-check-modality
  [defaults-cfg idx check]
  (let [path ["checks" idx]
        compat-errs (validate-modality-compatibility defaults-cfg check path)
        specific-errs (case (get check "modality")
                        "deterministic" (validate-deterministic-check check path)
                        "hybrid" (validate-hybrid-check check path)
                        "inferential" (validate-inferential-check check path)
                        "human_gate" (validate-human-gate-check check path)
                        [(result/error :catalog/invalid-modality
                                       (str "Unknown modality '" (get check "modality") "'")
                                       (conj path "modality"))])]
    (into compat-errs specific-errs)))

(defn validate-modalities
  "Validate all modality-specific invariants on a schema-valid `catalog`."
  [defaults-cfg catalog]
  (let [errs (vec
              (mapcat
               (fn [idx check]
                 (validate-check-modality defaults-cfg idx check))
               (range)
               (get catalog "checks")))]
    (if (seq errs)
      (result/errors errs)
      (result/ok catalog))))

;; ---------------------------------------------------------------------------
;; Order-independent deduplication, conflict detection, and canonical sorting
;; ---------------------------------------------------------------------------

(defn- diverging-keys
  [entries]
  (let [all-keys (into (sorted-set) (mapcat keys entries))]
    (vec
     (filter (fn [k]
               (> (count (distinct (map #(get % k ::missing) entries))) 1))
             all-keys))))

(defn- merge-checks
  [checks]
  (let [grouped (group-by #(get % "rule_id") checks)
        sorted-ids (sort (keys grouped))
        {:keys [merged conflicts]}
        (reduce
         (fn [acc rule-id]
           (let [entries (get grouped rule-id)
                 uniq (vec (distinct entries))]
             (if (= 1 (count uniq))
               (update acc :merged conj (first uniq))
               (let [diff-keys (diverging-keys uniq)]
                 (update acc :conflicts conj
                         (result/error {:code :catalog/conflict
                                        :message (str "Conflicting definitions for rule_id '" rule-id
                                                      "' (diverging fields: "
                                                      (str/join ", " diff-keys) ")")
                                        :path ["checks" rule-id]
                                        :rule-id rule-id
                                        :diverging-keys diff-keys}))))))
         {:merged [] :conflicts []}
         sorted-ids)]
    (if (seq conflicts)
      (result/errors conflicts)
      (result/ok merged))))

;; ---------------------------------------------------------------------------
;; Pure ingestion and multi-catalog merge API
;; ---------------------------------------------------------------------------

(defn ingest-catalog
  "Validate, normalize, and canonicalize a single parsed `check-fragments` catalog map.

  Options:
  - `:defaults` pre-loaded defaults configuration map (defaults to `resources/norma/defaults.yaml`)
  - `:source` optional source label for error context"
  ([catalog]
   (ingest-catalog catalog {}))
  ([catalog opts]
   (if-not (map? catalog)
     (result/err :catalog/invalid-root
                 "Check catalog root must be a map")
     (result/let-ok
      [defaults-cfg (resolve-defaults-config opts)
       _ (check-untrusted-commands catalog)
       _ (check-holdout-oracles catalog)
       normalized (result/ok (normalize-catalog defaults-cfg catalog))
       validated (schema/validate "check-fragments" normalized)
       _ (validate-modalities defaults-cfg validated)
       canonical-checks (merge-checks (get validated "checks"))]
      (result/ok (assoc validated "checks" canonical-checks))))))

(defn merge-catalogs
  "Ingest and merge a collection of parsed `check-fragments` catalogs into one canonical catalog.

  Produces a valid `check-fragments` map with `checks` sorted by `rule_id`.
  Merging duplicate `rule_id` entries is idempotent when normalized payloads are
  identical and fails closed with `:catalog/conflict` when any field diverges,
  regardless of input ordering.

  Options:
  - `:defaults` pre-loaded defaults configuration map
  - `:catalog-id` optional `catalog_id` string for the merged catalog"
  ([catalogs]
   (merge-catalogs catalogs {}))
  ([catalogs {:keys [catalog-id] :as opts}]
   (if-not (sequential? catalogs)
     (result/err :catalog/invalid-input
                 "Catalog collection must be sequential")
     (result/let-ok
      [ingested (result/collect
                 (map-indexed
                  (fn [idx cat-data]
                    (result/map-error-path (ingest-catalog cat-data opts) [idx]))
                  catalogs))
       merged-checks (merge-checks (mapcat #(get % "checks") ingested))]
      (result/ok (cond-> {"schema_version" "1.0"
                          "checks" merged-checks}
                   (non-blank-string? catalog-id) (assoc "catalog_id" catalog-id)))))))

;; ---------------------------------------------------------------------------
;; Parsing and thin file-I/O shell
;; ---------------------------------------------------------------------------

(defn- infer-format
  [source]
  (let [lower (some-> source str/lower-case)]
    (cond
      (nil? lower) :yaml
      (str/ends-with? lower ".json") :json
      (or (str/ends-with? lower ".yaml") (str/ends-with? lower ".yml")) :yaml
      :else nil)))

(defn parse-catalog-string
  "Parse a YAML 1.2 or JSON `check-fragments` string and ingest it.

  Options:
  - `:format` `:yaml` or `:json` (inferred from `:source` when omitted; defaults to `:yaml`)
  - `:source` optional filename/label used for format inference
  - `:defaults` pre-loaded defaults configuration map"
  ([s]
   (parse-catalog-string s {}))
  ([s {:keys [format source] :as opts}]
   (let [fmt (or format (infer-format source))]
     (case fmt
       :yaml (result/let-ok [parsed (yaml/parse-string s)]
                            (ingest-catalog parsed opts))
       :json (result/let-ok [parsed (json/parse-string s)]
                            (ingest-catalog parsed opts))
       (result/err :catalog/unsupported-format
                   (str "Unsupported catalog format for '" (or source fmt)
                        "'; expected .yaml, .yml, or .json"))))))

(defn load-catalog-file
  "Read, parse, and ingest a YAML 1.2 or JSON catalog file from disk."
  ([path]
   (load-catalog-file path {}))
  ([path opts]
   (let [^File f (io/file path)
         fname (.getName f)]
     (cond
       (not (.exists f))
       (result/err :catalog/file-not-found
                   (str "Catalog file not found: " path))

       (not (.isFile f))
       (result/err :catalog/invalid-input
                   (str "Catalog path is not a regular file: " path))

       :else
       (parse-catalog-string (slurp f) (assoc opts :source fname))))))

(defn load-catalog-files
  "Read, parse, ingest, and merge multiple YAML 1.2 / JSON catalog files into one canonical catalog."
  ([paths]
   (load-catalog-files paths {}))
  ([paths opts]
   (if-not (sequential? paths)
     (result/err :catalog/invalid-input "Catalog paths must be sequential")
     (result/let-ok
      [loaded (result/collect
               (map (fn [p]
                      (result/map-error-path (load-catalog-file p opts) [(str p)]))
                    paths))]
      (merge-catalogs loaded opts)))))

;; ---------------------------------------------------------------------------
;; Skills-manifest filtering & multi-catalog descriptor expansion
;; ---------------------------------------------------------------------------

(defn- normalize-name-list
  [x]
  (cond
    (string? x) (if (str/blank? x) #{} #{x})
    (map? x) (into #{} (filter non-blank-string? (map key->str (keys x))))
    (sequential? x) (into #{}
                          (keep (fn [elem]
                                  (cond
                                    (non-blank-string? elem) elem
                                    (and (map? elem) (non-blank-string? (get elem "name")))
                                    (get elem "name")
                                    :else nil))
                                x))
    :else #{}))

(defn parse-skills-manifest
  "Parse a YAML 1.2 or JSON `.agents/skills.yaml` manifest string into
  `{:direct #{...} :families #{...} :exclude #{...}}`."
  ([s]
   (parse-skills-manifest s {}))
  ([s {:keys [format source]}]
   (let [fmt (or format (infer-format source) :yaml)]
     (result/let-ok
      [parsed (case fmt
                :yaml (yaml/parse-string s)
                :json (json/parse-string s)
                (result/err :catalog/unsupported-format
                            (str "Unsupported skills manifest format for '" (or source fmt) "'")))]
      (if-not (or (nil? parsed) (map? parsed))
        (result/err :catalog/invalid-input "Skills manifest root must be a map")
        (let [m (or parsed {})]
          (result/ok
           {:direct (set/union (normalize-name-list (get m "skills"))
                               (normalize-name-list (get m "extra")))
            :families (set/union (normalize-name-list (get m "family"))
                                 (normalize-name-list (get m "families")))
            :exclude (normalize-name-list (get m "exclude"))})))))))

(defn load-skills-manifest-file
  "Read and parse a `.agents/skills.yaml` (or `.json`) manifest file from disk."
  [path]
  (let [^File f (io/file path)]
    (cond
      (not (.exists f))
      (result/err :catalog/file-not-found (str "Skills manifest not found: " path))

      (not (.isFile f))
      (result/err :catalog/invalid-input (str "Skills manifest path is not a regular file: " path))

      :else
      (parse-skills-manifest (slurp f) {:source (.getName f)}))))

(defn extract-family-skills
  "Extract `{family-name #{skill-name ...}}` from a parsed `catalog.json` map."
  [catalog-json]
  (let [families (when (map? catalog-json) (get catalog-json "families"))]
    (if-not (map? families)
      {}
      (reduce-kv
       (fn [acc fam-name members]
         (let [skills (cond
                        (and (map? members) (contains? members "skills"))
                        (normalize-name-list (get members "skills"))
                        :else
                        (normalize-name-list members))]
           (assoc acc (key->str fam-name) skills)))
       {}
       families))))

(defn active-skill-names
  "Compute the active skill name set from a parsed skills manifest and family map."
  [{:keys [direct families exclude]} family-skills]
  (let [expanded (reduce (fn [acc fam]
                           (set/union acc (get family-skills fam #{})))
                         #{}
                         families)]
    (set/difference (set/union (or direct #{}) expanded)
                    (or exclude #{}))))

(defn select-skill-catalog-paths
  "Select catalog paths from `{skill-name path}` sorted deterministically by skill name.
  When `skills-manifest` is non-nil, restrict to active skills after expanding `family-skills`."
  [by-skill-map skills-manifest family-skills]
  (let [sorted-keys (sort (keys by-skill-map))]
    (if (nil? skills-manifest)
      (mapv #(get by-skill-map %) sorted-keys)
      (let [active (active-skill-names skills-manifest family-skills)]
        (into []
              (comp (filter #(contains? active %))
                    (map #(get by-skill-map %)))
              sorted-keys)))))

(defn- resolve-catalog-entry-path
  [path]
  (let [^File f (io/file path)]
    (if (.isDirectory f)
      (let [yaml-f (io/file f "check-fragments.yaml")
            json-f (io/file f "check-fragments.json")]
        (cond
          (.isFile yaml-f) (.getPath yaml-f)
          (.isFile json-f) (.getPath json-f)
          :else path))
      path)))

(defn- load-family-skills-from-dir
  [root-dir]
  (if-not (non-blank-string? root-dir)
    (result/ok {})
    (let [^File cat-json (io/file root-dir "catalog.json")]
      (if-not (.isFile cat-json)
        (result/ok {})
        (result/let-ok
         [parsed (json/parse-string (slurp cat-json))]
         (result/ok (extract-family-skills parsed)))))))

(defn- scan-package-check-fragments
  [pkg-dir]
  (let [^File cf-dir (io/file pkg-dir "check-fragments")]
    (when (.isDirectory cf-dir)
      (let [children (sort-by #(.getName ^File %) (seq (.listFiles cf-dir)))]
        (reduce
         (fn [acc ^File child]
           (let [cname (.getName child)]
             (cond
               (.isDirectory child)
               (let [yf (io/file child "check-fragments.yaml")
                     jf (io/file child "check-fragments.json")]
                 (cond
                   (.isFile yf) (assoc acc cname (.getPath yf))
                   (.isFile jf) (assoc acc cname (.getPath jf))
                   :else acc))

               (str/ends-with? cname ".yaml")
               (assoc acc (subs cname 0 (- (count cname) 5)) (.getPath child))

               (str/ends-with? cname ".json")
               (assoc acc (subs cname 0 (- (count cname) 5)) (.getPath child))

               :else acc)))
         {}
         children)))))

(defn expand-catalog-path
  "Expand a single catalog file or package directory path using optional `skills-manifest`."
  [path skills-manifest]
  (let [^File f (io/file path)]
    (if-let [by-skill (when (.isDirectory f)
                        (scan-package-check-fragments path))]
      (result/let-ok
       [family-skills (load-family-skills-from-dir path)]
       (result/ok (mapv resolve-catalog-entry-path
                        (select-skill-catalog-paths by-skill skills-manifest family-skills))))
      (result/ok [(resolve-catalog-entry-path path)]))))

(defn expand-catalog-descriptor
  "Expand one catalog descriptor map (`single`, `by_skill`, or `package`) into
  a deterministic vector of catalog file paths."
  [descriptor skills-manifest]
  (if-not (map? descriptor)
    (result/err :catalog/invalid-input "Catalog descriptor must be a map")
    (case (get descriptor "kind")
      "single"
      (let [p (get descriptor "path")]
        (if (non-blank-string? p)
          (result/ok [(resolve-catalog-entry-path p)])
          (result/err :catalog/invalid-input "Single catalog descriptor requires non-empty path")))

      "by_skill"
      (let [by-skill (get descriptor "by_skill")
            pkg-root (get descriptor "package_root")]
        (if-not (map? by-skill)
          (result/err :catalog/invalid-input "by_skill catalog descriptor requires a map")
          (result/let-ok
           [family-skills (load-family-skills-from-dir pkg-root)]
           (result/ok (mapv resolve-catalog-entry-path
                            (select-skill-catalog-paths by-skill skills-manifest family-skills))))))

      "package"
      (let [p (get descriptor "path")]
        (if (non-blank-string? p)
          (expand-catalog-path p skills-manifest)
          (result/err :catalog/invalid-input "Package catalog descriptor requires non-empty path")))

      (result/err :catalog/invalid-input
                  (str "Unsupported catalog descriptor kind: '" (get descriptor "kind") "'")))))

(defn expand-catalogs-manifest-file
  "Read a JSON catalog descriptor manifest and expand all entries deterministically
  using optional parsed `skills-manifest`."
  [manifest-path skills-manifest]
  (let [^File f (io/file manifest-path)]
    (cond
      (not (.exists f))
      (result/err :catalog/file-not-found (str "Catalogs manifest not found: " manifest-path))

      (not (.isFile f))
      (result/err :catalog/invalid-input (str "Catalogs manifest path is not a regular file: " manifest-path))

      :else
      (result/let-ok
       [parsed (json/parse-string (slurp f))
        _ (if (sequential? parsed)
            (result/ok parsed)
            (result/err :catalog/invalid-input "Catalogs manifest root must be a JSON array"))
        expanded (result/collect
                  (map-indexed
                   (fn [idx desc]
                     (result/map-error-path (expand-catalog-descriptor desc skills-manifest) [idx]))
                   parsed))]
       (result/ok (vec (apply concat expanded)))))))
