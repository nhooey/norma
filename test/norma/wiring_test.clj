(ns norma.wiring-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [norma.capabilities :as caps]
   [norma.resolve :as resolve]
   [norma.result :as result]
   [norma.wiring :as wiring])
  (:import
   (java.nio.file Files Path)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(defn- make-temp-dir
  ^Path [prefix]
  (Files/createTempDirectory prefix (make-array FileAttribute 0)))

(defn- delete-tree!
  [^Path p]
  (when (fs/exists? p {:nofollow-links true})
    (fs/delete-tree p)))

(def ^:private claude-settings-verified
  "{\"hooks\":{\"PreToolUse\":[{\"matcher\":\"Bash\",\"hooks\":[{\"type\":\"command\",\"command\":\"norma run --stage pre-tool\"}]}],\"PostToolUse\":[{\"matcher\":\"Edit\",\"hooks\":[{\"type\":\"command\",\"command\":\"norma run --stage post-edit\"}]}]}}")

(def ^:private antigravity-hooks-verified
  "{\"hooks\":{\"PreToolUse\":[{\"command\":\"norma run --stage pre-tool --harness antigravity-cli\"}]}}")

(def ^:private codex-hooks-verified
  "{\"hooks\":{\"PreToolUse\":[{\"type\":\"command\",\"command\":\"norma run --stage pre-tool\"}],\"Stop\":[{\"type\":\"command\",\"command\":\"norma run --stage turn-end\"}]}}")

(def ^:private opencode-plugin-verified
  "export default { setup(ctx) { ctx.tool.hook(\"execute.before\", async (ev) => { Bun.spawn([\"norma\", \"run\", \"--stage\", \"pre-tool\", \"--harness-protocol\", \"canonical-v1\"]); }); } };\n")

(def ^:private lefthook-verified
  "pre-commit:\n  commands:\n    norma:\n      run: norma run --stage pre-commit --files {staged_files}\n")

(def ^:private flake-nix-verified
  "{ inputs.norma.url = \"github:nhooey/norma\"; outputs = { norma, ... }: { imports = [ norma.flakeModules.default ]; }; }\n")

(def ^:private flake-nix-unwired
  "{ inputs.norma.url = \"github:nhooey/norma\"; outputs = { ... }: { checks = {}; }; }\n")

(def ^:private github-workflow-verified
  "name: CI\non: [pull_request]\njobs:\n  checks:\n    runs-on: ubuntu-latest\n    steps:\n      - run: norma run --stage pr-check --format sarif\n")

(deftest harness-git-and-nix-verified-wiring-test
  (let [reg (when-let [d (caps/default-harness-specs-dir)]
              (:value (caps/load-registry {:harness-specs-dir d})))
        bindings [{:target "claude-code" :target_kind "harness" :stage "pre-tool"}
                  {:target "claude-code" :target_kind "harness" :stage "post-edit"}
                  {:target "antigravity-cli" :target_kind "harness" :stage "pre-tool"}
                  {:target "codex" :target_kind "harness" :stage "pre-tool"}
                  {:target "codex" :target_kind "harness" :stage "turn-end"}
                  {:target "opencode" :target_kind "harness" :stage "pre-tool"}
                  {:target "lefthook" :target_kind "git_runner" :stage "pre-commit"}
                  {:target "local-nix" :target_kind "forge" :stage "nix-check"}
                  {:target "github" :target_kind "forge" :stage "pr-check"}]
        observed {".claude/settings.json" claude-settings-verified
                  ".agents/hooks.json" antigravity-hooks-verified
                  ".codex/hooks.json" codex-hooks-verified
                  ".opencode/plugins/norma.ts" opencode-plugin-verified
                  "lefthook.yml" lefthook-verified
                  "flake.nix" flake-nix-verified
                  ".github/workflows/ci.yml" github-workflow-verified}
        res (wiring/audit-wiring {:registry reg
                                  :bindings bindings
                                  :observed-files observed})]
    (is (result/ok? res))
    (let [audit (:value res)]
      (is (true? (:all_verified? audit)))
      (is (= {:verified 9 :unverified 0 :missing 0 :total 9} (:summary audit)))
      (is (= "verified" (get-in audit [:observed-wiring "claude-code" "pre-tool"])))
      (is (= "verified" (get-in audit [:observed-wiring "claude-code" "post-edit"])))
      (is (= "verified" (get-in audit [:observed-wiring "antigravity-cli" "pre-tool"])))
      (is (= "verified" (get-in audit [:observed-wiring "codex" "pre-tool"])))
      (is (= "verified" (get-in audit [:observed-wiring "codex" "turn-end"])))
      (is (= "verified" (get-in audit [:observed-wiring "opencode" "pre-tool"])))
      (is (= "verified" (get-in audit [:observed-wiring "lefthook" "pre-commit"])))
      (is (= "verified" (get-in audit [:observed-wiring "local-nix" "nix-check"])))
      (is (= "verified" (get-in audit [:observed-wiring "github" "pr-check"]))))))

(deftest unwired-ambiguous-and-malformed-classifications-test
  (testing "unwired rules never emit verified; malformed or ambiguous configs emit unverified"
    (let [bindings [{:target "claude-code" :target_kind "harness" :stage "pre-tool"}
                    {:target "claude-code" :target_kind "harness" :stage "turn-end"}
                    {:target "antigravity-cli" :target_kind "harness" :stage "pre-tool"}
                    {:target "codex" :target_kind "harness" :stage "pre-tool"}
                    {:target "opencode" :target_kind "harness" :stage "pre-tool"}
                    {:target "lefthook" :target_kind "git_runner" :stage "pre-commit"}
                    {:target "local-nix" :target_kind "forge" :stage "nix-check"}
                    {:target "claude-code" :target_kind "harness" :stage "os-sandbox"}]
          observed {;; Malformed JSON -> unverified + parse error
                    ".claude/settings.json" "{not valid json"
                    ;; Valid JSON but missing norma command -> missing
                    ".agents/hooks.json" "{\"hooks\":{\"PreToolUse\":[{\"command\":\"echo ok\"}]}}"
                    ;; Ambiguous norma run without explicit --stage -> unverified
                    ".codex/hooks.json" "{\"hooks\":{\"PreToolUse\":[{\"command\":\"norma run --stage $STAGE\"}]}}"
                    ;; OpenCode plugin without hook event marker -> unverified
                    ".opencode/plugins/norma.ts" "Bun.spawn([\"norma\", \"run\", \"--stage\", \"pre-tool\"]);"
                    ;; Lefthook present but pre-commit does not call norma -> missing
                    "lefthook.yml" "pre-commit:\n  commands:\n    fmt:\n      run: treefmt\n"
                    ;; flake.nix lists norma input only, no check wiring -> missing
                    "flake.nix" flake-nix-unwired}
          res (wiring/audit-wiring {:bindings bindings
                                    :observed-files observed})]
      (is (result/ok? res))
      (let [audit (:value res)
            ow (:observed-wiring audit)]
        (is (false? (:all_verified? audit)))
        (is (= 0 (get-in audit [:summary :verified]))
            "Unwired or malformed configs must NEVER emit wiring_status: verified")
        (is (= "unverified" (get-in ow ["claude-code" "pre-tool"])))
        (is (= "unverified" (get-in ow ["claude-code" "turn-end"])))
        (is (= "missing" (get-in ow ["antigravity-cli" "pre-tool"])))
        (is (= "unverified" (get-in ow ["codex" "pre-tool"])))
        (is (= "unverified" (get-in ow ["opencode" "pre-tool"])))
        (is (= "missing" (get-in ow ["lefthook" "pre-commit"])))
        (is (= "missing" (get-in ow ["local-nix" "nix-check"])))
        (is (= "unverified" (get-in ow ["claude-code" "os-sandbox"])))
        (is (seq (:parse_errors audit)))))))

(deftest observed-wiring-flows-into-effective-enforcement-test
  (testing "audit-wiring :observed-wiring feeds directly into norma.resolve/resolve-policy"
    (let [reg (:value (caps/load-registry))
          catalog {"schema_version" "1.0"
                   "checks" [{"rule_id" "clj/unused-var"
                              "tool" "clj-kondo"
                              "modality" "deterministic"
                              "kind" "linter_rule"
                              "determinism" "deterministic"
                              "sandbox_safe" true
                              "cost_class" "fast"
                              "scope" "file"
                              "supports_scopes" ["file" "repo"]
                              "fragment" {"linters" {"unused-referred-var" {"level" "error"}}}
                              "default_placement" {"stages" ["pre-commit" "nix-check"]
                                                   "mode" "error"}}]}
          policy {"schema_version" "1.0"
                  "targets" {"forge" "local-nix"
                             "git_runner" "lefthook"}}
          ;; First resolve without wiring -> default unverified
          res-unwired (:value (resolve/resolve-policy {:catalog catalog
                                                       :policy policy
                                                       :registry reg}))
          audit (:value (wiring/audit-wiring
                         {:resolution res-unwired
                          :registry reg
                          :observed-files {"lefthook.yml" lefthook-verified
                                           "flake.nix" flake-nix-unwired}}))
          res-wired (:value (resolve/resolve-policy {:catalog catalog
                                                     :policy policy
                                                     :registry reg
                                                     :observed-wiring (:observed-wiring audit)}))
          eff (:effective-enforcement res-wired)]
      (is (= "verified" (get-in audit [:observed-wiring "lefthook" "pre-commit"])))
      (is (= "missing" (get-in audit [:observed-wiring "local-nix" "nix-check"])))
      (is (= "verified"
             (get-in eff ["targets" "lefthook" "local_vcs" 0 "wiring_status"])))
      (is (= "missing"
             (get-in eff ["targets" "local-nix" "nix_check" 0 "wiring_status"]))))))

(deftest additional-runner-configs-and-discovery-config-files-test
  (testing "hk.pkl, .grok/hooks/*.json, .gitlab-ci.yml, .forgejo/workflows/*.yml, and discovery config_files"
    (let [custom-reg {:harness-specs
                      {:harnesses
                       {"custom-harness"
                        {:id "custom-harness"
                         :domains {"discovery" {"config_files" [".custom/hooks.json"]}}}}}}
          bindings [{:target "custom-harness" :target_kind "harness" :stage "pre-tool"}
                    {:target "grok-build" :target_kind "harness" :stage "pre-tool"}
                    {:target "hk" :target_kind "git_runner" :stage "pre-commit"}
                    {:target "gitlab" :target_kind "forge" :stage "pr-check"}
                    {:target "forgejo" :target_kind "forge" :stage "pr-check"}]
          observed {".custom/hooks.json" "{\"hooks\":{\"PreToolUse\":[{\"command\":\"norma run --stage pre-tool\"}]}}"
                    ".grok/hooks/norma.json" "{\"hooks\":{\"PreToolUse\":[{\"type\":\"command\",\"command\":\"norma run --stage pre-tool\"}]}}"
                    "hk.pkl" "hooks {\n  [\"pre-commit\"] {\n    check = \"norma run --stage pre-commit\"\n  }\n}\n"
                    ".gitlab-ci.yml" "norma_pr:\n  script:\n    - norma run --stage pr-check\n"
                    ".forgejo/workflows/check.yml" "jobs:\n  norma:\n    steps:\n      - run: norma run --stage pr-check\n"}
          res (wiring/audit-wiring {:registry custom-reg
                                    :bindings bindings
                                    :observed-files observed})]
      (is (result/ok? res))
      (is (true? (get-in res [:value :all_verified?])))
      (is (= {:verified 5 :unverified 0 :missing 0 :total 5}
             (get-in res [:value :summary]))))))

(deftest thin-disk-reader-test
  (let [tmp (make-temp-dir "norma-wiring-repo")]
    (try
      (fs/create-dirs (fs/path tmp ".claude"))
      (spit (fs/file tmp ".claude/settings.json") claude-settings-verified)
      (spit (fs/file tmp "lefthook.yml") lefthook-verified)
      (spit (fs/file tmp "flake.nix") flake-nix-verified)
      (let [bindings [{:target "claude-code" :target_kind "harness" :stage "pre-tool"}
                      {:target "lefthook" :target_kind "git_runner" :stage "pre-commit"}
                      {:target "local-nix" :target_kind "forge" :stage "nix-check"}]
            read-res (wiring/read-observed-configs tmp {:bindings bindings})]
        (is (result/ok? read-res))
        (is (= #{".claude/settings.json" "lefthook.yml" "flake.nix"}
               (set (keys (:value read-res)))))
        (let [audit (:value (wiring/audit-wiring {:bindings bindings
                                                  :observed-files (:value read-res)}))]
          (is (true? (:all_verified? audit)))))
      (finally
        (delete-tree! tmp)))))

(deftest external-enforcers-wiring-audit-test
  (testing "shipped external_enforcers mark standalone hook configs verified and fail closed when absent"
    (let [observed {".claude/settings.json"
                    "{\"hooks\":{\"PreToolUse\":[{\"hooks\":[{\"type\":\"command\",\"command\":\"bin/command-guard --config .norma/stages/pre-tool/command-guard.yaml\"}]}],\"PostToolUse\":[{\"hooks\":[{\"type\":\"command\",\"command\":\"python3 hooks/rumdl_post_tool_use.py\"}]}]}}"
                    ".agents/hooks.json"
                    "{\"hooks\":{\"pre_tool_use\":[{\"command\":\"cc-safety-net\"}],\"post_tool_use\":[{\"command\":\"agy-markdown-lint\"}]}}"
                    "lefthook.yml"
                    "pre-commit:\n  jobs:\n    - name: marshal\n      run: git-marshal check\n"}
          bindings [{:target "claude-code" :target_kind "harness" :stage "pre-tool"}
                    {:target "claude-code" :target_kind "harness" :stage "post-edit"}
                    {:target "claude-code" :target_kind "harness" :stage "turn-end"}
                    {:target "antigravity-cli" :target_kind "harness" :stage "pre-tool"}
                    {:target "antigravity-cli" :target_kind "harness" :stage "post-edit"}
                    {:target "lefthook" :target_kind "git_runner" :stage "pre-commit"}
                    {:target "lefthook" :target_kind "git_runner" :stage "pre-push"}]
          res (wiring/audit-wiring {:observed-files observed
                                    :bindings bindings})]
      (is (result/ok? res))
      (let [ow (get-in res [:value :observed-wiring])]
        (is (= "verified" (get-in ow ["claude-code" "pre-tool"])))
        (is (= "verified" (get-in ow ["claude-code" "post-edit"])))
        (is (= "missing" (get-in ow ["claude-code" "turn-end"])))
        (is (= "verified" (get-in ow ["antigravity-cli" "pre-tool"])))
        (is (= "verified" (get-in ow ["antigravity-cli" "post-edit"])))
        (is (= "verified" (get-in ow ["lefthook" "pre-commit"])))
        (is (= "missing" (get-in ow ["lefthook" "pre-push"]))))))

  (testing "norma.yaml policy external_enforcers overrides merge cleanly"
    (let [observed {".claude/settings.json"
                    "{\"hooks\":{\"PreToolUse\":[{\"hooks\":[{\"type\":\"command\",\"command\":\"custom-guard --strict\"}]}]}}"}
          policy {"external_enforcers"
                  {"custom-guard" {"target_kind" "harness"
                                   "stages" ["pre-tool"]
                                   "match_commands" ["custom-guard"]}}}
          res (wiring/audit-wiring {:observed-files observed
                                    :policy policy
                                    :bindings [{:target "claude-code" :target_kind "harness" :stage "pre-tool"}]})]
      (is (result/ok? res))
      (is (= "verified" (get-in res [:value :observed-wiring "claude-code" "pre-tool"]))))))
