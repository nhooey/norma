(ns norma.shell.runner
  "Thin stage execution runner for `norma run --stage <stage>`.

  Reads `.norma/check-plan.yaml` (validating schema and enforcing the
  untrusted-command firewall), dispatches strictly to built-in trusted tool
  adapters on `PATH` via `babashka.process`, runs `command-guard` via
  Nix-pinned `shfmt --to-json` + `norma.targets.command-guard/evaluate-ast`,
  performs per-file `FileChannel/lock` locking with unified autofix diff
  capture on `post-edit`, enforces `turn-end` `max_vetoes` counters, evaluates
  `hybrid_gate` deterministic pre-filters before escalating, and delegates
  `prompt_judge` / `agent_reviewer` / `holdout_scenario` checks exclusively to
  trusted adapters in `$XDG_CONFIG_HOME/norma/runners.yaml` or explicit CLI flags."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as proc]
   [clojure.string :as str]
   [norma.catalog :as catalog]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.report :as report]
   [norma.result :as result]
   [norma.schema :as schema]
   [norma.shell.io :as sio]
   [norma.targets.command-guard :as command-guard])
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
  "Load trusted external runner adapters from `runners-config-path` (or `$XDG_CONFIG_HOME/norma/runners.yaml`).
  Returns `(result/ok {kind {:argv [...]}})` (empty map when no config file exists and none was explicitly requested)."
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
         (let [runners-map (get parsed "runners" {})]
           (if-not (map? runners-map)
             (result/err :runner/invalid-runners-config
                         (str "'runners' in '" path-str "' must be a map")
                         [path-str "runners"])
             (result/ok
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
               runners-map)))))))))

;; ---------------------------------------------------------------------------
;; `shfmt --to-json` worker for `command-guard`
;; ---------------------------------------------------------------------------

(defn parse-shell-with-shfmt
  "Parse shell command string `cmd-str` into a structured AST map using Nix-pinned `shfmt --to-json`."
  ([cmd-str]
   (parse-shell-with-shfmt cmd-str exec-process!))
  ([cmd-str exec-fn]
   (if-not (string? cmd-str)
     (result/err :command-guard/missing-command "Shell command string must be a string")
     (result/let-ok
      [res (exec-fn ["shfmt" "--to-json"] {:stdin cmd-str})]
      (if-not (zero? (:exit res))
        (result/err :command-guard/shfmt-parse-failed
                    (str "shfmt --to-json failed to parse command: " (str/trim (:err res))))
        (json/parse-string (:out res)))))))

(defn run-command-guard
  "Execute `command-guard` against `command-str` using staged `command-guard.yaml` and `shfmt --to-json`."
  [{:keys [config-path command-str exec-fn fail-policy]}]
  (let [runner (or exec-fn exec-process!)
        strength (if (= "fail_open" fail-policy)
                   "bypassable_deterministic"
                   "deterministic")]
    (if (str/blank? (or command-str ""))
      (result/ok {:findings [] :skipped 0})
      (result/let-ok
       [raw-cfg (sio/read-utf8-file config-path)
        cfg (yaml/parse-string raw-cfg)
        ast (parse-shell-with-shfmt command-str runner)
        eval-res (command-guard/evaluate-ast
                  cfg
                  ast
                  {:parse-shell-fn #(parse-shell-with-shfmt % runner)})]
       (let [findings (mapv (fn [f]
                              {"rule_id" (or (:rule_id f) "command-guard.match")
                               "tool" "command-guard"
                               "severity" (if (= "deny" (:action f)) "error" "warning")
                               "message" (or (:message f)
                                             (str "Command '" (:command f) "' matched command-guard rule"))
                               "enforcement_strength" strength})
                            (:findings eval-res))]
         (result/ok {:findings findings :skipped 0}))))))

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
;; Rubric bundle execution: `hybrid_gate` pre-filters + trusted external runners
;; ---------------------------------------------------------------------------

(defn- hybrid-prefilter-triggered?
  "Evaluate deterministic pre-filter on a `hybrid_gate` rubric entry.
  Returns `(result/ok bool)`."
  [entry files repo-dir exec-fn]
  (let [trigger (get entry "trigger")]
    (if-not (map? trigger)
      (result/ok true)
      (let [globs (get trigger "path_globs")
            ast-pat (or (get trigger "ast_grep") (get trigger "ast-grep"))
            glob-matched (if (seq globs)
                           (filter-files-by-globs files globs)
                           (vec files))]
        (cond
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

(defn- invoke-external-runner
  "Invoke a trusted external runner from `runners-config` for `kind` (`prompt_judge`,
  `agent_reviewer`, or `holdout_scenario`). Fails clearly when unconfigured."
  [kind entry files repo-dir runners-config exec-fn]
  (if-let [{:keys [argv]} (get runners-config kind)]
    (result/let-ok
     [payload-json (json/emit-string {"kind" kind
                                      "rule_id" (get entry "rule_id")
                                      "entry" entry
                                      "files" (vec files)})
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
                                    (cond-> {"rule_id" (or (get f "rule_id") (get entry "rule_id"))
                                             "tool" "rubric-bundle"
                                             "severity" (or (get f "severity") "error")
                                             "message" (or (get f "message") "External runner finding")
                                             "enforcement_strength" (or (get f "enforcement_strength") strength)}
                                      (string? (get f "path")) (assoc "path" (get f "path"))
                                      (integer? (get f "line")) (assoc "line" (long (get f "line")))))
                                  raw-findings)
                            (if (contains? #{"fail" "deny" "block"} verdict)
                              [{"rule_id" (get entry "rule_id")
                                "tool" "rubric-bundle"
                                "severity" (if (= "warn" (get entry "mode")) "warning" "error")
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
                                     "message" (or (not-empty (str/trim (:out proc-res)))
                                                   (not-empty (str/trim (:err proc-res)))
                                                   (str kind " runner failed"))
                                     "enforcement_strength" strength}]
                         :skipped 0}))))))
    (result/err :runner/unconfigured-external-runner
                (str "No trusted external runner configured for '" kind
                     "' (rule '" (get entry "rule_id")
                     "'); configure it in $XDG_CONFIG_HOME/norma/runners.yaml or pass --runners-config")
                ["runners" kind])))

(defn- run-rubric-bundle
  [{:keys [config-path files repo-dir runners-config exec-fn]}]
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
               (let [trig-res (hybrid-prefilter-triggered? entry files repo-dir runner)]
                 (if (result/err? trig-res)
                   trig-res
                   (if-not (:value trig-res)
                     (recur (rest remaining) findings (inc skipped))
                     (let [del-kind (get entry "delegate_kind")]
                       (if (= del-kind "human_approval")
                         (recur (rest remaining) findings (inc skipped))
                         (let [inv-res (invoke-external-runner del-kind entry files repo-dir runners-config runner)]
                           (if (result/err? inv-res)
                             inv-res
                             (recur (rest remaining)
                                    (into findings (:findings (:value inv-res)))
                                    (+ skipped (long (:skipped (:value inv-res))))))))))))

               (contains? inferential-kinds kind)
               (let [inv-res (invoke-external-runner kind entry files repo-dir runners-config runner)]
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

(defn run-stage!
  "Execute `stage` from `.norma/check-plan.yaml` and return `(result/ok stage-run-ir)`.

  Options map keys:
  - `:stage` — required lifecycle stage name (e.g. `\"pre-tool\"`, `\"post-edit\"`, `\"turn-end\"`, `\"pre-commit\"`)
  - `:norma-dir` — path to `.norma/` directory (default `\".norma\"`)
  - `:repo-dir` — path to repository root (default `\".\"`)
  - `:files` — optional vector of target file paths
  - `:changed-from` — optional Git ref for `git diff --name-only <ref>`
  - `:command` — optional shell command string for `command-guard`
  - `:veto-count` — optional integer veto count for `turn-end` `max_vetoes` enforcement
  - `:runners-config` — optional path to trusted external `runners.yaml`
  - `:env` — optional environment map (for `$XDG_CONFIG_HOME` lookup)
  - `:lock-dir` — optional override directory for `FileChannel/lock` lockfiles
  - `:lock-timeout-ms` — optional per-file lock timeout
  - `:exec-fn` — optional subprocess executor override for hermetic testing"
  [{:keys [stage norma-dir repo-dir files changed-from command veto-count
           runners-config env lock-dir lock-timeout-ms exec-fn measure-duration?]}]
  (let [n-dir (or norma-dir ".norma")
        r-dir (or repo-dir ".")
        runner (or exec-fn exec-process!)
        start-ns (when measure-duration? (System/nanoTime))
        elapsed-ms (fn []
                     (if start-ns
                       (max 0 (long (/ (- (System/nanoTime) (long start-ns)) 1000000)))
                       0))]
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
                                (let [d (defaults/load-shipped-defaults)]
                                  (when (result/ok? d)
                                    (get-in (:value d) ["limits" "default_turn_end_max_vetoes"])))
                                3)
                 vc (long (or veto-count 0))]
             ;; Enforce turn-end max_vetoes cap before running blocking turn-end checks
             (if (and (= stage "turn-end") (>= vc (long max-vetoes)))
               (let [dur-ms (elapsed-ms)
                     cap-finding {"rule_id" "norma.turn-end.max-vetoes"
                                  "tool" "rubric-bundle"
                                  "severity" "advisory"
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
               (let [tools-map (get stage-plan "tools" {})
                     sorted-tools (sort-by key tools-map)]
                 (loop [remaining sorted-tools
                        all-findings []
                        all-diffs []
                        total-skipped (long 0)]
                   (if (empty? remaining)
                     (let [dur-ms (elapsed-ms)
                           base-summary (reduce
                                         (fn [acc f]
                                           (let [sev (get f "severity")
                                                 fixed? (true? (get f "autofix_applied"))]
                                             (cond-> (update acc "total" inc)
                                               (= sev "error") (update "errors" inc)
                                               (= sev "warning") (update "warnings" inc)
                                               (or (= sev "advisory") (= sev "info")) (update "advisory" inc)
                                               fixed? (update "fixed" inc))))
                                         {"total" 0 "errors" 0 "warnings" 0 "advisory" 0 "fixed" 0 "skipped" total-skipped}
                                         all-findings)
                           status (cond
                                    (pos? (long (get base-summary "errors" 0))) "fail"
                                    (pos? (long (get base-summary "warnings" 0))) "warn"
                                    :else "pass")
                           joined-diff (when (seq all-diffs)
                                         (str/join "\n" all-diffs))]
                       (result/ok
                        (report/build-stage-run-ir
                         (cond-> {:stage stage
                                  :status status
                                  :wiring_status "unverified"
                                  :fail_policy fail-policy
                                  :duration_ms dur-ms
                                  :findings all-findings
                                  :summary base-summary}
                           joined-diff (assoc :autofix_diff joined-diff)))))
                     (let [[tool tool-cfg] (first remaining)]
                       (if-not (contains? trusted-builtin-tools tool)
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
                                   (case tool
                                     "command-guard"
                                     (run-command-guard {:config-path cfg-path
                                                         :command-str command
                                                         :exec-fn runner
                                                         :fail-policy fail-policy})

                                     "rubric-bundle"
                                     (run-rubric-bundle {:config-path cfg-path
                                                         :files resolved-files
                                                         :repo-dir r-dir
                                                         :runners-config runners-cfg
                                                         :exec-fn runner})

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
                                 (let [{:keys [findings autofix-diffs skipped]} (:value tool-res)]
                                   (recur (rest remaining)
                                          (into all-findings (or findings []))
                                          (into all-diffs (or autofix-diffs []))
                                          (+ total-skipped (long (or skipped 0))))))))))))))))))))))
