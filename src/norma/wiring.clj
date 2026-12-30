(ns norma.wiring
  "Pure read-only observed-config wiring auditor and thin repository config reader.

  Inspects repository runner configurations—harness hook files discovered via
  `agent-harness-specs` `discovery.yaml`, `lefthook.yml`, `hk.pkl`, `flake.nix`,
  and CI workflow files—using real JSON/YAML/TOML parsers and bounded text checks
  to classify every planned `(target, stage)` binding as `verified`, `unverified`,
  or `missing`. Never emits `verified` for unwired rules, and produces an
  `:observed-wiring` map directly consumable by `norma.resolve/resolve-policy`."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [norma.capabilities :as caps]
   [norma.codec.json :as json]
   [norma.codec.toml :as toml]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.reconcile :as reconcile]
   [norma.result :as result])
  (:import
   (java.nio.charset StandardCharsets)
   (java.nio.file Files LinkOption Path)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

(def ^:const default-max-bytes
  "Maximum bytes inspected per config file (1 MiB)."
  (* 1024 1024))

(def ^:private ^"[Ljava.nio.file.LinkOption;" nofollow-options
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^:private stage->target-kind
  {"os-sandbox" "harness"
   "pre-tool" "harness"
   "post-edit" "harness"
   "turn-end" "harness"
   "pre-commit" "git_runner"
   "pre-push" "git_runner"
   "nix-check" "forge"
   "pr-check" "forge"
   "merge-gate" "forge"
   "periodic" "forge"})

(def ^:private stage->hook-event-keys
  {"pre-tool" #{"PreToolUse" "preToolUse" "pre_tool_use" "tool.before_execute"}
   "post-edit" #{"PostToolUse" "postToolUse" "post_tool_use" "tool.after_execute"}
   "turn-end" #{"Stop" "stop" "turn.before_stop"}})

(def ^:private stage->opencode-event-markers
  {"pre-tool" ["execute.before"]
   "post-edit" ["execute.after"]
   "turn-end" ["experimental.idle"]})

(def ^:private default-harness-path-patterns
  {"claude-code" [{:type :exact :path ".claude/settings.json" :format :json}
                  {:type :exact :path ".claude/settings.local.json" :format :json}]
   "antigravity-cli" [{:type :exact :path ".agents/hooks.json" :format :json}]
   "codex" [{:type :exact :path ".codex/hooks.json" :format :json}]
   "grok-build" [{:type :prefix :prefix ".grok/hooks/" :ext ".json" :format :json}
                 {:type :exact :path ".grok/config.toml" :format :toml}
                 {:type :exact :path ".claude/settings.json" :format :json}
                 {:type :exact :path ".claude/settings.local.json" :format :json}]
   "opencode" [{:type :prefix :prefix ".opencode/plugins/" :format :opencode-plugin}]})

(def ^:private git-runner-path-patterns
  {"lefthook" [{:type :exact :path "lefthook.yml" :format :lefthook-yaml}
               {:type :exact :path ".lefthook.yml" :format :lefthook-yaml}
               {:type :exact :path "lefthook.yaml" :format :lefthook-yaml}]
   "hk" [{:type :exact :path "hk.pkl" :format :hk-pkl}]
   "prek" [{:type :exact :path ".pre-commit-config.yaml" :format :prek-yaml}
           {:type :exact :path ".pre-commit-config.yml" :format :prek-yaml}]
   "native_git" [{:type :exact :path ".git/hooks/pre-commit" :format :git-hook-script :stage "pre-commit"}
                 {:type :exact :path ".git/hooks/pre-push" :format :git-hook-script :stage "pre-push"}]})

(def ^:private forge-path-patterns
  {"local-nix" [{:type :exact :path "flake.nix" :format :flake-nix}
                {:type :exact :path "dev/flake-module.nix" :format :flake-nix}]
   "github" [{:type :prefix :prefix ".github/workflows/" :exts #{".yml" ".yaml"} :format :ci-workflow-yaml}
             {:type :exact :path "flake.nix" :format :flake-nix}
             {:type :exact :path "dev/flake-module.nix" :format :flake-nix}]
   "forgejo" [{:type :prefix :prefix ".forgejo/workflows/" :exts #{".yml" ".yaml"} :format :ci-workflow-yaml}
              {:type :exact :path "flake.nix" :format :flake-nix}
              {:type :exact :path "dev/flake-module.nix" :format :flake-nix}]
   "gitlab" [{:type :exact :path ".gitlab-ci.yml" :format :gitlab-ci-yaml}
             {:type :exact :path "flake.nix" :format :flake-nix}
             {:type :exact :path "dev/flake-module.nix" :format :flake-nix}]})

(def ^:private status-rank
  {"verified" 0
   "unverified" 1
   "missing" 2})

(def ^:private shipped-defaults-delay
  (delay (defaults/load-shipped-defaults)))

(defn- resolve-external-enforcers
  [{:keys [config policy external-enforcers]}]
  (let [shipped (let [res @shipped-defaults-delay]
                  (when (result/ok? res)
                    (get-in (:value res) ["external_enforcers"])))
        from-config (when (map? config) (get config "external_enforcers"))
        from-policy (when (map? policy) (get policy "external_enforcers"))]
    (into (sorted-map)
          (remove (comp nil? val))
          (merge shipped from-config from-policy external-enforcers))))

;; ---------------------------------------------------------------------------
;; Pure command / text matchers
;; ---------------------------------------------------------------------------

(defn- stage-wired-command?
  "Return true when `cmd` explicitly invokes `norma run --stage <stage>` (or
  the Bun.spawn / argv array equivalent)."
  [cmd stage]
  (when (and (string? cmd) (string? stage) (not (str/blank? stage)))
    (let [quoted-stage (Pattern/quote stage)
          shell-pat (re-pattern (str "(?:^|[\\s\"'/])norma\\s+run\\b[^\\n]*--stage(?:\\s+|=)[\"']?"
                                     quoted-stage
                                     "[\"']?(?:$|[\\s\"'&|;)])"))
          argv-pat (re-pattern (str "[\"']norma[\"']\\s*,\\s*[\"']run[\"'][^\\]]*[\"']--stage[\"']\\s*,\\s*[\"']"
                                    quoted-stage
                                    "[\"']"))]
      (boolean (or (re-find shell-pat cmd)
                   (re-find argv-pat cmd))))))

(defn- command-matches-token?
  [cmd token]
  (when (and (string? cmd) (string? token) (not (str/blank? token)))
    (let [pat (re-pattern (str "(?:^|[\\s\"'/])"
                               (Pattern/quote token)
                               "(?:$|[\\s\"'&|;)])"))]
      (boolean (re-find pat cmd)))))

(defn- matched-external-enforcer
  "Return the alias key of the first configured external enforcer matching
  `(cmd, target-kind, stage)`, or nil."
  [cmd target-kind stage external-enforcers]
  (when (and (string? cmd) (seq external-enforcers))
    (some (fn [[enforcer-id spec]]
            (when (and (map? spec)
                       (= target-kind (get spec "target_kind"))
                       (some #(= stage %) (get spec "stages" []))
                       (some #(command-matches-token? cmd %) (get spec "match_commands" [])))
              enforcer-id))
          (sort-by key external-enforcers))))

(defn- norma-ambiguous-command?
  "Return true when `cmd` invokes `norma run` without a statically provable `--stage <stage>`."
  [cmd]
  (when (string? cmd)
    (boolean (or (re-find #"(?:^|[\s\"'/])norma\s+run\b" cmd)
                 (re-find #"[\"']norma[\"']\s*,\s*[\"']run[\"']" cmd)))))

(defn- within-max-bytes?
  [content max-bytes]
  (and (string? content)
       (<= (alength (.getBytes ^String content StandardCharsets/UTF_8)) (long max-bytes))))

;; ---------------------------------------------------------------------------
;; Discovery path extraction from `agent-harness-specs` `discovery.yaml`
;; ---------------------------------------------------------------------------

(defn- infer-format-from-path
  [path file-format]
  (let [p-low (str/lower-case (or path ""))
        f-low (some-> file-format str/lower-case)]
    (cond
      (str/includes? p-low ".opencode/plugins") :opencode-plugin
      (= f-low "json") :json
      (= f-low "toml") :toml
      (or (= f-low "yaml") (= f-low "yml")) :yaml
      (str/ends-with? p-low ".json") :json
      (str/ends-with? p-low ".toml") :toml
      (or (str/ends-with? p-low ".yaml") (str/ends-with? p-low ".yml")) :yaml
      :else :text)))

(defn- normalize-discovery-path
  "Convert a project-scoped discovery path template (such as
  `$PROJECT_ROOT/.claude/settings.json`, `$CWD/.opencode/plugins/<plugin>`,
  or `$PROJECT_ROOT/<dir>/.codex/hooks.json`) into a path matcher descriptor."
  [raw-path file-format]
  (when (and (string? raw-path) (not (str/blank? raw-path)))
    (let [stripped (-> raw-path
                       (str/replace #"^\$(?:PROJECT_ROOT|CWD)/" "")
                       (str/replace #"^<dir>/" "")
                       (str/replace #"^/" ""))]
      (when-not (or (str/starts-with? stripped "$")
                    (str/includes? stripped " "))
        (let [fmt (infer-format-from-path stripped file-format)]
          (cond
            (str/includes? stripped "<plugin>")
            (let [prefix (first (str/split stripped #"<plugin>" 2))]
              {:type :prefix :prefix prefix :format fmt})

            (str/includes? stripped "*")
            (let [[prefix suffix] (str/split stripped #"\*" 2)]
              (cond-> {:type :prefix :prefix prefix :format fmt}
                (not (str/blank? suffix)) (assoc :ext suffix)))

            :else
            {:type :exact :path stripped :format fmt}))))))

(defn discovery-config-patterns
  "Extract project-scoped hook/config file matcher patterns for `harness-id` from
  `registry`'s `discovery.yaml` (`config_files` or `artifacts.artifact.hooks.locations`),
  falling back to `default-harness-path-patterns` when absent."
  [registry harness-id]
  (let [disc (when registry (caps/discovery registry harness-id))
        ;; Support explicit `config_files` if present in discovery.yaml
        from-config-files
        (let [cf (get disc "config_files")]
          (cond
            (sequential? cf)
            (keep (fn [entry]
                    (if (map? entry)
                      (normalize-discovery-path (get entry "path") (get entry "file_format"))
                      (normalize-discovery-path entry nil)))
                  cf)

            (map? cf)
            (keep (fn [[_ v]]
                    (if (map? v)
                      (normalize-discovery-path (get v "path") (get v "file_format"))
                      (normalize-discovery-path v nil)))
                  cf)

            :else []))
        ;; Support canonical agent-harness-specs `artifacts.artifact.hooks.locations`
        hook-locs (get-in disc ["artifacts" "artifact.hooks" "locations"] [])
        from-artifacts
        (keep (fn [loc]
                (when (contains? #{"scope.project" "scope.project_local"} (get loc "scope"))
                  (normalize-discovery-path (get loc "path") (get loc "file_format"))))
              hook-locs)
        combined (vec (distinct (concat from-config-files from-artifacts)))]
    (if (seq combined)
      combined
      (get default-harness-path-patterns harness-id []))))

(defn- pattern-matches-path?
  [pat rel-path]
  (case (:type pat)
    :exact (= (:path pat) rel-path)
    :prefix (and (str/starts-with? rel-path (:prefix pat))
                 (cond
                   (:ext pat) (str/ends-with? rel-path (:ext pat))
                   (:exts pat) (boolean (some #(str/ends-with? rel-path %) (:exts pat)))
                   :else true))
    false))

(defn- patterns-for-target
  [registry target-kind target-id]
  (case target-kind
    "harness" (discovery-config-patterns registry target-id)
    "git_runner" (get git-runner-path-patterns target-id [])
    "forge" (get forge-path-patterns target-id
                 [{:type :exact :path "flake.nix" :format :flake-nix}])
    []))

;; ---------------------------------------------------------------------------
;; Pure structured config inspectors (JSON, YAML, TOML, bounded text)
;; ---------------------------------------------------------------------------

(defn- collect-command-strings
  "Recursively extract command strings from a parsed hook event structure."
  [node]
  (cond
    (string? node) [node]
    (map? node)
    (let [direct (keep #(when (string? %) %)
                       [(get node "command") (get node "cmd") (get node "run") (get node "script")])
          nested (mapcat collect-command-strings
                         (keep #(get node %) ["hooks" "commands" "handlers" "steps"]))]
      (concat direct nested))
    (sequential? node)
    (mapcat collect-command-strings node)
    :else []))

(defn- classify-commands
  [cmds target-kind stage external-enforcers]
  (cond
    (some #(stage-wired-command? % stage) cmds)
    {:kind :verified}

    (some #(matched-external-enforcer % target-kind stage external-enforcers) cmds)
    {:kind :verified
     :enforcer (some #(matched-external-enforcer % target-kind stage external-enforcers) cmds)}

    (some norma-ambiguous-command? cmds)
    {:kind :unverified}

    :else
    {:kind :missing}))

(defn- format-command-classification
  [path stage {:keys [kind enforcer]}]
  (case kind
    :verified {:status "verified"
               :reason (if enforcer
                         (str "Verified external enforcer '" enforcer "' for stage '" stage "' in '" path "'")
                         (str "Verified 'norma run --stage " stage "' in '" path "'"))}
    :unverified {:status "unverified"
                 :reason (str "Ambiguous 'norma run' invocation in '" path "' without explicit '--stage " stage "'")}
    :missing {:status "missing"
              :reason (str "No 'norma run --stage " stage "' or matching external enforcer hook found in '" path "'")}))

(defn- inspect-harness-json
  [path content target-kind stage max-bytes external-enforcers]
  (let [parsed (json/parse-string content {:max-bytes max-bytes})]
    (if (result/err? parsed)
      {:status "unverified"
       :reason (str "Failed to parse JSON config '" path "'")
       :parse-error {:path path :errors (:errors parsed)}}
      (let [doc (:value parsed)
            hooks-root (if (map? (get doc "hooks")) (get doc "hooks") doc)
            event-keys (get stage->hook-event-keys stage #{})
            matched-sections (keep (fn [[k v]]
                                     (when (contains? event-keys k) v))
                                   (when (map? hooks-root) hooks-root))
            cmds (vec (mapcat collect-command-strings matched-sections))]
        (format-command-classification path stage (classify-commands cmds target-kind stage external-enforcers))))))

(defn- inspect-harness-toml
  [path content target-kind stage max-bytes external-enforcers]
  (if-not (within-max-bytes? content max-bytes)
    {:status "unverified"
     :reason (str "TOML config '" path "' exceeds max size")
     :parse-error {:path path :errors [(result/error :wiring/input-too-large "File exceeds max bytes" [path])]}}
    (let [parsed (toml/parse-string content)]
      (if (result/err? parsed)
        {:status "unverified"
         :reason (str "Failed to parse TOML config '" path "'")
         :parse-error {:path path :errors (:errors parsed)}}
        (let [doc (:value parsed)
              hooks-root (if (map? (get doc "hooks")) (get doc "hooks") doc)
              event-keys (get stage->hook-event-keys stage #{})
              matched-sections (keep (fn [[k v]]
                                       (when (contains? event-keys k) v))
                                     (when (map? hooks-root) hooks-root))
              cmds (vec (mapcat collect-command-strings matched-sections))]
          (format-command-classification path stage (classify-commands cmds target-kind stage external-enforcers)))))))

(defn- inspect-opencode-plugin
  [path content target-kind stage max-bytes external-enforcers]
  (if-not (within-max-bytes? content max-bytes)
    {:status "unverified"
     :reason (str "Plugin file '" path "' exceeds max size")}
    (let [markers (get stage->opencode-event-markers stage [])
          has-marker? (boolean (some #(str/includes? content %) markers))
          wired? (stage-wired-command? content stage)
          ext (matched-external-enforcer content target-kind stage external-enforcers)
          ambiguous? (norma-ambiguous-command? content)]
      (cond
        (and has-marker? (or wired? ext))
        {:status "verified"
         :reason (if ext
                   (str "Verified OpenCode hook + external enforcer '" ext "' for stage '" stage "' in '" path "'")
                   (str "Verified OpenCode hook + 'norma run --stage " stage "' in '" path "'"))}

        (or ambiguous? (and wired? (not has-marker?)))
        {:status "unverified"
         :reason (str "OpenCode plugin '" path "' invokes norma without verifiable hook event binding for '" stage "'")}

        :else
        {:status "missing"
         :reason (str "No OpenCode hook wiring for stage '" stage "' in '" path "'")}))))

(defn- inspect-lefthook-yaml
  [path content target-kind stage max-bytes external-enforcers]
  (let [parsed (yaml/parse-string content {:max-bytes max-bytes})]
    (if (result/err? parsed)
      {:status "unverified"
       :reason (str "Failed to parse lefthook YAML '" path "'")
       :parse-error {:path path :errors (:errors parsed)}}
      (let [doc (:value parsed)
            stage-cfg (when (map? doc) (get doc stage))
            cmd-runs (when (map? (get stage-cfg "commands"))
                       (keep #(get % "run") (vals (get stage-cfg "commands"))))
            job-runs (when (sequential? (get stage-cfg "jobs"))
                       (keep #(get % "run") (get stage-cfg "jobs")))
            cmds (vec (concat cmd-runs job-runs))]
        (format-command-classification path stage (classify-commands cmds target-kind stage external-enforcers))))))

(defn- inspect-prek-yaml
  [path content target-kind stage max-bytes external-enforcers]
  (let [parsed (yaml/parse-string content {:max-bytes max-bytes})]
    (if (result/err? parsed)
      {:status "unverified"
       :reason (str "Failed to parse pre-commit YAML '" path "'")
       :parse-error {:path path :errors (:errors parsed)}}
      (let [doc (:value parsed)
            hooks (mapcat #(get % "hooks" []) (get doc "repos" []))
            entries (keep (fn [h]
                            (let [stages (get h "stages")]
                              (when (or (nil? stages) (some #(= % stage) stages))
                                (get h "entry"))))
                          hooks)]
        (format-command-classification path stage (classify-commands entries target-kind stage external-enforcers))))))

(defn- inspect-hk-pkl
  [path content target-kind stage max-bytes external-enforcers]
  (if-not (within-max-bytes? content max-bytes)
    {:status "unverified"
     :reason (str "File '" path "' exceeds max size")}
    (let [has-stage-key? (or (str/includes? content stage)
                             (str/includes? content (str/replace stage "-" "_")))
          ext (matched-external-enforcer content target-kind stage external-enforcers)]
      (cond
        (and has-stage-key? (or (stage-wired-command? content stage) ext))
        {:status "verified"
         :reason (if ext
                   (str "Verified external enforcer '" ext "' for stage '" stage "' in '" path "'")
                   (str "Verified 'norma run --stage " stage "' in '" path "'"))}

        (norma-ambiguous-command? content)
        {:status "unverified"
         :reason (str "Ambiguous 'norma run' reference in '" path "'")}

        :else
        {:status "missing"
         :reason (str "No 'norma run --stage " stage "' wiring in '" path "'")}))))

(defn- inspect-git-hook-script
  [path content target-kind stage max-bytes external-enforcers]
  (if-not (within-max-bytes? content max-bytes)
    {:status "unverified"
     :reason (str "Hook script '" path "' exceeds max size")}
    (let [ext (matched-external-enforcer content target-kind stage external-enforcers)]
      (cond
        (stage-wired-command? content stage)
        {:status "verified"
         :reason (str "Verified 'norma run --stage " stage "' in '" path "'")}

        ext
        {:status "verified"
         :reason (str "Verified external enforcer '" ext "' for stage '" stage "' in '" path "'")}

        (norma-ambiguous-command? content)
        {:status "unverified"
         :reason (str "Ambiguous 'norma run' invocation in '" path "'")}

        :else
        {:status "missing"
         :reason (str "No 'norma run --stage " stage "' invocation in '" path "'")}))))

(defn- inspect-flake-nix
  [path content stage max-bytes]
  (if-not (= stage "nix-check")
    {:status "missing"
     :reason (str "flake.nix only wires 'nix-check', not '" stage "'")}
    (if-not (within-max-bytes? content max-bytes)
      {:status "unverified"
       :reason (str "File '" path "' exceeds max size")}
      (let [explicit-cli? (stage-wired-command? content "nix-check")
            flake-module? (boolean (or (re-find #"norma\.flakeModules\b" content)
                                       (re-find #"norma\.enable\s*=\s*true" content)
                                       (re-find #"(?s)\bnorma\s*=\s*\{[^}]*\benable\s*=\s*true\b" content)))
            ambiguous? (norma-ambiguous-command? content)]
        (cond
          (or explicit-cli? flake-module?)
          {:status "verified"
           :reason (str "Verified norma nix-check wiring in '" path "'")}

          ambiguous?
          {:status "unverified"
           :reason (str "Ambiguous 'norma run' invocation in '" path "'")}

          :else
          {:status "missing"
           :reason (str "No norma nix-check wiring found in '" path "'")})))))

(defn- inspect-ci-workflow-yaml
  [path content target-kind stage max-bytes external-enforcers]
  (let [parsed (yaml/parse-string content {:max-bytes max-bytes})]
    (if (result/err? parsed)
      {:status "unverified"
       :reason (str "Failed to parse workflow YAML '" path "'")
       :parse-error {:path path :errors (:errors parsed)}}
      (let [doc (:value parsed)
            jobs (when (map? doc) (vals (get doc "jobs")))
            steps (mapcat #(get % "steps" []) jobs)
            runs (keep #(get % "run") steps)]
        (format-command-classification path stage (classify-commands runs target-kind stage external-enforcers))))))

(defn- inspect-gitlab-ci-yaml
  [path content target-kind stage max-bytes external-enforcers]
  (let [parsed (yaml/parse-string content {:max-bytes max-bytes})]
    (if (result/err? parsed)
      {:status "unverified"
       :reason (str "Failed to parse GitLab CI YAML '" path "'")
       :parse-error {:path path :errors (:errors parsed)}}
      (let [doc (:value parsed)
            job-maps (filter map? (vals (when (map? doc) doc)))
            scripts (mapcat (fn [job]
                              (concat
                               (let [s (get job "script")] (if (sequential? s) s (when (string? s) [s])))
                               (let [s (get job "before_script")] (if (sequential? s) s (when (string? s) [s])))))
                            job-maps)]
        (format-command-classification path stage (classify-commands scripts target-kind stage external-enforcers))))))

(defn- inspect-file
  [pat path content target-kind stage max-bytes external-enforcers]
  (case (:format pat)
    :json (inspect-harness-json path content target-kind stage max-bytes external-enforcers)
    :toml (inspect-harness-toml path content target-kind stage max-bytes external-enforcers)
    :opencode-plugin (inspect-opencode-plugin path content target-kind stage max-bytes external-enforcers)
    :lefthook-yaml (inspect-lefthook-yaml path content target-kind stage max-bytes external-enforcers)
    :prek-yaml (inspect-prek-yaml path content target-kind stage max-bytes external-enforcers)
    :hk-pkl (inspect-hk-pkl path content target-kind stage max-bytes external-enforcers)
    :git-hook-script (inspect-git-hook-script path content target-kind stage max-bytes external-enforcers)
    :flake-nix (inspect-flake-nix path content stage max-bytes)
    :ci-workflow-yaml (inspect-ci-workflow-yaml path content target-kind stage max-bytes external-enforcers)
    :gitlab-ci-yaml (inspect-gitlab-ci-yaml path content target-kind stage max-bytes external-enforcers)
    ;; fallback generic text inspection
    (inspect-git-hook-script path content target-kind stage max-bytes external-enforcers)))

;; ---------------------------------------------------------------------------
;; Planned bindings derivation & pure audit-wiring entry point
;; ---------------------------------------------------------------------------

(defn derive-planned-bindings
  "Derive sorted unique `{:target :target_kind :stage}` bindings from `policy` and `check-plan`
  (or from a `norma.resolve` Resolution IR)."
  [{:keys [policy check-plan resolution]}]
  (let [plan (or check-plan (:check-plan resolution))
        pol (or policy
                (when-let [t (get-in resolution [:explain :targets])]
                  {"targets" {"harnesses" (:harnesses t)
                              "forge" (:forge t)
                              "git_runner" (:git_runner t)}}))
        harnesses (vec (or (get-in pol ["targets" "harnesses"]) []))
        forge (get-in pol ["targets" "forge"])
        git-runner (get-in pol ["targets" "git_runner"])
        stages (sort (keys (get plan "stages" {})))]
    (->> stages
         (mapcat (fn [stage]
                   (case (get stage->target-kind stage)
                     "harness"
                     (map (fn [h] {:target h :target_kind "harness" :stage stage}) harnesses)

                     "git_runner"
                     (when git-runner
                       [{:target git-runner :target_kind "git_runner" :stage stage}])

                     "forge"
                     (when forge
                       [{:target forge :target_kind "forge" :stage stage}])

                     [])))
         distinct
         (sort-by (juxt :target :stage))
         vec)))

(defn- audit-single-binding
  [registry observed-files max-bytes external-enforcers {:keys [target target_kind stage]}]
  (if (= stage "os-sandbox")
    {:target target
     :target_kind target_kind
     :stage stage
     :wiring_status "unverified"
     :checked_files []
     :matched_files []
     :reason "OS sandbox enforcement cannot be verified statically from repository hook files"}
    (let [patterns (->> (patterns-for-target registry target_kind target)
                        (filter (fn [pat]
                                  (or (nil? (:stage pat)) (= (:stage pat) stage))))
                        vec)
          matching-files (vec
                          (for [[rel-path content] (sort-by key observed-files)
                                :let [pat (first (filter #(pattern-matches-path? % rel-path) patterns))]
                                :when pat]
                            [pat rel-path content]))]
      (if (empty? matching-files)
        {:target target
         :target_kind target_kind
         :stage stage
         :wiring_status "missing"
         :checked_files []
         :matched_files []
         :reason (str "No observed runner config file found for target '" target "' (stage '" stage "')")}
        (let [inspections (mapv (fn [[pat rel-path content]]
                                  (assoc (inspect-file pat rel-path content target_kind stage max-bytes external-enforcers)
                                         :path rel-path))
                                matching-files)
              best (first (sort-by #(get status-rank (:status %) 9) inspections))
              matched (vec (keep #(when (= "verified" (:status %)) (:path %)) inspections))
              parse-errs (vec (keep :parse-error inspections))]
          (cond-> {:target target
                   :target_kind target_kind
                   :stage stage
                   :wiring_status (:status best)
                   :checked_files (mapv :path inspections)
                   :matched_files matched
                   :reason (:reason best)}
            (seq parse-errs) (assoc :parse_errors parse-errs)))))))

(defn audit-wiring
  "Pure observed-config wiring auditor.

  Input map keys:
  - `:observed-files` — map of `{rel-path -> utf8-content}`
  - `:bindings` — optional explicit vector of `{:target :target_kind :stage}`
  - `:policy`, `:check-plan`, `:resolution` — optional inputs to derive bindings when `:bindings` omitted
  - `:registry` — optional `norma.capabilities` registry for `discovery.yaml` lookup
  - `:max-bytes` — optional per-file byte limit (default `default-max-bytes`)

  Returns `(result/ok wiring-audit-ir)` where `:observed-wiring` is a
  `{target {stage wiring_status}}` map directly consumable by `norma.resolve/resolve-policy`."
  [{:keys [observed-files bindings registry max-bytes] :as input}]
  (if-not (map? observed-files)
    (result/err :wiring/invalid-observed-files
                "audit-wiring requires :observed-files map of rel-path -> content")
    (let [limit (long (or max-bytes default-max-bytes))
          norm-files (reduce-kv
                      (fn [acc k v]
                        (if (and (string? k) (string? v))
                          (assoc acc (str/replace k "\\" "/") v)
                          acc))
                      (sorted-map)
                      observed-files)
          planned (if (some? bindings)
                    (vec (sort-by (juxt :target :stage) bindings))
                    (derive-planned-bindings input))
          ext-enforcers (resolve-external-enforcers input)
          audited (mapv #(audit-single-binding registry norm-files limit ext-enforcers %) planned)
          observed-wiring (reduce
                           (fn [acc {:keys [target stage wiring_status]}]
                             (assoc-in acc [target stage] wiring_status))
                           (sorted-map)
                           audited)
          counts (reduce
                  (fn [acc {:keys [wiring_status]}]
                    (update acc (keyword wiring_status) (fnil inc 0)))
                  {:verified 0 :unverified 0 :missing 0}
                  audited)
          summary (assoc counts :total (count audited))
          parse-errors (vec (mapcat :parse_errors audited))
          clean-bindings (mapv #(dissoc % :parse_errors) audited)]
      (result/ok {:bindings clean-bindings
                  :observed-wiring observed-wiring
                  :summary summary
                  :all_verified? (and (zero? (:unverified summary))
                                      (zero? (:missing summary)))
                  :parse_errors parse-errors}))))

;; ---------------------------------------------------------------------------
;; Thin disk reader for repository wiring configs
;; ---------------------------------------------------------------------------

(defn- read-prefix-files
  [^Path root-path {:keys [prefix ext exts]}]
  (let [dir-rel (str/replace prefix #"/+$" "")]
    (if (str/blank? dir-rel)
      (result/ok [])
      (result/let-ok
       [dir-path (reconcile/resolve-contained-path root-path dir-rel)]
       (if-not (and (Files/exists dir-path nofollow-options)
                    (fs/directory? dir-path))
         (result/ok [])
         (let [entries (sort-by str (fs/glob dir-path "**" {:hidden true :follow-links false}))]
           (result/collect
            (for [^Path p entries
                  :when (Files/isRegularFile p nofollow-options)
                  :let [rel-str (-> (str (fs/relativize root-path p))
                                    (str/replace "\\" "/"))]
                  :when (and (str/starts-with? rel-str prefix)
                             (cond
                               ext (str/ends-with? rel-str ext)
                               exts (boolean (some #(str/ends-with? rel-str %) exts))
                               :else true))]
              (result/let-ok
               [safe-p (reconcile/resolve-contained-path root-path rel-str)]
               (result/ok [rel-str (String. (Files/readAllBytes ^Path safe-p) StandardCharsets/UTF_8)]))))))))))

(defn read-observed-configs
  "Read candidate runner configuration files from `repo-dir` strictly inside repository
  containment. Missing files are skipped; symlink escapes fail closed."
  ([repo-dir]
   (read-observed-configs repo-dir {}))
  ([repo-dir {:keys [registry bindings policy check-plan resolution]}]
   (if (or (nil? repo-dir) (str/blank? (str repo-dir)))
     (result/err :wiring/invalid-repo-dir "Repository directory must be a non-empty path")
     (let [^Path root-path (fs/canonicalize (fs/path repo-dir) {:nofollow-links false})]
       (if-not (fs/directory? root-path)
         (result/err :wiring/missing-repo-dir
                     (str "Repository directory does not exist: " repo-dir))
         (let [planned (if (some? bindings)
                         bindings
                         (derive-planned-bindings {:policy policy
                                                   :check-plan check-plan
                                                   :resolution resolution}))
               all-patterns (if (seq planned)
                              (vec (distinct
                                    (mapcat (fn [{:keys [target_kind target]}]
                                              (patterns-for-target registry target_kind target))
                                            planned)))
                              (vec (distinct
                                    (concat
                                     (mapcat #(discovery-config-patterns registry %)
                                             (keys default-harness-path-patterns))
                                     (mapcat val git-runner-path-patterns)
                                     (mapcat val forge-path-patterns)))))]
           (result/let-ok
            [chunks
             (result/collect
              (for [pat all-patterns]
                (case (:type pat)
                  :exact
                  (let [rel (:path pat)]
                    (result/let-ok
                     [safe-p (reconcile/resolve-contained-path root-path rel)]
                     (if (Files/isRegularFile ^Path safe-p nofollow-options)
                       (result/ok [[rel (String. (Files/readAllBytes ^Path safe-p) StandardCharsets/UTF_8)]])
                       (result/ok []))))

                  :prefix
                  (read-prefix-files root-path pat)

                  (result/ok []))))]
            (result/ok (into (sorted-map) (mapcat identity chunks))))))))))
