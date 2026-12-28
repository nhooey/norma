(ns norma.core-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [norma.core :as core]))

(deftest version-test
  (testing "packaged version is a non-blank semver string"
    (let [v (core/version)]
      (is (string? v))
      (is (not (str/blank? v)))
      (is (re-matches #"\d+\.\d+\.\d+.*" v)))))

(deftest dispatch-args-test
  (testing "--version returns exit 0 with version output"
    (let [res (core/dispatch-args ["--version"])]
      (is (= 0 (:exit res)))
      (is (= (str "norma " (core/version) "\n") (:out res)))
      (is (= "" (:err res)))))

  (testing "--help returns exit 0 with usage"
    (let [res (core/dispatch-args ["--help"])]
      (is (= 0 (:exit res)))
      (is (str/includes? (:out res) "Usage: norma"))))

  (testing "unknown flag returns exit 2 on stderr"
    (let [res (core/dispatch-args ["--nope"])]
      (is (= 2 (:exit res)))
      (is (= "" (:out res)))
      (is (str/includes? (:err res) "unknown option or command")))))
