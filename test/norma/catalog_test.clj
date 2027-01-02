(ns norma.catalog-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [norma.catalog :as catalog]
   [norma.result :as result]
   [norma.schema :as schema]))

(set! *warn-on-reflection* true)

(def ^:private valid-fixtures
  ["spec/fixtures/catalogs/valid/skill-deterministic.yaml"
   "spec/fixtures/catalogs/valid/skill-inferential-and-hybrid.json"
   "spec/fixtures/catalogs/valid/repo-overrides-and-custom.yaml"])

(defn- error-codes
  [res]
  (set (map :code (:errors res))))

;; ---------------------------------------------------------------------------
;; Golden multi-modality fixtures and default normalization
;; ---------------------------------------------------------------------------

(deftest valid-golden-fixtures-and-normalization-test
  (testing "YAML 1.2 and JSON golden fixtures load, normalize defaults, and sort by rule_id"
    (let [det-res (catalog/load-catalog-file (first valid-fixtures))
          inf-res (catalog/load-catalog-file (second valid-fixtures))
          repo-res (catalog/load-catalog-file (nth valid-fixtures 2))]
      (is (result/ok? det-res))
      (is (result/ok? inf-res))
      (is (result/ok? repo-res))

      ;; Verify defaults.yaml normalization on sparse deterministic check
      (let [det-checks (into {} (map (juxt #(get % "rule_id") identity)
                                     (get-in det-res [:value "checks"])))
            ast-check (get det-checks "clojure.ast.no-requiring-resolve")]
        (is (= "deterministic" (get ast-check "determinism")))
        (is (true? (get ast-check "sandbox_safe")))
        (is (= "fast" (get ast-check "cost_class")))
        (is (= "file" (get ast-check "scope")))
        (is (= "none" (get ast-check "autofix")))
        (is (= {"mode" "block"
                "stages" ["post-edit" "pre-commit" "nix-check"]}
               (get ast-check "default_placement"))))

      ;; Verify defaults.yaml normalization on inferential and human_gate checks
      (let [inf-checks (into {} (map (juxt #(get % "rule_id") identity)
                                     (get-in inf-res [:value "checks"])))
            reviewer (get inf-checks "quality.reviewer.concurrency-audit")
            human (get inf-checks "release.human.security-approval")]
        (is (= "probabilistic" (get reviewer "determinism")))
        (is (false? (get reviewer "sandbox_safe")))
        (is (= 4096 (get reviewer "token_budget")))
        (is (= "probabilistic" (get human "determinism")))
        (is (false? (get human "sandbox_safe")))
        ;; turn-end does not allow human_gate, so default_stages filters to compatible stages
        (is (= {"mode" "block" "stages" ["pr-check"]}
               (get human "default_placement"))))))

  (testing "Multi-source YAML + JSON merge deduplicates identical normalized rules and sorts by rule_id"
    (let [merged-fwd (catalog/load-catalog-files valid-fixtures)
          merged-rev (catalog/load-catalog-files (vec (reverse valid-fixtures)))]
      (is (result/ok? merged-fwd))
      (is (result/ok? merged-rev))
      (is (= merged-fwd merged-rev))
      (let [checks (get-in merged-fwd [:value "checks"])
            ids (mapv #(get % "rule_id") checks)]
        (is (= (vec (sort ids)) ids) "Merged checks must be sorted by rule_id")
        (is (= 10 (count ids))
            "Duplicate python.ruff.up007 across skill and repo catalogs must merge idempotently")
        (is (result/ok? (schema/validate "check-fragments" (:value merged-fwd))))))))

;; ---------------------------------------------------------------------------
;; Golden negative fixtures
;; ---------------------------------------------------------------------------

(deftest invalid-golden-fixtures-test
  (testing "Conflicting duplicate rule_id fails closed with :catalog/conflict regardless of order"
    (let [a "spec/fixtures/catalogs/valid/skill-deterministic.yaml"
          b "spec/fixtures/catalogs/invalid/conflict-diverging-rule.yaml"
          ab (catalog/load-catalog-files [a b])
          ba (catalog/load-catalog-files [b a])]
      (is (result/err? ab))
      (is (result/err? ba))
      (is (contains? (error-codes ab) :catalog/conflict))
      (is (= ab ba) "Conflict errors must be deterministic and order-independent")))

  (testing "Inferential check claiming sandbox_safe: true fails closed"
    (let [res (catalog/load-catalog-file "spec/fixtures/catalogs/invalid/inferential-sandbox-safe.yaml")]
      (is (result/err? res))
      (is (contains? (error-codes res) :catalog/invalid-modality))))

  (testing "Inferential check claiming determinism: deterministic fails closed"
    (let [res (catalog/load-catalog-file "spec/fixtures/catalogs/invalid/inferential-deterministic.json")]
      (is (result/err? res))
      (is (contains? (error-codes res) :catalog/invalid-modality))))

  (testing "holdout_scenario with inline scenarios oracle fails closed"
    (let [res (catalog/load-catalog-file "spec/fixtures/catalogs/invalid/holdout-inline-oracle.yaml")]
      (is (result/err? res))
      (is (contains? (error-codes res) :catalog/inline-holdout-oracle))))

  (testing "prompt_judge missing rubric fails closed"
    (let [res (catalog/load-catalog-file "spec/fixtures/catalogs/invalid/missing-rubric.yaml")]
      (is (result/err? res))
      (is (contains? (error-codes res) :catalog/invalid-modality))))

  (testing "Embedded shell command inside fragment fails closed with :catalog/untrusted-command"
    (let [res (catalog/load-catalog-file "spec/fixtures/catalogs/invalid/untrusted-command-in-fragment.yaml")]
      (is (result/err? res))
      (is (contains? (error-codes res) :catalog/untrusted-command)))))

;; ---------------------------------------------------------------------------
;; Untrusted-command firewall exhaustive tests
;; ---------------------------------------------------------------------------

(deftest untrusted-command-firewall-test
  (testing "Every forbidden command key fails closed at top-level, check-level, or nested inside fragment"
    (doseq [bad-key ["cmd" "command" "argv" "shell" "script" "exec" "bin" "CMD" "Shell"]]
      (let [top-cat {"schema_version" "1.0"
                     bad-key "echo nope"
                     "checks" []}
            frag-cat {"schema_version" "1.0"
                      "checks" [{"rule_id" "custom.rule.one"
                                 "modality" "deterministic"
                                 "tool" "my-tool"
                                 "kind" "custom"
                                 "fragment" {"nested" {bad-key "/bin/sh"}}}]}
            top-res (catalog/ingest-catalog top-cat)
            frag-res (catalog/ingest-catalog frag-cat)]
        (is (result/err? top-res) (str "Expected error for top-level key " bad-key))
        (is (= #{:catalog/untrusted-command} (error-codes top-res)))
        (is (result/err? frag-res) (str "Expected error for nested fragment key " bad-key))
        (is (= #{:catalog/untrusted-command} (error-codes frag-res)))))))

;; ---------------------------------------------------------------------------
;; Modality-specific invariant negative tests
;; ---------------------------------------------------------------------------

(deftest modality-invariants-negative-test
  (testing "deterministic check rejects empty fragment and probabilistic determinism"
    (let [empty-frag (catalog/ingest-catalog
                      {"schema_version" "1.0"
                       "checks" [{"rule_id" "det.empty.frag"
                                  "modality" "deterministic"
                                  "tool" "my-linter"
                                  "kind" "custom"
                                  "fragment" {}}]})
          prob-det (catalog/ingest-catalog
                    {"schema_version" "1.0"
                     "checks" [{"rule_id" "det.prob.bad"
                                "modality" "deterministic"
                                "tool" "my-linter"
                                "kind" "custom"
                                "determinism" "probabilistic"
                                "fragment" {"rule" "x"}}]})]
      (is (result/err? empty-frag))
      (is (contains? (error-codes empty-frag) :catalog/invalid-modality))
      (is (result/err? prob-det))
      (is (contains? (error-codes prob-det) :catalog/invalid-modality))))

  (testing "hybrid check rejects empty trigger, invalid consensus, and inline holdout oracle in delegate"
    (let [empty-trigger (catalog/ingest-catalog
                         {"schema_version" "1.0"
                          "checks" [{"rule_id" "hyb.no.trigger"
                                     "modality" "hybrid"
                                     "tool" "rubric-bundle"
                                     "kind" "hybrid_trigger"
                                     "trigger" {}
                                     "delegate" {"kind" "prompt_judge"
                                                 "rubric" "Review."
                                                 "verdict_schema" {"allowed_verdicts" ["pass" "fail"]}
                                                 "failure_policy" "warn"}}]})
          bad-consensus (catalog/ingest-catalog
                         {"schema_version" "1.0"
                          "checks" [{"rule_id" "hyb.bad.quorum"
                                     "modality" "hybrid"
                                     "tool" "rubric-bundle"
                                     "kind" "hybrid_trigger"
                                     "trigger" {"path_globs" ["src/**"]}
                                     "delegate" {"kind" "agent_reviewer"
                                                 "rubric" "Review."
                                                 "verdict_schema" {"allowed_verdicts" ["pass" "fail"]}
                                                 "failure_policy" "block"
                                                 "consensus" {"min_judges" 2 "quorum" 3}}}]})
          inline-del-oracle (catalog/ingest-catalog
                             {"schema_version" "1.0"
                              "checks" [{"rule_id" "hyb.inline.oracle"
                                         "modality" "hybrid"
                                         "tool" "rubric-bundle"
                                         "kind" "hybrid_trigger"
                                         "trigger" {"path_globs" ["src/**"]}
                                         "delegate" {"kind" "holdout_scenario"
                                                     "holdout_ref" "urn:holdout:x:v1"
                                                     "attestation" {"expected_issuer" "ci"}
                                                     "failure_policy" "block"
                                                     "oracle" "secret test"}}]})]
      (is (result/err? empty-trigger))
      (is (contains? (error-codes empty-trigger) :catalog/invalid-modality))
      (is (result/err? bad-consensus))
      (is (contains? (error-codes bad-consensus) :catalog/invalid-modality))
      (is (result/err? inline-del-oracle))
      (is (contains? (error-codes inline-del-oracle) :catalog/inline-holdout-oracle))))

  (testing "inferential checks reject missing verdict_schema, blank rubric, and missing holdout attestation"
    (let [no-verdict (catalog/ingest-catalog
                      {"schema_version" "1.0"
                       "checks" [{"rule_id" "inf.no.verdict"
                                  "modality" "inferential"
                                  "tool" "rubric-bundle"
                                  "kind" "prompt_judge"
                                  "rubric" "Check docs."
                                  "failure_policy" "warn"}]})
          blank-rubric (catalog/ingest-catalog
                        {"schema_version" "1.0"
                         "checks" [{"rule_id" "inf.blank.rubric"
                                    "modality" "inferential"
                                    "tool" "rubric-bundle"
                                    "kind" "agent_reviewer"
                                    "rubric" "   "
                                    "verdict_schema" {"allowed_verdicts" ["pass" "fail"]}
                                    "failure_policy" "warn"}]})
          no-attestation (catalog/ingest-catalog
                          {"schema_version" "1.0"
                           "checks" [{"rule_id" "inf.no.attest"
                                      "modality" "inferential"
                                      "tool" "rubric-bundle"
                                      "kind" "holdout_scenario"
                                      "holdout_ref" "urn:holdout:suite:v1"
                                      "failure_policy" "block"}]})
          multiline-ref (catalog/ingest-catalog
                         {"schema_version" "1.0"
                          "checks" [{"rule_id" "inf.multiline.ref"
                                     "modality" "inferential"
                                     "tool" "rubric-bundle"
                                     "kind" "holdout_scenario"
                                     "holdout_ref" "urn:holdout:suite:v1\ninline-oracle"
                                     "attestation" {"expected_issuer" "ci"}
                                     "failure_policy" "block"}]})]
      (is (result/err? no-verdict))
      (is (contains? (error-codes no-verdict) :catalog/invalid-modality))
      (is (result/err? blank-rubric))
      (is (contains? (error-codes blank-rubric) :catalog/invalid-modality))
      (is (result/err? no-attestation))
      (is (contains? (error-codes no-attestation) :catalog/invalid-modality))
      (is (result/err? multiline-ref))
      (is (contains? (error-codes multiline-ref) :catalog/invalid-modality))))

  (testing "human_gate rejects sandbox_safe: true and determinism: deterministic"
    (let [bad-ss (catalog/ingest-catalog
                  {"schema_version" "1.0"
                   "checks" [{"rule_id" "human.bad.ss"
                              "modality" "human_gate"
                              "tool" "rubric-bundle"
                              "kind" "human_approval"
                              "sandbox_safe" true
                              "approval_criteria" {"min_approvals" 1}}]})
          bad-det (catalog/ingest-catalog
                   {"schema_version" "1.0"
                    "checks" [{"rule_id" "human.bad.det"
                               "modality" "human_gate"
                               "tool" "rubric-bundle"
                               "kind" "human_approval"
                               "determinism" "deterministic"
                               "approval_criteria" {"min_approvals" 1}}]})]
      (is (result/err? bad-ss))
      (is (contains? (error-codes bad-ss) :catalog/invalid-modality))
      (is (result/err? bad-det))
      (is (contains? (error-codes bad-det) :catalog/invalid-modality)))))

;; ---------------------------------------------------------------------------
;; Within-catalog duplicates and file I/O edge cases
;; ---------------------------------------------------------------------------

(deftest within-catalog-duplicates-and-file-errors-test
  (testing "Identical duplicate rule_id within one catalog deduplicates; diverging conflicts"
    (let [rule {"rule_id" "dup.rule.one"
                "modality" "deterministic"
                "tool" "my-linter"
                "kind" "custom"
                "fragment" {"code" "E001"}}
          ok-res (catalog/ingest-catalog {"schema_version" "1.0"
                                          "checks" [rule rule]})
          bad-res (catalog/ingest-catalog {"schema_version" "1.0"
                                           "checks" [rule (assoc rule "cost_class" "slow")]})]
      (is (result/ok? ok-res))
      (is (= 1 (count (get-in ok-res [:value "checks"]))))
      (is (result/err? bad-res))
      (is (contains? (error-codes bad-res) :catalog/conflict))))

  (testing "Missing file and unsupported extension fail closed"
    (let [missing (catalog/load-catalog-file "spec/fixtures/catalogs/does-not-exist.yaml")
          bad-ext (catalog/parse-catalog-string "{}" {:source "checks.toml"})]
      (is (result/err? missing))
      (is (contains? (error-codes missing) :catalog/file-not-found))
      (is (result/err? bad-ext))
      (is (contains? (error-codes bad-ext) :catalog/unsupported-format)))))

;; ---------------------------------------------------------------------------
;; Property-based tests: commutativity, associativity, idempotence, shuffling
;; ---------------------------------------------------------------------------

(def ^:private gen-rule-suffix
  (gen/fmap #(str "r" %) (gen/choose 1 20)))

(def ^:private gen-cost-class
  (gen/elements ["instant" "fast" "medium" "slow"]))

(def ^:private gen-scope
  (gen/elements ["file" "changed_files" "package" "repo"]))

(def ^:private gen-deterministic-check
  (gen/let [suffix gen-rule-suffix
            cost gen-cost-class
            scope gen-scope
            code (gen/elements ["E001" "W002" "UP007" "S101"])]
    {"rule_id" (str "det.rule." suffix)
     "modality" "deterministic"
     "tool" "ruff"
     "kind" "linter_rule"
     "cost_class" cost
     "scope" scope
     "fragment" {"select" [code]}}))

(def ^:private gen-hybrid-check
  (gen/let [suffix gen-rule-suffix
            glob (gen/elements ["src/**" "lib/**" "api/**"])]
    {"rule_id" (str "hyb.rule." suffix)
     "modality" "hybrid"
     "tool" "rubric-bundle"
     "kind" "hybrid_trigger"
     "trigger" {"path_globs" [glob]}
     "delegate" {"kind" "prompt_judge"
                 "rubric" "Verify invariants."
                 "verdict_schema" {"allowed_verdicts" ["pass" "fail"]}
                 "failure_policy" "warn"}}))

(def ^:private gen-inferential-check
  (gen/let [suffix gen-rule-suffix
            kind (gen/elements ["prompt_judge" "agent_reviewer" "holdout_scenario"])]
    (if (= "holdout_scenario" kind)
      {"rule_id" (str "inf.rule." suffix)
       "modality" "inferential"
       "tool" "rubric-bundle"
       "kind" "holdout_scenario"
       "holdout_ref" (str "urn:holdout:" suffix ":v1")
       "attestation" {"expected_issuer" "ci-attestor"}
       "failure_policy" "block"}
      {"rule_id" (str "inf.rule." suffix)
       "modality" "inferential"
       "tool" "rubric-bundle"
       "kind" kind
       "rubric" (str "Evaluate quality for " suffix)
       "verdict_schema" {"allowed_verdicts" ["pass" "fail"]}
       "failure_policy" "warn"})))

(def ^:private gen-human-gate-check
  (gen/let [suffix gen-rule-suffix
            min-approvals (gen/choose 1 3)]
    {"rule_id" (str "hum.rule." suffix)
     "modality" "human_gate"
     "tool" "rubric-bundle"
     "kind" "human_approval"
     "approval_criteria" {"min_approvals" min-approvals}}))

(def ^:private gen-any-check
  (gen/one-of [gen-deterministic-check
               gen-hybrid-check
               gen-inferential-check
               gen-human-gate-check]))

(def ^:private gen-consistent-catalogs
  "Generate 1..5 catalogs drawn from a shared pool of unique-by-rule_id checks so
  overlapping rules across catalogs have identical payloads (valid merge domain)."
  (gen/let [pool-raw (gen/vector gen-any-check 1 12)
            ;; Deduplicate pool by rule_id so every rule_id has one canonical definition.
            pool (gen/return (vec (vals (into {} (map (juxt #(get % "rule_id") identity) pool-raw)))))
            cat-count (gen/choose 1 5)
            subsets (gen/vector (gen/vector (gen/elements pool) 0 6) cat-count)]
    (mapv (fn [idx checks]
            {"schema_version" "1.0"
             "catalog_id" (str "cat-" idx)
             "checks" checks})
          (range)
          subsets)))

(deftest merge-algebraic-properties-test
  (testing "Catalog merging is commutative, associative, idempotent, and order-independent over shuffled inputs"
    (let [prop-idempotent
          (prop/for-all [cats gen-consistent-catalogs]
                        (let [c (first cats)
                              once (catalog/merge-catalogs [c])
                              twice (catalog/merge-catalogs [c c])]
                          (and (result/ok? once)
                               (= once twice))))

          prop-commutative
          (prop/for-all [cats gen-consistent-catalogs]
                        (let [a (first cats)
                              b (or (second cats) a)
                              ab (catalog/merge-catalogs [a b])
                              ba (catalog/merge-catalogs [b a])]
                          (and (result/ok? ab)
                               (= ab ba))))

          prop-associative
          (prop/for-all [cats gen-consistent-catalogs]
                        (let [a (first cats)
                              b (or (second cats) a)
                              c (or (nth cats 2 nil) b)
                              ab (catalog/merge-catalogs [a b])
                              bc (catalog/merge-catalogs [b c])
                              left (catalog/merge-catalogs [(:value ab) c])
                              right (catalog/merge-catalogs [a (:value bc)])]
                          (and (result/ok? left)
                               (= left right))))

          prop-shuffle-invariant
          (prop/for-all [cats gen-consistent-catalogs
                         perm-seed (gen/choose 1 10000)]
                        (let [rng (java.util.Random. (long perm-seed))
                              shuffled (let [al (java.util.ArrayList. ^java.util.Collection cats)]
                                         (java.util.Collections/shuffle al rng)
                                         (vec al))
                              orig (catalog/merge-catalogs cats)
                              shuf (catalog/merge-catalogs shuffled)
                              ids (mapv #(get % "rule_id") (get-in orig [:value "checks"]))]
                          (and (result/ok? orig)
                               (= orig shuf)
                               (= (vec (sort ids)) ids)
                               (result/ok? (schema/validate "check-fragments" (:value orig))))))

          prop-conflict-commutative
          (prop/for-all [suffix gen-rule-suffix
                         code-a (gen/elements ["E001" "UP007"])
                         code-b (gen/elements ["W002" "S101"])]
                        (let [cat-a {"schema_version" "1.0"
                                     "checks" [{"rule_id" (str "det.conflict." suffix)
                                                "modality" "deterministic"
                                                "tool" "ruff"
                                                "kind" "linter_rule"
                                                "fragment" {"select" [code-a]}}]}
                              cat-b {"schema_version" "1.0"
                                     "checks" [{"rule_id" (str "det.conflict." suffix)
                                                "modality" "deterministic"
                                                "tool" "ruff"
                                                "kind" "linter_rule"
                                                "fragment" {"select" [code-b]}}]}
                              ab (catalog/merge-catalogs [cat-a cat-b])
                              ba (catalog/merge-catalogs [cat-b cat-a])]
                          (and (result/err? ab)
                               (contains? (error-codes ab) :catalog/conflict)
                               (= ab ba))))]

      (doseq [[label p] [["idempotence" prop-idempotent]
                         ["commutativity" prop-commutative]
                         ["associativity" prop-associative]
                         ["shuffle-invariance" prop-shuffle-invariant]
                         ["conflict-commutativity" prop-conflict-commutative]]]
        (let [res (tc/quick-check 50 p)]
          (is (true? (:pass? res))
              (str "Property '" label "' failed: " (pr-str res))))))))

(deftest skills-manifest-and-catalog-selection-test
  (testing "parse-skills-manifest parses family, families, skills, extra, and exclude"
    (let [res (catalog/parse-skills-manifest
               "family: core\nfamilies:\n  - ops\nskills:\n  - skill-d\nextra:\n  - skill-c\nexclude:\n  - skill-b\n")]
      (is (result/ok? res))
      (is (= {:direct #{"skill-c" "skill-d"}
              :families #{"core" "ops"}
              :exclude #{"skill-b"}}
             (:value res)))))

  (testing "extract-family-skills supports both flat skill arrays and structured family objects"
    (is (= {"core" #{"skill-a" "skill-b"}
            "ops" #{"skill-e"}}
           (catalog/extract-family-skills
            {"families" {"core" ["skill-a" "skill-b"]
                         "ops" {"skills" ["skill-e"]}}}))))

  (testing "select-skill-catalog-paths sorts deterministically and filters by expanded manifest"
    (let [by-skill {"skill-c" "/p/c.yaml"
                    "skill-a" "/p/a.yaml"
                    "skill-b" "/p/b.yaml"}
          family-skills {"core" #{"skill-a" "skill-b"}}
          manifest {:direct #{"skill-c"}
                    :families #{"core"}
                    :exclude #{"skill-b"}}]
      (is (= ["/p/a.yaml" "/p/b.yaml" "/p/c.yaml"]
             (catalog/select-skill-catalog-paths by-skill nil family-skills)))
      (is (= ["/p/a.yaml" "/p/c.yaml"]
             (catalog/select-skill-catalog-paths by-skill manifest family-skills)))))

  (testing "expand-catalog-descriptor rejects unsupported kinds fail-closed"
    (let [res (catalog/expand-catalog-descriptor {"kind" "unknown"} nil)]
      (is (result/err? res))
      (is (contains? (error-codes res) :catalog/invalid-input)))))
