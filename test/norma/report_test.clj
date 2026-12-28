(ns norma.report-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.reconcile :as reconcile]
   [norma.report :as report]
   [norma.result :as result]
   [norma.schema :as schema]
   [norma.wiring :as wiring])
  (:import
   (com.networknt.schema InputFormat Schema SchemaRegistry SpecificationVersion)
   (java.io File)))

(set! *warn-on-reflection* true)

(def ^:private ^File sarif-schema-file
  (io/file "spec/fixtures/schemas/sarif-2.1.0.schema.json"))

(defn- compile-sarif-schema
  ^Schema []
  (let [^SchemaRegistry registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)]
    (.getSchema registry (slurp sarif-schema-file))))

(def ^:private sample-blocking-stage-run
  (report/build-stage-run-ir
   {:stage "pre-tool"
    :wiring_status "verified"
    :fail_policy "fail_closed"
    :duration_ms 14
    :findings [{"rule_id" "sec/no-rm-rf"
                "tool" "command-guard"
                "severity" "error"
                "message" "Destructive rm -rf is blocked"
                "enforcement_strength" "deterministic"
                "path" "scripts/deploy.sh"
                "line" 12
                "column" 3
                "end_line" 12
                "end_column" 18}
               {"rule_id" "style/line-length"
                "tool" "rumdl"
                "severity" "warning"
                "message" "Line exceeds 120 characters"
                "enforcement_strength" "deterministic"
                "path" "README.md"
                "line" 42}]}))

(def ^:private sample-passing-stage-run
  (report/build-stage-run-ir
   {:stage "post-edit"
    :status "pass"
    :wiring_status "verified"
    :fail_policy "fail_open"
    :duration_ms 8
    :findings []
    :autofix_diff "--- a/src/app.py\n+++ b/src/app.py\n@@ -1 +1 @@\n-x=1\n+x = 1\n"}))

(deftest stage-run-ir-conforms-to-stage-report-schema-test
  (testing "build-stage-run-ir computes summary counts and validates against stage-report schema"
    (is (= :stage-run (:report_type sample-blocking-stage-run)))
    (let [sr (:stage_report sample-blocking-stage-run)]
      (is (= "fail" (get sr "status")))
      (is (= {"total" 2 "errors" 1 "warnings" 1 "advisory" 0 "fixed" 0 "skipped" 0}
             (get sr "summary")))
      (is (result/ok? (schema/validate "stage-report" sr))))))

(deftest sarif-2-1-0-schema-validation-test
  (testing "emitted SARIF 2.1.0 validates offline against OASIS SARIF 2.1.0 schema"
    (is (.isFile sarif-schema-file) "Offline SARIF 2.1.0 schema fixture must exist")
    (let [compiled (compile-sarif-schema)]
      (doseq [[label ir] [["blocking-with-locations" sample-blocking-stage-run]
                          ["passing-empty" sample-passing-stage-run]]]
        (testing label
          (let [sarif-map (report/stage-run-ir->sarif-map ir)
                rendered (report/render ir "sarif")]
            (is (result/ok? rendered))
            (is (= report/sarif-schema-uri (get sarif-map "$schema")))
            (is (= "2.1.0" (get sarif-map "version")))
            (is (= "norma" (get-in sarif-map ["runs" 0 "tool" "driver" "name"])))
            (is (= (report/norma-version)
                   (get-in sarif-map ["runs" 0 "tool" "driver" "version"])))
            (let [errs (vec (.validate compiled ^String (:value rendered) InputFormat/JSON))]
              (is (empty? errs)
                  (str "SARIF 2.1.0 schema validation failed: " (pr-str (mapv str errs)))))))))

    (testing "SARIF result mapping preserves ruleId, level, message, and physicalLocation"
      (let [sarif-map (report/stage-run-ir->sarif-map sample-blocking-stage-run)
            results (get-in sarif-map ["runs" 0 "results"])
            r0 (first results)
            r1 (second results)]
        (is (= "sec/no-rm-rf" (get r0 "ruleId")))
        (is (= "error" (get r0 "level")))
        (is (= "Destructive rm -rf is blocked" (get-in r0 ["message" "text"])))
        (is (= {"artifactLocation" {"uri" "scripts/deploy.sh"}
                "region" {"startLine" 12 "startColumn" 3 "endLine" 12 "endColumn" 18}}
               (get-in r0 ["locations" 0 "physicalLocation"])))
        (is (= "warning" (get r1 "level")))))))

(deftest canonical-v1-protocol-contract-test
  (testing "canonical-v1 emits deterministic JSON envelope for deny and allow (with autofix_diff)"
    (let [deny-res (report/render sample-blocking-stage-run "canonical-v1")
          allow-res (report/render sample-passing-stage-run "canonical-v1")]
      (is (result/ok? deny-res))
      (let [{:keys [exit-code stdout stderr envelope]} (:value deny-res)
            parsed (:value (json/parse-string stdout))]
        (is (= 2 exit-code))
        (is (nil? stderr))
        (is (= "canonical-v1" (get envelope "protocol")))
        (is (= "deny" (get envelope "decision")))
        (is (= 2 (get envelope "exit_code")))
        (is (= envelope parsed)))

      (is (result/ok? allow-res))
      (let [{:keys [exit-code envelope]} (:value allow-res)]
        (is (= 0 exit-code))
        (is (= "allow" (get envelope "decision")))
        (is (string? (get envelope "autofix_diff"))))))

  (testing "parse-canonical-v1-request parses valid JSON and rejects missing stage"
    (is (result/ok? (report/parse-canonical-v1-request "{\"stage\":\"pre-tool\",\"tool\":\"Bash\"}")))
    (is (result/err? (report/parse-canonical-v1-request "{\"tool\":\"Bash\"}")))))

(deftest native-harness-envelopes-contract-test
  (testing "antigravity-cli MUST exit 0 with decision=deny JSON on policy block"
    (let [res (report/render-harness-envelope "antigravity-cli" sample-blocking-stage-run)]
      (is (result/ok? res))
      (let [{:keys [exit-code stdout stderr envelope]} (:value res)]
        (is (= 0 exit-code) "antigravity-cli policy deny MUST use exit code 0")
        (is (nil? stderr))
        (is (= "deny" (get envelope "decision")))
        (is (string? (get envelope "reason")))
        (is (= envelope (:value (json/parse-string stdout)))))))

  (testing "claude-code exits 2 with stderr and permissionDecision=deny on block"
    (let [res (report/render-harness-envelope "claude-code" sample-blocking-stage-run)]
      (is (result/ok? res))
      (let [{:keys [exit-code stderr envelope]} (:value res)]
        (is (= 2 exit-code))
        (is (string? stderr))
        (is (false? (get envelope "continue")))
        (is (= "block" (get envelope "decision")))
        (is (= "deny" (get-in envelope ["hookSpecificOutput" "permissionDecision"]))))))

  (testing "codex exits 2 with stopReason and permissionDecision=deny on block"
    (let [res (report/render-harness-envelope "codex" sample-blocking-stage-run)]
      (is (result/ok? res))
      (let [{:keys [exit-code stderr envelope]} (:value res)]
        (is (= 2 exit-code))
        (is (string? stderr))
        (is (false? (get envelope "continue")))
        (is (string? (get envelope "stopReason")))
        (is (= "deny" (get-in envelope ["hookSpecificOutput" "permissionDecision"]))))))

  (testing "grok-build exits 2 with decision=deny and permissionDecision=deny on block"
    (let [res (report/render-harness-envelope "grok-build" sample-blocking-stage-run)]
      (is (result/ok? res))
      (let [{:keys [exit-code stderr envelope]} (:value res)]
        (is (= 2 exit-code))
        (is (string? stderr))
        (is (false? (get envelope "continue")))
        (is (= "deny" (get envelope "decision")))
        (is (= "deny" (get-in envelope ["hookSpecificOutput" "permissionDecision"]))))))

  (testing "all four native harnesses exit 0 on passing stage run and attach autofix_diff context"
    (doseq [h ["claude-code" "antigravity-cli" "codex" "grok-build"]]
      (let [res (report/render-harness-envelope h sample-passing-stage-run)]
        (is (result/ok? res))
        (is (= 0 (:exit-code (:value res))))
        (is (nil? (:stderr (:value res))))))))

(deftest humble-renderers-across-all-report-types-test
  (let [diff-ir (report/build-diff-ir
                 (:value (reconcile/diff-state {:norma {".norma/check-plan.yaml" "a\n"}} {})))
        wiring-ir (report/build-audit-wiring-ir
                   (:value (wiring/audit-wiring {:bindings [{:target "lefthook"
                                                             :target_kind "git_runner"
                                                             :stage "pre-commit"}]
                                                 :observed-files {}})))
        explain-ir (report/build-explain-ir
                    {:targets {:harnesses ["claude-code"] :forge "local-nix" :git_runner "lefthook"}
                     :rules {"clj/unused-var" {:decisions {"mode" {:value "error"}}
                                               :placements [{:stage "pre-commit"
                                                             :wiring_status "verified"
                                                             :enforcement_strength "deterministic"}]
                                               :has_non_bypassable_anchor true}}
                     :defense_in_depth []})
        config-ir (report/build-config-show-ir (:value (defaults/load-shipped-defaults)) {})]
    (doseq [[label ir] [["stage-run" sample-blocking-stage-run]
                        ["diff" diff-ir]
                        ["audit-wiring" wiring-ir]
                        ["explain" explain-ir]
                        ["config-show" config-ir]]]
      (testing label
        (let [human (report/render ir "human")
              yml (report/render ir "yaml")
              jsn (report/render ir "json")
              md (report/render ir "markdown-comment")]
          (is (result/ok? human))
          (is (str/ends-with? (:value human) "\n"))
          (is (result/ok? yml))
          (is (result/ok? (yaml/parse-string (:value yml))))
          (is (result/ok? jsn))
          (is (result/ok? (json/parse-string (:value jsn))))
          (is (result/ok? md))
          (is (str/ends-with? (:value md) "\n")))))))
