(ns norma.reconcile-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [norma.reconcile :as reconcile]
   [norma.result :as result]
   [norma.shell.io :as sio])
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

(deftest pure-diff-ir-and-stale-pruning-test
  (testing "diff-state classifies create, update, delete, unchanged and preserves unmanaged files"
    (let [desired {:out-dir ".norma"
                   :norma {".norma/check-plan.yaml" "schema_version: '1.0'\n"
                           ".norma/effective-enforcement.yaml" "schema_version: '1.0'\n"
                           ".norma/stages/pre-commit/ruff.toml" "[lint]\nselect = [\"E\"]\n"}
                   :root-projections {"ruff.toml" "extend = \".norma/stages/pre-commit/ruff.toml\"\n"}}
          observed {".norma/check-plan.yaml" "schema_version: '1.0'\n"
                    ".norma/stages/pre-commit/ruff.toml" "[lint]\nselect = [\"F\"]\n"
                    ".norma/stages/obsolete/old.toml" "stale = true\n"
                    "README.md" "# Unmanaged repo file\n"
                    "src/app.clj" "(ns app)\n"}
          res (reconcile/diff-state desired observed)]
      (is (result/ok? res))
      (let [diff (:value res)
            by-path (into {} (map (juxt :path identity) (:actions diff)))]
        (is (true? (:drift? diff)))
        (is (= {:create 2 :update 1 :delete 1 :unchanged 1 :total 5}
               (:summary diff)))
        (is (= :unchanged (:op (get by-path ".norma/check-plan.yaml"))))
        (is (= :create (:op (get by-path ".norma/effective-enforcement.yaml"))))
        (is (= :update (:op (get by-path ".norma/stages/pre-commit/ruff.toml"))))
        (is (= :delete (:op (get by-path ".norma/stages/obsolete/old.toml"))))
        (is (= :norma (:scope (get by-path ".norma/stages/obsolete/old.toml"))))
        (is (= :create (:op (get by-path "ruff.toml"))))
        (is (= :root-projection (:scope (get by-path "ruff.toml"))))
        ;; Unmanaged files outside .norma/ are never touched or scheduled for deletion
        (is (not (contains? by-path "README.md")))
        (is (not (contains? by-path "src/app.clj")))))))

(deftest check-drift-exit-code-semantics-test
  (testing "check-drift returns exit-code 1 on drift and 0 when clean"
    (let [desired {:norma {".norma/check-plan.yaml" "schema_version: '1.0'\n"}}
          drifted (reconcile/check-drift desired {})
          clean (reconcile/check-drift desired {".norma/check-plan.yaml" "schema_version: '1.0'\n"})]
      (is (result/ok? drifted))
      (is (true? (get-in drifted [:value :drift?])))
      (is (= 1 (get-in drifted [:value :exit-code])))

      (is (result/ok? clean))
      (is (false? (get-in clean [:value :drift?])))
      (is (= 0 (get-in clean [:value :exit-code]))))))

(deftest path-containment-rejection-test
  (testing "validate-relative-path and diff-state reject traversal, absolute paths, and NUL bytes"
    (doseq [bad-path ["../escape.yaml"
                      ".norma/../../etc/passwd"
                      "/etc/passwd"
                      "C:\\Windows\\win.ini"
                      ".norma/bad\u0000file.yaml"
                      ".norma//double.yaml"
                      ".norma/./dot.yaml"
                      ""]]
      (is (result/err? (reconcile/validate-relative-path bad-path))
          (str "Expected rejection for: " (pr-str bad-path))))

    (testing "diff-state rejects :norma files outside out-dir and :root-projection files inside out-dir"
      (let [bad-norma (reconcile/diff-state {:norma {"outside.yaml" "x"}} {})
            bad-proj (reconcile/diff-state {:root-projections {".norma/inside.yaml" "x"}} {})]
        (is (result/err? bad-norma))
        (is (= :reconcile/path-escape (-> bad-norma :errors first :code)))
        (is (result/err? bad-proj))
        (is (= :reconcile/invalid-scope (-> bad-proj :errors first :code)))))))

(deftest build-desired-state-test
  (testing "build-desired-state emits canonical YAML or JSON for check-plan and effective-enforcement"
    (let [res (reconcile/build-desired-state
               {:out-dir ".norma"
                :format "yaml"
                :check-plan {"schema_version" "1.0" "stages" {}}
                :effective-enforcement {"schema_version" "1.0" "targets" {} "rule_summary" {}
                                        "capability_gaps" [] "bypass_surfaces" []}
                :staged-files {".norma/stages/pre-commit/ruff.toml" "[lint]\n"}
                :root-projections {"ruff.toml" "extend = \".norma/stages/pre-commit/ruff.toml\"\n"}})]
      (is (result/ok? res))
      (is (= #{".norma/check-plan.yaml"
               ".norma/effective-enforcement.yaml"
               ".norma/stages/pre-commit/ruff.toml"}
             (set (keys (get-in res [:value :norma])))))
      (is (= #{"ruff.toml"}
             (set (keys (get-in res [:value :root-projections]))))))))

(deftest disk-apply-idempotence-pruning-and-preservation-test
  (let [tmp (make-temp-dir "norma-reconcile-test")]
    (try
      ;; Seed an unmanaged repo file and a stale file inside .norma/
      (spit (fs/file tmp "README.md") "# Keep me\n")
      (fs/create-dirs (fs/path tmp ".norma/stages/obsolete"))
      (spit (fs/file tmp ".norma/stages/obsolete/stale.toml") "old = true\n")

      (let [desired {:out-dir ".norma"
                     :norma {".norma/check-plan.yaml" "schema_version: '1.0'\n"
                             ".norma/stages/pre-commit/ruff.toml" "[lint]\nselect = [\"E\"]\n"}
                     :root-projections {"ruff.toml" "extend = \".norma/stages/pre-commit/ruff.toml\"\n"}}
            obs1 (:value (reconcile/read-observed-state tmp {:out-dir ".norma"
                                                             :root-projection-paths ["ruff.toml"]}))
            plan1 (:value (reconcile/plan-reconcile desired obs1))
            apply1 (sio/apply-reconcile-plan-atomic! tmp plan1)]
        (is (result/ok? apply1))
        (is (= 4 (:applied-count (:value apply1))))
        (is (= [".norma/stages/obsolete/stale.toml"] (:deleted (:value apply1))))
        ;; Unmanaged file untouched
        (is (= "# Keep me\n" (slurp (fs/file tmp "README.md"))))
        ;; Stale file and its empty parent directory removed
        (is (not (fs/exists? (fs/path tmp ".norma/stages/obsolete/stale.toml"))))
        (is (not (fs/exists? (fs/path tmp ".norma/stages/obsolete"))))

        ;; Second diff must be completely empty (idempotent)
        (let [obs2 (:value (reconcile/read-observed-state tmp {:out-dir ".norma"
                                                               :root-projection-paths ["ruff.toml"]}))
              drift2 (:value (reconcile/check-drift desired obs2))]
          (is (false? (:drift? drift2)))
          (is (= 0 (:exit-code drift2)))
          (is (= {:create 0 :update 0 :delete 0 :unchanged 3 :total 3}
                 (get-in drift2 [:diff :summary])))))
      (finally
        (delete-tree! tmp)))))

(deftest symlink-escape-rejection-test
  (let [repo-dir (make-temp-dir "norma-reconcile-repo")
        outside-dir (make-temp-dir "norma-reconcile-outside")]
    (try
      (let [secret-file (fs/path outside-dir "secret.txt")]
        (spit (fs/file secret-file) "top-secret\n")
        (fs/create-dirs (fs/path repo-dir ".norma"))
        ;; Create a symlink inside .norma/ pointing outside repo-dir
        (Files/createSymbolicLink (fs/path repo-dir ".norma/escape.yaml") secret-file
                                  (make-array FileAttribute 0))

        (testing "resolve-contained-path rejects symlink pointing outside root"
          (let [res (reconcile/resolve-contained-path repo-dir ".norma/escape.yaml")]
            (is (result/err? res))
            (is (= :reconcile/symlink-escape (-> res :errors first :code)))))

        (testing "read-observed-state fails closed on symlink escape inside .norma/"
          (let [res (reconcile/read-observed-state repo-dir {:out-dir ".norma"})]
            (is (result/err? res))
            (is (= :reconcile/symlink-escape (-> res :errors first :code)))))

        (testing "apply-reconcile-plan-atomic! fails closed before mutating a symlink target outside root"
          (let [plan {:out-dir ".norma"
                      :apply-actions [{:op :update
                                       :path ".norma/escape.yaml"
                                       :scope :norma
                                       :desired "overwritten\n"}]}
                res (sio/apply-reconcile-plan-atomic! repo-dir plan)]
            (is (result/err? res))
            (is (= :reconcile/symlink-escape (-> res :errors first :code)))
            (is (= "top-secret\n" (slurp (fs/file secret-file)))))))
      (finally
        (delete-tree! repo-dir)
        (delete-tree! outside-dir)))))
