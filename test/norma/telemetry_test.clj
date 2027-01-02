(ns norma.telemetry-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [norma.cli :as cli]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.schema :as schema]
   [norma.schema.json-schema :as json-schema]
   [norma.shell.runner :as runner]
   [norma.shell.telemetry :as shell-telemetry])
  (:import
   (com.networknt.schema InputFormat Schema SchemaRegistry SpecificationVersion)
   (java.nio.file Files)
   (java.nio.file.attribute PosixFilePermissions)))

(set! *warn-on-reflection* true)

(defn- compile-telemetry-schema
  ^Schema []
  (let [^String js (:value (json-schema/export-schema-json "telemetry-event"))
        ^SchemaRegistry registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)]
    (.getSchema registry js)))

(defn- setup-minimal-stage-repo!
  [tmp-dir stage]
  (let [norma-dir (fs/path tmp-dir ".norma")
        stage-dir (fs/path norma-dir "stages" stage)]
    (fs/create-dirs stage-dir)
    (spit (str (fs/path norma-dir "check-plan.yaml"))
          (:value
           (yaml/emit-string
            {"schema_version" "1.0"
             "stages" {stage {"enforcement_bucket" (if (= stage "nix-check") "nix_check" "local_vcs")
                              "timeout_ms" 30000
                              "fail_policy" "fail_closed"
                              "tools" {"ruff" {"config_file" "ruff.toml"
                                               "config_format" "toml"
                                               "rules" ["py/no-secret"]
                                               "rule_modes" {"py/no-secret" "block"}
                                               "autofix" "none"
                                               "shared_build_cache" false}}}}})))
    (spit (str (fs/path stage-dir "ruff.toml")) "line-length = 100\n")
    norma-dir))

(deftest telemetry-schema-permissions-and-summarize-test
  (let [tmp-dir (fs/create-temp-dir {:prefix "norma-telemetry-perm-"})
        state-dir (fs/path tmp-dir "xdg-state")
        repo-dir (fs/path tmp-dir "repo")
        norma-dir (setup-minimal-stage-repo! repo-dir "pre-commit")
        compiled (compile-telemetry-schema)
        ruff-stub (fn [_argv _opts]
                    (result/ok
                     {:exit 1
                      :err ""
                      :out (:value
                            (json/emit-string
                             [{"code" "py/no-secret"
                               "message" "Found violation"
                               "filename" "src/app.py"
                               "location" {"row" 4 "column" 1}}]))}))]
    (try
      (let [res (runner/run-stage! {:stage "pre-commit"
                                    :norma-dir (str norma-dir)
                                    :repo-dir (str repo-dir)
                                    :harness "claude-code"
                                    :model-id "claude-sonnet-4"
                                    :repo-id "nhooey/norma"
                                    :telemetry-timestamp "2027-01-02T14:30:00Z"
                                    :env {"XDG_STATE_HOME" (str state-dir)}
                                    :exec-fn ruff-stub})
            telem-dir (fs/path state-dir "norma" "telemetry")
            shard-path (fs/path telem-dir "events-2027-01.jsonl")]
        (is (result/ok? res))
        (is (fs/directory? telem-dir))
        (is (fs/regular-file? shard-path))

        (testing "Unix POSIX permissions are 0700 on telemetry dir and 0600 on JSONL shard"
          (let [dir-mode (PosixFilePermissions/toString (Files/getPosixFilePermissions telem-dir (make-array java.nio.file.LinkOption 0)))
                file-mode (PosixFilePermissions/toString (Files/getPosixFilePermissions shard-path (make-array java.nio.file.LinkOption 0)))]
            (is (= "rwx------" dir-mode))
            (is (= "rw-------" file-mode))))

        (testing "emitted JSONL lines validate against Draft 2020-12 telemetry-event.schema.json"
          (let [lines (remove str/blank? (str/split-lines (slurp (str shard-path))))]
            (is (= 1 (count lines)))
            (let [line (first lines)
                  parsed (:value (json/parse-string line))
                  js-errs (vec (.validate compiled ^String line InputFormat/JSON))]
              (is (result/ok? (schema/validate "telemetry-event" parsed)))
              (is (empty? js-errs) (str "Draft 2020-12 errors: " (pr-str (mapv str js-errs))))
              (is (= "block" (get parsed "mode")))
              (is (= "claude-code" (get parsed "harness")))
              (is (= "nhooey/norma" (get parsed "repo_id"))))))

        (testing "norma telemetry summarize renders human, json, and yaml"
          (let [h-res (cli/run-cli ["telemetry" "summarize" "--format" "human"]
                                   {:env {"XDG_STATE_HOME" (str state-dir)}})
                j-res (cli/run-cli ["telemetry" "summarize" "--format" "json"]
                                   {:env {"XDG_STATE_HOME" (str state-dir)}})
                y-res (cli/run-cli ["telemetry" "summarize" "--format" "yaml"]
                                   {:env {"XDG_STATE_HOME" (str state-dir)}})]
            (is (= 0 (:exit h-res)) (:stderr h-res))
            (is (str/includes? (:stdout h-res) "1 events"))
            (is (= 0 (:exit j-res)) (:stderr j-res))
            (is (= 1 (get-in (:value (json/parse-string (:stdout j-res))) ["total_events"])))
            (is (= {"block" 1} (get-in (:value (json/parse-string (:stdout j-res))) ["by_mode"])))
            (is (= 0 (:exit y-res)) (:stderr y-res))
            (is (= 1 (get-in (:value (yaml/parse-string (:stdout y-res))) ["total_events"]))))))
      (finally
        (fs/delete-tree tmp-dir)))))

(deftest nix-check-and-opt-out-write-zero-files-test
  (let [tmp-dir (fs/create-temp-dir {:prefix "norma-telemetry-nowrite-"})
        state-dir (fs/path tmp-dir "xdg-state")
        repo-dir (fs/path tmp-dir "repo")
        nix-norma (setup-minimal-stage-repo! repo-dir "nix-check")
        ruff-stub (fn [_argv _opts]
                    (result/ok
                     {:exit 1
                      :err ""
                      :out (:value
                            (json/emit-string
                             [{"code" "py/no-secret"
                               "message" "Violation"
                               "filename" "src/a.py"
                               "location" {"row" 1 "column" 1}}]))}))]
    (try
      (testing "--stage nix-check writes zero telemetry files even with writable XDG_STATE_HOME"
        (let [res (runner/run-stage! {:stage "nix-check"
                                      :norma-dir (str nix-norma)
                                      :repo-dir (str repo-dir)
                                      :env {"XDG_STATE_HOME" (str state-dir)}
                                      :exec-fn ruff-stub})]
          (is (result/ok? res))
          (is (not (fs/exists? (fs/path state-dir "norma" "telemetry"))))))

      (testing "NORMA_TELEMETRY=off writes zero telemetry files"
        (let [repo2 (fs/path tmp-dir "repo2")
              n2 (setup-minimal-stage-repo! repo2 "pre-commit")
              res (runner/run-stage! {:stage "pre-commit"
                                      :norma-dir (str n2)
                                      :repo-dir (str repo2)
                                      :env {"XDG_STATE_HOME" (str state-dir)
                                            "NORMA_TELEMETRY" "off"}
                                      :exec-fn ruff-stub})]
          (is (result/ok? res))
          (is (not (fs/exists? (fs/path state-dir "norma" "telemetry"))))))

      (testing "fail-open when XDG_STATE_HOME target is unwritable (regular file blocking directory)"
        (let [blocker (fs/path tmp-dir "not-a-dir")
              _ (spit (str blocker) "occupied")
              repo3 (fs/path tmp-dir "repo3")
              n3 (setup-minimal-stage-repo! repo3 "pre-commit")
              res (runner/run-stage! {:stage "pre-commit"
                                      :norma-dir (str n3)
                                      :repo-dir (str repo3)
                                      :env {"XDG_STATE_HOME" (str blocker)}
                                      :exec-fn ruff-stub})]
          (is (result/ok? res) "Telemetry I/O failure must fail open without crashing norma run")))
      (finally
        (fs/delete-tree tmp-dir)))))

(deftest privacy-regression-secrets-and-home-paths-test
  (let [tmp-dir (fs/create-temp-dir {:prefix "norma-telemetry-privacy-"})
        state-dir (fs/path tmp-dir "xdg-state")
        repo-dir (fs/path tmp-dir "repo")
        norma-dir (setup-minimal-stage-repo! repo-dir "pre-commit")
        secret-gh "ghp_SYNTHETICSECRETTOKEN987654321"
        secret-aws "AKIA_SYNTHETIC_KEY_1234567890"
        home-path "/Users/alice/private-projects/secret.py"
        ruff-stub (fn [_argv _opts]
                    (result/ok
                     {:exit 1
                      :err ""
                      :out (:value
                            (json/emit-string
                             [{"code" "py/no-secret"
                               "message" (str "Leaked " secret-gh " and " secret-aws " in " home-path)
                               "filename" home-path
                               "location" {"row" 9 "column" 2}}]))}))]
    (try
      (let [res (runner/run-stage! {:stage "pre-commit"
                                    :norma-dir (str norma-dir)
                                    :repo-dir home-path
                                    :repo-id home-path
                                    :telemetry-timestamp "2027-01-02T15:00:00Z"
                                    :env {"XDG_STATE_HOME" (str state-dir)
                                          "SECRET_API_KEY" secret-gh}
                                    :exec-fn ruff-stub})
            telem-dir (fs/path state-dir "norma" "telemetry")
            shard-path (fs/path telem-dir "events-2027-01.jsonl")
            content (slurp (str shard-path))]
        (is (result/ok? res))
        (is (not (str/includes? content secret-gh)))
        (is (not (str/includes? content secret-aws)))
        (is (not (str/includes? content "/Users/alice")))
        (is (not (str/includes? content "private-projects")))
        (is (str/includes? content "sha256:")))
      (finally
        (fs/delete-tree tmp-dir)))))

(deftest concurrent-telemetry-writers-integrity-test
  (let [tmp-dir (fs/create-temp-dir {:prefix "norma-telemetry-conc-"})
        telem-dir (fs/path tmp-dir "telemetry")
        compiled (compile-telemetry-schema)
        worker-count 8
        events-per-worker 10]
    (try
      (let [futs (doall
                  (for [w (range worker-count)]
                    (future
                      (dotimes [i events-per-worker]
                        (let [ev {"schema_version" "1.0"
                                  "timestamp" "2027-01-02T16:00:00Z"
                                  "rule_id" (str "conc.rule." w "." i)
                                  "traces_to" []
                                  "skill" nil
                                  "skill_revision" nil
                                  "tool" "ast-grep"
                                  "layer" "pre-commit"
                                  "harness" "claude-code"
                                  "model_id" nil
                                  "check_kind" "deterministic"
                                  "mode" "block"
                                  "baseline_state" "new"
                                  "repo_id" "nhooey/norma"}
                              r (shell-telemetry/append-events!
                                 [ev]
                                 {:telemetry-dir-override (str telem-dir)})]
                          (is (true? (:ok r))))))))]
        (doseq [f futs] @f)
        (let [shard-path (fs/path telem-dir "events-2027-01.jsonl")
              lines (vec (remove str/blank? (str/split-lines (slurp (str shard-path)))))]
          (is (= (* worker-count events-per-worker) (count lines)))
          (doseq [ln lines]
            (let [p (json/parse-string ln)]
              (is (result/ok? p))
              (is (empty? (vec (.validate compiled ^String ln InputFormat/JSON))))))))
      (finally
        (fs/delete-tree tmp-dir)))))
