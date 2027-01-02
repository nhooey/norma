(ns norma.sarif-test
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.report :as report]
   [norma.result :as result]
   [norma.sarif :as sarif]
   [norma.shell.runner :as runner])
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

(deftest parse-sarif-basic-and-metrics-test
  (testing "parse-sarif extracts findings, locations, fingerprints, baselineState, and norma_metrics"
    (let [doc {"version" "2.1.0"
               "runs" [{"tool" {"driver" {"name" "deadnix"}}
                        "properties" {"norma_metrics" {"unused_bindings" 4
                                                       "complexity_max" 12.5}}
                        "results" [{"ruleId" "nix/unused-binding"
                                    "kind" "fail"
                                    "level" "error"
                                    "message" {"text" "Unused binding 'foo'"}
                                    "partialFingerprints" {"primaryLocationLineHash" "abc123"}
                                    "baselineState" "new"
                                    "locations" [{"physicalLocation"
                                                  {"artifactLocation" {"uri" "flake.nix"}
                                                   "region" {"startLine" 14 "startColumn" 3}}}]}
                                   {"ruleId" "nix/review-note"
                                    "kind" "review"
                                    "level" "none"
                                    "message" {"text" "Consider simplifying overlay"}}]}]}
          res (sarif/parse-sarif doc)]
      (is (result/ok? res))
      (let [{:keys [findings metrics]} (:value res)]
        (is (= 2 (count findings)))
        (is (= {"complexity_max" 12.5 "unused_bindings" 4} metrics))
        (is (= "deadnix" (get-in findings [0 "tool"])))
        (is (= "error" (get-in findings [0 "severity"])))
        (is (= "fail" (get-in findings [0 "kind"])))
        (is (= "flake.nix" (get-in findings [0 "path"])))
        (is (= 14 (get-in findings [0 "line"])))
        (is (= {"primaryLocationLineHash" "abc123"} (get-in findings [0 "partial_fingerprints"])))
        (is (= "new" (get-in findings [0 "baseline_state"])))
        (is (= "advisory" (get-in findings [1 "severity"])))
        (is (= "review" (get-in findings [1 "kind"])))))))

(deftest parse-sarif-malformed-rejection-test
  (testing "rejects invalid version, missing runs, and non-numeric norma_metrics"
    (is (result/err? (sarif/parse-sarif {"version" "2.0.0" "runs" []})))
    (is (result/err? (sarif/parse-sarif {"version" "2.1.0" "runs" []})))
    (is (result/err? (sarif/parse-sarif "not json")))
    (let [bad-metrics (sarif/parse-sarif
                       {"version" "2.1.0"
                        "runs" [{"tool" {"driver" {"name" "t"}}
                                 "properties" {"norma_metrics" {"loc" "not-a-number"}}
                                 "results" []}]})]
      (is (result/err? bad-metrics))
      (is (= :sarif/invalid-metrics (:code (first (:errors bad-metrics))))))))

(defspec sarif-roundtrip-schema-conformance-property 30
  (prop/for-all [rule-id (gen/elements ["audit/dead-code" "audit/complexity" "style/hint"])
                 sev (gen/elements ["error" "warning" "advisory"])
                 line (gen/choose 1 500)
                 metric-val (gen/choose 0 100)]
                (let [kind (if (= sev "advisory") "review" "fail")
                      ir (report/build-stage-run-ir
                          {:stage "periodic"
                           :findings [{"rule_id" rule-id
                                       "tool" "auditor"
                                       "severity" sev
                                       "kind" kind
                                       "message" "audit finding"
                                       "enforcement_strength" "deterministic"
                                       "path" "src/a.clj"
                                       "line" line}]
                           :metrics {"hotspot_count" metric-val}})
                      sarif-json (:value (report/render ir "sarif"))
                      compiled (compile-sarif-schema)
                      schema-errs (vec (.validate compiled ^String sarif-json InputFormat/JSON))
                      reparsed (sarif/parse-sarif sarif-json {:tool "auditor"})]
                  (and (empty? schema-errs)
                       (result/ok? reparsed)
                       (= 1 (count (:findings (:value reparsed))))
                       (= {"hotspot_count" metric-val} (:metrics (:value reparsed)))))))

(deftest phase1-sarif-adapter-to-phase2-rubric-bundle-test
  (let [tmp-dir (fs/create-temp-dir {:prefix "norma-phase2-"})
        norma-dir (fs/path tmp-dir ".norma")
        stage-dir (fs/path norma-dir "stages" "periodic")]
    (try
      (fs/create-dirs stage-dir)
      ;; Write check-plan with custom SARIF adapter tool + rubric-bundle
      (spit (str (fs/path norma-dir "check-plan.yaml"))
            (:value
             (yaml/emit-string
              {"schema_version" "1.0"
               "stages" {"periodic" {"enforcement_bucket" "periodic"
                                     "timeout_ms" 30000
                                     "fail_policy" "fail_open"
                                     "tools" {"auditor" {"config_file" "auditor.yaml"
                                                         "config_format" "yaml"
                                                         "rules" ["audit/complexity"]
                                                         "rule_modes" {"audit/complexity" "review"}
                                                         "autofix" "none"
                                                         "shared_build_cache" false}
                                              "rubric-bundle" {"config_file" "rubric-bundle.yaml"
                                                               "config_format" "yaml"
                                                               "rules" ["judge/hotspot-review"]
                                                               "rule_modes" {"judge/hotspot-review" "review"}
                                                               "autofix" "none"
                                                               "shared_build_cache" false}}}}})))
      (spit (str (fs/path stage-dir "auditor.yaml")) "threshold: 10\n")
      (spit (str (fs/path stage-dir "rubric-bundle.yaml"))
            (:value
             (yaml/emit-string
              {"schema_version" "1.0"
               "stage" "periodic"
               "rubrics" [{"rule_id" "judge/hotspot-review"
                           "kind" "hybrid_gate"
                           "delegate_kind" "prompt_judge"
                           "mode" "review"
                           "failure_policy" "advisory"
                           "trigger" {"from_rules" ["audit/complexity"]
                                      "metric_thresholds" {"complexity_max" {">" 10}}}
                           "rubric" "Review high complexity hotspots"}]})))
      (let [runners-file (fs/path tmp-dir "runners.yaml")
            _ (spit (str runners-file)
                    (:value
                     (yaml/emit-string
                      {"tools" {"auditor" {"argv" ["auditor-bin"]
                                           "protocol" "sarif-2.1.0"
                                           "input" "stdin_json"
                                           "config_flag" "--config"}}
                       "runners" {"prompt_judge" {"argv" ["judge-bin"]}}})))
            captured-stdin (atom nil)
            exec-stub (fn [argv {:keys [stdin]}]
                        (case (first argv)
                          "auditor-bin"
                          (result/ok
                           {:exit 0
                            :err ""
                            :out (:value
                                  (json/emit-string
                                   {"version" "2.1.0"
                                    "runs" [{"tool" {"driver" {"name" "auditor"}}
                                             "properties" {"norma_metrics" {"complexity_max" 18}}
                                             "results" [{"ruleId" "audit/complexity"
                                                         "kind" "review"
                                                         "level" "none"
                                                         "message" {"text" "Cyclomatic complexity 18"}
                                                         "locations" [{"physicalLocation"
                                                                       {"artifactLocation" {"uri" "src/core.clj"}
                                                                        "region" {"startLine" 22}}}]}]}]}))})

                          "judge-bin"
                          (do
                            (reset! captured-stdin (:value (json/parse-string stdin)))
                            (result/ok
                             {:exit 0
                              :err ""
                              :out (:value
                                    (json/emit-string
                                     {"verdict" "review"
                                      "reason" "Split function into two pure helpers"}))}))

                          (result/err :runner/exec-failed (str "Unexpected binary: " (first argv)))))
            res (runner/run-stage! {:stage "periodic"
                                    :norma-dir (str norma-dir)
                                    :repo-dir (str tmp-dir)
                                    :runners-config (str runners-file)
                                    :exec-fn exec-stub})]
        (is (result/ok? res) (str "run-stage! failed: " (:errors res)))
        (let [sr (:stage_report (:value res))]
          (is (= "pass" (get sr "status")))
          (is (= {"complexity_max" 18} (get sr "metrics")))
          (is (= 2 (count (get sr "findings"))))
          (is (= 2 (get-in sr ["summary" "advisory"])))
          (is (some? @captured-stdin) "Phase-2 judge must be invoked when Phase-1 trigger matches")
          (is (= 1 (count (get-in @captured-stdin ["evidence" "findings"]))))
          (is (= {"complexity_max" 18} (get-in @captured-stdin ["evidence" "metrics"]))))

        (testing "unconfigured custom tool fails closed with :runner/untrusted-tool"
          (let [unconfigured-res (runner/run-stage! {:stage "periodic"
                                                     :norma-dir (str norma-dir)
                                                     :repo-dir (str tmp-dir)
                                                     :exec-fn exec-stub})]
            (is (result/err? unconfigured-res))
            (is (= :runner/untrusted-tool (:code (first (:errors unconfigured-res))))))))
      (finally
        (fs/delete-tree tmp-dir)))))
