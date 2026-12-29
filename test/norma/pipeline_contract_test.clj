(ns norma.pipeline-contract-test
  "End-to-end `ingest-catalog` -> `resolve-policy` -> `compose-resolution` contract tests
  covering every built-in target to enforce strict 1:1 parity between closed
  `norma.schema/builtin-tool-fragment-schemas`, `norma.catalog` firewalls, and
  `norma.targets.*` composers."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [norma.capabilities :as caps]
   [norma.catalog :as catalog]
   [norma.codec.edn :as edn]
   [norma.codec.toml :as toml]
   [norma.codec.yaml :as yaml]
   [norma.compose :as compose]
   [norma.resolve :as resolve]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

(def ^:private registry-delay
  (delay
    (let [res (caps/load-registry {:harness-specs-dir "spec/fixtures/capabilities/mini-registry"})]
      (when-not (result/ok? res)
        (throw (ex-info "Failed to load mini-registry" {:errors (:errors res)})))
      (:value res))))

(def ^:private all-builtin-targets-catalog
  {"schema_version" "1.0"
   "catalog_id" "pipeline-all-builtins"
   "checks"
   [{"rule_id" "sh.dialect.strict"
     "tool" "shellcheck"
     "modality" "deterministic"
     "kind" "linter_rule"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "fast"
     "scope" "file"
     "default_placement" {"stages" ["pre-commit"] "mode" "error"}
     "fragment" {"enable" ["require-variable-braces"]
                 "disable" ["SC2034"]
                 "dialect" "bash"
                 "severity" "warning"
                 "external_sources" true
                 "source_path" "SCRIPTDIR"}}

    {"rule_id" "go.v2.standard"
     "tool" "golangci-lint"
     "modality" "deterministic"
     "kind" "linter_rule"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "medium"
     "scope" "package"
     "default_placement" {"stages" ["nix-check"] "mode" "error"}
     "fragment" {"default" "standard"
                 "enable" ["bodyclose" "errcheck"]
                 "disable" ["exhaustruct"]
                 "settings" {"errcheck" {"check-type-assertions" true}}
                 "exclusions" {"presets" ["comments"]
                               "rules" [{"path" "_test\\.go" "linters" ["errcheck"]}]}
                 "formatters" {"enable" ["gofmt"]
                               "settings" {"gofmt" {"simplify" true}}}}}

    {"rule_id" "rs.clippy.strict"
     "tool" "clippy"
     "modality" "deterministic"
     "kind" "linter_rule"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "medium"
     "scope" "package"
     "default_placement" {"stages" ["nix-check"] "mode" "error"}
     "fragment" {"lints" {"unwrap_used" "deny"
                          "pedantic" {"level" "warn" "priority" -1}}
                 "config" {"msrv" "1.80.0"}}}

    {"rule_id" "nix.statix.core"
     "tool" "statix"
     "modality" "deterministic"
     "kind" "linter_rule"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "fast"
     "scope" "file"
     "default_placement" {"stages" ["pre-commit"] "mode" "error"}
     "fragment" {"disabled" ["repeated_keys"]
                 "ignore" [".direnv" "result"]}}

    {"rule_id" "py.ruff.core"
     "tool" "ruff"
     "modality" "deterministic"
     "kind" "linter_rule"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "instant"
     "scope" "file"
     "default_placement" {"stages" ["pre-commit"] "mode" "error"}
     "fragment" {"select" ["E" "F"]
                 "extend_select" ["UP"]
                 "ignore" ["E501"]
                 "per_file_ignores" {"tests/*.py" ["S101"]}
                 "options" {"line-length" 100}}}

    {"rule_id" "clj.kondo.core"
     "tool" "clj-kondo"
     "modality" "deterministic"
     "kind" "linter_rule"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "fast"
     "scope" "file"
     "default_placement" {"stages" ["pre-commit"] "mode" "error"}
     "fragment" {"linters" {"unresolved-symbol" {"level" "error"}}
                 "config" {"output" {"progress" false}}}}

    {"rule_id" "md.rumdl.core"
     "tool" "rumdl"
     "modality" "deterministic"
     "kind" "linter_rule"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "instant"
     "scope" "file"
     "default_placement" {"stages" ["pre-commit"] "mode" "error"}
     "fragment" {"enable" ["MD001"]
                 "disable" ["MD033"]
                 "config" {"line_length" 120}}}

    {"rule_id" "py.ast-grep.no-eval"
     "tool" "ast-grep"
     "modality" "deterministic"
     "kind" "ast_pattern"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "fast"
     "scope" "file"
     "default_placement" {"stages" ["pre-commit"] "mode" "error"}
     "fragment" {"language" "python"
                 "rule" {"pattern" "eval($X)"}
                 "message" "Avoid eval()"
                 "severity" "error"}}

    {"rule_id" "sec.command-guard.no-rm"
     "tool" "command-guard"
     "modality" "deterministic"
     "kind" "command_guard"
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "instant"
     "scope" "file"
     "canonical_tools" ["tool.shell"]
     "default_placement" {"stages" ["pre-tool"] "mode" "error"}
     "fragment" {"parser" "shell_ast"
                 "action" "deny"
                 "deny_commands" ["rm"]
                 "deny_patterns" ["rm -rf /"]
                 "allow_commands" ["echo"]
                 "message" "Destructive rm forbidden"}}

    {"rule_id" "qual.rubric.clarity"
     "tool" "rubric-bundle"
     "modality" "inferential"
     "kind" "prompt_judge"
     "determinism" "probabilistic"
     "sandbox_safe" false
     "cost_class" "medium"
     "scope" "changed_files"
     "rubric" "Verify public error messages include remediation."
     "verdict_schema" {"allowed_verdicts" ["pass" "warn"]}
     "failure_policy" "warn"
     "default_placement" {"stages" ["pre-push"] "mode" "warn"}}]})

(deftest full-pipeline-all-builtin-targets-test
  (let [ingested (catalog/ingest-catalog all-builtin-targets-catalog {:source "pipeline-test"})]
    (is (result/ok? ingested) (str "Ingest errors: " (:errors ingested)))
    (let [policy {"schema_version" "1.0"
                  "targets" {"forge" "local-nix"
                             "git_runner" "lefthook"
                             "harnesses" ["mock-harness"]}
                  "defaults" {"root_projection" "extend"}}
          resolved (resolve/resolve-policy {:catalog (:value ingested)
                                            :policy policy
                                            :registry @registry-delay})
          composed (compose/compose-resolution resolved)]
      (is (result/ok? resolved) (str "Resolve errors: " (:errors resolved)))
      (is (result/ok? composed) (str "Compose errors: " (:errors composed)))
      (let [{:keys [files root-projections]} (:value composed)]
        (testing "shellcheck emits dialect/severity/external_sources/source_path"
          (let [rc (get files ".norma/stages/pre-commit/.shellcheckrc")
                flags (get files ".norma/stages/pre-commit/shellcheck.flags")]
            (is (str/includes? rc "shell=bash"))
            (is (str/includes? rc "external-sources=true"))
            (is (str/includes? rc "source-path=SCRIPTDIR"))
            (is (str/includes? flags "--shell=bash"))
            (is (str/includes? flags "--severity=warning"))
            (is (str/includes? flags "--external-sources"))
            (is (str/includes? flags "--source-path=SCRIPTDIR"))))

        (testing "golangci-lint emits v2 .golangci.yaml with all fields and root projection"
          (let [yaml-str (get files ".norma/stages/nix-check/.golangci.yaml")
                parsed (:value (yaml/parse-string yaml-str))]
            (is (string? yaml-str))
            (is (= yaml-str (get root-projections ".golangci.yaml")))
            (is (not (contains? files ".norma/stages/nix-check/.golangci.yml")))
            (is (= "2" (get parsed "version")))
            (is (= "standard" (get-in parsed ["linters" "default"])))
            (is (= ["bodyclose" "errcheck"] (get-in parsed ["linters" "enable"])))
            (is (= ["exhaustruct"] (get-in parsed ["linters" "disable"])))
            (is (= ["comments"] (get-in parsed ["linters" "exclusions" "presets"])))
            (is (= ["gofmt"] (get-in parsed ["formatters" "enable"])))))

        (testing "clippy emits clippy-lints.toml, clippy.toml, and clippy.flags"
          (let [lints (:value (toml/parse-string (get files ".norma/stages/nix-check/clippy-lints.toml")))
                cfg (:value (toml/parse-string (get files ".norma/stages/nix-check/clippy.toml")))]
            (is (= {"level" "warn" "priority" -1} (get-in lints ["lints" "clippy" "pedantic"])))
            (is (= "1.80.0" (get cfg "msrv")))))

        (testing "statix, ruff, clj-kondo, rumdl, ast-grep, command-guard, and rubric-bundle all emit cleanly"
          (is (= {"disabled" ["repeated_keys"] "ignore" [".direnv" "result"]}
                 (:value (toml/parse-string (get files ".norma/stages/pre-commit/statix.toml")))))
          (is (result/ok? (toml/parse-string (get files ".norma/stages/pre-commit/ruff.toml"))))
          (is (result/ok? (edn/parse-string (get files ".norma/stages/pre-commit/clj-kondo.edn"))))
          (is (result/ok? (toml/parse-string (get files ".norma/stages/pre-commit/.rumdl.toml"))))
          (is (result/ok? (yaml/parse-string (get files ".norma/stages/pre-commit/sgconfig.yml"))))
          (let [cg (:value (yaml/parse-string (get files ".norma/stages/pre-tool/command-guard.yaml")))
                rule (first (get cg "rules"))]
            (is (= ["rm"] (get-in rule ["match" "commands"])))
            (is (= ["rm -rf /"] (get rule "deny_patterns")))
            (is (= ["echo"] (get rule "allow_commands"))))
          (is (result/ok? (yaml/parse-string (get files ".norma/stages/pre-push/rubrics.yaml")))))))))

(deftest shellcheck-legacy-shell-key-is-rejected-test
  (let [bad-catalog {"schema_version" "1.0"
                     "checks" [{"rule_id" "sh.bad.shell-key"
                                "tool" "shellcheck"
                                "modality" "deterministic"
                                "kind" "linter_rule"
                                "determinism" "deterministic"
                                "sandbox_safe" true
                                "cost_class" "fast"
                                "scope" "file"
                                "fragment" {"shell" "bash"}}]}
        res (catalog/ingest-catalog bad-catalog {:source "bad-shellcheck"})]
    (is (result/err? res))
    (is (some #(= :catalog/untrusted-command (:code %)) (:errors res)))))
