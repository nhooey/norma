(ns emit-target-configs
  "Emit golden staged native configs and root projections for pilot and secondary
  composers so `tools/check-target-configs` can verify them offline with real
  Nix-pinned binaries (`clj-kondo`, `rumdl`, `ast-grep`, `ruff`, `golangci-lint`,
  `shellcheck`, `statix`, and `shfmt --to-json`)."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as proc]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.compose :as compose]
   [norma.result :as result]
   [norma.targets.command-guard :as command-guard]))

(set! *warn-on-reflection* true)

(def ^:private golden-stage-buckets
  {"pre-tool"
   {"command-guard"
    [{:rule_id "sec/no-rm-rf-root"
      :mode "error"
      :rule {"rule_id" "sec/no-rm-rf-root"
             "tool" "command-guard"
             "fragment" {"parser" "shell_ast"
                         "action" "deny"
                         "match" {"command" "rm"
                                  "flags_all" ["-r" "-f"]
                                  "args_any" ["/" "~"]}
                         "message" "Destructive recursive rm on root/home is forbidden"}}}
     {:rule_id "sec/no-git-force-push"
      :mode "error"
      :rule {"rule_id" "sec/no-git-force-push"
             "tool" "command-guard"
             "fragment" {"parser" "shell_ast"
                         "action" "deny"
                         "match" {"command" "git"
                                  "subcommand" "push"
                                  "flags_any" ["-f" "--force"]}
                         "message" "Force push is forbidden"}}}]}

   "pre-commit"
   {"clj-kondo"
    [{:rule_id "clj/unresolved-symbol"
      :mode "error"
      :rule {"rule_id" "clj/unresolved-symbol"
             "tool" "clj-kondo"
             "fragment" {"linters" {"unresolved-symbol" {"level" "error"}
                                    "unused-binding" {"level" "warning"}}
                         "config" {"output" {"progress" false}
                                   "lint-as" {"norma.result/let-ok" "clojure.core/let"}}}}}]

    "rumdl"
    [{:rule_id "md/headings"
      :mode "error"
      :rule {"rule_id" "md/headings"
             "tool" "rumdl"
             "fragment" {"enable" ["MD001" "MD013"]
                         "disable" ["MD033"]
                         "config" {"line_length" 120
                                   "MD013" {"line-length" 120}}}}}]

    "ast-grep"
    [{:rule_id "py/no-eval"
      :mode "error"
      :rule {"rule_id" "py/no-eval"
             "tool" "ast-grep"
             "fragment" {"language" "python"
                         "rule" {"pattern" "eval($X)"}
                         "message" "Avoid eval() calls"
                         "severity" "error"}}}]

    "ruff"
    [{:rule_id "py/fast-lint"
      :mode "error"
      :rule {"rule_id" "py/fast-lint"
             "tool" "ruff"
             "fragment" {"select" ["E" "F" "UP"]
                         "ignore" ["E501"]
                         "per_file_ignores" {"tests/*.py" ["S101"]}
                         "options" {"line-length" 100
                                    "target-version" "py312"}}}}]

    "shellcheck"
    [{:rule_id "sh/core-lints"
      :mode "error"
      :rule {"rule_id" "sh/core-lints"
             "tool" "shellcheck"
             "fragment" {"enable" ["require-variable-braces"]
                         "disable" ["SC2034"]
                         "dialect" "bash"
                         "severity" "warning"
                         "external_sources" true}}}]

    "statix"
    [{:rule_id "nix/core-lints"
      :mode "error"
      :rule {"rule_id" "nix/core-lints"
             "tool" "statix"
             "fragment" {"disabled" ["repeated_keys"]
                         "ignore" [".direnv" "result"]}}}]}

   "nix-check"
   {"golangci-lint"
    [{:rule_id "go/core-linters"
      :mode "error"
      :rule {"rule_id" "go/core-linters"
             "tool" "golangci-lint"
             "fragment" {"default" "standard"
                         "enable" ["bodyclose" "errcheck" "govet" "staticcheck"]
                         "disable" ["exhaustruct"]
                         "settings" {"errcheck" {"check-type-assertions" true}}
                         "exclusions" {"presets" ["comments" "std-error-handling"]}
                         "formatters" {"enable" ["gofmt"]}}}}]

    "clippy"
    [{:rule_id "rs/core-lints"
      :mode "error"
      :rule {"rule_id" "rs/core-lints"
             "tool" "clippy"
             "fragment" {"lints" {"unwrap_used" "deny"
                                  "pedantic" {"level" "warn" "priority" -1}}
                         "config" {"cognitive-complexity-threshold" 20
                                   "msrv" "1.80.0"}}}}]}})

(defn- write-files!
  [root file-map]
  (doseq [[rel-path content] file-map]
    (let [dest (fs/path root rel-path)]
      (fs/create-dirs (fs/parent dest))
      (spit (str dest) content))))

(defn- parse-shell-ast
  [script]
  (let [{:keys [exit out err]} (proc/shell {:in script :out :string :err :string :continue true}
                                           "shfmt" "--to-json")]
    (if (zero? (long exit))
      (json/parse-string out)
      (result/err :shfmt/parse-failed (str "shfmt --to-json failed: " err)))))

(defn- verify-command-guard!
  [yaml-path]
  (let [cfg-res (yaml/parse-string (slurp yaml-path))]
    (when-not (result/ok? cfg-res)
      (binding [*out* *err*]
        (println "Failed to parse command-guard.yaml:" (:errors cfg-res)))
      (System/exit 1))
    (let [cfg (:value cfg-res)
          evasions [["pipeline" "echo hi | rm -rf /"]
                    ["subshell" "false || (git push --force origin main)"]
                    ["command-subst" "echo $(rm -rf /)"]
                    ["quoted-cmd" "'r'\"m\" -rf /"]
                    ["sh-c" "sh -c 'rm -rf /'"]]
          safe-cmds ["echo hello" "git status" "rm -f /tmp/scratch.txt"]]
      (doseq [[label script] evasions]
        (let [ast-res (parse-shell-ast script)
              eval-res (when (result/ok? ast-res)
                         (command-guard/evaluate-ast cfg (:value ast-res)
                                                     {:parse-shell-fn parse-shell-ast}))]
          (when-not (and (result/ok? ast-res)
                         (result/ok? eval-res)
                         (false? (get-in eval-res [:value :allowed?])))
            (binding [*out* *err*]
              (println "Expected command-guard to deny evasion" label script "got:" eval-res))
            (System/exit 1))))
      (doseq [script safe-cmds]
        (let [ast-res (parse-shell-ast script)
              eval-res (when (result/ok? ast-res)
                         (command-guard/evaluate-ast cfg (:value ast-res)
                                                     {:parse-shell-fn parse-shell-ast}))]
          (when-not (and (result/ok? ast-res)
                         (result/ok? eval-res)
                         (true? (get-in eval-res [:value :allowed?])))
            (binding [*out* *err*]
              (println "Expected command-guard to allow safe command" script "got:" eval-res))
            (System/exit 1)))))))

(let [[arg1 arg2] *command-line-args*]
  (cond
    (= "--verify-command-guard" arg1)
    (do
      (when-not arg2
        (binding [*out* *err*]
          (println "Usage: clojure -M tools/emit_target_configs.clj --verify-command-guard <yaml-path>"))
        (System/exit 2))
      (verify-command-guard! arg2))

    (some? arg1)
    (let [res (compose/compose-stage-buckets
               golden-stage-buckets
               {:out-dir ".norma"
                :root-projection-strategy "extend"})]
      (when-not (result/ok? res)
        (binding [*out* *err*]
          (println "Failed to compose golden target configs:" (:errors res)))
        (System/exit 1))
      (let [{:keys [files root-projections]} (:value res)]
        (write-files! arg1 files)
        (write-files! arg1 root-projections)))

    :else
    (do
      (binding [*out* *err*]
        (println "Usage: clojure -M tools/emit_target_configs.clj <out-dir>"))
      (System/exit 2))))
