(ns norma.shell.runner
  "Thin stage execution runner for `norma run --stage <stage>`.

  Reads `.norma/check-plan.yaml` (validating schema and enforcing the
  untrusted-command firewall), dispatches strictly to built-in trusted tool
  adapters on `PATH` via `babashka.process`, performs per-file
  `FileChannel/lock` locking with unified autofix diff capture on `post-edit`,
  enforces `turn-end` `max_vetoes` counters, evaluates `hybrid_gate`
  deterministic pre-filters before escalating, and delegates `prompt_judge` /
  `agent_reviewer` / `holdout_scenario` checks exclusively to trusted adapters
  in `$XDG_CONFIG_HOME/norma/runners.yaml` or explicit CLI flags."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as proc]
   [clojure.string :as str]
   [norma.baseline :as baseline]
   [norma.catalog :as catalog]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.report :as report]
   [norma.result :as result]
   [norma.sarif :as sarif]
   [norma.schema :as schema]
   [norma.shell.io :as sio]
   [norma.shell.telemetry :as shell-telemetry]
   [norma.suppress :as suppress])
  (:import
   (java.nio.file FileSystems Path)))

(set! *warn-on-reflection* true)

(def trusted-builtin-tools
  "Set of built-in trusted tool adapter IDs allowed for stage execution."
  #{"clj-kondo"
    "rumdl"
    "ast-grep"
    "ruff"
    "golangci-lint"
    "clippy"
    "shellcheck"
    "statix"
    "command-guard"
    "rubric-bundle"})

(def ^:private inferential-kinds
  #{"prompt_judge" "agent_reviewer" "holdout_scenario"})

(def ^:private tool-file-globs
  "Default file globs per built-in deterministic tool when explicit `--files` contain mixed paths."
  {"clj-kondo" ["**/*.clj" "**/*.cljs" "**/*.cljc" "**/*.edn"]
   "rumdl" ["**/*.md" "**/*.markdown"]
   "ruff" ["**/*.py" "**/*.pyi"]
   "shellcheck" ["**/*.sh" "**/*.bash"]
   "statix" ["**/*.nix"]})

;; ---------------------------------------------------------------------------
;; Pure helpers: glob matching, path normalization, and subprocess exec wrapper
;; ---------------------------------------------------------------------------

(defn glob-matches?
  "Return true when relative POSIX `file-path` matches glob pattern `pattern`."
  [^String pattern ^String file-path]
  (let [norm-path (str/replace (or file-path "") "\\" "/")
        norm-pat (str/replace (or pattern "") "\\" "/")
        fs-default (FileSystems/getDefault)
        matcher (.getPathMatcher fs-default (str "glob:" norm-pat))
        ^Path p (fs/path norm-path)]
    (or (.matches matcher p)
        (when (str/starts-with? norm-pat "**/")
          (.matches (.getPathMatcher fs-default (str "glob:" (subs norm-pat 3))) p)))))

(defn filter-files-by-globs
  "Return vector of `files` matching any pattern in `globs`."
  [files globs]
  (if (empty? globs)
    (vec files)
    (vec (filter (fn [f] (some #(glob-matches? % f) globs)) files))))

(defn exec-process!
  "Execute `argv` via `babashka.process/process` without a shell.
  Returns `(result/ok {:exit int :out str :err str})` or `(result/err :runner/exec-failed ...)`."
  ([argv]
   (exec-process! argv {}))
  ([argv {:keys [dir stdin env]}]
   (try
     (let [opts (cond-> {:out :string
                         :err :string
                         :continue true}
                  dir (assoc :dir (str dir))
                  (some? stdin) (assoc :in stdin)
                  (map? env) (assoc :extra-env env))
           p @(proc/process argv opts)]
       (result/ok {:exit (int (:exit p))
                   :out (or (:out p) "")
                   :err (or (:err p) "")}))
     (catch Exception e
       (result/err :runner/exec-failed
                   (str "Failed to execute '" (first argv) "': " (.getMessage e))
                   [(str (first argv))])))))

(defn changed-files-from-git
  "Return vector of changed file paths relative to `repo-dir` via `git diff --name-only <ref>`."
  ([repo-dir git-ref]
   (changed-files-from-git repo-dir git-ref exec-process!))
  ([repo-dir git-ref exec-fn]
   (result/let-ok
    [res (exec-fn ["git" "diff" "--name-only" git-ref] {:dir repo-dir})]
    (if (zero? (:exit res))
      (result/ok (->> (str/split-lines (:out res))
                      (map str/trim)
                      (remove str/blank?)
                      vec))
      (result/err :runner/git-diff-failed
                  (str "git diff --name-only " git-ref " failed: " (str/trim (:err res)))
                  [git-ref])))))

;; ---------------------------------------------------------------------------
;; Pure check-plan loading & untrusted-manifest firewall
;; ---------------------------------------------------------------------------

(defn load-check-plan
  "Load and validate `.norma/check-plan.yaml` (or `.json`) from `norma-dir`,
  enforcing the untrusted-command firewall."
  [norma-dir]
  (let [yaml-path (fs/path norma-dir "check-plan.yaml")
        json-path (fs/path norma-dir "check-plan.json")
        [target-path fmt] (cond
                            (fs/regular-file? yaml-path) [yaml-path :yaml]
                            (fs/regular-file? json-path) [json-path :json]
                            :else [nil nil])]
    (if-not target-path
      (result/err :runner/missing-check-plan
                  (str "No check-plan.yaml or check-plan.json found in '" norma-dir "'")
                  [(str norma-dir)])
      (result/let-ok
       [raw-str (sio/read-utf8-file target-path)
        parsed (if (= fmt :json)
                 (json/parse-string raw-str)
                 (yaml/parse-string raw-str))
        _ (catalog/check-untrusted-commands parsed)
        validated (schema/validate "check-plan" parsed)]
       (result/ok validated)))))

;; ---------------------------------------------------------------------------
;; Trusted external runner configuration (`$XDG_CONFIG_HOME/norma/runners.yaml`)
;; ---------------------------------------------------------------------------

(defn default-runners-config-path
  "Return the default path to trusted external runner configuration (`$XDG_CONFIG_HOME/norma/runners.yaml`)."
  [env]
  (let [xdg (or (get env "XDG_CONFIG_HOME")
                (System/getenv "XDG_CONFIG_HOME"))
        home (or (get env "HOME")
                 (System/getenv "HOME")
                 (System/getProperty "user.home"))]
    (if (and (string? xdg) (not (str/blank? xdg)))
      (str (fs/path xdg "norma" "runners.yaml"))
      (when (and (string? home) (not (str/blank? home)))
        (str (fs/path home ".config" "norma" "runners.yaml"))))))

(defn load-runners-config
  "Load trusted external runner adapters and SARIF 2.1.0 tool adapters from
  `runners-config-path` (or `$XDG_CONFIG_HOME/norma/runners.yaml`).

  Returns `(result/ok {<runner-kind> {:argv [...]} :tools {<tool-id> {:argv [...] :protocol ... :input ... :config-flag ...}}})`
  (empty map when no config file exists and none was explicitly requested)."
  [runners-config-path env]
  (let [explicit? (and (string? runners-config-path) (not (str/blank? runners-config-path)))
        path-str (if explicit?
                   runners-config-path
                   (default-runners-config-path env))]
    (cond
      (nil? path-str)
      (result/ok {})

      (not (fs/regular-file? (fs/path path-str)))
      (if explicit?
        (result/err :runner/runners-config-not-found
                    (str "Trusted runners config not found: " path-str)
                    [path-str])
        (result/ok {}))

      :else
      (result/let-ok
       [raw (sio/read-utf8-file path-str)
        parsed (if (str/ends-with? (str/lower-case path-str) ".json")
                 (json/parse-string raw)
                 (yaml/parse-string raw))]
       (if-not (map? parsed)
         (result/err :runner/invalid-runners-config
                     (str "Trusted runners config '" path-str "' must be a map")
                     [path-str])
         (let [runners-map (get parsed "runners" {})
               tools-map (get parsed "tools" {})]
           (cond
             (not (map? runners-map))
             (result/err :runner/invalid-runners-config
                         (str "'runners' in '" path-str "' must be a map")
                         [path-str "runners"])

             (not (map? tools-map))
             (result/err :runner/invalid-runners-config
                         (str "'tools' in '" path-str "' must be a map")
                         [path-str "tools"])

             :else
             (let [parsed-runners
                   (reduce-kv
                    (fn [acc k v]
                      (let [argv (cond
                                   (and (map? v) (sequential? (get v "argv")))
                                   (mapv str (get v "argv"))

                                   (sequential? v)
                                   (mapv str v)

                                   :else nil)]
                        (if (seq argv)
                          (assoc acc (str k) {:argv argv})
                          acc)))
                    {}
                    runners-map)
                   parsed-tools
                   (reduce-kv
                    (fn [acc k v]
                      (let [argv (cond
                                   (and (map? v) (sequential? (get v "argv")))
                                   (mapv str (get v "argv"))

                                   (sequential? v)
                                   (mapv str v)

                                   :else nil)
                            protocol (if (map? v) (get v "protocol" "sarif-2.1.0") "sarif-2.1.0")
                            input-mode (if (map? v) (get v "input" "cli_args") "cli_args")
                            cfg-flag (when (map? v) (get v "config_flag"))]
                        (if (seq argv)
                          (assoc acc (str k)
                                 (cond-> {:argv argv
                                          :protocol protocol
                                          :input input-mode}
                                   (and (string? cfg-flag) (not (str/blank? cfg-flag)))
                                   (assoc :config-flag cfg-flag)))
                          acc)))
                    {}
                    tools-map)]
               (result/ok (cond-> parsed-runners
                            (seq parsed-tools) (assoc :tools parsed-tools)))))))))))

;; ---------------------------------------------------------------------------
;; Pure per-rule mode & SARIF kind projection
;; ---------------------------------------------------------------------------

(defn apply-policy-modes
  "Project raw `findings` through `rule-modes` (`{rule-id -> mode}`), canonicalizing
  legacy `error`/`warn`/`advisory` onto `{off, remind, review, block}` and pairing
  `severity` with OASIS SARIF 2.1.0 `kind` (`\"fail\" | \"review\" | \"informational\"`).

  Preserves per-finding `kind: \"review\"` even under a `block`-mode rule, drops
  findings for `off` rules, and preserves `autofix_applied: true` findings as
  non-blocking `informational`."
  [findings rule-modes]
  (let [canonical-modes (into {}
                              (map (fn [[k v]] [(str k) (schema/canonicalize-enforcement-mode v)]))
                              (or rule-modes {}))]
    (vec
     (keep
      (fn [f]
        (let [rid (get f "rule_id")
              mode (get canonical-modes rid)
              existing-kind (get f "kind")
              existing-sev (get f "severity" "error")]
          (cond
            (= mode "off")
            nil

            (true? (get f "autofix_applied"))
            (assoc f
                   "severity" "advisory"
                   "kind" (or existing-kind "informational"))

            (= mode "review")
            (assoc f
                   "severity" "advisory"
                   "kind" "review")

            (= mode "remind")
            (if (= existing-kind "review")
              (assoc f "severity" "advisory" "kind" "review")
              (assoc f "severity" "warning" "kind" "fail"))

            (= mode "block")
            (if (= existing-kind "review")
              (assoc f "severity" "advisory" "kind" "review")
              (assoc f "severity" "error" "kind" "fail"))

            :else
            (let [inferred-kind (or existing-kind
                                    (case existing-sev
                                      "advisory" "review"
                                      "info" "informational"
                                      "fail"))]
              (assoc f "kind" inferred-kind)))))
      findings))))

;; ---------------------------------------------------------------------------
;; Pure output parsers for built-in deterministic tools
;; ---------------------------------------------------------------------------

(defn- default-finding
  [tool rule-id severity message strength]
  {"rule_id" (or rule-id (str tool ".finding"))
   "tool" tool
   "severity" severity
   "message" (if (str/blank? message) (str tool " reported a finding") message)
   "enforcement_strength" strength})

(defn- parse-ruff-json
  [stdout strength]
  (let [parsed (json/parse-string stdout)]
    (if (and (result/ok? parsed) (sequential? (:value parsed)))
      (mapv (fn [item]
              (cond-> (default-finding "ruff"
                                       (or (get item "code") "ruff.lint")
                                       "error"
                                       (or (get item "message") "ruff violation")
                                       strength)
                (string? (get item "filename")) (assoc "path" (get item "filename"))
                (integer? (get-in item ["location" "row"])) (assoc "line" (long (get-in item ["location" "row"])))
                (integer? (get-in item ["location" "column"])) (assoc "column" (long (get-in item ["location" "column"])))))
            (:value parsed))
      [])))

(defn- parse-shellcheck-json
  [stdout strength]
  (let [parsed (json/parse-string stdout)]
    (if (and (result/ok? parsed) (sequential? (:value parsed)))
      (mapv (fn [item]
              (let [lvl (get item "level")
                    sev (case lvl
                          "error" "error"
                          "warning" "warning"
                          "advisory")]
                (cond-> (default-finding "shellcheck"
                                         (str "SC" (get item "code"))
                                         sev
                                         (or (get item "message") "shellcheck finding")
                                         strength)
                  (string? (get item "file")) (assoc "path" (get item "file"))
                  (integer? (get item "line")) (assoc "line" (long (get item "line")))
                  (integer? (get item "column")) (assoc "column" (long (get item "column"))))))
            (:value parsed))
      [])))

(defn- parse-ast-grep-json
  [stdout strength]
  (let [parsed (json/parse-string stdout)]
    (if (and (result/ok? parsed) (sequential? (:value parsed)))
      (mapv (fn [item]
              (let [sev (case (get item "severity")
                          "error" "error"
                          "warning" "warning"
                          "advisory")]
                (cond-> (default-finding "ast-grep"
                                         (or (get item "ruleId") "ast-grep.rule")
                                         sev
                                         (or (get item "message") "ast-grep match")
                                         strength)
                  (string? (get item "file")) (assoc "path" (get item "file"))
                  (integer? (get-in item ["range" "start" "line"]))
                  (assoc "line" (inc (long (get-in item ["range" "start" "line"])))))))
            (:value parsed))
      [])))

(defn- parse-generic-tool-output
  [tool exit-code stdout stderr strength]
  (if (zero? (int exit-code))
    []
    (let [raw (if-not (str/blank? stdout) stdout stderr)
          lines (->> (str/split-lines (or raw ""))
                     (map str/trim)
                     (remove str/blank?)
                     (take 20)
                     vec)]
      (if (seq lines)
        (mapv (fn [ln]
                (default-finding tool (str tool ".violation") "error" ln strength))
              lines)
        [(default-finding tool (str tool ".failed") "error"
                          (str tool " exited with code " exit-code)
                          strength)]))))

;; ---------------------------------------------------------------------------
;; Built-in deterministic tool argv builders (pure)
;; ---------------------------------------------------------------------------

(defn build-tool-argv
  "Build the trusted argv vector for built-in `tool`. Never invokes a shell."
  [tool config-path files autofix?]
  (let [cfg (str config-path)
        fs-vec (vec files)]
    (case tool
      "clj-kondo"
      (into ["clj-kondo" "--config" cfg "--lint"] (if (seq fs-vec) fs-vec ["src" "test"]))

      "rumdl"
      (into (cond-> ["rumdl" "check" "--no-cache" "--config" cfg]
              autofix? (conj "--fix"))
            (if (seq fs-vec) fs-vec ["."]))

      "ast-grep"
      (into ["ast-grep" "scan" "--config" cfg "--json"] fs-vec)

      "ruff"
      (into (cond-> ["ruff" "check" "--no-cache" "--output-format" "json" "--config" cfg]
              autofix? (conj "--fix"))
            (if (seq fs-vec) fs-vec ["."]))

      "golangci-lint"
      ["golangci-lint" "run" "--config" cfg]

      "clippy"
      ["cargo" "clippy" "--all-targets"]

      "shellcheck"
      (into ["shellcheck" "--format=json"] fs-vec)

      "statix"
      ["statix" "check" "--config" cfg]

      nil)))

(defn- parse-tool-findings
  [tool exit-code stdout stderr strength]
  (case tool
    "ruff" (let [fs (parse-ruff-json stdout strength)]
             (if (or (seq fs) (zero? (int exit-code)))
               fs
               (parse-generic-tool-output tool exit-code stdout stderr strength)))
    "shellcheck" (let [fs (parse-shellcheck-json stdout strength)]
                   (if (or (seq fs) (zero? (int exit-code)))
                     fs
                     (parse-generic-tool-output tool exit-code stdout stderr strength)))
    "ast-grep" (let [fs (parse-ast-grep-json stdout strength)]
                 (if (or (seq fs) (zero? (int exit-code)))
                   fs
                   (parse-generic-tool-output tool exit-code stdout stderr strength)))
    (parse-generic-tool-output tool exit-code stdout stderr strength)))

(defn- run-deterministic-tool
  [{:keys [tool config-path files repo-dir stage autofix exec-fn fail-policy lock-dir lock-timeout-ms]}]
  (let [runner (or exec-fn exec-process!)
        strength (if (= "fail_open" fail-policy)
                   "bypassable_deterministic"
                   "deterministic")
        globs (get tool-file-globs tool)
        scoped-files (if (and (seq files) (seq globs))
                       (filter-files-by-globs files globs)
                       (vec files))
        autofix? (and (= stage "post-edit")
                      (contains? #{"safe" "unsafe"} autofix))]
    (if (and (seq files) (seq globs) (empty? scoped-files))
      (result/ok {:findings [] :skipped 1})
      (if (and autofix? (seq scoped-files))
        ;; Per-file FileChannel/lock + before/after unified diff capture for post-edit autofix
        (loop [remaining (vec scoped-files)
               all-findings []
               diffs []]
          (if (empty? remaining)
            (result/ok {:findings all-findings
                        :autofix-diffs diffs
                        :skipped 0})
            (let [rel-file (first remaining)
                  abs-file (if (fs/absolute? rel-file)
                             (fs/path rel-file)
                             (fs/path repo-dir rel-file))
                  step-res
                  (sio/with-file-lock
                    abs-file
                    (cond-> {}
                      lock-dir (assoc :lock-dir lock-dir)
                      lock-timeout-ms (assoc :timeout-ms lock-timeout-ms))
                    (fn []
                      (let [before-res (sio/read-utf8-file abs-file)
                            before-str (when (result/ok? before-res) (:value before-res))
                            argv (build-tool-argv tool config-path [rel-file] true)]
                        (result/let-ok
                         [proc-res (runner argv {:dir repo-dir})]
                         (let [after-res (sio/read-utf8-file abs-file)
                               after-str (when (result/ok? after-res) (:value after-res))
                               udiff (when (and (string? before-str) (string? after-str))
                                       (sio/unified-diff rel-file before-str after-str))
                               parsed-fs (parse-tool-findings tool
                                                              (:exit proc-res)
                                                              (:out proc-res)
                                                              (:err proc-res)
                                                              strength)
                               fixed-fs (if udiff
                                          (conj parsed-fs
                                                (assoc (default-finding tool
                                                                        (str tool ".autofix")
                                                                        "advisory"
                                                                        (str "Autofix modified '" rel-file "'")
                                                                        strength)
                                                       "path" rel-file
                                                       "autofix_applied" true))
                                          parsed-fs)]
                           (result/ok {:findings fixed-fs
                                       :diff udiff}))))))]
              (if (result/err? step-res)
                step-res
                (recur (rest remaining)
                       (into all-findings (:findings (:value step-res)))
                       (cond-> diffs
                         (:diff (:value step-res)) (conj (:diff (:value step-res)))))))))
        ;; Standard non-autofix deterministic invocation
        (let [argv (build-tool-argv tool config-path scoped-files false)]
          (if-not argv
            (result/err :runner/untrusted-tool
                        (str "Tool '" tool "' is not a trusted built-in adapter")
                        [tool])
            (result/let-ok
             [proc-res (runner argv {:dir repo-dir})]
             (result/ok {:findings (parse-tool-findings tool
                                                        (:exit proc-res)
                                                        (:out proc-res)
                                                        (:err proc-res)
                                                        strength)
                         :skipped 0}))))))))

;; ---------------------------------------------------------------------------
;; Trusted SARIF 2.1.0 tool adapter execution & `--ingest-sarif`
;; ---------------------------------------------------------------------------

(defn- run-trusted-sarif-tool
  [{:keys [tool adapter config-path files repo-dir stage fail-policy exec-fn]}]
  (let [runner (or exec-fn exec-process!)
        strength (if (= "fail_open" fail-policy)
                   "bypassable_deterministic"
                   "deterministic")
        {:keys [argv protocol input config-flag]} adapter]
    (if (not= protocol "sarif-2.1.0")
      (result/err :runner/unsupported-tool-protocol
                  (str "Trusted tool '" tool "' declares unsupported protocol '" protocol
                       "'; expected 'sarif-2.1.0'")
                  ["tools" tool "protocol"])
      (let [base-argv (cond-> (vec argv)
                        (and config-flag config-path) (conj config-flag (str config-path)))
            stdin-res (if (= input "stdin_json")
                        (json/emit-string (cond-> {"tool" tool
                                                   "stage" stage
                                                   "files" (vec files)}
                                            config-path (assoc "config_file" (str config-path))))
                        (result/ok nil))
            final-argv (if (= input "cli_args")
                         (into base-argv (vec files))
                         base-argv)]
        (result/let-ok
         [stdin-str stdin-res
          proc-res (runner final-argv (cond-> {:dir repo-dir}
                                        (some? stdin-str) (assoc :stdin stdin-str)))]
         (if-not (contains? #{0 1 2} (:exit proc-res))
           (result/err :runner/external-runner-failed
                       (str "Trusted SARIF tool '" tool "' failed with exit "
                            (:exit proc-res) ": " (str/trim (:err proc-res)))
                       ["tools" tool])
           (result/let-ok
            [parsed (sarif/parse-sarif (:out proc-res)
                                       {:tool tool
                                        :enforcement-strength strength})]
            (result/ok {:findings (:findings parsed)
                        :metrics (:metrics parsed)
                        :skipped 0}))))))))

(defn parse-ingest-sarif-spec
  "Parse `<tool>=<path>` flag value into `{:tool str :path str}`."
  [spec]
  (let [s (str spec)
        idx (str/index-of s "=")]
    (if (and idx (pos? (long idx)) (< (inc (long idx)) (count s)))
      (result/ok {:tool (str/trim (subs s 0 idx))
                  :path (str/trim (subs s (inc (long idx))))})
      (result/err :cli/invalid-ingest-sarif
                  (str "Invalid --ingest-sarif value '" s "'; expected <tool>=<path>")
                  ["ingest-sarif"]))))

(defn- ingest-sarif-files!
  [ingest-specs repo-dir fail-policy]
  (let [strength (if (= "fail_open" fail-policy)
                   "bypassable_deterministic"
                   "deterministic")]
    (loop [remaining (vec (or ingest-specs []))
           all-findings []
           all-metrics (sorted-map)]
      (if (empty? remaining)
        (result/ok {:findings all-findings :metrics all-metrics})
        (let [spec-res (if (map? (first remaining))
                         (result/ok (first remaining))
                         (parse-ingest-sarif-spec (first remaining)))]
          (if (result/err? spec-res)
            spec-res
            (let [{:keys [tool path]} (:value spec-res)
                  abs-path (if (fs/absolute? path)
                             (fs/path path)
                             (fs/path repo-dir path))
                  step-res (result/let-ok
                            [raw (sio/read-utf8-file abs-path)
                             parsed (sarif/parse-sarif raw {:tool tool
                                                            :enforcement-strength strength})]
                            (result/ok parsed))]
              (if (result/err? step-res)
                step-res
                (recur (rest remaining)
                       (into all-findings (:findings (:value step-res)))
                       (sarif/merge-metrics all-metrics (:metrics (:value step-res))))))))))))

;; ---------------------------------------------------------------------------
;; Rubric bundle execution: `hybrid_gate` pre-filters + trusted external runners
;; ---------------------------------------------------------------------------

(def ^:private severity-rank
  {"info" 0
   "advisory" 1
   "warning" 2
   "error" 3})

(defn phase1-trigger-matched?
  "Evaluate pure Phase-1 trigger predicates (`from_rules`, `min_severity`,
  `baseline_states`, `metric_thresholds`) against Phase-1 findings, metrics,
  and optional metric deltas. Returns boolean."
  [trigger phase1-findings phase1-metrics metric-deltas]
  (let [from-rules (get trigger "from_rules")
        min-sev (get trigger "min_severity")
        bstates (get trigger "baseline_states")
        m-thresh (get trigger "metric_thresholds")
        has-finding-pred? (or (seq from-rules) (string? min-sev) (seq bstates))
        has-metric-pred? (and (map? m-thresh) (seq m-thresh))
        finding-matched?
        (if-not has-finding-pred?
          true
          (let [rule-set (when (seq from-rules) (set from-rules))
                min-rank (when (string? min-sev) (get severity-rank min-sev 0))
                bstate-set (when (seq bstates) (set bstates))]
            (boolean
             (some (fn [f]
                     (and (or (nil? rule-set) (contains? rule-set (get f "rule_id")))
                          (or (nil? min-rank)
                              (>= (long (get severity-rank (get f "severity") 0)) (long min-rank)))
                          (or (nil? bstate-set)
                              (contains? bstate-set (get f "baseline_state")))))
                   phase1-findings))))
        metric-matched?
        (if-not has-metric-pred?
          true
          (boolean
           (some (fn [[metric-name spec]]
                   (let [val (get phase1-metrics metric-name)
                         delta (get metric-deltas metric-name)]
                     (or (and (number? val) (number? (get spec ">"))
                              (> (double val) (double (get spec ">"))))
                         (and (number? val) (number? (get spec ">="))
                              (>= (double val) (double (get spec ">="))))
                         (and (number? delta) (number? (get spec "delta_>"))
                              (> (double delta) (double (get spec "delta_>"))))
                         (and (number? delta) (number? (get spec "delta_>="))
                              (>= (double delta) (double (get spec "delta_>=")))))))
                 m-thresh)))]
    (cond
      (and has-finding-pred? has-metric-pred?)
      (or finding-matched? metric-matched?)

      has-finding-pred?
      finding-matched?

      has-metric-pred?
      metric-matched?

      :else true)))

(defn- hybrid-prefilter-triggered?
  "Evaluate deterministic pre-filter on a `hybrid_gate` rubric entry.
  Returns `(result/ok bool)`."
  [entry files repo-dir exec-fn phase1-ctx]
  (let [trigger (get entry "trigger")]
    (if-not (map? trigger)
      (result/ok true)
      (let [globs (get trigger "path_globs")
            ast-pat (or (get trigger "ast_grep") (get trigger "ast-grep"))
            glob-matched (if (seq globs)
                           (filter-files-by-globs files globs)
                           (vec files))
            phase1-ok? (phase1-trigger-matched? trigger
                                                (:findings phase1-ctx)
                                                (:metrics phase1-ctx)
                                                (:metric-deltas phase1-ctx))]
        (cond
          (not phase1-ok?)
          (result/ok false)

          (and (seq globs) (empty? glob-matched))
          (result/ok false)

          (and (string? ast-pat) (not (str/blank? ast-pat)))
          (let [argv (into ["ast-grep" "run" "--pattern" ast-pat "--json"]
                           (if (seq glob-matched) glob-matched ["."]))]
            (result/let-ok
             [res (exec-fn argv {:dir repo-dir})]
             (let [parsed (json/parse-string (:out res))]
               (result/ok (boolean (and (result/ok? parsed)
                                        (sequential? (:value parsed))
                                        (seq (:value parsed))))))))

          :else
          (result/ok true))))))

(defn- verdict->severity-and-kind
  [verdict entry]
  (let [fp (get entry "failure_policy")
        mode (schema/canonicalize-enforcement-mode (get entry "mode"))]
    (cond
      (contains? #{"review" "advisory"} verdict)
      ["advisory" "review"]

      (contains? #{"warn" "remind"} verdict)
      ["warning" "fail"]

      (contains? #{"fail" "deny" "block"} verdict)
      (cond
        (= fp "advisory") ["advisory" "review"]
        (= fp "warn") ["warning" "fail"]
        (= mode "review") ["advisory" "review"]
        (= mode "remind") ["warning" "fail"]
        :else ["error" "fail"])

      :else nil)))

(defn- build-bounded-evidence
  [phase1-ctx max-evidence-findings]
  (when phase1-ctx
    (let [limit (long (max 1 (or max-evidence-findings 50)))
          findings (vec (take limit (or (:findings phase1-ctx) [])))
          metrics (into (sorted-map) (or (:metrics phase1-ctx) {}))
          bsum (or (:baseline-summary phase1-ctx) {})]
      (cond-> {"findings" findings
               "metrics" metrics}
        (seq bsum) (assoc "baseline_summary" bsum)))))

(defn- invoke-external-runner
  "Invoke a trusted external runner from `runners-config` for `kind` (`prompt_judge`,
  `agent_reviewer`, or `holdout_scenario`). Fails clearly when unconfigured."
  [kind entry files repo-dir runners-config exec-fn phase1-ctx max-evidence-findings]
  (if-let [{:keys [argv]} (get runners-config kind)]
    (let [evidence (build-bounded-evidence phase1-ctx max-evidence-findings)
          req-payload (cond-> {"kind" kind
                               "rule_id" (get entry "rule_id")
                               "entry" entry
                               "files" (vec files)}
                        (some? evidence) (assoc "evidence" evidence))]
      (result/let-ok
       [payload-json (json/emit-string req-payload)
        proc-res (exec-fn argv {:dir repo-dir :stdin payload-json})]
       (if-not (contains? #{0 1 2} (:exit proc-res))
         (result/err :runner/external-runner-failed
                     (str "External runner for '" kind "' failed with exit "
                          (:exit proc-res) ": " (str/trim (:err proc-res)))
                     [kind])
         (let [parsed (json/parse-string (:out proc-res))
               strength (or (get entry "enforcement_strength") "inferential")]
           (if (and (result/ok? parsed) (map? (:value parsed)))
             (let [v (:value parsed)
                   verdict (get v "verdict" "pass")
                   raw-findings (get v "findings")
                   findings (if (sequential? raw-findings)
                              (mapv (fn [f]
                                      (let [f-kind (get f "kind")
                                            f-sev (or (get f "severity")
                                                      (if (= f-kind "review") "advisory" "error"))]
                                        (cond-> {"rule_id" (or (get f "rule_id") (get entry "rule_id"))
                                                 "tool" "rubric-bundle"
                                                 "severity" f-sev
                                                 "kind" (or f-kind
                                                            (case f-sev
                                                              "advisory" "review"
                                                              "info" "informational"
                                                              "fail"))
                                                 "message" (or (get f "message") "External runner finding")
                                                 "enforcement_strength" (or (get f "enforcement_strength") strength)}
                                          (string? (get f "path")) (assoc "path" (get f "path"))
                                          (integer? (get f "line")) (assoc "line" (long (get f "line"))))))
                                    raw-findings)
                              (if-let [[sev f-kind] (verdict->severity-and-kind verdict entry)]
                                [{"rule_id" (get entry "rule_id")
                                  "tool" "rubric-bundle"
                                  "severity" sev
                                  "kind" f-kind
                                  "message" (or (get v "reason")
                                                (str kind " returned verdict '" verdict "'"))
                                  "enforcement_strength" strength}]
                                []))]
               (result/ok {:findings findings :skipped 0}))
             (if (zero? (:exit proc-res))
               (result/ok {:findings [] :skipped 0})
               (result/ok {:findings [{"rule_id" (get entry "rule_id")
                                       "tool" "rubric-bundle"
                                       "severity" "error"
                                       "kind" "fail"
                                       "message" (or (not-empty (str/trim (:out proc-res)))
                                                     (not-empty (str/trim (:err proc-res)))
                                                     (str kind " runner failed"))
                                       "enforcement_strength" strength}]
                           :skipped 0})))))))
    (result/err :runner/unconfigured-external-runner
                (str "No trusted external runner configured for '" kind
                     "' (rule '" (get entry "rule_id")
                     "'); configure it in $XDG_CONFIG_HOME/norma/runners.yaml or pass --runners-config")
                ["runners" kind])))

(defn- run-rubric-bundle
  [{:keys [config-path files repo-dir runners-config exec-fn phase1-ctx max-evidence-findings]}]
  (let [runner (or exec-fn exec-process!)]
    (result/let-ok
     [raw-str (sio/read-utf8-file config-path)
      bundle (yaml/parse-string raw-str)
      _ (catalog/check-untrusted-commands bundle)]
     (let [rubrics (vec (get bundle "rubrics" []))]
       (loop [remaining rubrics
              findings []
              skipped (long 0)]
         (if (empty? remaining)
           (result/ok {:findings findings :skipped skipped})
           (let [entry (first remaining)
                 kind (get entry "kind")]
             (cond
               (= kind "human_gate")
               (recur (rest remaining) findings (inc skipped))

               (= kind "hybrid_gate")
               (let [trig-res (hybrid-prefilter-triggered? entry files repo-dir runner phase1-ctx)]
                 (if (result/err? trig-res)
                   trig-res
                   (if-not (:value trig-res)
                     (recur (rest remaining) findings (inc skipped))
                     (let [del-kind (get entry "delegate_kind")]
                       (if (= del-kind "human_approval")
                         (recur (rest remaining) findings (inc skipped))
                         (let [inv-res (invoke-external-runner del-kind entry files repo-dir
                                                               runners-config runner phase1-ctx
                                                               max-evidence-findings)]
                           (if (result/err? inv-res)
                             inv-res
                             (recur (rest remaining)
                                    (into findings (:findings (:value inv-res)))
                                    (+ skipped (long (:skipped (:value inv-res))))))))))))

               (contains? inferential-kinds kind)
               (let [inv-res (invoke-external-runner kind entry files repo-dir
                                                     runners-config runner phase1-ctx
                                                     max-evidence-findings)]
                 (if (result/err? inv-res)
                   inv-res
                   (recur (rest remaining)
                          (into findings (:findings (:value inv-res)))
                          (+ skipped (long (:skipped (:value inv-res)))))))

               :else
               (recur (rest remaining) findings (inc skipped))))))))))

;; ---------------------------------------------------------------------------
;; Main stage execution entry point
;; ---------------------------------------------------------------------------

(defn- make-repo-file-lines-fn
  [repo-dir]
  (let [cache (atom {})]
    (fn [rel-path]
      (if (contains? @cache rel-path)
        (get @cache rel-path)
        (let [abs-path (if (fs/absolute? rel-path)
                         (fs/path rel-path)
                         (fs/path repo-dir rel-path))
              lines (when (fs/regular-file? abs-path)
                      (let [r (sio/read-utf8-file abs-path)]
                        (when (result/ok? r)
                          (vec (str/split-lines (:value r))))))]
          (swap! cache assoc rel-path lines)
          lines)))))

(defn- load-baseline-file
  [baseline-path repo-dir]
  (if (or (nil? baseline-path) (str/blank? (str baseline-path)))
    (result/ok nil)
    (let [abs-path (if (fs/absolute? baseline-path)
                     (fs/path baseline-path)
                     (fs/path repo-dir baseline-path))]
      (result/let-ok
       [raw (sio/read-utf8-file abs-path)
        parsed (baseline/parse-baseline-string raw (str abs-path))]
       (result/ok parsed)))))

(defn run-stage!
  "Execute `stage` from `.norma/check-plan.yaml` and return `(result/ok stage-run-ir)`.

  Options map keys:
  - `:stage` — required lifecycle stage name (e.g. `\"pre-tool\"`, `\"post-edit\"`, `\"turn-end\"`, `\"pre-commit\"`)
  - `:norma-dir` — path to `.norma/` directory (default `\".norma\"`)
  - `:repo-dir` — path to repository root (default `\".\"`)
  - `:files` — optional vector of target file paths
  - `:changed-from` — optional Git ref for `git diff --name-only <ref>`
  - `:veto-count` — optional integer veto count for `turn-end` `max_vetoes` enforcement
  - `:runners-config` — optional path to trusted external `runners.yaml`
  - `:env` — optional environment map (for `$XDG_CONFIG_HOME` lookup)
  - `:lock-dir` — optional override directory for `FileChannel/lock` lockfiles
  - `:lock-timeout-ms` — optional per-file lock timeout
  - `:exec-fn` — optional subprocess executor override for hermetic testing"
  [{:keys [stage norma-dir repo-dir files changed-from veto-count
           runners-config ingest-sarif baseline ratchet fail-on-stale-baseline
           as-of max-evidence-findings harness model-id repo-id telemetry-dir
           telemetry-timestamp env lock-dir lock-timeout-ms exec-fn measure-duration?]}]
  (let [n-dir (or norma-dir ".norma")
        r-dir (or repo-dir ".")
        runner (or exec-fn exec-process!)
        start-ns (when measure-duration? (System/nanoTime))
        elapsed-ms (fn []
                     (if start-ns
                       (max 0 (long (/ (- (System/nanoTime) (long start-ns)) 1000000)))
                       0))
        defaults-val (let [d (defaults/load-shipped-defaults)]
                       (when (result/ok? d) (:value d)))
        ev-limit (long (or max-evidence-findings
                           (get-in defaults-val ["limits" "max_evidence_findings"])
                           50))]
    (if (str/blank? (or stage ""))
      (result/err :runner/missing-stage "Stage name is required (pass --stage <stage>)")
      (result/let-ok
       [plan (load-check-plan n-dir)
        runners-cfg (load-runners-config runners-config (or env {}))
        resolved-files (cond
                         (seq files) (result/ok (vec files))
                         (and (string? changed-from) (not (str/blank? changed-from)))
                         (changed-files-from-git r-dir changed-from runner)
                         :else (result/ok []))]
       (let [stage-plan (get-in plan ["stages" stage])]
         (if-not (map? stage-plan)
           (result/ok
            (report/build-stage-run-ir
             {:stage stage
              :status "skipped"
              :wiring_status "unverified"
              :fail_policy "fail_closed"
              :duration_ms 0
              :findings []
              :summary {"total" 0 "errors" 0 "warnings" 0 "advisory" 0 "fixed" 0 "skipped" 0}}))
           (let [fail-policy (get stage-plan "fail_policy" "fail_closed")
                 max-vetoes (or (get stage-plan "max_vetoes")
                                (get-in defaults-val ["limits" "default_turn_end_max_vetoes"])
                                3)
                 vc (long (or veto-count 0))]
             ;; Enforce turn-end max_vetoes cap before running blocking turn-end checks
             (if (and (= stage "turn-end") (>= vc (long max-vetoes)))
               (let [dur-ms (elapsed-ms)
                     cap-finding {"rule_id" "norma.turn-end.max-vetoes"
                                  "tool" "rubric-bundle"
                                  "severity" "advisory"
                                  "kind" "review"
                                  "message" (str "turn-end veto budget reached (" vc "/" max-vetoes
                                                 "); terminating veto loop cleanly")
                                  "enforcement_strength" "inferential"}]
                 (result/ok
                  (report/build-stage-run-ir
                   {:stage stage
                    :status "pass"
                    :wiring_status "unverified"
                    :fail_policy fail-policy
                    :duration_ms dur-ms
                    :findings [cap-finding]
                    :summary {"total" 1 "errors" 0 "warnings" 0 "advisory" 1 "fixed" 0 "skipped" 0}})))
               (result/let-ok
                [ingested (ingest-sarif-files! ingest-sarif r-dir fail-policy)]
                (let [tools-map (get stage-plan "tools" {})
                      trusted-tools (get runners-cfg :tools {})
                      phase1-tools (->> tools-map
                                        (remove #(= "rubric-bundle" (key %)))
                                        (sort-by key))
                      phase2-entry (when (contains? tools-map "rubric-bundle")
                                     ["rubric-bundle" (get tools-map "rubric-bundle")])
                      all-stage-rule-modes (apply merge (map #(get (val %) "rule_modes" {}) tools-map))
                      ingested-projected (apply-policy-modes (:findings ingested) all-stage-rule-modes)
                      ;; Phase 1: built-in linters + trusted SARIF tool adapters
                      phase1-res
                      (loop [remaining phase1-tools
                             p1-findings (vec ingested-projected)
                             p1-diffs []
                             p1-metrics (:metrics ingested)
                             p1-skipped (long 0)]
                        (if (empty? remaining)
                          (result/ok {:findings p1-findings
                                      :diffs p1-diffs
                                      :metrics p1-metrics
                                      :skipped p1-skipped})
                          (let [[tool tool-cfg] (first remaining)
                                builtin? (contains? trusted-builtin-tools tool)
                                sarif-adapter (get trusted-tools tool)]
                            (if-not (or builtin? sarif-adapter)
                              (result/err :runner/untrusted-tool
                                          (str "Refusing to execute untrusted tool '" tool
                                               "' declared in check-plan.yaml")
                                          ["stages" stage "tools" tool])
                              (let [cfg-rel (get tool-cfg "config_file")
                                    stage-dir (fs/path n-dir "stages" stage)
                                    cfg-res (sio/resolve-contained-path stage-dir cfg-rel)]
                                (if (result/err? cfg-res)
                                  cfg-res
                                  (let [cfg-path (:value cfg-res)
                                        tool-res
                                        (cond
                                          (= tool "command-guard")
                                          (result/ok {:findings [] :skipped 1})

                                          (some? sarif-adapter)
                                          (run-trusted-sarif-tool {:tool tool
                                                                   :adapter sarif-adapter
                                                                   :config-path cfg-path
                                                                   :files resolved-files
                                                                   :repo-dir r-dir
                                                                   :stage stage
                                                                   :fail-policy fail-policy
                                                                   :exec-fn runner})

                                          :else
                                          (run-deterministic-tool {:tool tool
                                                                   :config-path cfg-path
                                                                   :files resolved-files
                                                                   :repo-dir r-dir
                                                                   :stage stage
                                                                   :autofix (get tool-cfg "autofix" "none")
                                                                   :exec-fn runner
                                                                   :fail-policy fail-policy
                                                                   :lock-dir lock-dir
                                                                   :lock-timeout-ms lock-timeout-ms}))]
                                    (if (result/err? tool-res)
                                      tool-res
                                      (let [{:keys [findings autofix-diffs metrics skipped]} (:value tool-res)
                                            projected (apply-policy-modes (or findings [])
                                                                          (get tool-cfg "rule_modes"))]
                                        (recur (rest remaining)
                                               (into p1-findings projected)
                                               (into p1-diffs (or autofix-diffs []))
                                               (sarif/merge-metrics p1-metrics metrics)
                                               (+ p1-skipped (long (or skipped 0)))))))))))))]
                  (result/let-ok
                   [{p1-findings :findings p1-diffs :diffs p1-metrics :metrics p1-skipped :skipped} phase1-res
                    baseline-map (load-baseline-file (or baseline (get stage-plan "baseline")) r-dir)]
                   (let [file-lines-fn (make-repo-file-lines-fn r-dir)
                         p1-fingerprinted (baseline/attach-fingerprints p1-findings file-lines-fn)
                         plan-exceptions (vec (get plan "exceptions" []))
                         exp-mode (or (get-in defaults-val ["policy" "expired_exception_mode"]) "block")
                         stale-mode (or (get-in defaults-val ["policy" "stale_suppression_mode"]) "remind")
                         ;; Hermetic determinism: never read ambient wall clock when as-of is omitted.
                         supp-out (if (seq plan-exceptions)
                                    (suppress/apply-exceptions p1-fingerprinted plan-exceptions
                                                               {:as-of as-of
                                                                :scanned-files resolved-files
                                                                :expired-exception-mode exp-mode
                                                                :stale-suppression-mode stale-mode})
                                    {:findings p1-fingerprinted :suppressed-count 0})
                         p1-suppressed (:findings supp-out)
                         ratchet-mode (or ratchet (get stage-plan "ratchet") "none")
                         stale-fail? (if (some? fail-on-stale-baseline)
                                       (boolean fail-on-stale-baseline)
                                       (boolean (get stage-plan "fail_on_stale_baseline")))
                         diff-out (if baseline-map
                                    (baseline/diff-reports p1-suppressed p1-metrics baseline-map
                                                           {:ratchet ratchet-mode
                                                            :fail-on-stale-baseline stale-fail?
                                                            :file-lines-fn file-lines-fn})
                                    {:findings p1-suppressed
                                     :resolved nil
                                     :metric_deltas {}
                                     :baseline_summary {}})
                         p1-final (:findings diff-out)
                         metric-deltas (:metric_deltas diff-out)
                         baseline-summary (:baseline_summary diff-out)
                         resolved-count (:resolved diff-out)]
                     (result/let-ok
                      [phase2-res
                       (if-not phase2-entry
                         (result/ok {:findings [] :skipped 0})
                         (let [[_ tool-cfg] phase2-entry
                               cfg-rel (get tool-cfg "config_file")
                               stage-dir (fs/path n-dir "stages" stage)]
                           (result/let-ok
                            [cfg-path (sio/resolve-contained-path stage-dir cfg-rel)
                             rb-res (run-rubric-bundle {:config-path cfg-path
                                                        :files resolved-files
                                                        :repo-dir r-dir
                                                        :runners-config runners-cfg
                                                        :exec-fn runner
                                                        :phase1-ctx {:findings p1-final
                                                                     :metrics p1-metrics
                                                                     :metric-deltas metric-deltas
                                                                     :baseline-summary baseline-summary}
                                                        :max-evidence-findings ev-limit})]
                            (result/ok {:findings (baseline/attach-fingerprints
                                                   (apply-policy-modes (:findings rb-res)
                                                                       (get tool-cfg "rule_modes"))
                                                   file-lines-fn)
                                        :skipped (:skipped rb-res)}))))]
                      (let [all-findings (into p1-final (:findings phase2-res))
                            total-skipped (+ (long p1-skipped) (long (:skipped phase2-res)))
                            dur-ms (elapsed-ms)
                            base-summary (cond-> (reduce
                                                  (fn [acc f]
                                                    (let [suppressed? (some? (get f "suppression"))
                                                          sev (get f "severity")
                                                          kind (get f "kind")
                                                          review? (= kind "review")
                                                          fixed? (true? (get f "autofix_applied"))]
                                                      (if suppressed?
                                                        (-> acc
                                                            (update "total" inc)
                                                            (update "suppressed" (fnil inc 0)))
                                                        (cond-> (update acc "total" inc)
                                                          (and (not review?) (= sev "error")) (update "errors" inc)
                                                          (and (not review?) (= sev "warning")) (update "warnings" inc)
                                                          (or review? (= sev "advisory") (= sev "info")) (update "advisory" inc)
                                                          fixed? (update "fixed" inc)))))
                                                  {"total" 0 "errors" 0 "warnings" 0 "advisory" 0 "fixed" 0 "skipped" total-skipped}
                                                  all-findings)
                                           (integer? resolved-count)
                                           (assoc "resolved" (long resolved-count)))
                            status (cond
                                     (pos? (long (get base-summary "errors" 0))) "fail"
                                     (pos? (long (get base-summary "warnings" 0))) "warn"
                                     :else "pass")
                            joined-diff (when (seq p1-diffs)
                                          (str/join "\n" p1-diffs))
                            stage-ir (report/build-stage-run-ir
                                      (cond-> {:stage stage
                                               :status status
                                               :wiring_status "unverified"
                                               :fail_policy fail-policy
                                               :duration_ms dur-ms
                                               :findings all-findings
                                               :summary base-summary}
                                        (seq p1-metrics) (assoc :metrics p1-metrics)
                                        (seq metric-deltas) (assoc :metric_deltas metric-deltas)
                                        joined-diff (assoc :autofix_diff joined-diff)))]
                        (shell-telemetry/record-stage-run!
                         stage-ir
                         {:stage stage
                          :env (or env {})
                          :repo-dir r-dir
                          :repo-id repo-id
                          :harness harness
                          :model-id model-id
                          :rule-modes all-stage-rule-modes
                          :timestamp telemetry-timestamp
                          :telemetry-dir-override telemetry-dir})
                        (result/ok stage-ir)))))))))))))))
