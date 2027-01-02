(ns norma.resolve-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [norma.capabilities :as caps]
   [norma.catalog :as catalog]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.resolve :as resolve]
   [norma.result :as result]
   [norma.schema :as schema]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(def ^:private pinned-registry-delay
  (delay
    (let [specs-dir (caps/default-harness-specs-dir)
          res (caps/load-registry (cond-> {}
                                    specs-dir (assoc :harness-specs-dir specs-dir)))]
      (when-not (result/ok? res)
        (throw (ex-info "Failed to load pinned capability registry" {:errors (:errors res)})))
      (:value res))))

(def ^:private shipped-config-delay
  (delay (:value (defaults/load-shipped-defaults))))

(defn- load-fixture
  [path]
  (let [parsed (yaml/parse-string (slurp path))]
    (assert (result/ok? parsed) (str "Failed to parse fixture " path ": " (:errors parsed)))
    (:value parsed)))

(defn- det-rule
  ([rule-id tool stages]
   (det-rule rule-id tool stages {}))
  ([rule-id tool stages extra]
   (merge
    {"rule_id" rule-id
     "modality" "deterministic"
     "kind" "linter_rule"
     "tool" tool
     "determinism" "deterministic"
     "sandbox_safe" true
     "cost_class" "fast"
     "scope" "file"
     "supports_scopes" ["file" "changed_files" "package" "repo"]
     "fragment" {"select" ["E001"]}
     "default_placement" {"stages" stages
                          "mode" "error"}}
    extra)))

;; ---------------------------------------------------------------------------
;; 1. Golden multi-repo & multi-harness fixtures + schema validation
;; ---------------------------------------------------------------------------

(deftest github-enterprise-multi-harness-fixture-test
  (let [reg @pinned-registry-delay
        fx (load-fixture "spec/fixtures/resolve/github-enterprise-multi-harness.yaml")
        ingested (catalog/ingest-catalog (get fx "catalog"))]
    (is (result/ok? ingested) (str "Catalog ingest failed: " (:errors ingested)))
    (let [res (resolve/resolve {:catalog (:value ingested)
                                :policy (get fx "policy")
                                :registry reg
                                :observed-wiring (get fx "observed_wiring")
                                :stage-flags (get fx "stage_flags")
                                :policy-digest "sha256:fixture-gh-ent"
                                :provenance-ref "urn:fixture:github-enterprise"})]
      (is (result/ok? res) (str "Resolution failed: " (:errors res)))
      (let [{:keys [explain check-plan effective-enforcement stage-buckets root-projections]} (:value res)]
        (testing "projected check-plan and effective-enforcement strictly satisfy closed Malli schemas"
          (let [pv (schema/validate "check-plan" check-plan)
                ev (schema/validate "effective-enforcement" effective-enforcement)]
            (is (result/ok? pv) (str "check-plan schema errors: " (:errors pv)))
            (is (result/ok? ev) (str "effective-enforcement schema errors: " (:errors ev)))))

        (testing "all 5 harnesses, github forge, and lefthook appear in effective-enforcement targets"
          (is (= #{"antigravity-cli" "claude-code" "codex" "github" "grok-build" "lefthook" "opencode"}
                 (set (keys (get effective-enforcement "targets"))))))

        (testing "claude-code and opencode fall back from os-sandbox to pre-tool, while codex/antigravity/grok keep os-sandbox"
          (let [fallbacks (get check-plan "fallbacks")
                os-fbs (filter #(= "os-sandbox" (get % "from_stage")) fallbacks)]
            (is (= 2 (count os-fbs)))
            (is (every? #(= "pre-tool" (get % "to_stage")) os-fbs)))
          (is (some #(= "os-sandbox" (get % "stage"))
                    (get-in effective-enforcement ["targets" "codex" "in_loop"])))
          (is (some #(= "os-sandbox" (get % "stage"))
                    (get-in effective-enforcement ["targets" "antigravity-cli" "in_loop"])))
          (is (some #(= "os-sandbox" (get % "stage"))
                    (get-in effective-enforcement ["targets" "grok-build" "in_loop"]))))

        (testing "fail_open hooks report bypassable_deterministic while fail_closed opencode reports deterministic"
          (let [claude-pre (first (filter #(and (= "sec/no-curl-pipe-sh" (get % "rule_id"))
                                                (= "pre-tool" (get % "stage")))
                                          (get-in effective-enforcement ["targets" "claude-code" "in_loop"])))
                opencode-pre (first (filter #(and (= "sec/no-curl-pipe-sh" (get % "rule_id"))
                                                  (= "pre-tool" (get % "stage")))
                                            (get-in effective-enforcement ["targets" "opencode" "in_loop"])))]
            (is (= "fail_open" (get claude-pre "fail_policy")))
            (is (= "bypassable_deterministic" (get claude-pre "enforcement_strength")))
            (is (= "verified" (get claude-pre "wiring_status")))
            (is (= "fail_closed" (get opencode-pre "fail_policy")))
            (is (= "deterministic" (get opencode-pre "enforcement_strength")))
            (is (= "unverified" (get opencode-pre "wiring_status")))))

        (testing "all 4 modalities project accurate enforcement_strength and turn-end max_vetoes"
          (is (= "deterministic" (get-in effective-enforcement ["rule_summary" "py/ruff-up007" "highest_strength"])))
          (is (= "hybrid" (get-in effective-enforcement ["rule_summary" "arch/auth-hybrid-review" "highest_strength"])))
          (is (= "inferential" (get-in effective-enforcement ["rule_summary" "qual/holdout-smoke" "highest_strength"])))
          (is (= "human_gate" (get-in effective-enforcement ["rule_summary" "sec/prod-human-signoff" "highest_strength"])))
          (is (= 2 (get-in check-plan ["stages" "turn-end" "max_vetoes"]))))

        (testing "shared_build_cache warns on divergent clippy flags across pre-push and pr-check"
          (is (some #(= "shared_build_cache_flag_divergence" (get % "code"))
                    (get check-plan "diagnostics")))
          (is (= 1 (count (get-in explain [:shared_build_cache :diagnostics])))))

        (testing "root_projection emits extend entry for ruff (supports_root_projection: true) but not clippy"
          (is (some #(and (= "ruff" (get % "tool"))
                          (= "extend" (get % "strategy"))
                          (= "ruff.toml" (get % "target_path")))
                    root-projections))
          (is (not (some #(= "clippy" (get % "tool")) root-projections))))

        (testing "stage-buckets groups rules by (stage, tool) for downstream composers"
          (is (contains? (get stage-buckets "post-edit") "ruff"))
          (is (contains? (get stage-buckets "pre-push") "clippy"))
          (is (contains? (get stage-buckets "pr-check") "rubric-bundle")))))))

(deftest forgejo-opencode-fallback-fixture-test
  (let [reg @pinned-registry-delay
        fx (load-fixture "spec/fixtures/resolve/forgejo-opencode-fallback.yaml")
        ingested (catalog/ingest-catalog (get fx "catalog"))]
    (is (result/ok? ingested))
    (let [res (resolve/resolve {:catalog (:value ingested)
                                :policy (get fx "policy")
                                :registry reg})]
      (is (result/ok? res) (str "Resolution failed: " (:errors res)))
      (let [{:keys [explain check-plan effective-enforcement]} (:value res)]
        (is (result/ok? (schema/validate "check-plan" check-plan)))
        (is (result/ok? (schema/validate "effective-enforcement" effective-enforcement)))

        (testing "degrade_to_prose_with_exception records audited reason and mitigation"
          (let [exc-rule (get-in explain [:rules "sec/sandbox-isolation"])]
            (is (= 1 (count (:exceptions exc-rule))))
            (is (= "Run OpenCode inside rootless container wrapper"
                   (:mitigation (first (:exceptions exc-rule)))))
            (is (some #(= "degrade_to_prose_with_exception" (get % "action"))
                      (get check-plan "fallbacks")))))

        (testing "fallback_sibling_surface moves rumdl from opencode's partial turn-end to post-edit"
          (is (some #(and (= "md/rumdl-headings" (get % "rule_id"))
                          (= "turn-end" (get % "from_stage"))
                          (= "post-edit" (get % "to_stage"))
                          (= "fallback_sibling_surface" (get % "action")))
                    (get check-plan "fallbacks"))))

        (testing "bypassable_only_gate fires for security rules lacking a non-bypassable anchor"
          (let [b-diags (filter #(= "bypassable_only_gate" (get % "code"))
                                (get check-plan "diagnostics"))]
            (is (some #(= "sec/pre-tool-only-guard" (get % "rule_id")) b-diags))
            (is (false? (get-in effective-enforcement
                                ["rule_summary" "sec/pre-tool-only-guard" "has_non_bypassable_anchor"])))))))))

(deftest local-nix-hermetic-fixture-test
  (let [reg @pinned-registry-delay
        fx (load-fixture "spec/fixtures/resolve/local-nix-hermetic.yaml")
        ingested (catalog/ingest-catalog (get fx "catalog"))]
    (is (result/ok? ingested))
    (let [res (resolve/resolve {:catalog (:value ingested)
                                :policy (get fx "policy")
                                :registry reg
                                :observed-wiring (get fx "observed_wiring")})]
      (is (result/ok? res) (str "Resolution failed: " (:errors res)))
      (let [{:keys [check-plan effective-enforcement root-projections]} (:value res)]
        (is (result/ok? (schema/validate "check-plan" check-plan)))
        (is (result/ok? (schema/validate "effective-enforcement" effective-enforcement)))

        (testing "local nix-check counts as a non-bypassable security anchor on local-nix repos"
          (is (true? (get-in effective-enforcement
                             ["rule_summary" "sec/nix-statix-guard" "has_non_bypassable_anchor"])))
          (is (not (some #(= "bypassable_only_gate" (get % "code"))
                         (get check-plan "diagnostics")))))

        (testing "verified wiring_status propagates for local-nix and lefthook while unverified defaults for harnesses"
          (let [nix-entries (get-in effective-enforcement ["targets" "local-nix" "nix_check"])
                claude-entries (get-in effective-enforcement ["targets" "claude-code" "in_loop"])]
            (is (every? #(= "verified" (get % "wiring_status")) nix-entries))
            (is (every? #(= "unverified" (get % "wiring_status")) claude-entries))))

        (testing "root_projection sync emits clj-kondo.edn pointer"
          (is (some #(and (= "clj-kondo" (get % "tool"))
                          (= "sync" (get % "strategy"))
                          (= "clj-kondo.edn" (get % "target_path")))
                    root-projections)))))))

;; ---------------------------------------------------------------------------
;; 2. Policy precedence & per-decision provenance
;; ---------------------------------------------------------------------------

(deftest policy-precedence-and-provenance-test
  (let [reg @pinned-registry-delay
        rule (det-rule "py/precedence-rule" "ruff" ["post-edit"]
                       {"tags" ["python" "style"]
                        "default_placement" {"stages" ["post-edit"] "mode" "advisory"}})
        policy {"schema_version" "1.0"
                "targets" {"harnesses" ["claude-code" "codex"]
                           "forge" "github"
                           "git_runner" "lefthook"}
                "selectors" [{"id" "sel-python"
                              "match" {"tags" ["python"]}
                              "set" {"mode" "warn"
                                     "stages" ["post-edit" "pre-commit"]}}
                             {"id" "sel-ruff-override"
                              "match" {"tool" "ruff"}
                              "set" {"mode" "error"}}]
                "rules" {"py/precedence-rule" {"mode" "warn"
                                               "autofix" "safe"}}
                "target_overrides" {"codex" {"py/precedence-rule" {"mode" "error"}}}}
        res (resolve/resolve {:checks [rule] :policy policy :registry reg})]
    (is (result/ok? res) (str "Resolution failed: " (:errors res)))
    (let [{:keys [explain effective-enforcement]} (:value res)
          rule-exp (get-in explain [:rules "py/precedence-rule"])
          base-decs (:decisions rule-exp)
          codex-decs (get-in rule-exp [:target_decisions "codex"])]
      (testing "selector overrides default_placement, rule_id overrides selector, per-target overrides rule_id"
        (is (= :selector (get-in base-decs ["stages" :tier])))
        (is (= ["post-edit" "pre-commit"] (get-in base-decs ["stages" :value])))
        (is (= :rule_id_override (get-in base-decs ["mode" :tier])))
        (is (= "remind" (get-in base-decs ["mode" :value])))
        (is (= :per_target_override (get-in codex-decs ["mode" :tier])))
        (is (= "block" (get-in codex-decs ["mode" :value]))))

      (testing "effective-enforcement reflects per-target mode difference"
        (let [claude-entry (first (get-in effective-enforcement ["targets" "claude-code" "in_loop"]))
              codex-entry (first (get-in effective-enforcement ["targets" "codex" "in_loop"]))]
          (is (= "remind" (get claude-entry "mode")))
          (is (= "block" (get codex-entry "mode"))))))))

;; ---------------------------------------------------------------------------
;; 3. All 5 on_capability_gap strategies & security downgrade protection
;; ---------------------------------------------------------------------------

(deftest capability-gap-strategies-test
  (let [reg @pinned-registry-delay
        base-policy {"schema_version" "1.0"
                     "targets" {"harnesses" ["opencode"]
                                "forge" "github"
                                "git_runner" "lefthook"}}
        os-rule (det-rule "style/os-check" "command-guard" ["os-sandbox"]
                          {"kind" "command_guard"
                           "cost_class" "instant"
                           "fragment" {"parser" "shell_ast" "deny_commands" ["echo"] "message" "No echo"}})]
    (testing "strategy: fail -> fails closed with :resolve/capability-gap"
      (let [res (resolve/resolve {:checks [(assoc-in os-rule ["default_placement" "on_capability_gap"] "fail")]
                                  :policy base-policy
                                  :registry reg})]
        (is (result/err? res))
        (is (= :resolve/capability-gap (:code (first (:errors res)))))))

    (testing "strategy: fallback_downstream -> moves from os-sandbox to pre-tool on opencode"
      (let [res (resolve/resolve {:checks [(assoc-in os-rule ["default_placement" "on_capability_gap"] "fallback_downstream")]
                                  :policy base-policy
                                  :registry reg})]
        (is (result/ok? res))
        (is (= "pre-tool" (get-in res [:value :check-plan "fallbacks" 0 "to_stage"])))))

    (testing "strategy: degrade_to_advisory -> downgrades non-security rule to review"
      (let [res (resolve/resolve {:checks [(assoc-in os-rule ["default_placement" "on_capability_gap"] "degrade_to_advisory")]
                                  :policy base-policy
                                  :registry reg})]
        (is (result/ok? res))
        (let [entry (first (get-in res [:value :effective-enforcement "targets" "opencode" "in_loop"]))]
          (is (= "review" (get entry "mode")))
          (is (= "bypassable_deterministic" (get entry "enforcement_strength"))))))

    (testing "strategy: degrade_to_advisory on security/safety rule -> rejected fail-closed"
      (let [sec-rule (-> os-rule
                         (assoc "tags" ["security"])
                         (assoc-in ["default_placement" "on_capability_gap"] "degrade_to_advisory"))
            res (resolve/resolve {:checks [sec-rule] :policy base-policy :registry reg})]
        (is (result/err? res))
        (is (= :resolve/forbidden-security-downgrade (:code (first (:errors res)))))))

    (testing "strategy: degrade_to_prose_with_exception -> fails without audit_reason, succeeds with it"
      (let [sec-rule (-> os-rule
                         (assoc "tags" ["safety"])
                         (assoc-in ["default_placement" "on_capability_gap"] "degrade_to_prose_with_exception"))
            fail-res (resolve/resolve {:checks [sec-rule] :policy base-policy :registry reg})
            ok-res (resolve/resolve {:checks [sec-rule]
                                     :policy (assoc base-policy "exceptions"
                                                    [{"rule_id" "style/os-check"
                                                      "reason" "Container wrapper enforces isolation"
                                                      "approved_by" "sec-team"}])
                                     :registry reg})]
        (is (result/err? fail-res))
        (is (= :resolve/missing-audit-exception (:code (first (:errors fail-res)))))
        (is (result/ok? ok-res))
        (is (= "degrade_to_prose_with_exception"
               (get-in ok-res [:value :check-plan "fallbacks" 0 "action"])))))))

;; ---------------------------------------------------------------------------
;; 4. Cross-cutting safety & operational invariants
;; ---------------------------------------------------------------------------

(deftest nix-check-sandbox-safety-rejection-test
  (let [reg @pinned-registry-delay
        policy {"schema_version" "1.0"
                "targets" {"forge" "local-nix"}}
        unsafe-rule (det-rule "net/unsafe-check" "ruff" ["nix-check"]
                              {"sandbox_safe" false})
        prob-rule {"rule_id" "ai/judge"
                   "modality" "inferential"
                   "kind" "prompt_judge"
                   "tool" "rubric-bundle"
                   "determinism" "probabilistic"
                   "sandbox_safe" false
                   "cost_class" "medium"
                   "scope" "repo"
                   "rubric" "Check design"
                   "verdict_schema" {"allowed_verdicts" ["pass" "fail"]}
                   "failure_policy" "block"
                   "default_placement" {"stages" ["nix-check"] "mode" "error"}}
        r1 (resolve/resolve {:checks [unsafe-rule] :policy policy :registry reg})
        r2 (resolve/resolve {:checks [prob-rule] :policy policy :registry reg})]
    (is (result/err? r1))
    (is (= :resolve/nix-check-incompatible (:code (first (:errors r1)))))
    (is (result/err? r2))
    (is (= :resolve/nix-check-incompatible (:code (first (:errors r2)))))))

(deftest turn-end-max-vetoes-and-block-with-override-test
  (let [reg @pinned-registry-delay
        policy {"schema_version" "1.0"
                "targets" {"harnesses" ["claude-code"]
                           "forge" "github"}}
        rule-no-mv (det-rule "loop/no-mv" "ruff" ["turn-end"])
        rule-zero-mv (det-rule "loop/zero-mv" "ruff" ["turn-end"]
                               {"default_placement" {"stages" ["turn-end"] "mode" "error" "max_vetoes" 0}})
        rule-huge-mv (det-rule "loop/huge-mv" "ruff" ["turn-end"]
                               {"default_placement" {"stages" ["turn-end"] "mode" "error" "max_vetoes" 99}})
        rule-ok-mv (det-rule "loop/ok-mv" "ruff" ["turn-end"]
                             {"default_placement" {"stages" ["turn-end"] "mode" "error" "max_vetoes" 3}})]
    (testing "turn-end requires explicit bounded max_vetoes (1..max_turn_end_max_vetoes)"
      (is (= :resolve/missing-max-vetoes
             (:code (first (:errors (resolve/resolve {:checks [rule-no-mv] :policy policy :registry reg}))))))
      (is (= :resolve/invalid-max-vetoes
             (:code (first (:errors (resolve/resolve {:checks [rule-zero-mv] :policy policy :registry reg}))))))
      (is (= :resolve/invalid-max-vetoes
             (:code (first (:errors (resolve/resolve {:checks [rule-huge-mv] :policy policy :registry reg}))))))
      (let [ok (resolve/resolve {:checks [rule-ok-mv] :policy policy :registry reg})]
        (is (result/ok? ok))
        (is (= 3 (get-in ok [:value :check-plan "stages" "turn-end" "max_vetoes"])))))

    (testing "failure_policy: block_with_override requires an auditable override record"
      (let [bwo-rule {"rule_id" "ai/bwo-judge"
                      "modality" "inferential"
                      "kind" "prompt_judge"
                      "tool" "rubric-bundle"
                      "determinism" "probabilistic"
                      "sandbox_safe" false
                      "cost_class" "medium"
                      "scope" "changed_files"
                      "rubric" "Check API ergonomics"
                      "verdict_schema" {"allowed_verdicts" ["pass" "fail"]}
                      "failure_policy" "block_with_override"
                      "default_placement" {"stages" ["pr-check"] "mode" "error"}}
            fail-res (resolve/resolve {:checks [bwo-rule] :policy policy :registry reg})
            ok-res (resolve/resolve {:checks [bwo-rule]
                                     :policy (assoc policy "exceptions"
                                                    [{"rule_id" "ai/bwo-judge"
                                                      "reason" "Emergency hotfix window"
                                                      "approved_by" "staff-eng"}])
                                     :registry reg})]
        (is (result/err? fail-res))
        (is (= :resolve/missing-override-audit (:code (first (:errors fail-res)))))
        (is (result/ok? ok-res))
        (is (= "staff-eng"
               (get-in ok-res [:value :explain :rules "ai/bwo-judge" :override_audit :approved_by])))))))

(deftest shared-build-cache-policies-test
  (let [reg @pinned-registry-delay
        clippy-rule (det-rule "rust/clippy" "clippy" ["pre-push" "pr-check"]
                              {"cost_class" "medium"
                               "scope" "package"
                               "fragment" {"lints" {"unwrap_used" "deny"}}})
        flags {"clippy" {"pre-push" {"rustflags" "-D warnings"}
                         "pr-check" {"rustflags" "-D warnings -W clippy::all"}}}
        mk-policy (fn [sbc]
                    {"schema_version" "1.0"
                     "targets" {"forge" "github" "git_runner" "lefthook"}
                     "defaults" {"shared_build_cache_policy" sbc}})]
    (testing "warn emits shared_build_cache_flag_divergence diagnostic"
      (let [res (resolve/resolve {:checks [clippy-rule] :policy (mk-policy "warn")
                                  :registry reg :stage-flags flags})]
        (is (result/ok? res))
        (is (some #(= "shared_build_cache_flag_divergence" (get % "code"))
                  (get-in res [:value :check-plan "diagnostics"])))))

    (testing "error fails closed with :resolve/shared-build-cache-divergence"
      (let [res (resolve/resolve {:checks [clippy-rule] :policy (mk-policy "error")
                                  :registry reg :stage-flags flags})]
        (is (result/err? res))
        (is (= :resolve/shared-build-cache-divergence (:code (first (:errors res)))))))

    (testing "collapse merges divergent flags into stage-buckets and emits info diagnostic"
      (let [res (resolve/resolve {:checks [clippy-rule] :policy (mk-policy "collapse")
                                  :registry reg :stage-flags flags})]
        (is (result/ok? res))
        (is (some #(= "shared_build_cache_flags_collapsed" (get % "code"))
                  (get-in res [:value :check-plan "diagnostics"])))
        (is (map? (get-in res [:value :stage-buckets "pre-push" "clippy" :collapsed_flags])))))))

(deftest forgejo-sarif-reporting-gap-test
  (let [reg @pinned-registry-delay
        rule (det-rule "py/sarif-check" "ruff" ["pr-check"]
                       {"default_placement" {"stages" ["pr-check"]
                                             "mode" "error"
                                             "reporting" "sarif"
                                             "on_capability_gap" "fail"}})
        gh-res (resolve/resolve {:checks [rule]
                                 :policy {"schema_version" "1.0" "targets" {"forge" "github"}}
                                 :registry reg})
        fj-res (resolve/resolve {:checks [rule]
                                 :policy {"schema_version" "1.0" "targets" {"forge" "forgejo"}}
                                 :registry reg})]
    (is (result/ok? gh-res))
    (is (result/err? fj-res))
    (is (= :resolve/capability-gap (:code (first (:errors fj-res)))))))

(deftest blocking-vs-advisory-enforcement-accounting-test
  (let [reg @pinned-registry-delay
        warn-rule (det-rule "sec/warn-only" "statix" ["nix-check"]
                            {"tags" ["security"]
                             "default_placement" {"stages" ["nix-check"] "mode" "warn"}})
        advisory-rule (det-rule "style/advisory-only" "ruff" ["pre-commit"]
                                {"default_placement" {"stages" ["pre-commit"] "mode" "advisory"}})
        error-rule (det-rule "sec/blocking" "statix" ["nix-check"]
                             {"tags" ["security"]
                              "default_placement" {"stages" ["nix-check"] "mode" "error"}})
        res (resolve/resolve {:checks [warn-rule advisory-rule error-rule]
                              :policy {"schema_version" "1.0"
                                       "targets" {"forge" "local-nix"
                                                  "git_runner" "lefthook"}}
                              :registry reg
                              :observed-wiring {"local-nix" {"nix-check" "verified"}
                                                "lefthook" {"pre-commit" "verified"}}})]
    (is (result/ok? res) (str "Errors: " (:errors res)))
    (let [plan (:check-plan (:value res))
          ee (:effective-enforcement (:value res))
          warn-summary (get-in ee ["rule_summary" "sec/warn-only"])
          adv-summary (get-in ee ["rule_summary" "style/advisory-only"])
          err-summary (get-in ee ["rule_summary" "sec/blocking"])]
      (is (result/ok? (schema/validate "check-plan" plan)))
      (is (result/ok? (schema/validate "effective-enforcement" ee)))
      (testing "check-plan preserves per-rule canonical rule_modes (via legacy shim)"
        (is (= {"sec/blocking" "block" "sec/warn-only" "remind"}
               (get-in plan ["stages" "nix-check" "tools" "statix" "rule_modes"])))
        (is (= {"style/advisory-only" "review"}
               (get-in plan ["stages" "pre-commit" "tools" "ruff" "rule_modes"]))))
      (testing "warn and advisory placements are excluded from enforced_buckets and non-bypassable anchors"
        (is (= [] (get warn-summary "enforced_buckets")))
        (is (= ["nix_check"] (get warn-summary "advisory_buckets")))
        (is (false? (get warn-summary "has_non_bypassable_anchor")))
        (is (= "missing" (get warn-summary "wiring_status")))
        (is (= [] (get adv-summary "enforced_buckets")))
        (is (= ["local_vcs"] (get adv-summary "advisory_buckets")))
        (is (false? (get adv-summary "has_non_bypassable_anchor"))))
      (testing "blocking error placements populate enforced_buckets and anchor status"
        (is (= ["nix_check"] (get err-summary "enforced_buckets")))
        (is (= [] (get err-summary "advisory_buckets")))
        (is (true? (get err-summary "has_non_bypassable_anchor")))
        (is (= "verified" (get err-summary "wiring_status")))
        (is (= "fail_closed" (get err-summary "fail_policy")))))))

;; ---------------------------------------------------------------------------
;; 5. Property-based tests (clojure.test.check)
;; ---------------------------------------------------------------------------

(def ^:private gen-stage
  (gen/elements ["os-sandbox" "pre-tool" "post-edit" "turn-end"
                 "pre-commit" "pre-push" "nix-check" "pr-check" "merge-gate" "periodic"]))

(def ^:private gen-harness
  (gen/elements ["antigravity-cli" "claude-code" "codex" "grok-build" "opencode"]))

(def ^:private gen-forge
  (gen/elements ["github" "forgejo" "local-nix"]))

(def ^:private gen-mode
  (gen/elements ["block" "remind" "review" "off"]))

(def ^:private gen-modality
  (gen/elements ["deterministic" "hybrid" "inferential" "human_gate"]))

(def ^:private gen-determinism
  (gen/elements ["deterministic" "bounded_nondeterministic" "probabilistic"]))

(def ^:private gen-fail-policy
  (gen/elements ["fail_open" "fail_closed"]))

(defspec fallback-termination-property 50
  (prop/for-all [stage gen-stage
                 harness gen-harness
                 forge gen-forge
                 strategy (gen/elements ["fail" "fallback_downstream" "fallback_sibling_surface"
                                         "degrade_to_advisory"])]
                (let [reg @pinned-registry-delay
                      rule (det-rule "prop/term" "ruff" [stage]
                                     {"cost_class" "instant"
                                      "default_placement" {"stages" [stage]
                                                           "mode" "error"
                                                           "max_vetoes" 2
                                                           "on_capability_gap" strategy}})
                      policy {"schema_version" "1.0"
                              "targets" {"harnesses" [harness]
                                         "forge" forge
                                         "git_runner" "lefthook"}}
                      res (resolve/resolve {:checks [rule] :policy policy :registry reg})]
      ;; Always terminates and returns a valid result envelope; when ok, projections validate.
                  (and (or (result/ok? res) (result/err? res))
                       (if (result/ok? res)
                         (and (result/ok? (schema/validate "check-plan" (get-in res [:value :check-plan])))
                              (result/ok? (schema/validate "effective-enforcement" (get-in res [:value :effective-enforcement]))))
                         true)))))

(defspec precedence-monotonicity-property 50
  (prop/for-all [dp-mode gen-mode
                 sel-mode gen-mode
                 rule-mode gen-mode
                 target-mode gen-mode]
                (let [reg @pinned-registry-delay
                      rule (det-rule "prop/prec" "ruff" ["post-edit"]
                                     {"tags" ["prop"]
                                      "default_placement" {"stages" ["post-edit"] "mode" dp-mode}})
                      base-pol {"schema_version" "1.0"
                                "targets" {"harnesses" ["claude-code"] "forge" "github"}}
                      r0 (:value (resolve/resolve {:checks [rule] :policy base-pol :registry reg}))
                      p1 (assoc base-pol "selectors" [{"match" {"tags" ["prop"]} "set" {"mode" sel-mode}}])
                      r1 (:value (resolve/resolve {:checks [rule] :policy p1 :registry reg}))
                      p2 (assoc p1 "rules" {"prop/prec" {"mode" rule-mode}})
                      r2 (:value (resolve/resolve {:checks [rule] :policy p2 :registry reg}))
                      p3 (assoc p2 "target_overrides" {"claude-code" {"prop/prec" {"mode" target-mode}}})
                      r3 (:value (resolve/resolve {:checks [rule] :policy p3 :registry reg}))]
                  (and (= dp-mode (get-in r0 [:explain :rules "prop/prec" :decisions "mode" :value]))
                       (= sel-mode (get-in r1 [:explain :rules "prop/prec" :decisions "mode" :value]))
                       (= rule-mode (get-in r2 [:explain :rules "prop/prec" :decisions "mode" :value]))
                       (= target-mode (get-in r3 [:explain :rules "prop/prec" :target_decisions "claude-code" "mode" :value]))))))

(defspec zero-silent-security-downgrade-property 40
  (prop/for-all [sec-tag (gen/elements ["security" "safety"])
                 bad-strategy (gen/elements ["degrade_to_advisory" "fallback_sibling_surface"])]
                (let [reg @pinned-registry-delay
          ;; opencode lacks os-sandbox, guaranteeing a capability gap
                      rule (det-rule "prop/sec" "command-guard" ["os-sandbox"]
                                     {"kind" "command_guard"
                                      "cost_class" "instant"
                                      "tags" [sec-tag]
                                      "fragment" {"parser" "shell_ast" "deny_commands" ["rm"] "message" "No rm"}
                                      "default_placement" {"stages" ["os-sandbox"]
                                                           "mode" "error"
                                                           "on_capability_gap" bad-strategy}})
                      policy {"schema_version" "1.0"
                              "targets" {"harnesses" ["opencode"] "forge" "github"}}
                      res (resolve/resolve {:checks [rule] :policy policy :registry reg})]
                  (and (result/err? res)
                       (= :resolve/forbidden-security-downgrade (:code (first (:errors res))))))))

(defspec probabilistic-and-fail-open-never-deterministic-property 100
  (prop/for-all [modality gen-modality
                 determinism gen-determinism
                 fp gen-fail-policy]
                (let [cfg @shipped-config-delay
                      strength (resolve/compute-enforcement-strength cfg modality determinism fp)]
                  (and (if (= determinism "probabilistic")
                         (not= strength "deterministic")
                         true)
                       (if (= fp "fail_open")
                         (not= strength "deterministic")
                         true)))))

(deftest split-placements-and-effective-enforcement-parity-test
  (testing "resolve-placements followed by build-effective-enforcement matches resolve-policy exactly"
    (let [reg @pinned-registry-delay
          rule (det-rule "split/ruff" "ruff" ["pre-commit" "nix-check"])
          policy {"schema_version" "1.0"
                  "targets" {"harnesses" ["claude-code"]
                             "git_runner" "lefthook"
                             "forge" "local-nix"}}
          observed-wiring {"lefthook" {"pre-commit" "verified"}
                           "local-nix" {"nix-check" "verified"}}
          base-input {:checks [rule]
                      :policy policy
                      :registry reg}
          placements-res (resolve/resolve-placements base-input)
          direct-res (resolve/resolve-policy (assoc base-input :observed-wiring observed-wiring))]
      (is (result/ok? placements-res))
      (is (result/ok? direct-res))
      (is (= (:value direct-res)
             (resolve/build-effective-enforcement (:value placements-res) observed-wiring))))))
