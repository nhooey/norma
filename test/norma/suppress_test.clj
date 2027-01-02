(ns norma.suppress-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [norma.capabilities :as caps]
   [norma.report :as report]
   [norma.resolve :as resolve]
   [norma.result :as result]
   [norma.suppress :as suppress])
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

(deftest relax-suppress-paths-fingerprint-and-expiry-test
  (let [findings [{"rule_id" "sec/no-eval"
                   "tool" "ast-grep"
                   "severity" "error"
                   "kind" "fail"
                   "path" "test/fixtures/legacy.sh"
                   "line" 10
                   "fingerprint" "fp-legacy-1"
                   "message" "eval used"
                   "enforcement_strength" "deterministic"}
                  {"rule_id" "style/long-fn"
                   "tool" "ruff"
                   "severity" "error"
                   "kind" "fail"
                   "path" "src/app.py"
                   "line" 42
                   "fingerprint" "fp-app-42"
                   "message" "function too long"
                   "enforcement_strength" "deterministic"}]
        exceptions [{"id" "exc-suppress-fixture"
                     "rule_id" "sec/no-eval"
                     "action" "suppress"
                     "paths" ["test/fixtures/**"]
                     "reason" "Legacy fixture test input"
                     "approved_by" "sec-team"
                     "expires_at" "2027-06-01"}
                    {"id" "exc-relax-app"
                     "rule_id" "style/long-fn"
                     "action" "relax"
                     "target_mode" "review"
                     "fingerprint" "fp-app-42"
                     "reason" "Tracked refactor in Q2"
                     "approved_by" "tech-lead"
                     "expires_at" "2026-01-01"}]]

    (testing "before expiry: suppress emits suppression metadata and relax downgrades severity"
      (let [res (suppress/apply-exceptions findings exceptions {:as-of "2025-12-01"})
            by-id (into {} (map (juxt #(get % "rule_id") identity)) (:findings res))]
        (is (= 1 (:suppressed-count res)))
        (is (empty? (:expired-exceptions res)))
        (is (empty? (:stale-exceptions res)))
        (is (= "accepted" (get-in by-id ["sec/no-eval" "suppression" "status"])))
        (is (= "Legacy fixture test input" (get-in by-id ["sec/no-eval" "suppression" "justification"])))
        (is (= "advisory" (get-in by-id ["style/long-fn" "severity"])))
        (is (= "review" (get-in by-id ["style/long-fn" "kind"])))
        (is (= "error" (get-in by-id ["style/long-fn" "relaxed_from"])))

        (let [ir (report/build-stage-run-ir {:stage "pre-commit" :findings (:findings res)})
              sr (:stage_report ir)
              sarif-json (:value (report/render ir "sarif"))
              sarif-map (report/stage-run-ir->sarif-map ir)
              compiled (compile-sarif-schema)]
          (is (= "pass" (get sr "status")))
          (is (= 1 (get-in sr ["summary" "suppressed"])))
          (is (= 1 (get-in sr ["summary" "advisory"])))
          (is (= 0 (get-in sr ["summary" "errors"])))
          (is (= 1 (count (get-in sarif-map ["runs" 0 "results" 0 "suppressions"]))))
          (is (empty? (vec (.validate compiled ^String sarif-json InputFormat/JSON)))))))

    (testing "after expiry: expired exception is dropped and norma.exception.expired is emitted"
      (let [res (suppress/apply-exceptions findings exceptions {:as-of "2026-06-01"})
            by-id (into {} (map (juxt #(get % "rule_id") identity)) (:findings res))]
        (is (= 1 (count (:expired-exceptions res))))
        (is (some? (get by-id "norma.exception.expired")))
        (is (= "error" (get-in by-id ["norma.exception.expired" "severity"])))
        (is (= "error" (get-in by-id ["style/long-fn" "severity"]))
            "Expired relaxation must no longer relax the finding")))

    (testing "omitted --as-of never reads ambient wall clock (hermetic determinism)"
      (let [res (suppress/apply-exceptions findings exceptions {:as-of nil})]
        (is (empty? (:expired-exceptions res)))))))

(deftest stale-suppression-scoping-test
  (let [exc {"id" "exc-stale"
             "rule_id" "sec/no-eval"
             "action" "suppress"
             "paths" ["scripts/legacy.sh"]
             "reason" "Old script"
             "approved_by" "sec-team"}]
    (testing "emits norma.suppression.stale on full-repo scan when zero findings match"
      (let [res (suppress/apply-exceptions [] [exc] {:scanned-files []})]
        (is (= 1 (count (:stale-exceptions res))))
        (is (= "norma.suppression.stale" (get-in res [:findings 0 "rule_id"])))))

    (testing "skips stale check on single-file scan when unscanned file does not match exception paths"
      (let [res (suppress/apply-exceptions [] [exc] {:scanned-files ["src/other.clj"]})]
        (is (empty? (:stale-exceptions res)))
        (is (empty? (:findings res)))))))

(deftest inline-directive-guardrails-test
  (let [src (str "# norma:relax style/a reason=\"Legacy loop\"\n"
                 "x = 1\n"
                 "# norma:relax style/* reason=\"Wildcard\"\n"
                 "# norma:relax sec/blocked reason=\"Not allowed\"\n"
                 "# norma:relax style/a\n"
                 "# norma:region-start style/a reason=\"Block\"\n"
                 "y = 2\n")
        res (suppress/extract-directives "src/a.py" src #{"style/a"})
        finding-ids (set (map #(get % "rule_id") (:findings res)))]
    (is (= 1 (count (:directives res))))
    (is (contains? finding-ids "norma.directive.forbidden"))
    (is (contains? finding-ids "norma.directive.missing-reason"))
    (is (contains? finding-ids "norma.directive.unclosed"))))

(deftest resolver-broad-vs-scoped-exception-and-inline-security-test
  (let [reg (:value (caps/load-registry {:include-shipped? true}))
        sec-rule {"rule_id" "sec/statix"
                  "modality" "deterministic"
                  "kind" "linter_rule"
                  "tool" "statix"
                  "determinism" "deterministic"
                  "sandbox_safe" true
                  "cost_class" "fast"
                  "scope" "repo"
                  "tags" ["security"]
                  "fragment" {"disabled" []}
                  "default_placement" {"stages" ["nix-check"] "mode" "block"}}
        style-rule {"rule_id" "style/statix"
                    "modality" "deterministic"
                    "kind" "linter_rule"
                    "tool" "statix"
                    "determinism" "deterministic"
                    "sandbox_safe" true
                    "cost_class" "fast"
                    "scope" "repo"
                    "fragment" {"disabled" []}
                    "default_placement" {"stages" ["nix-check"] "mode" "block"}}]

    (testing "broad exception downgrades highest_strength and clears enforced_buckets"
      (let [res (resolve/resolve {:checks [style-rule]
                                  :policy {"schema_version" "1.0"
                                           "targets" {"forge" "local-nix"}
                                           "exceptions" [{"rule_id" "style/statix"
                                                          "scope" "repo"
                                                          "reason" "Temporary repo waiver"
                                                          "approved_by" "eng"}]}
                                  :registry reg
                                  :observed-wiring {"local-nix" {"nix-check" "verified"}}})
            summary (get-in res [:value :effective-enforcement "rule_summary" "style/statix"])]
        (is (result/ok? res))
        (is (= "bypassable_deterministic" (get summary "highest_strength")))
        (is (= [] (get summary "enforced_buckets")))
        (is (false? (get summary "has_non_bypassable_anchor")))
        (is (some #{"broad_exception"} (get summary "bypass_surfaces")))))

    (testing "scoped exception preserves blocking coverage while recording scoped_exception"
      (let [res (resolve/resolve {:checks [style-rule]
                                  :policy {"schema_version" "1.0"
                                           "targets" {"forge" "local-nix"}
                                           "exceptions" [{"rule_id" "style/statix"
                                                          "paths" ["test/fixtures/**"]
                                                          "reason" "Fixture only"
                                                          "approved_by" "eng"}]}
                                  :registry reg
                                  :observed-wiring {"local-nix" {"nix-check" "verified"}}})
            summary (get-in res [:value :effective-enforcement "rule_summary" "style/statix"])]
        (is (result/ok? res))
        (is (= "deterministic" (get summary "highest_strength")))
        (is (= ["nix_check"] (get summary "enforced_buckets")))
        (is (true? (get summary "has_non_bypassable_anchor")))
        (is (some #{"scoped_exception"} (get summary "bypass_surfaces")))))

    (testing "security/safety rule rejects allow_inline_directives: true without audit approval"
      (let [bad-res (resolve/resolve {:checks [sec-rule]
                                      :policy {"schema_version" "1.0"
                                               "targets" {"forge" "local-nix"}
                                               "rules" {"sec/statix" {"allow_inline_directives" true}}}
                                      :registry reg})]
        (is (result/err? bad-res))
        (is (= :resolve/forbidden-inline-security-directive (:code (first (:errors bad-res)))))))))
