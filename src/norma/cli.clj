(ns norma.cli
  "CLI subcommand dispatch and orchestration shell for `norma`.

  Separates pure-ish `run-cli` (returning `{:exit int :stdout str :stderr str}`)
  from the thin `-main` entrypoint so every subcommand, exit code, and wire
  protocol can be tested deterministically in-process as well as across JVM
  and GraalVM native-image binaries."
  (:require
   [babashka.cli :as cli]
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [norma.baseline :as baseline]
   [norma.capabilities :as caps]
   [norma.catalog :as catalog]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.compose :as compose]
   [norma.defaults :as defaults]
   [norma.reconcile :as reconcile]
   [norma.report :as report]
   [norma.resolve :as resolve]
   [norma.result :as result]
   [norma.schema :as schema]
   [norma.schema.json-schema :as json-schema]
   [norma.shell.io :as sio]
   [norma.shell.runner :as runner]
   [norma.shell.telemetry :as shell-telemetry]
   [norma.telemetry :as telemetry]
   [norma.wiring :as wiring])
  (:gen-class))

(set! *warn-on-reflection* true)

(def ^:private version-delay
  (delay
    (if-let [res (io/resource "norma/VERSION")]
      (str/trim (slurp res))
      "0.0.0-dev")))

(defn version
  "Return the packaged `norma` version string."
  []
  @version-delay)

(defn usage-text
  "Return the top-level CLI usage summary."
  []
  (str "norma " (version) "\n"
       "Usage: norma <command> [options]\n\n"
       "Commands:\n"
       "  resolve        Resolve policy + catalogs and reconcile .norma/ atomically\n"
       "  explain        Explain rule precedence, placements, fallbacks, and gaps\n"
       "  audit-wiring   Audit observed repository hook and CI wiring read-only\n"
       "  check          Check .norma/ for drift without mutating disk\n"
       "  run            Execute one lifecycle stage from .norma/check-plan.yaml\n"
       "  baseline       Manage offline ratchet baselines (baseline update)\n"
       "  telemetry      Inspect local privacy-clean telemetry shards (telemetry summarize)\n"
       "  verify         Validate policy, catalogs, .norma/ drift, and wiring\n"
       "  config show    Show shipped configuration --defaults\n"
       "  schema export  Export offline Draft 2020-12 JSON Schemas to --out <dir>\n"
       "  targets list   List registered built-in target composers\n\n"
       "Global options:\n"
       "  -h, --help     Show this help message\n"
       "  -v, --version  Show norma version\n"))

;; ---------------------------------------------------------------------------
;; Deterministic exit code mapping & error formatting
;; ---------------------------------------------------------------------------

(def ^:private io-or-runner-error-codes
  #{:io/file-not-found
    :io/not-a-file
    :io/read-failed
    :io/write-failed
    :io/delete-failed
    :io/lock-timeout
    :runner/exec-failed
    :runner/git-diff-failed
    :runner/missing-check-plan
    :runner/runners-config-not-found
    :runner/unconfigured-external-runner
    :runner/external-runner-failed
    :capabilities/missing-dir
    :capabilities/missing-file
    :catalog/file-not-found
    :reconcile/missing-root
    :wiring/missing-repo-dir})

(def ^:private usage-or-schema-error-ns
  #{"cli" "schema" "defaults" "yaml" "json" "toml" "edn" "reconcile" "report" "command-guard"})

(defn classify-error-exit-code
  "Map a `norma.result` failure envelope to deterministic exit code `1`, `2`, or `3`:
  - `1`: check / policy / drift / wiring failure
  - `2`: usage / schema / containment / untrusted-manifest error
  - `3`: I/O or external runner error"
  [err-res]
  (let [codes (map :code (:errors err-res))]
    (cond
      (some #(or (contains? io-or-runner-error-codes %)
                 (= "io" (namespace %)))
            codes)
      3

      (some #(or (contains? #{:catalog/untrusted-command
                              :catalog/inline-holdout-oracle
                              :catalog/invalid-root
                              :catalog/invalid-input
                              :catalog/unsupported-format
                              :catalog/invalid-modality
                              :runner/untrusted-tool
                              :runner/missing-stage
                              :runner/invalid-runners-config
                              :capabilities/path-escape
                              :capabilities/invalid-dir
                              :capabilities/invalid-index
                              :capabilities/invalid-index-path}
                            %)
                 (contains? usage-or-schema-error-ns (namespace %)))
            codes)
      2

      :else
      1)))

(defn format-errors
  "Render a `norma.result` failure envelope to a deterministic stderr string."
  [err-res]
  (str (str/join
        "\n"
        (map (fn [{:keys [code message path]}]
               (str "error [" (if code (subs (str code) 1) "norma") "]"
                    (when (seq path)
                      (str " (" (str/join "." (map str path)) ")"))
                    ": " message))
             (:errors err-res)))
       "\n"))

(defn- err-response
  ([err-res]
   (err-response err-res (classify-error-exit-code err-res)))
  ([err-res exit-code]
   {:exit (int exit-code)
    :stdout ""
    :stderr (format-errors err-res)}))

(defn- usage-err
  [msg]
  {:exit 2
   :stdout ""
   :stderr (str "norma: " msg "\n")})

;; ---------------------------------------------------------------------------
;; Pure option helpers & shared input loaders
;; ---------------------------------------------------------------------------

(defn- normalize-format
  [fmt default-fmt]
  (let [raw (or fmt default-fmt)]
    (if (= "markdown" raw)
      "markdown-comment"
      raw)))

(defn- resolve-path-against
  [base-dir p]
  (let [path (fs/path p)]
    (if (fs/absolute? path)
      (str path)
      (str (fs/path (or base-dir ".") path)))))

(defn- load-exception-files
  "Load explicitly declared `exception_files` from `policy` (zero recursive auto-discovery)."
  [repo-dir policy]
  (let [files (vec (or (get policy "exception_files") []))]
    (if (empty? files)
      (result/ok policy)
      (result/let-ok
       [loaded-lists
        (result/collect
         (map (fn [rel-path]
                (let [abs-path (resolve-path-against repo-dir rel-path)
                      lower (str/lower-case abs-path)]
                  (result/let-ok
                   [raw (sio/read-utf8-file abs-path)
                    parsed (if (str/ends-with? lower ".json")
                             (json/parse-string raw)
                             (yaml/parse-string raw))
                    _ (defaults/check-untrusted-commands {:layer :repo :source abs-path :data parsed})]
                   (cond
                     (and (map? parsed) (sequential? (get parsed "exceptions")))
                     (result/ok (vec (get parsed "exceptions")))

                     (sequential? parsed)
                     (result/ok (vec parsed))

                     :else
                     (result/err :schema/invalid-value
                                 (str "Exception file '" rel-path "' must contain a top-level 'exceptions' list or list of exceptions")
                                 ["exception_files" rel-path])))))
              files))]
       (let [merged (into (vec (or (get policy "exceptions") []))
                          (apply concat loaded-lists))]
         (schema/validate "norma-policy" (assoc policy "exceptions" merged)))))))

(defn- load-policy-file
  [repo-dir policy-arg]
  (let [p-path (resolve-path-against repo-dir (or policy-arg "norma.yaml"))
        lower (str/lower-case p-path)]
    (result/let-ok
     [raw (sio/read-utf8-file p-path)
      parsed (if (str/ends-with? lower ".json")
               (json/parse-string raw)
               (yaml/parse-string raw))
      _ (defaults/check-untrusted-commands {:layer :repo :source p-path :data parsed})
      valid (schema/validate "norma-policy" parsed)
      with-excs (load-exception-files repo-dir valid)]
     (result/ok with-excs))))

(defn- load-catalogs
  [repo-dir policy opts]
  (let [catalog-args (:catalog opts)
        catalogs-manifest-arg (:catalogs-manifest opts)
        skills-manifest-arg (:skills-manifest opts)
        from-flags (cond
                     (sequential? catalog-args) (vec catalog-args)
                     (string? catalog-args) [catalog-args]
                     :else [])]
    (result/let-ok
     [skills-manifest (if (and (string? skills-manifest-arg)
                               (not (str/blank? skills-manifest-arg)))
                        (catalog/load-skills-manifest-file
                         (resolve-path-against repo-dir skills-manifest-arg))
                        (result/ok nil))
      from-manifest (if (and (string? catalogs-manifest-arg)
                             (not (str/blank? catalogs-manifest-arg)))
                      (catalog/expand-catalogs-manifest-file
                       (resolve-path-against repo-dir catalogs-manifest-arg)
                       skills-manifest)
                      (result/ok []))
      expanded-flags (result/collect
                      (map #(catalog/expand-catalog-path
                             (resolve-path-against repo-dir %)
                             skills-manifest)
                           from-flags))
      explicit-paths (result/ok (into (mapv #(resolve-path-against repo-dir %) from-manifest)
                                      (apply concat expanded-flags)))
      final-paths (if (seq explicit-paths)
                    (result/ok explicit-paths)
                    (let [policy-paths (vec (keep (fn [entry]
                                                    (cond
                                                      (string? entry) entry
                                                      (map? entry) (get entry "path")
                                                      :else nil))
                                                  (or (get policy "catalogs") [])))]
                      (result/let-ok
                       [expanded (result/collect
                                  (map #(catalog/expand-catalog-path
                                         (resolve-path-against repo-dir %)
                                         skills-manifest)
                                       policy-paths))]
                       (result/ok (vec (apply concat expanded))))))]
     (if (empty? final-paths)
       (result/ok {"schema_version" "1.0" "checks" []})
       (catalog/load-catalog-files final-paths)))))

(defn- load-capability-registry
  [opts env]
  (let [hs-dir (or (:harness-specs opts)
                   (get env caps/harness-specs-env-var)
                   (caps/default-harness-specs-dir))
        fs-dir (:forge-specs opts)]
    (caps/load-registry (cond-> {:include-shipped? true}
                          (and (string? hs-dir) (not (str/blank? hs-dir)))
                          (assoc :harness-specs-dir hs-dir)

                          (and (string? fs-dir) (not (str/blank? fs-dir)))
                          (assoc :forge-specs-dir fs-dir)))))

(defn- resolve-pipeline
  "Load policy, catalogs, capability registry, and optional observed wiring, then run
  `norma.resolve/resolve-placements` once and project `effective-enforcement`."
  [opts env]
  (let [repo-dir (or (:repo opts) ".")]
    (result/let-ok
     [policy (load-policy-file repo-dir (:policy opts))
      cat (load-catalogs repo-dir policy opts)
      registry (load-capability-registry opts env)
      observed-configs (if (fs/directory? (fs/path repo-dir))
                         (wiring/read-observed-configs repo-dir {:registry registry :policy policy})
                         (result/ok {}))
      placements (resolve/resolve-placements (cond-> {:catalog cat
                                                      :policy policy
                                                      :registry registry}
                                               (:as-of opts) (assoc :as-of (:as-of opts))))
      audit-res (wiring/audit-wiring {:observed-files observed-configs
                                      :policy policy
                                      :check-plan (:check-plan placements)
                                      :registry registry})
      final-res (result/ok (resolve/build-effective-enforcement placements
                                                                (:observed-wiring audit-res)))]
     (result/ok {:repo-dir repo-dir
                 :policy policy
                 :catalog cat
                 :registry registry
                 :audit audit-res
                 :resolution final-res}))))

;; ---------------------------------------------------------------------------
;; Subcommand handlers
;; ---------------------------------------------------------------------------

(defn- cmd-resolve
  [{:keys [opts]} env]
  (let [out-dir (reconcile/normalize-out-dir (or (:out opts) ".norma"))
        fmt (normalize-format (:format opts) "yaml")
        artifact-fmt (if (= fmt "json") "json" "yaml")
        report-fmt (if (contains? #{"human" "yaml" "json" "markdown-comment"} fmt) fmt "human")
        res (result/let-ok
             [{:keys [repo-dir resolution]} (resolve-pipeline opts env)
              composed (compose/compose-resolution resolution {:out-dir out-dir})
              desired (reconcile/build-desired-state
                       {:out-dir out-dir
                        :format artifact-fmt
                        :check-plan (:check-plan resolution)
                        :effective-enforcement (:effective-enforcement resolution)
                        :staged-files (:files composed)
                        :root-projections (:root-projections composed)})
              observed (reconcile/read-observed-state
                        repo-dir
                        {:out-dir out-dir
                         :root-projection-paths (keys (:root-projections desired))})
              plan (reconcile/plan-reconcile desired observed {:out-dir out-dir})
              _ (sio/apply-reconcile-plan-atomic! repo-dir plan)
              rendered (report/render (report/build-diff-ir plan) report-fmt)]
             (result/ok rendered))]
    (if (result/ok? res)
      {:exit 0 :stdout (:value res) :stderr ""}
      (err-response res))))

(defn- cmd-explain
  [{:keys [opts]} env]
  (let [fmt (normalize-format (:format opts) "human")
        res (result/let-ok
             [{:keys [resolution]} (resolve-pipeline opts env)
              ir (result/ok (report/build-explain-ir resolution))
              rendered (report/render ir fmt)]
             (result/ok rendered))]
    (if (result/ok? res)
      {:exit 0 :stdout (:value res) :stderr ""}
      (err-response res))))

(defn- cmd-audit-wiring
  [{:keys [opts]} env]
  (let [fmt (normalize-format (:format opts) "human")
        res (result/let-ok
             [{:keys [audit]} (resolve-pipeline opts env)
              ir (result/ok (report/build-audit-wiring-ir audit))
              rendered (report/render ir fmt)]
             (result/ok {:rendered rendered
                         :all-verified? (:all_verified? audit)}))]
    (if (result/ok? res)
      {:exit (if (:all-verified? (:value res)) 0 1)
       :stdout (:rendered (:value res))
       :stderr ""}
      (err-response res))))

(defn- evaluate-repo-drift
  [repo-dir resolution out-dir]
  (result/let-ok
   [composed (compose/compose-resolution resolution {:out-dir out-dir})
    artifact-fmt (result/ok
                  (if (fs/regular-file? (fs/path repo-dir out-dir "check-plan.json"))
                    "json"
                    "yaml"))
    desired (reconcile/build-desired-state
             {:out-dir out-dir
              :format artifact-fmt
              :check-plan (:check-plan resolution)
              :effective-enforcement (:effective-enforcement resolution)
              :staged-files (:files composed)
              :root-projections (:root-projections composed)})
    observed (reconcile/read-observed-state
              repo-dir
              {:out-dir out-dir
               :root-projection-paths (keys (:root-projections desired))})]
   (reconcile/check-drift desired observed {:out-dir out-dir})))

(defn- cmd-check
  [{:keys [opts]} env]
  (let [out-dir (reconcile/normalize-out-dir (or (:dir opts) ".norma"))
        fmt (normalize-format (:format opts) "human")
        res (result/let-ok
             [{:keys [repo-dir resolution]} (resolve-pipeline opts env)
              drift (evaluate-repo-drift repo-dir resolution out-dir)
              rendered (report/render (report/build-diff-ir (:diff drift)) fmt)]
             (result/ok {:exit (:exit-code drift)
                         :stdout rendered}))]
    (if (result/ok? res)
      {:exit (:exit (:value res))
       :stdout (:stdout (:value res))
       :stderr ""}
      (err-response res))))

(defn- cmd-verify
  [{:keys [opts]} env]
  (let [out-dir (reconcile/normalize-out-dir (or (:dir opts) ".norma"))
        fmt (normalize-format (:format opts) "human")
        res (result/let-ok
             [{:keys [repo-dir resolution audit]} (resolve-pipeline opts env)
              drift (evaluate-repo-drift repo-dir resolution out-dir)
              diff-ir (result/ok (report/build-diff-ir (:diff drift)))
              wiring-ir (result/ok (report/build-audit-wiring-ir audit))
              ok? (result/ok (and (not (:drift? drift)) (:all_verified? audit)))
              combined (let [payload {"ok" ok?
                                      "drift" (:drift? drift)
                                      "all_verified" (:all_verified? audit)
                                      "diff" diff-ir
                                      "wiring" wiring-ir}]
                         (case fmt
                           "json" (json/emit-string payload)
                           "yaml" (yaml/emit-string payload)
                           (result/let-ok
                            [diff-out (report/render diff-ir fmt)
                             wiring-out (report/render wiring-ir fmt)]
                            (result/ok (str diff-out "\n" wiring-out)))))]
             (result/ok {:exit (if ok? 0 1)
                         :stdout combined}))]
    (if (result/ok? res)
      {:exit (:exit (:value res))
       :stdout (:stdout (:value res))
       :stderr ""}
      (err-response res))))

(defn- extract-stdin-hook-fields
  [stdin-str]
  (if (or (nil? stdin-str) (str/blank? stdin-str))
    (result/ok {})
    (result/let-ok
     [parsed (json/parse-string stdin-str)]
     (if-not (map? parsed)
       (result/err :cli/invalid-stdin "Hook stdin payload must be a JSON object")
       (let [tool-input (or (get parsed "tool_input") (get parsed "input") {})
             file-from-input (when (map? tool-input)
                               (or (get tool-input "file_path")
                                   (get tool-input "path")))
             files (cond
                     (sequential? (get parsed "files")) (mapv str (get parsed "files"))
                     (string? file-from-input) [file-from-input]
                     :else nil)]
         (result/ok (cond-> {}
                      (string? (get parsed "stage")) (assoc :stage (get parsed "stage"))
                      (seq files) (assoc :files files)
                      (integer? (get parsed "veto_count")) (assoc :veto-count (long (get parsed "veto_count")))
                      (string? (or (get parsed "model_id") (get parsed "model")))
                      (assoc :model-id (or (get parsed "model_id") (get parsed "model"))))))))))

(defn- normalize-files-opt
  [files-opt]
  (let [raw (cond
              (sequential? files-opt) files-opt
              (string? files-opt) [files-opt]
              :else [])]
    (->> raw
         (mapcat #(str/split (str %) #","))
         (map str/trim)
         (remove str/blank?)
         vec)))

(defn- cmd-run
  [{:keys [opts]} {:keys [stdin env exec-fn lock-dir]}]
  (let [harness (:harness opts)
        protocol (:harness-protocol opts)
        harness-mode (or protocol harness)
        fmt (normalize-format (:format opts) "human")
        repo-dir (or (:repo opts) ".")
        norma-dir (resolve-path-against repo-dir (or (:dir opts) ".norma"))
        res (result/let-ok
             [stdin-fields (if harness-mode
                             (extract-stdin-hook-fields stdin)
                             (result/ok {}))
              stage (let [s (or (:stage opts) (:stage stdin-fields))]
                      (if (and (string? s) (not (str/blank? s)))
                        (result/ok s)
                        (result/err :runner/missing-stage "Missing required option --stage <stage>")))
              files (let [cli-files (normalize-files-opt (:files opts))]
                      (result/ok (if (seq cli-files) cli-files (or (:files stdin-fields) []))))
              veto-count (result/ok (or (:veto-count opts) (:veto-count stdin-fields)))
              stage-ir (runner/run-stage!
                        (cond-> {:stage stage
                                 :norma-dir norma-dir
                                 :repo-dir repo-dir
                                 :files files
                                 :changed-from (:changed-from opts)
                                 :veto-count veto-count
                                 :runners-config (:runners-config opts)
                                 :ingest-sarif (:ingest-sarif opts)
                                 :baseline (:baseline opts)
                                 :ratchet (:ratchet opts)
                                 :as-of (:as-of opts)
                                 :harness harness
                                 :model-id (or (:model-id opts) (:model-id stdin-fields))
                                 :repo-id (:repo-id opts)
                                 :env (or env {})}
                          exec-fn (assoc :exec-fn exec-fn)
                          lock-dir (assoc :lock-dir lock-dir)))]
             (if harness-mode
               (result/let-ok
                [env-res (report/render stage-ir harness-mode)]
                (result/ok {:exit (:exit-code env-res)
                            :stdout (:stdout env-res)
                            :stderr (or (:stderr env-res) "")}))
               (result/let-ok
                [rendered (report/render stage-ir fmt)
                 _ (if-let [out-file (:out opts)]
                     (sio/write-file-atomic! out-file rendered)
                     (result/ok nil))]
                (let [status (get-in stage-ir [:stage_report "status"])
                      exit-code (case status
                                  ("pass" "warn" "skipped") 0
                                  "fail" 1
                                  3)]
                  (result/ok {:exit exit-code
                              :stdout (if (:out opts) "" rendered)
                              :stderr ""})))))]
    (if (result/ok? res)
      (:value res)
      (err-response res))))

(defn- cmd-telemetry-summarize
  [{:keys [opts]} env]
  (let [fmt (normalize-format (:format opts) "human")
        res (result/let-ok
             [loaded (shell-telemetry/read-telemetry-shards
                      {:env (or env {})
                       :telemetry-dir-override (:dir opts)})
              summary (result/ok (telemetry/summarize-events
                                  (:events loaded)
                                  {:shards (:shards loaded)
                                   :malformed-lines (:malformed-lines loaded)}))
              rendered (telemetry/render-summary summary fmt)]
             (result/ok rendered))]
    (if (result/ok? res)
      {:exit 0 :stdout (:value res) :stderr ""}
      (err-response res))))

(defn- cmd-baseline-update
  [{:keys [opts]}]
  (let [from-path (:from opts)
        out-path (or (:out opts) ".norma/baseline.yaml")
        repo-dir (or (:repo opts) ".")
        fmt (normalize-format (:format opts)
                              (if (str/ends-with? (str/lower-case out-path) ".json")
                                "json"
                                "yaml"))]
    (cond
      (or (nil? from-path) (str/blank? (str from-path)))
      (usage-err "baseline update requires --from <report.yaml|report.sarif>")

      (not (contains? #{"yaml" "json"} fmt))
      (usage-err (str "Unsupported format '" fmt "' for baseline update (expected yaml or json)"))

      :else
      (let [resolved-from (resolve-path-against repo-dir from-path)
            resolved-out (resolve-path-against repo-dir out-path)
            lower-from (str/lower-case resolved-from)
            file-lines-fn (fn [rel-path]
                            (let [abs (resolve-path-against repo-dir rel-path)]
                              (when (fs/regular-file? (fs/path abs))
                                (let [r (sio/read-utf8-file abs)]
                                  (when (result/ok? r)
                                    (vec (str/split-lines (:value r))))))))
            res (result/let-ok
                 [raw (sio/read-utf8-file resolved-from)
                  parsed (if (or (str/ends-with? lower-from ".json")
                                 (str/ends-with? lower-from ".sarif"))
                           (json/parse-string raw)
                           (yaml/parse-string raw))
                  canon (baseline/canonicalize-baseline parsed file-lines-fn)
                  rendered (if (= fmt "json")
                             (json/emit-string canon {:pretty? true})
                             (yaml/emit-string canon))
                  _ (sio/write-file-atomic! resolved-out rendered)]
                 (result/ok {:out resolved-out
                             :count (count (get canon "findings" []))}))]
        (if (result/ok? res)
          {:exit 0
           :stdout (str "Updated baseline " (:out (:value res))
                        " (" (:count (:value res)) " findings)\n")
           :stderr ""}
          (err-response res))))))

(defn- cmd-config-show
  [{:keys [opts]}]
  (let [fmt (normalize-format (:format opts) "yaml")]
    (if-not (contains? #{"yaml" "json" "human"} fmt)
      (usage-err (str "Unsupported format '" fmt "' for config show"))
      (let [res (result/let-ok
                 [cfg (defaults/load-shipped-defaults)
                  rendered (case fmt
                             "yaml" (yaml/emit-string cfg)
                             "json" (json/emit-string cfg)
                             "human" (result/map-ok (yaml/emit-string cfg)
                                                    #(str "norma config:\n" %)))]
                 (result/ok rendered))]
        (if (result/ok? res)
          {:exit 0 :stdout (:value res) :stderr ""}
          (err-response res))))))

(defn- cmd-schema-export
  [{:keys [opts]}]
  (let [out-dir (:out opts)]
    (if (or (nil? out-dir) (str/blank? (str out-dir)))
      (usage-err "schema export requires --out <dir>")
      (let [res (json-schema/write-schemas! out-dir)]
        (if (result/ok? res)
          {:exit 0
           :stdout (str "Exported " (count (:value res)) " schemas to " out-dir "\n")
           :stderr ""}
          (err-response res))))))

(defn- cmd-targets-list
  [{:keys [opts]}]
  (let [fmt (normalize-format (:format opts) "human")
        defs-res (defaults/load-shipped-defaults)]
    (if (result/err? defs-res)
      (err-response defs-res)
      (let [defs-targets (get (:value defs-res) "targets" {})
            entries (mapv (fn [tid]
                            (let [meta (get defs-targets tid {})]
                              {"id" tid
                               "modality" (get meta "modality" "deterministic")
                               "config_format" (get meta "config_format" "yaml")
                               "config_file" (get meta "config_file" "-")
                               "shared_build_cache" (boolean (get meta "shared_build_cache"))}))
                          (sort (keys compose/default-registry)))]
        (case fmt
          "json"
          (let [r (json/emit-string {"targets" entries})]
            (if (result/ok? r)
              {:exit 0 :stdout (:value r) :stderr ""}
              (err-response r)))

          "yaml"
          (let [r (yaml/emit-string {"targets" entries})]
            (if (result/ok? r)
              {:exit 0 :stdout (:value r) :stderr ""}
              (err-response r)))

          "human"
          {:exit 0
           :stdout (str (str/join "\n"
                                  (map (fn [e]
                                         (str (get e "id")
                                              "\t" (get e "modality")
                                              "\t" (get e "config_format")
                                              "\t" (get e "config_file")))
                                       entries))
                        "\n")
           :stderr ""}

          (usage-err (str "Unsupported format '" fmt "' for targets list")))))))

;; ---------------------------------------------------------------------------
;; Pure `babashka.cli` dispatch table & `run-cli`
;; ---------------------------------------------------------------------------

(def ^:private common-resolve-spec
  {:policy {:desc "Path to norma.yaml policy file"}
   :catalog {:coerce [] :desc "Path to check-fragments catalog (repeatable)"}
   :catalogs-manifest {:desc "Path to JSON catalog descriptor manifest"}
   :skills-manifest {:desc "Path to .agents/skills.yaml manifest for filtering skill catalogs"}
   :harness-specs {:desc "Path to pinned agent-harness-specs registry"}
   :forge-specs {:desc "Path to external forge/runner capability snapshots"}
   :repo {:desc "Repository root directory"}
   :as-of {:desc "Explicit ISO-8601 date/timestamp for deterministic exception expiry"}
   :format {:desc "Output format"}})

(def ^:private resolve-spec
  (merge common-resolve-spec
         {:out {:desc "Managed output directory (default .norma)"}}))

(def ^:private check-spec
  (merge common-resolve-spec
         {:dir {:desc "Managed .norma directory (default .norma)"}}))

(def ^:private run-spec
  {:stage {:desc "Lifecycle stage name"}
   :dir {:desc "Managed .norma directory (default .norma)"}
   :repo {:desc "Repository root directory"}
   :files {:coerce [] :desc "Target files (repeatable or comma-separated)"}
   :changed-from {:desc "Git ref for changed files"}
   :harness {:desc "Native harness hook envelope target"}
   :harness-protocol {:desc "Harness wire protocol (canonical-v1)"}
   :format {:desc "Report format (human|yaml|json|sarif|markdown-comment)"}
   :out {:desc "Optional output file for rendered report"}
   :runners-config {:desc "Path to trusted external runners.yaml"}
   :ingest-sarif {:coerce [] :desc "Ingest pre-produced SARIF 2.1.0 file as <tool>=<path> (repeatable)"}
   :baseline {:desc "Path to compact baseline YAML/JSON or SARIF 2.1.0 file for ratchet diffing"}
   :ratchet {:desc "Ratchet policy override (none|fail_on_new|fail_on_increase)"}
   :as-of {:desc "Explicit ISO-8601 date/timestamp for deterministic exception expiry"}
   :veto-count {:coerce :long :desc "Current turn-end veto count"}})

(def ^:private baseline-update-spec
  {:from {:desc "Source stage-report YAML/JSON or SARIF 2.1.0 file"}
   :out {:desc "Destination baseline file (default .norma/baseline.yaml)"}
   :repo {:desc "Repository root directory"}
   :format {:desc "Output format (yaml|json)"}})

(def ^:private telemetry-summarize-spec
  {:dir {:desc "Telemetry shards directory (default $XDG_STATE_HOME/norma/telemetry)"}
   :format {:desc "Output format (human|json|yaml)"}})

(def ^:private config-show-spec
  {:defaults {:coerce :boolean :desc "Show shipped defaults"}
   :format {:desc "Output format (yaml|json|human)"}})

(def ^:private schema-export-spec
  {:out {:desc "Output directory for Draft 2020-12 JSON Schemas"}})

(def ^:private targets-list-spec
  {:format {:desc "Output format (human|yaml|json)"}})

(defn run-cli
  "Execute `norma` CLI arguments and return `{:exit int :stdout str :stderr str}`.

  Optional `ctx` map supports `:stdin`, `:env`, `:exec-fn`, and `:lock-dir` for
  deterministic testing without mutating global state."
  ([args]
   (run-cli args {}))
  ([args ctx]
   (let [args-vec (vec (or args []))
         first-arg (first args-vec)
         env (or (:env ctx) {})]
     (cond
       (or (empty? args-vec) (#{"-h" "--help" "help"} first-arg))
       {:exit 0 :stdout (usage-text) :stderr ""}

       (#{"-v" "--version" "version"} first-arg)
       {:exit 0 :stdout (str "norma " (version) "\n") :stderr ""}

       (str/starts-with? (str first-arg) "-")
       (usage-err (str "unknown option or command: " first-arg "\n" (usage-text)))

       :else
       (try
         (let [dispatch-table
               [{:cmds ["resolve"]
                 :spec resolve-spec
                 :fn (fn [m] (cmd-resolve m env))}
                {:cmds ["explain"]
                 :spec common-resolve-spec
                 :fn (fn [m] (cmd-explain m env))}
                {:cmds ["audit-wiring"]
                 :spec common-resolve-spec
                 :fn (fn [m] (cmd-audit-wiring m env))}
                {:cmds ["check"]
                 :spec check-spec
                 :fn (fn [m] (cmd-check m env))}
                {:cmds ["verify"]
                 :spec check-spec
                 :fn (fn [m] (cmd-verify m env))}
                {:cmds ["run"]
                 :spec run-spec
                 :fn (fn [m] (cmd-run m ctx))}
                {:cmds ["baseline" "update"]
                 :spec baseline-update-spec
                 :fn (fn [m] (cmd-baseline-update m))}
                {:cmds ["telemetry" "summarize"]
                 :spec telemetry-summarize-spec
                 :fn (fn [m] (cmd-telemetry-summarize m env))}
                {:cmds ["config" "show"]
                 :spec config-show-spec
                 :fn (fn [m] (cmd-config-show m))}
                {:cmds ["schema" "export"]
                 :spec schema-export-spec
                 :fn (fn [m] (cmd-schema-export m))}
                {:cmds ["targets" "list"]
                 :spec targets-list-spec
                 :fn (fn [m] (cmd-targets-list m))}
                {:cmds []
                 :fn (fn [{:keys [args]}]
                       (usage-err (str "unknown option or command: "
                                       (str/join " " args)
                                       "\n" (usage-text))))}]
               dispatched (cli/dispatch dispatch-table args-vec
                                        {:error-fn (fn [{:keys [msg]}]
                                                     (throw (ex-info msg {:type :cli/parse-error})))})]
           (or dispatched
               (usage-err (str "unknown option or command: " (str/join " " args-vec)))))
         (catch clojure.lang.ExceptionInfo e
           (usage-err (.getMessage e))))))))

(defn- read-stdin-if-harness-mode
  [args]
  (let [arg-set (set args)
        harness-mode? (and (= "run" (first args))
                           (or (contains? arg-set "--harness")
                               (contains? arg-set "--harness-protocol")
                               (some #(or (str/starts-with? % "--harness=")
                                          (str/starts-with? % "--harness-protocol="))
                                     args)))]
    (when harness-mode?
      (try
        (cond
          (pos? (.available System/in))
          (slurp System/in)

          (nil? (System/console))
          (slurp System/in)

          :else nil)
        (catch Exception _
          nil)))))

(defn -main
  "Thin CLI entrypoint: invokes `run-cli`, writes stdout/stderr, shuts down agent
  threads so subprocess-backed runs exit immediately, and exits with `:exit`."
  [& args]
  (let [code (try
               (let [stdin-str (read-stdin-if-harness-mode args)
                     {:keys [exit stdout stderr]} (run-cli args {:stdin stdin-str})]
                 (when-not (str/blank? stdout)
                   (print stdout)
                   (flush))
                 (when-not (str/blank? stderr)
                   (binding [*out* *err*]
                     (print stderr)
                     (flush)))
                 (int exit))
               (finally
                 (shutdown-agents)))]
    (when-not (zero? code)
      (System/exit code))))
