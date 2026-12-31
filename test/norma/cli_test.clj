(ns norma.cli-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [norma.cli :as cli]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.shell.io :as sio])
  (:import
   (java.nio.file Files Path)
   (java.util.concurrent CountDownLatch TimeUnit)
   (java.util.concurrent.atomic AtomicInteger)))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Test fixture helpers (standalone tracked fixtures under spec/fixtures/cli/)
;; ---------------------------------------------------------------------------

(def ^:private fixtures-dir
  (fs/path "spec" "fixtures" "cli"))

(defn- read-fixture
  [filename]
  (let [res (sio/read-utf8-file (fs/path fixtures-dir filename))]
    (when (result/err? res)
      (throw (ex-info (str "Missing test fixture: " filename) res)))
    (:value res)))

(defn- with-temp-dir
  [f]
  (let [^Path tmp (fs/create-temp-dir {:prefix "norma-cli-test-"})]
    (try
      (f (str tmp))
      (finally
        (fs/delete-tree tmp)))))

(defn- write-repo-fixtures!
  [repo-dir {:keys [policy-fixture catalog-fixture lefthook? flake? claude?]}]
  (sio/write-file-atomic! (fs/path repo-dir "norma.yaml")
                          (read-fixture (or policy-fixture "sample-policy.yaml")))
  (sio/write-file-atomic! (fs/path repo-dir "checks.yaml")
                          (read-fixture (or catalog-fixture "sample-catalog.yaml")))
  (when lefthook?
    (sio/write-file-atomic! (fs/path repo-dir "lefthook.yml")
                            (read-fixture "lefthook.yml")))
  (when claude?
    (sio/write-file-atomic! (fs/path repo-dir ".claude" "settings.json")
                            (read-fixture "claude-settings.json")))
  (when flake?
    (sio/write-file-atomic! (fs/path repo-dir "flake.nix")
                            (read-fixture "sample-flake.nix"))))

;; ---------------------------------------------------------------------------
;; 1. `norma.shell.io` atomic writes, symlink containment, locking, unified diff
;; ---------------------------------------------------------------------------

(deftest shell-io-atomic-write-and-containment-test
  (with-temp-dir
    (fn [tmp]
      (testing "atomic write creates file cleanly with UTF-8 content"
        (let [target (fs/path tmp "sub" "file.txt")
              res (sio/write-file-atomic! target "hello\nworld\n")]
          (is (result/ok? res))
          (is (= "hello\nworld\n" (:value (sio/read-utf8-file target))))))

      (testing "resolve-contained-path rejects traversal and symlink escapes"
        (let [outside (fs/create-temp-dir {:prefix "norma-outside-"})]
          (try
            (let [outside-file (fs/path outside "secret.txt")
                  _ (sio/write-file-atomic! outside-file "secret")
                  escape-link (fs/path tmp "escape.txt")]
              (Files/createSymbolicLink escape-link outside-file (make-array java.nio.file.attribute.FileAttribute 0))
              (is (result/err? (sio/resolve-contained-path tmp "../secret.txt")))
              (is (result/err? (sio/resolve-contained-path tmp "escape.txt"))))
            (finally
              (fs/delete-tree outside)))))

      (testing "unified-diff returns nil on identical strings and unified hunk on mutation"
        (is (nil? (sio/unified-diff "a.py" "x = 1\n" "x = 1\n")))
        (let [d (sio/unified-diff "a.py" "x = 1\ny = 2\n" "x = 1\ny = 3\n")]
          (is (string? d))
          (is (str/includes? d "--- a/a.py"))
          (is (str/includes? d "+++ b/a.py"))
          (is (str/includes? d "-y = 2"))
          (is (str/includes? d "+y = 3")))))))

;; ---------------------------------------------------------------------------
;; 2. Subcommands: version, help, targets, config, schema export
;; ---------------------------------------------------------------------------

(deftest basic-subcommands-test
  (testing "--version and --help return exit 0"
    (let [ver (cli/version)
          v (cli/run-cli ["--version"])
          h (cli/run-cli ["--help"])]
      (is (string? ver))
      (is (re-matches #"\d+\.\d+\.\d+.*" ver))
      (is (= 0 (:exit v)))
      (is (= (str "norma " ver "\n") (:stdout v)))
      (is (= 0 (:exit h)))
      (is (str/includes? (:stdout h) "Usage: norma"))))

  (testing "targets list supports human, yaml, and json"
    (doseq [fmt ["human" "yaml" "json"]]
      (let [res (cli/run-cli ["targets" "list" "--format" fmt])]
        (is (= 0 (:exit res)))
        (is (str/includes? (:stdout res) "command-guard"))
        (is (str/includes? (:stdout res) "clj-kondo")))))

  (testing "config show --defaults emits valid YAML, JSON, and human output"
    (let [y (cli/run-cli ["config" "show" "--defaults" "--format" "yaml"])
          j (cli/run-cli ["config" "show" "--defaults" "--format" "json"])
          h (cli/run-cli ["config" "show" "--defaults" "--format" "human"])]
      (is (= 0 (:exit y)))
      (is (result/ok? (yaml/parse-string (:stdout y))))
      (is (= 0 (:exit j)))
      (is (result/ok? (json/parse-string (:stdout j))))
      (is (= 0 (:exit h)))
      (is (str/starts-with? (:stdout h) "norma config:\n"))))

  (testing "schema export writes all Draft 2020-12 schema files"
    (with-temp-dir
      (fn [tmp]
        (let [out-dir (str (fs/path tmp "schemas"))
              res (cli/run-cli ["schema" "export" "--out" out-dir])]
          (is (= 0 (:exit res)))
          (is (fs/regular-file? (fs/path out-dir "check-plan.schema.json")))
          (is (fs/regular-file? (fs/path out-dir "stage-report.schema.json")))
          (is (fs/regular-file? (fs/path out-dir "effective-enforcement.schema.json")))))))

  (testing "usage errors return exit 2"
    (is (= 2 (:exit (cli/run-cli ["--unknown-flag"]))))
    (is (= 2 (:exit (cli/run-cli ["schema" "export"]))))
    (is (= 2 (:exit (cli/run-cli ["run"]))))))

;; ---------------------------------------------------------------------------
;; 3. Full pipeline: resolve -> check -> explain -> audit-wiring -> verify
;; ---------------------------------------------------------------------------

(deftest resolve-check-explain-audit-verify-test
  (with-temp-dir
    (fn [repo]
      (write-repo-fixtures! repo {:lefthook? true :flake? true :claude? true})
      (let [common ["--repo" repo "--policy" "norma.yaml" "--catalog" "checks.yaml"]]
        (testing "resolve creates .norma/ artifacts atomically"
          (let [res (cli/run-cli (into ["resolve" "--out" ".norma" "--format" "human"] common))]
            (is (= 0 (:exit res)) (:stderr res))
            (is (fs/regular-file? (fs/path repo ".norma" "check-plan.yaml")))
            (is (fs/regular-file? (fs/path repo ".norma" "effective-enforcement.yaml")))
            (is (fs/regular-file? (fs/path repo ".norma" "stages" "pre-tool" "command-guard.yaml")))
            (is (fs/regular-file? (fs/path repo ".norma" "stages" "pre-commit" "ruff.toml")))))

        (testing "check exits 0 when clean and 1 when drift exists"
          (let [clean (cli/run-cli (into ["check" "--dir" ".norma" "--format" "human"] common))]
            (is (= 0 (:exit clean)))
            (is (str/includes? (:stdout clean) "CLEAN")))
          ;; Mutate a managed file to introduce drift
          (sio/write-file-atomic! (fs/path repo ".norma" "stages" "pre-commit" "ruff.toml") "# drifted\n")
          (let [drifted (cli/run-cli (into ["check" "--dir" ".norma" "--format" "json"] common))]
            (is (= 1 (:exit drifted)))
            (is (true? (get (:value (json/parse-string (:stdout drifted))) "drift"))))
          ;; Re-resolve restores clean state
          (is (= 0 (:exit (cli/run-cli (into ["resolve" "--out" ".norma"] common))))))

        (testing "explain renders human, yaml, json, and markdown-comment"
          (doseq [fmt ["human" "yaml" "json" "markdown-comment"]]
            (let [res (cli/run-cli (into ["explain" "--format" fmt] common))]
              (is (= 0 (:exit res)) (str "format=" fmt " stderr=" (:stderr res)))
              (is (str/includes? (:stdout res) "shell.no-force-push")))))

        (testing "audit-wiring verifies lefthook pre-commit wiring"
          (let [res (cli/run-cli (into ["audit-wiring" "--format" "json"] common))
                parsed (:value (json/parse-string (:stdout res)))]
            (is (= 0 (:exit res)) (:stdout res))
            (is (true? (get parsed "all_verified")))))

        (testing "verify succeeds when clean and wired (JSON and YAML parity), fails when unwired"
          (let [ok-json (cli/run-cli (into ["verify" "--dir" ".norma" "--format" "json"] common))
                ok-yaml (cli/run-cli (into ["verify" "--dir" ".norma" "--format" "yaml"] common))
                parsed-json (:value (json/parse-string (:stdout ok-json)))
                parsed-yaml (:value (yaml/parse-string (:stdout ok-yaml)))]
            (is (= 0 (:exit ok-json)))
            (is (= 0 (:exit ok-yaml)))
            (is (= parsed-json parsed-yaml))
            (is (contains? parsed-yaml "diff"))
            (is (contains? parsed-yaml "wiring")))
          (fs/delete (fs/path repo "lefthook.yml"))
          (let [fail-res (cli/run-cli (into ["verify" "--dir" ".norma" "--format" "json"] common))]
            (is (= 1 (:exit fail-res)))))))))

;; ---------------------------------------------------------------------------
;; 4. Declarative `command-guard` + SARIF & harness protocol envelopes
;; ---------------------------------------------------------------------------

(deftest stage-run-formats-and-harness-protocols-test
  (with-temp-dir
    (fn [repo]
      (write-repo-fixtures! repo {:lefthook? true})
      (is (= 0 (:exit (cli/run-cli ["resolve" "--repo" repo "--policy" "norma.yaml" "--catalog" "checks.yaml"]))))
      (is (fs/regular-file? (fs/path repo ".norma" "stages" "pre-tool" "command-guard.yaml")))

      (testing "command-guard is declarative-only and skipped cleanly by norma run"
        (let [res (cli/run-cli ["run" "--repo" repo "--stage" "pre-tool" "--format" "json"])
              sr (:value (json/parse-string (:stdout res)))]
          (is (= 0 (:exit res)) (:stderr res))
          (is (= "pass" (get sr "status")))
          (is (= 1 (get-in sr ["summary" "skipped"])))))

      (let [fail-exec (fn [argv _opts]
                        (if (= "ruff" (first argv))
                          (result/ok {:exit 1
                                      :out "[{\"code\":\"E501\",\"message\":\"Line too long\",\"filename\":\"bad.py\",\"location\":{\"row\":1,\"column\":1}}]\n"
                                      :err ""})
                          (result/ok {:exit 0 :out "" :err ""})))]
        (sio/write-file-atomic! (fs/path repo "bad.py") "x = 1\n")

        (testing "SARIF 2.1.0 and markdown-comment formats work on stage run"
          (let [sarif-out (str (fs/path repo "report.sarif"))
                s-res (cli/run-cli ["run" "--repo" repo "--stage" "pre-commit"
                                    "--files" "bad.py"
                                    "--format" "sarif" "--out" sarif-out]
                                   {:exec-fn fail-exec})
                m-res (cli/run-cli ["run" "--repo" repo "--stage" "pre-commit"
                                    "--files" "bad.py"
                                    "--format" "markdown-comment"]
                                   {:exec-fn fail-exec})]
            (is (= 1 (:exit s-res)))
            (is (fs/regular-file? (fs/path sarif-out)))
            (let [sarif (:value (json/parse-string (:value (sio/read-utf8-file sarif-out))))]
              (is (= "2.1.0" (get sarif "version")))
              (is (= 1 (count (get-in sarif ["runs" 0 "results"])))))
            (is (= 1 (:exit m-res)))
            (is (str/includes? (:stdout m-res) "FAIL"))))

        (testing "--harness-protocol canonical-v1 returns exit 2 on deny"
          (let [res (cli/run-cli ["run" "--repo" repo "--stage" "pre-commit"
                                  "--files" "bad.py"
                                  "--harness-protocol" "canonical-v1"]
                                 {:exec-fn fail-exec})
                env (:value (json/parse-string (:stdout res)))]
            (is (= 2 (:exit res)))
            (is (= "canonical-v1" (get env "protocol")))
            (is (= "deny" (get env "decision")))))

        (testing "native harness envelopes respect antigravity-cli exit-0 deny vs claude-code exit-2 deny"
          (let [ag (cli/run-cli ["run" "--repo" repo "--stage" "pre-commit"
                                 "--files" "bad.py" "--harness" "antigravity-cli"]
                                {:exec-fn fail-exec})
                ag-env (:value (json/parse-string (:stdout ag)))
                cc (cli/run-cli ["run" "--repo" repo "--stage" "pre-commit"
                                 "--files" "bad.py" "--harness" "claude-code"]
                                {:exec-fn fail-exec})
                cc-env (:value (json/parse-string (:stdout cc)))]
            (is (= 0 (:exit ag)))
            (is (= "deny" (get ag-env "decision")))
            (is (= 2 (:exit cc)))
            (is (= "block" (get cc-env "decision")))))))))

;; ---------------------------------------------------------------------------
;; 5. Concurrent `post-edit` per-file `FileChannel/lock` + unified autofix diff
;; ---------------------------------------------------------------------------

(deftest concurrent-post-edit-autofix-lock-and-diff-test
  (with-temp-dir
    (fn [repo]
      (write-repo-fixtures! repo {:lefthook? true})
      (is (= 0 (:exit (cli/run-cli ["resolve" "--repo" repo "--policy" "norma.yaml" "--catalog" "checks.yaml"]))))
      (let [target-rel "app.py"
            target-abs (fs/path repo target-rel)
            lock-dir (str (fs/path repo ".locks"))
            _ (sio/write-file-atomic! target-abs "x=1\n")
            in-flight (AtomicInteger. 0)
            max-overlap (AtomicInteger. 0)
            start-latch (CountDownLatch. 1)
            ;; Simulated autofix tool that increments counter in file while checking mutual exclusion
            mock-exec (fn [argv _opts]
                        (let [cur (.incrementAndGet in-flight)]
                          (.accumulateAndGet max-overlap cur
                                             (reify java.util.function.IntBinaryOperator
                                               (applyAsInt [_ a b] (Math/max a b))))
                          (try
                            (Thread/sleep 25)
                            (let [prev (:value (sio/read-utf8-file target-abs))
                                  next-str (str prev "# fixed-by-" (first argv) "\n")]
                              (sio/write-file-atomic! target-abs next-str)
                              (result/ok {:exit 0 :out "[]" :err ""}))
                            (finally
                              (.decrementAndGet in-flight)))))
            workers (mapv (fn [_]
                            (future
                              (.await start-latch 5 TimeUnit/SECONDS)
                              (cli/run-cli ["run" "--repo" repo "--stage" "post-edit"
                                            "--files" target-rel "--harness" "claude-code"]
                                           {:exec-fn mock-exec
                                            :lock-dir lock-dir})))
                          (range 4))]
        (.countDown start-latch)
        (let [results (mapv deref workers)]
          (testing "per-file lock strictly serializes concurrent post-edit autofix invocations"
            (is (= 1 (.get max-overlap)) "Expected zero concurrent overlap under FileChannel/lock"))

          (testing "all 4 serialized mutations are preserved without lost updates"
            (let [final-content (:value (sio/read-utf8-file target-abs))
                  lines (str/split-lines final-content)]
              (is (= 5 (count lines)))))

          (testing "unified autofix diff is injected into claude-code additionalContext"
            (doseq [r results]
              (is (= 0 (:exit r)))
              (let [env (:value (json/parse-string (:stdout r)))
                    add-ctx (get-in env ["hookSpecificOutput" "additionalContext"])]
                (is (string? add-ctx))
                (is (str/includes? add-ctx "--- a/app.py"))
                (is (str/includes? add-ctx "+# fixed-by-ruff"))))))))))

;; ---------------------------------------------------------------------------
;; 6. `turn-end` `max_vetoes` termination, `hybrid_gate` pre-filter, external runners
;; ---------------------------------------------------------------------------

(deftest turn-end-max-vetoes-and-hybrid-external-runners-test
  (with-temp-dir
    (fn [repo]
      (let [norma-dir (fs/path repo ".norma")]
        (sio/write-file-atomic! (fs/path norma-dir "check-plan.yaml")
                                (read-fixture "turn-end-check-plan.yaml"))
        (sio/write-file-atomic! (fs/path norma-dir "stages" "turn-end" "rubrics.yaml")
                                (read-fixture "turn-end-rubrics.yaml"))

        (testing "hybrid_gate skips escalation when path_globs do not match"
          (let [res (cli/run-cli ["run" "--repo" repo "--stage" "turn-end"
                                  "--files" "README.md" "--format" "json"])
                sr (:value (json/parse-string (:stdout res)))]
            (is (= 0 (:exit res)))
            (is (= "pass" (get sr "status")))
            (is (= 1 (get-in sr ["summary" "skipped"])))))

        (testing "hybrid_gate escalates when path_globs match and fails with exit 3 when unconfigured"
          (let [res (cli/run-cli ["run" "--repo" repo "--stage" "turn-end"
                                  "--files" "src/app.clj" "--format" "json"]
                                 {:env {"XDG_CONFIG_HOME" (str (fs/path repo "empty-xdg"))}})]
            (is (= 3 (:exit res)))
            (is (str/includes? (:stderr res) "unconfigured-external-runner"))))

        (testing "trusted external runner in runners.yaml executes when configured"
          (let [runners-path (str (fs/path repo "runners.yaml"))
                _ (sio/write-file-atomic! runners-path (read-fixture "runners.yaml"))
                mock-exec (fn [argv _opts]
                            (is (= ["mock-judge" "--strict"] argv))
                            (result/ok {:exit 1
                                        :out "{\"verdict\":\"fail\",\"reason\":\"Impure call in core\"}"
                                        :err ""}))
                res (cli/run-cli ["run" "--repo" repo "--stage" "turn-end"
                                  "--files" "src/app.clj"
                                  "--runners-config" runners-path
                                  "--veto-count" "1"
                                  "--format" "json"]
                                 {:exec-fn mock-exec})]
            (is (= 1 (:exit res)))
            (is (= "fail" (get (:value (json/parse-string (:stdout res))) "status")))))

        (testing "turn-end max_vetoes terminates veto loop cleanly when budget reached"
          (let [res (cli/run-cli ["run" "--repo" repo "--stage" "turn-end"
                                  "--files" "src/app.clj"
                                  "--veto-count" "2"
                                  "--format" "json"])
                sr (:value (json/parse-string (:stdout res)))]
            (is (= 0 (:exit res)))
            (is (= "pass" (get sr "status")))
            (is (str/includes? (get-in sr ["findings" 0 "message"]) "veto budget reached"))))))))

;; ---------------------------------------------------------------------------
;; 7. Untrusted-manifest rejection, config_file containment, and I/O errors
;; ---------------------------------------------------------------------------

(deftest untrusted-manifest-and-io-errors-test
  (with-temp-dir
    (fn [repo]
      (testing "policy with forbidden command key fails closed with exit 2"
        (sio/write-file-atomic! (fs/path repo "norma.yaml")
                                (read-fixture "untrusted-policy.yaml"))
        (let [res (cli/run-cli ["explain" "--repo" repo "--policy" "norma.yaml"])]
          (is (= 2 (:exit res)))
          (is (str/includes? (:stderr res) "untrusted-command"))))

      (testing "check-plan.yaml declaring untrusted tool fails closed with exit 2"
        (sio/write-file-atomic! (fs/path repo ".norma" "check-plan.yaml")
                                (read-fixture "untrusted-tool-check-plan.yaml"))
        (let [res (cli/run-cli ["run" "--repo" repo "--stage" "pre-commit"])]
          (is (= 2 (:exit res)))
          (is (str/includes? (:stderr res) "untrusted-tool"))))

      (testing "check-plan.yaml with escaping config_file traversal fails closed with exit 2"
        (fs/create-dirs (fs/path repo ".norma" "stages" "pre-tool"))
        (sio/write-file-atomic! (fs/path repo ".norma" "check-plan.yaml")
                                (read-fixture "escape-config-check-plan.yaml"))
        (let [res (cli/run-cli ["run" "--repo" repo "--stage" "pre-tool"])]
          (is (= 2 (:exit res)))
          (is (str/includes? (:stderr res) "reconcile/path-escape"))))

      (testing "missing policy file returns exit 3 (I/O error)"
        (let [res (cli/run-cli ["explain" "--repo" repo "--policy" "does-not-exist.yaml"])]
          (is (= 3 (:exit res))))))))

(deftest main-shuts-down-agents-on-exit-zero-test
  (let [shutdown-called (volatile! false)]
    (with-redefs [clojure.core/shutdown-agents (fn [] (vreset! shutdown-called true))
                  cli/run-cli (fn [_ _] {:exit 0 :stdout "ok\n" :stderr ""})]
      (is (= "ok\n" (with-out-str (cli/-main "--version"))))
      (is (true? @shutdown-called)))))
