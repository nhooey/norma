(ns norma.compose-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [norma.capabilities :as caps]
   [norma.codec.edn :as edn]
   [norma.codec.toml :as toml]
   [norma.codec.yaml :as yaml]
   [norma.compose :as compose]
   [norma.resolve :as resolve]
   [norma.result :as result]
   [norma.targets.ast-grep :as ast-grep]
   [norma.targets.clj-kondo :as clj-kondo]
   [norma.targets.golangci-lint :as golangci-lint]
   [norma.targets.ruff :as ruff]
   [norma.targets.rumdl :as rumdl]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- resolved-entry
  ([rule-id tool fragment]
   (resolved-entry rule-id tool fragment "error"))
  ([rule-id tool fragment mode]
   {:rule_id rule-id
    :mode mode
    :autofix "none"
    :rule {"rule_id" rule-id
           "modality" "deterministic"
           "kind" (if (= tool "ast-grep") "ast_pattern" "linter_rule")
           "tool" tool
           "determinism" "deterministic"
           "sandbox_safe" true
           "cost_class" "fast"
           "scope" "file"
           "supports_scopes" ["file" "changed_files" "package" "repo"]
           "fragment" fragment}}))

(def ^:private pinned-registry-delay
  (delay
    (let [specs-dir (caps/default-harness-specs-dir)
          res (caps/load-registry (cond-> {}
                                    specs-dir (assoc :harness-specs-dir specs-dir)))]
      (when-not (result/ok? res)
        (throw (ex-info "Failed to load pinned capability registry" {:errors (:errors res)})))
      (:value res))))

;; ---------------------------------------------------------------------------
;; 1. Unit tests for all 5 MVP pilot & self-hosting composers
;; ---------------------------------------------------------------------------

(deftest clj-kondo-composer-test
  (let [rules [(resolved-entry "clj/unresolved-symbol" "clj-kondo"
                               {"linters" {"unresolved-symbol" {"level" "error"}}
                                "config" {"output" {"progress" false}
                                          "lint-as" {"norma.result/let-ok" "clojure.core/let"}}})
               (resolved-entry "clj/unused-binding" "clj-kondo"
                               {"linters" {"unused-binding" {}}}
                               "warn")]
        res (clj-kondo/compose-stage {:stage "pre-commit"} rules)]
    (is (result/ok? res))
    (let [content (get-in res [:value "clj-kondo.edn"])
          parsed (edn/parse-string content)]
      (is (string? content))
      (is (result/ok? parsed))
      (is (= {:lint-as {'norma.result/let-ok 'clojure.core/let}
              :linters {:unresolved-symbol {:level :error}
                        :unused-binding {:level :warning}}
              :output {:progress false}}
             (:value parsed))))))

(deftest rumdl-composer-test
  (let [rules [(resolved-entry "md/heading-increment" "rumdl"
                               {"enable" ["MD001" "MD013"]
                                "config" {"line_length" 120
                                          "MD013" {"line-length" 120}}})
               (resolved-entry "md/no-inline-html-off" "rumdl"
                               {"disable" ["MD033"]
                                "config" {"global" {"flavor" "standard"}}})]
        res (rumdl/compose-stage {:stage "pre-commit"} rules)]
    (is (result/ok? res))
    (let [content (get-in res [:value ".rumdl.toml"])
          parsed (toml/parse-string content)]
      (is (string? content))
      (is (result/ok? parsed))
      (is (= {"global" {"enable" ["MD001" "MD013"]
                        "disable" ["MD033"]
                        "flavor" "standard"
                        "line_length" 120}
              "MD013" {"line-length" 120}}
             (:value parsed))))))

(deftest ast-grep-composer-test
  (let [rules [(resolved-entry "go/no-fmt-println" "ast-grep"
                               {"language" "go"
                                "rule" {"pattern" "fmt.Println($$$ARGS)"}
                                "message" "Avoid fmt.Println in library code"
                                "severity" "warning"
                                "files" ["**/*.go"]
                                "ignores" ["**/*_test.go"]})
               (resolved-entry "py/no-bare-except" "ast-grep"
                               {"language" "python"
                                "rule" {"pattern" "except:\n  $$$BODY"}
                                "message" "Avoid bare except clauses"
                                "fix" "except Exception:\n  $$$BODY"})]
        res (ast-grep/compose-stage {:stage "pre-commit"} rules)]
    (is (result/ok? res))
    (let [files (:value res)
          sg (yaml/parse-string (get files "sgconfig.yml"))
          r1 (yaml/parse-string (get files "ast-grep-rules/go-no-fmt-println.yml"))
          r2 (yaml/parse-string (get files "ast-grep-rules/py-no-bare-except.yml"))]
      (is (= ["ast-grep-rules/go-no-fmt-println.yml"
              "ast-grep-rules/py-no-bare-except.yml"
              "sgconfig.yml"]
             (vec (keys files))))
      (is (result/ok? sg))
      (is (= {"ruleDirs" ["ast-grep-rules"]} (:value sg)))
      (is (result/ok? r1))
      (is (= "go-no-fmt-println" (get-in r1 [:value "id"])))
      (is (= "warning" (get-in r1 [:value "severity"])))
      (is (result/ok? r2))
      (is (= "error" (get-in r2 [:value "severity"])))
      (is (= "except Exception:\n  $$$BODY" (get-in r2 [:value "fix"]))))))

(deftest ruff-composer-test
  (let [rules [(resolved-entry "py/pyflakes-and-up" "ruff"
                               {"select" ["F" "UP"]
                                "ignore" ["E501"]
                                "per_file_ignores" {"tests/*.py" ["S101"]}
                                "options" {"line-length" 100
                                           "target-version" "py312"}})
               (resolved-entry "py/bugbear" "ruff"
                               {"extend_select" ["B"]
                                "per_file_ignores" {"tests/*.py" ["PLR2004"]}
                                "options" {"line-length" 100}})]
        res (ruff/compose-stage {:stage "pre-commit"} rules)]
    (is (result/ok? res))
    (let [content (get-in res [:value "ruff.toml"])
          parsed (toml/parse-string content)]
      (is (string? content))
      (is (result/ok? parsed))
      (is (= {"line-length" 100
              "target-version" "py312"
              "lint" {"select" ["F" "UP"]
                      "extend-select" ["B"]
                      "ignore" ["E501"]
                      "per-file-ignores" {"tests/*.py" ["PLR2004" "S101"]}}}
             (:value parsed))))))

(deftest golangci-lint-v2-composer-test
  (let [rules [(resolved-entry "go/errcheck" "golangci-lint"
                               {"default" "standard"
                                "enable" ["bodyclose" "errcheck"]
                                "disable" ["exhaustruct"]
                                "settings" {"errcheck" {"check-type-assertions" true}}
                                "exclusions" {"presets" ["comments"]
                                              "rules" [{"path" "_test\\.go" "linters" ["errcheck"]}]}
                                "formatters" {"enable" ["gofmt"]
                                              "settings" {"gofmt" {"simplify" true}}}})
               (resolved-entry "go/govet" "golangci-lint"
                               {"default" "standard"
                                "enable" ["govet" "staticcheck"]
                                "settings" {"govet" {"enable" ["shadow"]}}
                                "exclusions" {"presets" ["std-error-handling"]}
                                "formatters" {"enable" ["goimports"]}})]
        res (golangci-lint/compose-stage {:stage "nix-check"} rules)]
    (is (result/ok? res) (str "Errors: " (:errors res)))
    (let [content (get-in res [:value ".golangci.yaml"])
          parsed (yaml/parse-string content)]
      (is (string? content))
      (is (or (str/includes? content "version: '2'")
              (str/includes? content "version: \"2\"")))
      (is (result/ok? parsed))
      (is (= {"version" "2"
              "linters" {"default" "standard"
                         "enable" ["bodyclose" "errcheck" "govet" "staticcheck"]
                         "disable" ["exhaustruct"]
                         "settings" {"errcheck" {"check-type-assertions" true}
                                     "govet" {"enable" ["shadow"]}}
                         "exclusions" {"presets" ["comments" "std-error-handling"]
                                       "rules" [{"path" "_test\\.go" "linters" ["errcheck"]}]}}
              "formatters" {"enable" ["gofmt" "goimports"]
                            "settings" {"gofmt" {"simplify" true}}}}
             (:value parsed)))))

  (testing "golangci-lint defaults to \"none\" when no fragment declares default"
    (let [res (golangci-lint/compose-stage
               {:stage "nix-check"}
               [(resolved-entry "go/bodyclose" "golangci-lint" {"enable" ["bodyclose"]})])
          parsed (yaml/parse-string (get-in res [:value ".golangci.yaml"]))]
      (is (result/ok? res))
      (is (= {"version" "2"
              "linters" {"default" "none"
                         "enable" ["bodyclose"]}}
             (:value parsed))))))

;; ---------------------------------------------------------------------------
;; 2. Fail-closed :compose/conflict diagnostics naming both rule IDs
;; ---------------------------------------------------------------------------

(deftest conflict-detection-names-both-rule-ids-test
  (testing "ruff select/ignore overlap fails closed with both rule_ids"
    (let [res (ruff/compose-stage
               {:stage "pre-commit"}
               [(resolved-entry "py/enable-e501" "ruff" {"select" ["E501"]})
                (resolved-entry "py/ignore-e501" "ruff" {"ignore" ["E501"]})])]
      (is (result/err? res))
      (let [err (first (:errors res))]
        (is (= :compose/conflict (:code err)))
        (is (= ["py/enable-e501" "py/ignore-e501"] (:rule_ids err)))
        (is (str/includes? (:message err) "py/enable-e501"))
        (is (str/includes? (:message err) "py/ignore-e501")))))

  (testing "ruff mismatched scalar options fail closed with both rule_ids"
    (let [res (ruff/compose-stage
               {:stage "pre-commit"}
               [(resolved-entry "py/len-88" "ruff" {"select" ["E"] "options" {"line-length" 88}})
                (resolved-entry "py/len-120" "ruff" {"select" ["F"] "options" {"line-length" 120}})])]
      (is (result/err? res))
      (let [err (first (:errors res))]
        (is (= :compose/conflict (:code err)))
        (is (= ["py/len-120" "py/len-88"] (:rule_ids err)))
        (is (str/includes? (:message err) "py/len-88"))
        (is (str/includes? (:message err) "py/len-120")))))

  (testing "rumdl enable/disable overlap and config mismatch fail closed"
    (let [res (rumdl/compose-stage
               {:stage "pre-commit"}
               [(resolved-entry "md/enable-13" "rumdl" {"enable" ["MD013"] "config" {"line_length" 80}})
                (resolved-entry "md/disable-13" "rumdl" {"disable" ["MD013"] "config" {"line_length" 120}})])]
      (is (result/err? res))
      (is (= 2 (count (:errors res))))
      (is (every? #(= :compose/conflict (:code %)) (:errors res)))
      (is (every? #(= ["md/disable-13" "md/enable-13"] (:rule_ids %)) (:errors res)))))

  (testing "clj-kondo conflicting linter level fails closed"
    (let [res (clj-kondo/compose-stage
               {:stage "pre-commit"}
               [(resolved-entry "clj/unused-err" "clj-kondo" {"linters" {"unused-binding" {"level" "error"}}})
                (resolved-entry "clj/unused-off" "clj-kondo" {"linters" {"unused-binding" {"level" "off"}}})])]
      (is (result/err? res))
      (let [err (first (:errors res))]
        (is (= :compose/conflict (:code err)))
        (is (= ["clj/unused-err" "clj/unused-off"] (:rule_ids err))))))

  (testing "golangci-lint conflicting linter settings, enable/disable overlap, and default mismatch fail closed"
    (let [res (golangci-lint/compose-stage
               {:stage "nix-check"}
               [(resolved-entry "go/err-strict" "golangci-lint"
                                {"default" "standard"
                                 "enable" ["errcheck"]
                                 "settings" {"errcheck" {"check-type-assertions" true}}})
                (resolved-entry "go/err-loose" "golangci-lint"
                                {"default" "none"
                                 "disable" ["errcheck"]
                                 "settings" {"errcheck" {"check-type-assertions" false}}})])]
      (is (result/err? res))
      (is (= 3 (count (:errors res))))
      (is (every? #(= :compose/conflict (:code %)) (:errors res)))
      (is (every? #(= ["go/err-loose" "go/err-strict"] (:rule_ids %)) (:errors res)))))

  (testing "ast-grep slug collision fails closed with both rule_ids"
    (let [res (ast-grep/compose-stage
               {:stage "pre-commit"}
               [(resolved-entry "go/no-fmt" "ast-grep"
                                {"language" "go" "rule" {"pattern" "fmt.Print($A)"} "message" "m1"})
                (resolved-entry "go:no-fmt" "ast-grep"
                                {"language" "go" "rule" {"pattern" "fmt.Println($A)"} "message" "m2"})])]
      (is (result/err? res))
      (let [err (first (:errors res))]
        (is (= :compose/conflict (:code err)))
        (is (= ["go/no-fmt" "go:no-fmt"] (:rule_ids err)))))))

;; ---------------------------------------------------------------------------
;; 3. Staged separation (lean vs heavy), root projections, and registry dispatch
;; ---------------------------------------------------------------------------

(deftest lean-vs-heavy-stage-separation-and-root-projection-test
  (let [reg @pinned-registry-delay
        catalog {"schema_version" "1.0"
                 "checks"
                 [{"rule_id" "py/fast-syntax"
                   "modality" "deterministic"
                   "kind" "linter_rule"
                   "tool" "ruff"
                   "determinism" "deterministic"
                   "sandbox_safe" true
                   "cost_class" "fast"
                   "scope" "file"
                   "supports_scopes" ["file" "changed_files" "package" "repo"]
                   "fragment" {"select" ["E" "F"]}
                   "default_placement" {"stages" ["pre-commit" "nix-check"] "mode" "error"}}
                  {"rule_id" "py/heavy-security"
                   "modality" "deterministic"
                   "kind" "linter_rule"
                   "tool" "ruff"
                   "determinism" "deterministic"
                   "sandbox_safe" true
                   "cost_class" "slow"
                   "scope" "repo"
                   "supports_scopes" ["repo"]
                   "fragment" {"select" ["S" "B"]}
                   "default_placement" {"stages" ["nix-check"] "mode" "error"}}
                  {"rule_id" "clj/self-host-lint"
                   "modality" "deterministic"
                   "kind" "linter_rule"
                   "tool" "clj-kondo"
                   "determinism" "deterministic"
                   "sandbox_safe" true
                   "cost_class" "fast"
                   "scope" "file"
                   "supports_scopes" ["file" "changed_files" "package" "repo"]
                   "fragment" {"linters" {"unresolved-symbol" {"level" "error"}}}
                   "default_placement" {"stages" ["pre-commit" "nix-check"] "mode" "error"}}
                  {"rule_id" "md/self-host-docs"
                   "modality" "deterministic"
                   "kind" "linter_rule"
                   "tool" "rumdl"
                   "determinism" "deterministic"
                   "sandbox_safe" true
                   "cost_class" "fast"
                   "scope" "file"
                   "supports_scopes" ["file" "changed_files" "package" "repo"]
                   "fragment" {"enable" ["MD001"]}
                   "default_placement" {"stages" ["pre-commit"] "mode" "error"}}
                  {"rule_id" "go/heavy-lint"
                   "modality" "deterministic"
                   "kind" "linter_rule"
                   "tool" "golangci-lint"
                   "determinism" "deterministic"
                   "sandbox_safe" true
                   "cost_class" "medium"
                   "scope" "package"
                   "supports_scopes" ["package" "repo"]
                   "fragment" {"enable" ["errcheck" "govet"]}
                   "default_placement" {"stages" ["nix-check"] "mode" "error"}}]}
        policy {"schema_version" "1.0"
                "targets" {"forge" "local-nix"
                           "git_runner" "lefthook"}
                "defaults" {"root_projection" "extend"}}
        resolved (resolve/resolve-policy {:catalog catalog
                                          :policy policy
                                          :registry reg})
        composed (compose/compose-resolution resolved)]
    (is (result/ok? resolved) (str "Resolve errors: " (:errors resolved)))
    (is (result/ok? composed) (str "Compose errors: " (:errors composed)))
    (let [{:keys [files root-projections]} (:value composed)
          pre-commit-ruff (:value (toml/parse-string (get files ".norma/stages/pre-commit/ruff.toml")))
          nix-check-ruff (:value (toml/parse-string (get files ".norma/stages/nix-check/ruff.toml")))
          root-ruff (:value (toml/parse-string (get root-projections "ruff.toml")))]
      (testing "lean pre-commit ruff config contains only fast rules while nix-check includes heavy rules"
        (is (= ["E" "F"] (get-in pre-commit-ruff ["lint" "select"])))
        (is (= ["B" "E" "F" "S"] (get-in nix-check-ruff ["lint" "select"]))))

      (testing "emitted file paths are deterministically sorted"
        (is (= (sort (keys files)) (keys files)))
        (is (= (sort (keys root-projections)) (keys root-projections))))

      (testing "root projections emit Ruff extend pointer and root-synced clj-kondo/golangci/rumdl configs"
        (is (= {"extend" ".norma/stages/pre-commit/ruff.toml"} root-ruff))
        (is (= (get files ".norma/stages/pre-commit/clj-kondo.edn")
               (get root-projections ".clj-kondo/config.edn")))
        (is (= (get files ".norma/stages/nix-check/.golangci.yaml")
               (get root-projections ".golangci.yaml")))
        (is (= (get files ".norma/stages/pre-commit/.rumdl.toml")
               (get root-projections ".rumdl.toml")))))))

(deftest register-target-and-unknown-target-test
  (testing "unknown target fails closed with :compose/unknown-target"
    (let [res (compose/compose-stage-buckets
               {"pre-commit" {"custom-linter" [(resolved-entry "x/1" "custom-linter" {"a" 1})]}})]
      (is (result/err? res))
      (is (= :compose/unknown-target (:code (first (:errors res)))))))

  (testing "register-target extends pure registry immutably"
    (let [custom-spec {:id "custom-linter"
                       :shared-build-cache? false
                       :compose (fn [_ctx rules]
                                  (result/ok (sorted-map "custom.txt" (str (count rules) "\n"))))}
          reg (compose/register-target compose/default-registry custom-spec)
          res (compose/compose-stage-buckets
               {"pre-commit" {"custom-linter" [(resolved-entry "x/1" "custom-linter" {})]}}
               {:registry reg})]
      (is (not (contains? compose/default-registry "custom-linter")))
      (is (result/ok? res))
      (is (= {".norma/stages/pre-commit/custom.txt" "1\n"}
             (get-in res [:value :files]))))))

;; ---------------------------------------------------------------------------
;; 4. Property-based tests: commutativity, associativity, idempotence, round-trip
;; ---------------------------------------------------------------------------

(def ^:private gen-ruff-rules
  (gen/let [n (gen/choose 1 6)
            codes (gen/vector-distinct (gen/elements ["B" "C" "E" "F" "I" "N" "S" "UP" "W"])
                                       {:min-elements 2 :max-elements 9})
            split-idx (gen/choose 1 (dec (count codes)))
            line-len (gen/elements [80 88 100 120])]
    (let [sel-pool (subvec codes 0 split-idx)
          ign-pool (subvec codes split-idx)]
      (mapv (fn [idx]
              (resolved-entry
               (str "py/rule-" idx)
               "ruff"
               {"select" [(nth sel-pool (mod idx (count sel-pool)))]
                "ignore" [(nth ign-pool (mod idx (count ign-pool)))]
                "options" {"line-length" line-len}}))
            (range n)))))

(def ^:private gen-rumdl-rules
  (gen/let [n (gen/choose 1 6)
            codes (gen/vector-distinct (gen/elements ["MD001" "MD003" "MD007" "MD013" "MD022" "MD033"])
                                       {:min-elements 2 :max-elements 6})
            split-idx (gen/choose 1 (dec (count codes)))
            line-len (gen/elements [80 100 120])]
    (let [en-pool (subvec codes 0 split-idx)
          dis-pool (subvec codes split-idx)]
      (mapv (fn [idx]
              (resolved-entry
               (str "md/rule-" idx)
               "rumdl"
               {"enable" [(nth en-pool (mod idx (count en-pool)))]
                "disable" [(nth dis-pool (mod idx (count dis-pool)))]
                "config" {"line_length" line-len}}))
            (range n)))))

(def ^:private gen-clj-kondo-rules
  (gen/let [linters (gen/vector-distinct
                     (gen/elements ["unresolved-symbol" "unused-binding" "unused-namespace"
                                    "redundant-let" "shadowed-var"])
                     {:min-elements 1 :max-elements 5})
            level (gen/elements ["error" "warning"])]
    (mapv (fn [idx l]
            (resolved-entry
             (str "clj/rule-" idx)
             "clj-kondo"
             {"linters" {l {"level" level}}
              "config" {"output" {"progress" false}}}))
          (range)
          linters)))

(def ^:private gen-ast-grep-rules
  (gen/let [n (gen/choose 1 5)
            lang (gen/elements ["go" "python" "clojure"])]
    (mapv (fn [idx]
            (resolved-entry
             (str lang "/rule-" idx)
             "ast-grep"
             {"language" lang
              "rule" {"pattern" (str "fn_" idx "($A)")}
              "message" (str "Avoid fn_" idx)}))
          (range n))))

(def ^:private gen-golangci-rules
  (gen/let [linters (gen/vector-distinct
                     (gen/elements ["errcheck" "govet" "ineffassign" "staticcheck" "unused"])
                     {:min-elements 1 :max-elements 5})
            default-mode (gen/elements ["none" "standard"])
            check-ta gen/boolean]
    (mapv (fn [idx l]
            (resolved-entry
             (str "go/rule-" idx)
             "golangci-lint"
             (cond-> {"default" default-mode
                      "enable" [l]}
               (= l "errcheck") (assoc "settings" {"errcheck" {"check-type-assertions" check-ta}}))))
          (range)
          linters)))

(defn- round-trip-all-files?
  [files]
  (every?
   (fn [[path content]]
     (cond
       (str/ends-with? path ".toml") (result/ok? (toml/parse-string content))
       (or (str/ends-with? path ".yml") (str/ends-with? path ".yaml")) (result/ok? (yaml/parse-string content))
       (str/ends-with? path ".edn") (result/ok? (edn/parse-string content))
       :else (string? content)))
   files))

(defn- check-algebraic-laws
  [{:keys [compose-stage rules->state combine-states emit-state]} rules shuffled]
  (let [r1 (compose-stage {:stage "pre-commit"} rules)
        r-shuf (compose-stage {:stage "pre-commit"} shuffled)
        r-idem (compose-stage {:stage "pre-commit"} (into rules rules))
        n (count rules)
        a (subvec rules 0 (quot n 3))
        b (subvec rules (quot n 3) (quot (* 2 n) 3))
        c (subvec rules (quot (* 2 n) 3))
        sa (rules->state a)
        sb (rules->state b)
        sc (rules->state c)
        r-assoc-l (emit-state (combine-states (combine-states sa sb) sc))
        r-assoc-r (emit-state (combine-states sa (combine-states sb sc)))]
    (and (result/ok? r1)
         (= r1 r-shuf)
         (= r1 r-idem)
         (= r1 r-assoc-l)
         (= r-assoc-l r-assoc-r)
         (round-trip-all-files? (:value r1)))))

(defn- gen-with-shuffle
  [g]
  (gen/let [xs g
            shuf (gen/shuffle xs)]
    [xs shuf]))

(defspec ruff-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-ruff-rules)]
                (check-algebraic-laws {:compose-stage ruff/compose-stage
                                       :rules->state ruff/rules->state
                                       :combine-states ruff/combine-states
                                       :emit-state ruff/emit-state}
                                      rules
                                      shuffled)))

(defspec rumdl-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-rumdl-rules)]
                (check-algebraic-laws {:compose-stage rumdl/compose-stage
                                       :rules->state rumdl/rules->state
                                       :combine-states rumdl/combine-states
                                       :emit-state rumdl/emit-state}
                                      rules
                                      shuffled)))

(defspec clj-kondo-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-clj-kondo-rules)]
                (check-algebraic-laws {:compose-stage clj-kondo/compose-stage
                                       :rules->state clj-kondo/rules->state
                                       :combine-states clj-kondo/combine-states
                                       :emit-state clj-kondo/emit-state}
                                      rules
                                      shuffled)))

(defspec ast-grep-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-ast-grep-rules)]
                (check-algebraic-laws {:compose-stage ast-grep/compose-stage
                                       :rules->state ast-grep/rules->state
                                       :combine-states ast-grep/combine-states
                                       :emit-state ast-grep/emit-state}
                                      rules
                                      shuffled)))

(defspec golangci-lint-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-golangci-rules)]
                (check-algebraic-laws {:compose-stage golangci-lint/compose-stage
                                       :rules->state golangci-lint/rules->state
                                       :combine-states golangci-lint/combine-states
                                       :emit-state golangci-lint/emit-state}
                                      rules
                                      shuffled)))
