(ns norma.capabilities
  "Unified read-only capability registry loader and query interface.

  Loads coding-agent harness capabilities strictly from `canonical/index.yaml`
  inside a pinned `agent-harness-specs` directory (supporting both Nix store
  `packages.<system>.registry` paths and local `--harness-specs <dir>` paths),
  and loads shipped plus external `--forge-specs <dir>` forge and Git-runner
  capability snapshots conforming to `:norma/CapabilitySnapshot`."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.schema :as schema])
  (:import
   (java.nio.file Path)))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Constants and pure data tables
;; ---------------------------------------------------------------------------

(def ^:const harness-specs-env-var
  "Environment variable pointing to a pinned `agent-harness-specs` registry root."
  "NORMA_HARNESS_SPECS_DIR")

(def ^:const shipped-capabilities-prefix
  "Classpath resource prefix for shipped forge and Git-runner capability snapshots."
  "norma/capabilities/")

(def shipped-snapshot-files
  "Shipped baseline forge and Git-runner capability YAML filenames."
  ["github.yaml"
   "gitlab.yaml"
   "forgejo.yaml"
   "local-nix.yaml"
   "native_git.yaml"
   "lefthook.yaml"
   "hk.yaml"
   "prek.yaml"])

(def known-harness-domains
  "Canonical `agent-harness-specs` domains consumed by `norma`."
  ["tools"
   "lifecycle"
   "discovery"
   "plugins"
   "permissions-sandbox"
   "observability"])

(def valid-verification-statuses
  "Four-state verification status vocabulary preserved without promotion."
  #{"verified" "partial" "unverified" "unsupported"})

(def ^:private valid-fail-policies
  #{"fail_open" "fail_closed"})

(def ^:private valid-snapshot-kinds
  #{"harness" "forge" "git_runner"})

(def ^:private ahs-severity->schema-severity
  {"critical" "critical"
   "blocking" "high"
   "high" "high"
   "degraded" "medium"
   "medium" "medium"
   "low" "low"
   "info" "info"
   "minor" "low"})

(def ^:private compiled-registry-candidates
  ["registry.json" "dist/registry.json"])

(def ^:private supported-snapshot-extensions
  #{"yaml" "yml" "json"})

;; ---------------------------------------------------------------------------
;; Pure normalization helpers
;; ---------------------------------------------------------------------------

(defn- normalize-kind
  [kind]
  (cond
    (string? kind) kind
    (keyword? kind) (name kind)
    :else (str kind)))

(defn normalize-verification-status
  "Preserve a four-state `verification_status`, defaulting unknown or nil values to `\"unverified\"`.

  Never promotes `\"unverified\"` or `\"partial\"` claims."
  [status]
  (if (contains? valid-verification-statuses status)
    status
    "unverified"))

(defn verified?
  "Return true only when `status` is strictly `\"verified\"`."
  [status]
  (= "verified" status))

(defn- parse-document-string
  [content ext source-label]
  (let [parsed (if (= "json" ext)
                 (json/parse-string content)
                 (yaml/parse-string content))]
    (result/map-error-path parsed [source-label])))

(defn- parse-snapshot-data
  [data source-label]
  (result/map-error-path
   (schema/validate "capability-snapshot" data)
   [source-label]))

;; ---------------------------------------------------------------------------
;; Pure `agent-harness-specs` projection to `:norma/CapabilitySnapshot`
;; ---------------------------------------------------------------------------

(defn- extract-lifecycle-gaps
  [lifecycle-doc]
  (let [top-gaps (for [g (get lifecycle-doc "gaps")]
                   (assoc g "source" "lifecycle"))
        event-gaps (for [[event-id ev] (sort-by key (get lifecycle-doc "events"))
                         g (get ev "gaps")]
                     (assoc g "event" event-id))]
    (vec (concat top-gaps event-gaps))))

(defn- extract-active-bypass-surfaces
  [perms-doc]
  (->> (get perms-doc "bypass_surfaces")
       (sort-by key)
       (keep (fn [[surface-id entry]]
               (when (true? (get entry "applies"))
                 surface-id)))
       vec))

(defn- normalize-ahs-gap
  [gap]
  (let [code (or (get gap "code") "harness.gap")
        raw-sev (get gap "severity")
        sev (get ahs-severity->schema-severity raw-sev "medium")
        msg (or (get gap "message") (get gap "summary") code)]
    (cond-> {"code" code
             "severity" sev
             "message" msg}
      (string? (get gap "mitigation"))
      (assoc "mitigation" (get gap "mitigation")))))

(defn harness->snapshot
  "Project a loaded `agent-harness-specs` harness entry into a `:norma/CapabilitySnapshot` map."
  [{:keys [id meta domains]}]
  (let [lifecycle (get domains "lifecycle")
        perms (get domains "permissions-sandbox")
        plugins (get domains "plugins")
        exec-model (get lifecycle "execution_model")
        raw-fail (get-in exec-model ["fail_policy" "default"])
        status (normalize-verification-status (get exec-model "verification_status"))
        sandbox-os (get-in perms ["sandbox" "sandbox.os_exec"])
        packaging (get plugins "packaging")
        caps (cond-> {"handler_types" (vec (or (get exec-model "handler_types") []))
                      "sandbox_os_exec" (= "verified" (get sandbox-os "verification_status"))
                      "sandbox_os_exec_status" (normalize-verification-status
                                                (get sandbox-os "verification_status"))}
               (map? (get exec-model "wire_protocol"))
               (assoc "wire_protocol" (get exec-model "wire_protocol"))

               (contains? packaging "packaging.readonly_store")
               (assoc "readonly_store" (get-in packaging ["packaging.readonly_store" "value"]))

               (contains? packaging "packaging.symlink_tolerance")
               (assoc "symlink_tolerance" (get-in packaging ["packaging.symlink_tolerance" "value"]))

               (contains? packaging "packaging.hook_file_path")
               (assoc "hook_file_path" (get-in packaging ["packaging.hook_file_path" "value"])))
        raw-gaps (extract-lifecycle-gaps lifecycle)
        base {"schema_version" "1.0"
              "snapshot_kind" "harness"
              "subject_id" id
              "verification_status" status
              "provenance_ref" (str "urn:provenance:agent-harness-specs:" id)
              "capabilities" caps
              "bypass_surfaces" (extract-active-bypass-surfaces perms)
              "gaps" (mapv normalize-ahs-gap raw-gaps)}]
    (cond-> base
      (string? (get meta "display_name"))
      (assoc "display_name" (get meta "display_name"))

      (contains? valid-fail-policies raw-fail)
      (assoc "fail_policy" raw-fail))))

;; ---------------------------------------------------------------------------
;; Thin I/O shell: path containment and file reading
;; ---------------------------------------------------------------------------

(defn default-harness-specs-dir
  "Return the `NORMA_HARNESS_SPECS_DIR` environment variable value, or nil if unset/blank."
  []
  (let [v (System/getenv harness-specs-env-var)]
    (when-not (str/blank? v)
      v)))

(defn- resolve-contained-path
  [^Path root-path rel-path]
  (if-not (and (string? rel-path) (not (str/blank? rel-path)))
    (result/err :capabilities/invalid-index-path
                "Index path entry must be a non-empty string")
    (let [candidate (fs/canonicalize (fs/path root-path rel-path) {:nofollow-links false})]
      (if (fs/starts-with? candidate root-path)
        (result/ok candidate)
        (result/err :capabilities/path-escape
                    (str "Index path '" rel-path "' escapes registry root")
                    [rel-path])))))

(defn- read-yaml-file
  [^Path file-path label]
  (if-not (fs/regular-file? file-path)
    (result/err :capabilities/missing-file
                (str "Required capability file not found: " label)
                [label])
    (result/map-error-path
     (yaml/parse-string (slurp (fs/file file-path)))
     [label])))

(defn- load-harness-entry
  [^Path root-path domains-index harness-id harness-entry]
  (let [meta-rel (get harness-entry "meta")]
    (result/let-ok
     [meta-path (resolve-contained-path root-path meta-rel)
      meta-doc (read-yaml-file meta-path meta-rel)
      harness-dir (result/ok (fs/parent meta-path))
      domain-pairs
      (result/collect
       (for [domain-name known-harness-domains
             :let [domain-def (get domains-index domain-name)
                   leaf-name (get domain-def "harness_leaf")]
             :when (string? leaf-name)]
         (let [leaf-rel (str (fs/relativize root-path (fs/path harness-dir leaf-name)))]
           (result/let-ok
            [leaf-path (resolve-contained-path root-path leaf-rel)
             leaf-doc (read-yaml-file leaf-path leaf-rel)]
            (result/ok [domain-name leaf-doc])))))
      domains-map (result/ok (into {} domain-pairs))
      entry (result/ok {:id harness-id
                        :meta meta-doc
                        :domains domains-map})
      snap (result/ok (harness->snapshot entry))
      _ (parse-snapshot-data snap (str "harness:" harness-id))]
     (result/ok [harness-id (assoc entry :snapshot snap)]))))

(defn- yaml-stem
  [rel-path]
  (let [fname (str (fs/file-name (fs/path rel-path)))]
    (str/replace fname #"\.(yaml|yml)$" "")))

(defn- find-compiled-registry-json
  [^Path root-path]
  (some (fn [rel]
          (let [p (fs/path root-path rel)]
            (when (fs/exists? p {:nofollow-links true})
              [rel p])))
        compiled-registry-candidates))

(defn- load-harness-specs-from-json
  [^Path root-path label ^Path json-path]
  (result/let-ok
   [doc (result/map-error-path
         (json/parse-string (slurp (fs/file json-path)))
         [label])
    canonical-map (if (and (map? doc) (map? (get doc "canonical")) (map? (get doc "harnesses")))
                    (result/ok (get doc "canonical"))
                    (result/err :capabilities/invalid-index
                                (str label " must define 'canonical' and 'harnesses' maps")
                                [label]))
    index-doc (let [idx (get canonical-map "index")]
                (if (and (map? idx)
                         (map? (get idx "traits"))
                         (map? (get idx "domains"))
                         (map? (get idx "harnesses")))
                  (result/ok idx)
                  (result/err :capabilities/invalid-index
                              (str label " canonical.index must define 'traits', 'domains', and 'harnesses' maps")
                              [label "canonical" "index"])))
    traits-doc (let [traits-rel (get-in index-doc ["traits" "canonical"])
                     traits-key (if (string? traits-rel) (yaml-stem traits-rel) "traits")
                     t (get canonical-map traits-key)]
                 (if (map? t)
                   (result/ok t)
                   (result/err :capabilities/missing-file
                               (str "Required canonical traits entry '" traits-key "' not found in " label)
                               [label "canonical" traits-key])))
    domains-index (result/ok (get index-doc "domains"))
    canonical-domain-pairs
    (result/collect
     (for [domain-name known-harness-domains
           :let [canon-rel (get-in domains-index [domain-name "canonical"])]
           :when (string? canon-rel)]
       (let [canon-key (yaml-stem canon-rel)
             canon-doc (get canonical-map canon-key)]
         (if (map? canon-doc)
           (result/ok [domain-name canon-doc])
           (result/err :capabilities/missing-file
                       (str "Required canonical domain '" canon-key "' not found in " label)
                       [label "canonical" canon-key])))))
    harnesses-map (result/ok (get doc "harnesses"))
    harness-pairs
    (result/collect
     (for [[harness-id harness-entry] (sort-by key (get index-doc "harnesses"))]
       (let [h-doc (get harnesses-map harness-id)
             meta-rel (get harness-entry "meta")
             meta-key (if (string? meta-rel) (yaml-stem meta-rel) "meta")
             meta-doc (when (map? h-doc) (get h-doc meta-key))]
         (if-not (and (map? h-doc) (map? meta-doc))
           (result/err :capabilities/missing-file
                       (str "Required harness entry '" harness-id "' (" meta-key ") not found in " label)
                       [label "harnesses" harness-id])
           (result/let-ok
            [domain-pairs
             (result/collect
              (for [domain-name known-harness-domains
                    :let [leaf-name (get-in domains-index [domain-name "harness_leaf"])]
                    :when (string? leaf-name)]
                (let [leaf-key (yaml-stem leaf-name)
                      leaf-doc (get h-doc leaf-key)]
                  (if (map? leaf-doc)
                    (result/ok [domain-name leaf-doc])
                    (result/err :capabilities/missing-file
                                (str "Required harness domain '" harness-id "/" leaf-key "' not found in " label)
                                [label "harnesses" harness-id leaf-key])))))
             domains-map (result/ok (into {} domain-pairs))
             entry (result/ok {:id harness-id
                               :meta meta-doc
                               :domains domains-map})
             snap (result/ok (harness->snapshot entry))
             _ (parse-snapshot-data snap (str "harness:" harness-id))]
            (result/ok [harness-id (assoc entry :snapshot snap)]))))))]
   (result/ok
    {:source (str root-path)
     :index index-doc
     :canonical (assoc (into {} canonical-domain-pairs) "traits" traits-doc)
     :harnesses (into {} harness-pairs)})))

(defn- load-harness-specs-from-yaml
  [^Path root-path]
  (result/let-ok
   [index-path (resolve-contained-path root-path "canonical/index.yaml")
    index-doc (read-yaml-file index-path "canonical/index.yaml")
    _ (if (and (map? index-doc)
               (map? (get index-doc "traits"))
               (map? (get index-doc "domains"))
               (map? (get index-doc "harnesses")))
        (result/ok nil)
        (result/err :capabilities/invalid-index
                    "canonical/index.yaml must define 'traits', 'domains', and 'harnesses' maps"
                    ["canonical/index.yaml"]))
    traits-rel (result/ok (get-in index-doc ["traits" "canonical"]))
    traits-path (resolve-contained-path root-path traits-rel)
    traits-doc (read-yaml-file traits-path traits-rel)
    domains-index (result/ok (get index-doc "domains"))
    canonical-domain-pairs
    (result/collect
     (for [domain-name known-harness-domains
           :let [canon-rel (get-in domains-index [domain-name "canonical"])]
           :when (string? canon-rel)]
       (result/let-ok
        [canon-path (resolve-contained-path root-path canon-rel)
         canon-doc (read-yaml-file canon-path canon-rel)]
        (result/ok [domain-name canon-doc]))))
    harness-pairs
    (result/collect
     (for [[harness-id harness-entry] (sort-by key (get index-doc "harnesses"))]
       (load-harness-entry root-path domains-index harness-id harness-entry)))]
   (result/ok
    {:source (str root-path)
     :index index-doc
     :canonical (assoc (into {} canonical-domain-pairs) "traits" traits-doc)
     :harnesses (into {} harness-pairs)})))

(defn load-harness-specs
  "Load coding-agent harness capabilities from compiled `registry.json` (or `dist/registry.json`)
  when present inside `dir`, falling back to `canonical/index.yaml` and the YAML tree.

  Ignores unlisted directories and unrelated experiment domains that are not part
  of `known-harness-domains`."
  [dir]
  (if (or (nil? dir) (str/blank? (str dir)))
    (result/err :capabilities/invalid-dir "Harness specs directory must be a non-empty path")
    (let [root-path (fs/canonicalize (fs/path dir))]
      (if-not (fs/directory? root-path)
        (result/err :capabilities/missing-dir
                    (str "Harness specs directory does not exist: " dir))
        (if-let [[rel _] (find-compiled-registry-json root-path)]
          (result/let-ok
           [json-path (resolve-contained-path root-path rel)]
           (if (fs/regular-file? json-path)
             (load-harness-specs-from-json root-path rel json-path)
             (load-harness-specs-from-yaml root-path)))
          (load-harness-specs-from-yaml root-path))))))

(defn- index-snapshots
  [snapshots]
  (reduce
   (fn [acc snap]
     (assoc-in acc [(get snap "snapshot_kind") (get snap "subject_id")] snap))
   {"forge" {} "git_runner" {} "harness" {}}
   snapshots))

(defn load-shipped-snapshots
  "Load and validate all shipped forge and Git-runner snapshots from `resources/norma/capabilities/`."
  []
  (result/let-ok
   [loaded
    (result/collect
     (for [filename shipped-snapshot-files
           :let [res-path (str shipped-capabilities-prefix filename)]]
       (if-let [res (io/resource res-path)]
         (result/let-ok
          [parsed (parse-document-string (slurp res) "yaml" res-path)
           valid (parse-snapshot-data parsed res-path)]
          (result/ok valid))
         (result/err :capabilities/resource-missing
                     (str "Shipped capability resource '" res-path "' not found on classpath")
                     [res-path]))))]
   (result/ok (index-snapshots loaded))))

(defn load-snapshot-dir
  "Load and validate external capability snapshot YAML/JSON files from `dir` (`--forge-specs <dir>`)."
  [dir]
  (if (or (nil? dir) (str/blank? (str dir)))
    (result/err :capabilities/invalid-dir "Snapshot directory must be a non-empty path")
    (let [root-path (fs/canonicalize (fs/path dir))]
      (if-not (fs/directory? root-path)
        (result/err :capabilities/missing-dir
                    (str "Snapshot directory does not exist: " dir))
        (let [files (->> (fs/list-dir root-path)
                         (filter fs/regular-file?)
                         (filter (fn [p]
                                   (let [ext (some-> (fs/extension p) str/lower-case)]
                                     (contains? supported-snapshot-extensions ext))))
                         (sort-by #(str (fs/file-name %))))]
          (result/let-ok
           [loaded
            (result/collect
             (for [^Path p files
                   :let [fname (str (fs/file-name p))
                         ext (str/lower-case (or (fs/extension p) "yaml"))]]
               (result/let-ok
                [parsed (parse-document-string (slurp (fs/file p)) ext fname)
                 valid (parse-snapshot-data parsed fname)]
                (result/ok valid))))]
           (result/ok (index-snapshots loaded))))))))

(defn- merge-snapshot-buckets
  [base over]
  (reduce
   (fn [acc kind]
     (assoc acc kind (merge (get base kind {}) (get over kind {}))))
   {}
   valid-snapshot-kinds))

(defn load-registry
  "Build a unified read-only capability registry.

  Options:
  - `:harness-specs-dir` path to `agent-harness-specs` root (or `packages.<system>.registry`)
  - `:forge-specs-dir` optional external directory overriding shipped forge/runner snapshots
  - `:include-shipped?` whether to load shipped forge/runner snapshots (default `true`)"
  ([]
   (load-registry {}))
  ([{:keys [harness-specs-dir forge-specs-dir include-shipped?]
     :or {include-shipped? true}}]
   (result/let-ok
    [shipped (if include-shipped?
               (load-shipped-snapshots)
               (result/ok {"forge" {} "git_runner" {} "harness" {}}))
     external (if (some? forge-specs-dir)
                (load-snapshot-dir forge-specs-dir)
                (result/ok {"forge" {} "git_runner" {} "harness" {}}))
     harness-data (if (some? harness-specs-dir)
                    (load-harness-specs harness-specs-dir)
                    (result/ok nil))]
    (let [harness-snaps (into {}
                              (map (fn [[hid entry]] [hid (:snapshot entry)]))
                              (:harnesses harness-data))
          merged (-> (merge-snapshot-buckets shipped external)
                     (update "harness" merge harness-snaps))]
      (result/ok
       {:harness-specs harness-data
        :snapshots merged})))))

;; ---------------------------------------------------------------------------
;; Pure query surface: canonical traits & tools
;; ---------------------------------------------------------------------------

(defn canonical-traits-doc
  "Return the parsed `canonical/traits.yaml` document, or nil when no harness specs are loaded."
  [registry]
  (get-in registry [:harness-specs :canonical "traits"]))

(defn fallback-layers
  "Return the ordered vector of fallback layers from `canonical/traits.yaml` sorted by `order`."
  [registry]
  (->> (get (canonical-traits-doc registry) "fallback_layers")
       (map (fn [[layer-id spec]]
              (assoc spec "id" layer-id)))
       (sort-by (fn [entry] [(or (get entry "order") Long/MAX_VALUE) (get entry "id")]))
       vec))

(defn canonical-tools
  "Return the `tools` map from `canonical/tools.yaml`."
  [registry]
  (get-in registry [:harness-specs :canonical "tools" "tools"] {}))

;; ---------------------------------------------------------------------------
;; Pure query surface: harness domains
;; ---------------------------------------------------------------------------

(defn list-harnesses
  "Return sorted vector of loaded harness IDs."
  [registry]
  (vec (sort (keys (get-in registry [:harness-specs :harnesses])))))

(defn get-harness
  "Return the loaded harness record for `harness-id`, or nil."
  [registry harness-id]
  (get-in registry [:harness-specs :harnesses harness-id]))

(defn harness-domain
  "Return the parsed domain document (`tools`, `lifecycle`, `discovery`, `plugins`,
  `permissions-sandbox`, `observability`) for `harness-id`, or nil."
  [registry harness-id domain-name]
  (get-in (get-harness registry harness-id) [:domains (normalize-kind domain-name)]))

(defn lower-tool
  "Lower a canonical `tool.*` ID for `harness-id`, preserving mappings, `argument_slots`,
  combined-tool notes (such as `apply_patch` and `search_replace`), and four-state `verification_status`."
  [registry harness-id canonical-tool-id]
  (when-let [tools-doc (harness-domain registry harness-id "tools")]
    (let [all-tools (get tools-doc "tools" {})
          entry (get all-tools canonical-tool-id)
          mappings (vec (or (get entry "mappings") []))
          native-names (set (keep #(get % "native_name") mappings))
          combined-tools
          (->> all-tools
               (sort-by key)
               (keep (fn [[other-id other-entry]]
                       (when (and (not= other-id canonical-tool-id)
                                  (some (fn [m]
                                          (contains? native-names (get m "native_name")))
                                        (get other-entry "mappings")))
                         other-id)))
               vec)
          canon-tool (get (canonical-tools registry) canonical-tool-id)]
      (cond-> {:harness harness-id
               :canonical_tool canonical-tool-id
               :verification_status (normalize-verification-status
                                     (get entry "verification_status"))
               :mappings mappings
               :native_names (vec (sort native-names))
               :combined_tools combined-tools
               :canonical_slots (vec (or (get canon-tool "slots") []))}
        (some? (get entry "notes"))
        (assoc :notes (get entry "notes"))

        (seq (get entry "citations"))
        (assoc :citations (vec (get entry "citations")))))))

(defn execution-model
  "Return the `execution_model` map from `lifecycle.yaml` for `harness-id`, preserving `verification_status`."
  [registry harness-id]
  (when-let [em (get (harness-domain registry harness-id "lifecycle") "execution_model")]
    (assoc em "verification_status"
           (normalize-verification-status (get em "verification_status")))))

(defn handler-types
  "Return `{:handler_types [...] :verification_status ...}` for `harness-id`."
  [registry harness-id]
  (when-let [em (execution-model registry harness-id)]
    {:handler_types (vec (or (get em "handler_types") []))
     :verification_status (get em "verification_status")}))

(defn fail-policy
  "Return the `fail_policy` map plus `verification_status` for `harness-id`."
  [registry harness-id]
  (when-let [em (execution-model registry harness-id)]
    (assoc (or (get em "fail_policy") {})
           "verification_status" (get em "verification_status"))))

(defn lifecycle-event
  "Return the lifecycle event record for `event-id` on `harness-id`, preserving `verification_status` and `gaps`."
  [registry harness-id event-id]
  (when-let [ev (get-in (harness-domain registry harness-id "lifecycle") ["events" event-id])]
    (assoc ev "verification_status"
           (normalize-verification-status (get ev "verification_status")))))

(defn harness-traits
  "Return the `traits` map from `lifecycle.yaml` for `harness-id`."
  [registry harness-id]
  (get (harness-domain registry harness-id "lifecycle") "traits" {}))

(defn permission-rules
  "Return the `rules` map from `permissions-sandbox.yaml` for `harness-id`."
  [registry harness-id]
  (get (harness-domain registry harness-id "permissions-sandbox") "rules" {}))

(defn permission-rule
  "Return a single permission rule entry (`perm.*`) from `permissions-sandbox.yaml`, preserving `verification_status`."
  [registry harness-id rule-id]
  (when-let [rule (get (permission-rules registry harness-id) rule-id)]
    (assoc rule "verification_status"
           (normalize-verification-status (get rule "verification_status")))))

(defn sandbox-capabilities
  "Return the `sandbox` map from `permissions-sandbox.yaml` for `harness-id`."
  [registry harness-id]
  (get (harness-domain registry harness-id "permissions-sandbox") "sandbox" {}))

(defn sandbox-capability
  "Return a single sandbox capability (`sandbox.*`) from `permissions-sandbox.yaml`, preserving `verification_status`."
  [registry harness-id sandbox-id]
  (when-let [sb (get (sandbox-capabilities registry harness-id) sandbox-id)]
    (assoc sb "verification_status"
           (normalize-verification-status (get sb "verification_status")))))

(defn bypass-surfaces
  "Return the `bypass_surfaces` map from `permissions-sandbox.yaml` for `harness-id`."
  [registry harness-id]
  (get (harness-domain registry harness-id "permissions-sandbox") "bypass_surfaces" {}))

(defn discovery
  "Return the parsed `discovery.yaml` map for `harness-id`."
  [registry harness-id]
  (harness-domain registry harness-id "discovery"))

(defn observability
  "Return the parsed `observability.yaml` map for `harness-id`."
  [registry harness-id]
  (harness-domain registry harness-id "observability"))

;; ---------------------------------------------------------------------------
;; Uniform query surface across `forge`, `git_runner`, and `harness` snapshots
;; ---------------------------------------------------------------------------

(defn get-snapshot
  "Return the `:norma/CapabilitySnapshot` map for `(kind, subject-id)`, or nil."
  [registry kind subject-id]
  (get-in registry [:snapshots (normalize-kind kind) subject-id]))

(defn capability
  "Look up `cap-key` inside the `capabilities` map of snapshot `(kind, subject-id)`."
  [registry kind subject-id cap-key]
  (get-in (get-snapshot registry kind subject-id) ["capabilities" cap-key]))

(defn verification-status
  "Return the four-state `verification_status` of snapshot `(kind, subject-id)`."
  [registry kind subject-id]
  (when-let [snap (get-snapshot registry kind subject-id)]
    (normalize-verification-status (get snap "verification_status"))))

(defn snapshot-bypass-surfaces
  "Return the vector of active `bypass_surfaces` on snapshot `(kind, subject-id)`."
  [registry kind subject-id]
  (vec (or (get (get-snapshot registry kind subject-id) "bypass_surfaces") [])))
