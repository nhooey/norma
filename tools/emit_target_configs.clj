(ns emit-target-configs
  "Emit golden staged native configs and root projections for all 5 pilot composers
  so `tools/check-target-configs` can verify them offline with real Nix-pinned binaries."
  (:require
   [babashka.fs :as fs]
   [norma.compose :as compose]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

(def ^:private golden-stage-buckets
  {"pre-commit"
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
                                    "target-version" "py312"}}}}]}

   "nix-check"
   {"golangci-lint"
    [{:rule_id "go/core-linters"
      :mode "error"
      :rule {"rule_id" "go/core-linters"
             "tool" "golangci-lint"
             "fragment" {"linters" ["errcheck" "govet" "staticcheck"]
                         "settings" {"errcheck" {"check-type-assertions" true}}}}}]}})

(defn- write-files!
  [root file-map]
  (doseq [[rel-path content] file-map]
    (let [dest (fs/path root rel-path)]
      (fs/create-dirs (fs/parent dest))
      (spit (str dest) content))))

(let [out-dir (first *command-line-args*)]
  (when-not out-dir
    (binding [*out* *err*]
      (println "Usage: clojure -M tools/emit_target_configs.clj <out-dir>"))
    (System/exit 2))
  (let [res (compose/compose-stage-buckets
             golden-stage-buckets
             {:out-dir ".norma"
              :root-projection-strategy "extend"})]
    (when-not (result/ok? res)
      (binding [*out* *err*]
        (println "Failed to compose golden target configs:" (:errors res)))
      (System/exit 1))
    (let [{:keys [files root-projections]} (:value res)]
      (write-files! out-dir files)
      (write-files! out-dir root-projections))))
