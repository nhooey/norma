(ns norma.capabilities-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [norma.capabilities :as caps]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.schema :as schema])
  (:import
   (java.nio.file Path)))

(set! *warn-on-reflection* true)

(def ^:private mini-registry-dir
  "spec/fixtures/capabilities/mini-registry")

(def ^:private forge-overrides-dir
  "spec/fixtures/capabilities/forge-overrides")

;; ---------------------------------------------------------------------------
;; 1. Shipped forge and Git-runner snapshots
;; ---------------------------------------------------------------------------

(deftest shipped-snapshots-validate-against-schema-test
  (testing "every YAML file under resources/norma/capabilities conforms to :norma/CapabilitySnapshot"
    (let [files (->> (fs/list-dir "resources/norma/capabilities")
                     (filter fs/regular-file?)
                     (filter #(= "yaml" (fs/extension %)))
                     (sort-by #(str (fs/file-name %))))]
      (is (= (sort caps/shipped-snapshot-files)
             (mapv #(str (fs/file-name %)) files)))
      (doseq [p files]
        (let [parsed (yaml/parse-string (slurp (fs/file p)))]
          (is (result/ok? parsed) (str "Failed to parse " p))
          (when (result/ok? parsed)
            (let [validated (schema/validate "capability-snapshot" (:value parsed))]
              (is (result/ok? validated)
                  (str "Schema validation failed for " p ": " (:errors validated)))))))))

  (testing "load-registry loads all 4 forges and 4 Git runners by default"
    (let [res (caps/load-registry)]
      (is (result/ok? res))
      (let [reg (:value res)]
        (is (= ["forgejo" "github" "gitlab" "local-nix"]
               (vec (sort (keys (get-in reg [:snapshots "forge"]))))))
        (is (= ["hk" "lefthook" "native_git" "prek"]
               (vec (sort (keys (get-in reg [:snapshots "git_runner"]))))))))))

(deftest forge-and-runner-tier-differences-test
  (let [reg (:value (caps/load-registry))]
    (testing "GitHub enterprise has merge_queue and sarif_upload while Forgejo lacks both"
      (is (= "enterprise" (get (caps/get-snapshot reg "forge" "github") "tier")))
      (is (true? (caps/capability reg "forge" "github" "merge_queue")))
      (is (true? (caps/capability reg "forge" "github" "sarif_upload")))
      (is (empty? (get (caps/get-snapshot reg "forge" "github") "gaps")))

      (is (false? (caps/capability reg "forge" "forgejo" "merge_queue")))
      (is (false? (caps/capability reg "forge" "forgejo" "sarif_upload")))
      (is (= #{"forge.no_merge_queue" "forge.no_sarif_upload"}
             (set (map #(get % "code") (get (caps/get-snapshot reg "forge" "forgejo") "gaps"))))))

    (testing "local-nix models hermetic offline nix-check without bypass surfaces"
      (is (true? (caps/capability reg "forge" "local-nix" "hermetic_nix_check")))
      (is (true? (caps/capability reg "forge" "local-nix" "offline_deterministic")))
      (is (some #{"nix-check"} (caps/capability reg "forge" "local-nix" "supported_stages")))
      (is (empty? (caps/snapshot-bypass-surfaces reg "forge" "local-nix"))))

    (testing "lefthook models no_auto_install, stage_fixed, and global-hook shadowing gap"
      (is (true? (caps/capability reg "git_runner" "lefthook" "no_auto_install")))
      (is (false? (caps/capability reg "git_runner" "lefthook" "stage_fixed")))
      (is (= {"no_auto_install" true "stage_fixed" false}
             (caps/capability reg "git_runner" "lefthook" "traits")))
      (is (some #{"git_no_verify"} (caps/snapshot-bypass-surfaces reg "git_runner" "lefthook")))
      (is (some (fn [g]
                  (and (= "git_runner.lefthook_install_shadows_global_hooks" (get g "code"))
                       (= "high" (get g "severity"))))
                (get (caps/get-snapshot reg "git_runner" "lefthook") "gaps"))))))

(deftest external-forge-specs-override-test
  (testing "external --forge-specs dir overrides shipped snapshots and loads JSON + YAML uniformly"
    (let [res (caps/load-registry {:forge-specs-dir forge-overrides-dir})]
      (is (result/ok? res))
      (let [reg (:value res)]
        ;; github overridden from enterprise -> free
        (is (= "free" (get (caps/get-snapshot reg "forge" "github") "tier")))
        (is (false? (caps/capability reg "forge" "github" "merge_queue")))
        (is (true? (caps/capability reg "forge" "github" "sarif_upload")))
        ;; custom-forge added from JSON and keeps unverified status
        (is (= "unverified" (caps/verification-status reg "forge" "custom-forge")))
        (is (not (caps/verified? (caps/verification-status reg "forge" "custom-forge"))))
        (is (true? (caps/capability reg "forge" "custom-forge" "hermetic_nix_check")))
        ;; untouched shipped snapshots remain available
        (is (true? (caps/capability reg "forge" "local-nix" "hermetic_nix_check")))
        (is (true? (caps/capability reg "git_runner" "lefthook" "no_auto_install")))))))

;; ---------------------------------------------------------------------------
;; 2. Standalone minimal registry fixture & resilience
;; ---------------------------------------------------------------------------

(deftest mini-registry-discovery-and-status-preservation-test
  (let [res (caps/load-registry {:harness-specs-dir mini-registry-dir})]
    (is (result/ok? res) (str "Failed loading mini-registry: " (:errors res)))
    (let [reg (:value res)]
      (testing "discovers only harnesses declared in canonical/index.yaml and ignores unrelated experiment domains"
        (is (= ["mock-harness"] (caps/list-harnesses reg)))
        (is (= ["os_sandbox" "harness_permission" "harness_hook"]
               (mapv #(get % "id") (caps/fallback-layers reg)))))

      (testing "preserves four-state verification_status without promoting unverified claims"
        (is (= "unverified" (caps/verification-status reg "harness" "mock-harness")))
        (is (not (caps/verified? (caps/verification-status reg "harness" "mock-harness"))))
        (let [shell-low (caps/lower-tool reg "mock-harness" "tool.shell")
              write-low (caps/lower-tool reg "mock-harness" "tool.file_write")
              edit-low (caps/lower-tool reg "mock-harness" "tool.file_edit")]
          (is (= "verified" (:verification_status shell-low)))
          (is (= "unverified" (:verification_status write-low)))
          (is (= "partial" (:verification_status edit-low)))
          (is (= ["apply_patch"] (:native_names write-low)))
          (is (= ["tool.file_edit"] (:combined_tools write-low)))
          (is (= ["tool.file_write"] (:combined_tools edit-low))))
        (is (= "unsupported"
               (get (caps/sandbox-capability reg "mock-harness" "sandbox.os_exec")
                    "verification_status"))))

      (testing "preserves lifecycle gaps and active bypass surfaces on projected snapshot"
        (let [gaps (get (caps/get-snapshot reg "harness" "mock-harness") "gaps")]
          (is (= 1 (count gaps)))
          (is (= "no_stop_veto" (get (first gaps) "code")))
          (is (= "high" (get (first gaps) "severity"))))
        (is (= ["compound_shell_command"]
               (caps/snapshot-bypass-surfaces reg "harness" "mock-harness")))))))

(defn- build-compiled-registry-json
  "Compile a loaded `norma.capabilities/load-harness-specs` map into the exact
  `agent-harness-specs` `registry.json` schema."
  [loaded]
  {"schema_version" 1
   "canonical" (assoc (:canonical loaded) "index" (:index loaded))
   "harnesses" (into (sorted-map)
                     (map (fn [[hid {:keys [meta domains]}]]
                            [hid (assoc domains "meta" meta)]))
                     (:harnesses loaded))
   "experiments" {}})

(deftest compiled-registry-json-parity-test
  (testing "loading compiled registry.json and dist/registry.json matches YAML tree exactly"
    (let [yaml-res (caps/load-harness-specs mini-registry-dir)]
      (is (result/ok? yaml-res))
      (let [yaml-specs (:value yaml-res)
            compiled-json (:value (json/emit-string (build-compiled-registry-json yaml-specs)))]
        (doseq [rel-target ["registry.json" "dist/registry.json"]]
          (let [^Path tmp (fs/create-temp-dir {:prefix "norma-caps-json-"})]
            (try
              (let [target-path (fs/path tmp rel-target)]
                (fs/create-dirs (fs/parent target-path))
                (spit (fs/file target-path) compiled-json)
                (let [json-res (caps/load-harness-specs (str tmp))]
                  (is (result/ok? json-res) (str rel-target ": " (:errors json-res)))
                  (is (= (dissoc yaml-specs :source)
                         (dissoc (:value json-res) :source))
                      (str "Parity mismatch for " rel-target))))
              (finally
                (fs/delete-tree tmp))))))))

  (testing "malformed registry.json returns structured error envelope"
    (let [^Path tmp (fs/create-temp-dir {:prefix "norma-caps-bad-json-"})]
      (try
        (spit (fs/file tmp "registry.json") "{\"canonical\": {}}\n")
        (let [res (caps/load-harness-specs (str tmp))]
          (is (result/err? res))
          (is (= :capabilities/invalid-index (:code (first (:errors res))))))
        (finally
          (fs/delete-tree tmp))))))

(deftest error-handling-test
  (testing "missing directories return structured error envelopes"
    (let [r1 (caps/load-harness-specs "spec/fixtures/capabilities/does-not-exist")
          r2 (caps/load-snapshot-dir "spec/fixtures/capabilities/does-not-exist")]
      (is (result/err? r1))
      (is (= :capabilities/missing-dir (:code (first (:errors r1)))))
      (is (result/err? r2))
      (is (= :capabilities/missing-dir (:code (first (:errors r2))))))))

;; ---------------------------------------------------------------------------
;; 3. Pinned `agent-harness-specs` registry integration tests
;; ---------------------------------------------------------------------------

(deftest pinned-agent-harness-specs-registry-test
  (let [specs-dir (caps/default-harness-specs-dir)]
    (is (some? specs-dir)
        "NORMA_HARNESS_SPECS_DIR must be set to the pinned agent-harness-specs registry")
    (when specs-dir
      (let [res (caps/load-registry {:harness-specs-dir specs-dir})]
        (is (result/ok? res) (str "Failed loading pinned agent-harness-specs: " (:errors res)))
        (let [reg (:value res)]
          (testing "loads all 5 canonical harnesses and canonical/traits.yaml vocabulary"
            (is (= ["antigravity-cli" "claude-code" "codex" "grok-build" "opencode"]
                   (caps/list-harnesses reg)))
            (is (= ["os_sandbox"
                    "harness_permission"
                    "harness_hook"
                    "git_hook"
                    "build_check"
                    "forge_policy"
                    "skill_prose"]
                   (mapv #(get % "id") (caps/fallback-layers reg))))
            (is (contains? (caps/canonical-tools reg) "tool.shell")))

          (testing "exact lowering for tool.shell, tool.file_write, and tool.file_edit across all 5 harnesses"
            (let [expected
                  {"claude-code"
                   {:shell ["Bash" "PowerShell"]
                    :write ["Write"]
                    :write-combined []
                    :edit ["Edit" "NotebookEdit"]
                    :edit-combined []}
                   "antigravity-cli"
                   {:shell ["run_command"]
                    :write ["write_file"]
                    :write-combined []
                    :edit ["edit_file"]
                    :edit-combined []}
                   "codex"
                   {:shell ["exec_command" "write_stdin"]
                    :write ["apply_patch"]
                    :write-combined ["tool.file_edit"]
                    :edit ["apply_patch"]
                    :edit-combined ["tool.file_write"]}
                   "grok-build"
                   {:shell ["run_terminal_command"]
                    :write ["search_replace"]
                    :write-combined ["tool.file_edit"]
                    :edit ["search_replace"]
                    :edit-combined ["tool.file_write"]}
                   "opencode"
                   {:shell ["shell"]
                    :write ["patch" "write"]
                    :write-combined ["tool.file_edit"]
                    :edit ["edit" "patch"]
                    :edit-combined ["tool.file_write"]}}]
              (doseq [[h exp] expected]
                (let [sh (caps/lower-tool reg h "tool.shell")
                      wr (caps/lower-tool reg h "tool.file_write")
                      ed (caps/lower-tool reg h "tool.file_edit")]
                  (is (= (:shell exp) (:native_names sh)) (str h " tool.shell"))
                  (is (= "verified" (:verification_status sh)) (str h " tool.shell status"))
                  (is (= (:write exp) (:native_names wr)) (str h " tool.file_write"))
                  (is (= (:write-combined exp) (:combined_tools wr)) (str h " tool.file_write combined"))
                  (is (= (:edit exp) (:native_names ed)) (str h " tool.file_edit"))
                  (is (= (:edit-combined exp) (:combined_tools ed)) (str h " tool.file_edit combined"))))))

          (testing "handler_types, fail_policy, sandbox.os_exec, and bypass_surfaces across all 5 harnesses"
            (is (= ["command" "http" "mcp_tool" "prompt" "agent"]
                   (:handler_types (caps/handler-types reg "claude-code"))))
            (is (= ["command"]
                   (:handler_types (caps/handler-types reg "antigravity-cli"))))
            (is (= ["command" "mcp_tool"]
                   (:handler_types (caps/handler-types reg "codex"))))
            (is (= ["command" "http"]
                   (:handler_types (caps/handler-types reg "grok-build"))))
            (is (= ["promise_plugin" "effect_plugin"]
                   (:handler_types (caps/handler-types reg "opencode"))))

            (is (= "fail_open" (get (caps/fail-policy reg "claude-code") "default")))
            (is (= "fail_open" (get (caps/fail-policy reg "antigravity-cli") "default")))
            (is (= "fail_closed" (get-in (caps/fail-policy reg "antigravity-cli") ["by_scope" "scope.org"])))
            (is (= "fail_open" (get (caps/fail-policy reg "codex") "default")))
            (is (= "fail_open" (get (caps/fail-policy reg "grok-build") "default")))
            (is (= "fail_closed" (get (caps/fail-policy reg "opencode") "default")))

            (is (= "partial" (get (caps/sandbox-capability reg "claude-code" "sandbox.os_exec") "verification_status")))
            (is (= "verified" (get (caps/sandbox-capability reg "antigravity-cli" "sandbox.os_exec") "verification_status")))
            (is (= "verified" (get (caps/sandbox-capability reg "codex" "sandbox.os_exec") "verification_status")))
            (is (= "verified" (get (caps/sandbox-capability reg "grok-build" "sandbox.os_exec") "verification_status")))
            (is (= "unsupported" (get (caps/sandbox-capability reg "opencode" "sandbox.os_exec") "verification_status")))

            (is (= ["compound_shell_command" "hook_trust_bypass" "subagent_inheritance"]
                   (caps/snapshot-bypass-surfaces reg "harness" "claude-code")))
            (is (= ["compound_shell_command" "subagent_inheritance"]
                   (caps/snapshot-bypass-surfaces reg "harness" "antigravity-cli")))
            (is (= ["compound_shell_command" "hook_trust_bypass"]
                   (caps/snapshot-bypass-surfaces reg "harness" "codex")))
            (is (= ["compound_shell_command" "hook_trust_bypass" "symlink_traversal"]
                   (caps/snapshot-bypass-surfaces reg "harness" "grok-build")))
            (is (= ["compound_shell_command" "hook_trust_bypass" "subagent_inheritance"]
                   (caps/snapshot-bypass-surfaces reg "harness" "opencode"))))

          (testing "discovery, observability, and snapshot validation across all 5 harnesses"
            (doseq [h (caps/list-harnesses reg)]
              (is (map? (caps/discovery reg h)) (str h " discovery"))
              (is (map? (caps/observability reg h)) (str h " observability"))
              (is (result/ok? (schema/validate "capability-snapshot"
                                               (caps/get-snapshot reg "harness" h)))
                  (str h " projected snapshot valid")))
            (is (= "hooks/hooks.json"
                   (caps/capability reg "harness" "claude-code" "hook_file_path"))))

          (testing "compiled registry.json parity against full pinned agent-harness-specs"
            (let [yaml-specs (:harness-specs reg)
                  compiled-json (:value (json/emit-string (build-compiled-registry-json yaml-specs)))
                  ^Path tmp (fs/create-temp-dir {:prefix "norma-pinned-json-"})]
              (try
                (spit (fs/file tmp "registry.json") compiled-json)
                (let [json-reg-res (caps/load-registry {:harness-specs-dir (str tmp)})]
                  (is (result/ok? json-reg-res) (str (:errors json-reg-res)))
                  (is (= (dissoc yaml-specs :source)
                         (dissoc (:harness-specs (:value json-reg-res)) :source)))
                  (is (= (:snapshots reg) (:snapshots (:value json-reg-res)))))
                (finally
                  (fs/delete-tree tmp))))))))))
