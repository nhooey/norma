(ns norma.baseline-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [norma.baseline :as baseline]
   [norma.cli :as cli]
   [norma.codec.yaml :as yaml]
   [norma.report :as report]))

(set! *warn-on-reflection* true)

(deftest content-fingerprint-stability-across-shifted-lines-test
  (testing "content-anchored fingerprint stays identical when line numbers shift"
    (let [lines-v1 ["(ns demo)"
                    "(defn f [x]"
                    "  (eval x))"
                    "(defn g [] 1)"]
          lines-v2 ["(ns demo)"
                    ";; added comment 1"
                    ";; added comment 2"
                    "(defn f [x]"
                    "  (eval x))"
                    "(defn g [] 1)"]
          f1 {"rule_id" "sec/no-eval" "tool" "ast-grep" "severity" "error"
              "path" "src/demo.clj" "line" 3 "message" "Avoid eval"}
          f2 (assoc f1 "line" 5)
          fp1 (baseline/compute-fingerprint f1 (constantly lines-v1))
          fp2 (baseline/compute-fingerprint f2 (constantly lines-v2))]
      (is (= (:fingerprint fp1) (:fingerprint fp2)))
      (is (string? (get-in fp1 [:partial_fingerprints baseline/fingerprint-key])))))

  (testing "preserves upstream primaryLocationLineHash when present"
    (let [f {"rule_id" "r/1" "tool" "t" "severity" "error" "message" "m"
             "partial_fingerprints" {"primaryLocationLineHash" "upstream-hash-42"}}
          fp (baseline/compute-fingerprint f)]
      (is (= "upstream-hash-42" (:fingerprint fp))))))

(deftest baseline-diff-states-ratchet-and-metrics-test
  (let [base-finding {"rule_id" "r/old" "tool" "ruff" "severity" "error" "kind" "fail"
                      "path" "a.py" "message" "old bug" "enforcement_strength" "deterministic"}
        upd-finding {"rule_id" "r/upd" "tool" "ruff" "severity" "warning" "kind" "fail"
                     "path" "b.py" "message" "changed sev" "enforcement_strength" "deterministic"}
        gone-finding {"rule_id" "r/gone" "tool" "ruff" "severity" "error" "kind" "fail"
                      "path" "c.py" "message" "fixed bug" "enforcement_strength" "deterministic"}
        base-doc (:value (baseline/canonicalize-baseline
                          {"findings" [base-finding upd-finding gone-finding]
                           "metrics" {"complexity_max" 10 "loc" 200}}))
        new-finding {"rule_id" "r/new" "tool" "ruff" "severity" "error" "kind" "fail"
                     "path" "d.py" "message" "brand new" "enforcement_strength" "deterministic"}
        cur-upd (assoc upd-finding "severity" "error")
        diff (baseline/diff-reports [base-finding cur-upd new-finding]
                                    {"complexity_max" 14 "loc" 190}
                                    base-doc
                                    {:ratchet "fail_on_new"
                                     :fail-on-stale-baseline true})
        by-id (into {} (map (juxt #(get % "rule_id") identity)) (:findings diff))]
    (is (= 1 (:resolved diff)))
    (is (= {"complexity_max" 4 "loc" -10} (:metric_deltas diff)))
    (is (= {"new" 1 "unchanged" 1 "updated" 1 "absent" 1} (:baseline_summary diff)))
    (is (= "unchanged" (get-in by-id ["r/old" "baseline_state"])))
    (is (= "advisory" (get-in by-id ["r/old" "severity"]))
        "fail_on_new downgrades unchanged findings to non-blocking advisory")
    (is (= "review" (get-in by-id ["r/old" "kind"])))
    (is (= "updated" (get-in by-id ["r/upd" "baseline_state"])))
    (is (= "new" (get-in by-id ["r/new" "baseline_state"])))
    (is (= "error" (get-in by-id ["r/new" "severity"])))
    (is (some? (get by-id "norma.baseline.stale"))
        "fail_on_stale_baseline emits norma.baseline.stale when resolved > 0")))

(deftest cli-baseline-update-from-yaml-and-sarif-test
  (let [tmp-dir (fs/create-temp-dir {:prefix "norma-baseline-cli-"})]
    (try
      (let [sr-ir (report/build-stage-run-ir
                   {:stage "periodic"
                    :findings [{"rule_id" "r/b" "tool" "ruff" "severity" "error" "kind" "fail"
                                "path" "b.py" "line" 10 "message" "msg b" "enforcement_strength" "deterministic"}
                               {"rule_id" "r/a" "tool" "ruff" "severity" "warning" "kind" "fail"
                                "path" "a.py" "line" 4 "message" "msg a" "enforcement_strength" "deterministic"}]
                    :metrics {"warnings_total" 1}})
            yaml-rep (fs/path tmp-dir "report.yaml")
            sarif-rep (fs/path tmp-dir "report.sarif")
            out-yaml (fs/path tmp-dir ".norma" "baseline.yaml")
            out-from-sarif (fs/path tmp-dir ".norma" "baseline-sarif.yaml")]
        (spit (str yaml-rep) (:value (report/render sr-ir "yaml")))
        (spit (str sarif-rep) (:value (report/render sr-ir "sarif")))
        (let [r1 (cli/run-cli ["baseline" "update" "--repo" (str tmp-dir)
                               "--from" "report.yaml" "--out" ".norma/baseline.yaml"])
              r2 (cli/run-cli ["baseline" "update" "--repo" (str tmp-dir)
                               "--from" "report.sarif" "--out" ".norma/baseline-sarif.yaml"])]
          (is (= 0 (:exit r1)) (:stderr r1))
          (is (= 0 (:exit r2)) (:stderr r2))
          (let [b1 (:value (yaml/parse-string (slurp (str out-yaml))))
                b2 (:value (yaml/parse-string (slurp (str out-from-sarif))))]
            (is (= ["r/a" "r/b"] (mapv #(get % "rule_id") (get b1 "findings"))))
            (is (every? #(not (contains? % "line")) (get b1 "findings"))
                "Compact baseline must not store line numbers")
            (is (= {"warnings_total" 1} (get b1 "metrics")))
            (is (= (count (get b1 "findings")) (count (get b2 "findings")))))))
      (finally
        (fs/delete-tree tmp-dir)))))

(defspec baseline-canonical-ordering-property 30
  (prop/for-all [rules (gen/vector (gen/elements ["r/a" "r/b" "r/c" "r/d"]) 1 8)]
                (let [fs-a (mapv (fn [idx r]
                                   {"rule_id" r "tool" "ruff" "severity" "error"
                                    "path" (str "f" idx ".py") "message" (str "m" idx)
                                    "enforcement_strength" "deterministic"})
                                 (range) rules)
                      b1 (:value (baseline/canonicalize-baseline {"findings" fs-a}))
                      b2 (:value (baseline/canonicalize-baseline {"findings" (vec (reverse fs-a))}))]
                  (= b1 b2))))
