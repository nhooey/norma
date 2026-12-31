(ns norma.defaults-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [malli.core :as m]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.result :as result]))

(defn- uncommented-yaml-keys
  "Return a vector of `{:line :key}` for every YAML mapping key in `yaml-text`
  that lacks both an inline `#` comment and a preceding `#` comment line."
  [yaml-text]
  (let [lines (str/split-lines yaml-text)]
    (loop [idx 0
           prev-comment? false
           missing []]
      (if (= idx (count lines))
        missing
        (let [line (nth lines idx)
              trimmed (str/trim line)]
          (cond
            (str/blank? trimmed)
            (recur (inc idx) false missing)

            (str/starts-with? trimmed "#")
            (recur (inc idx) true missing)

            (str/starts-with? trimmed "-")
            (recur (inc idx) false missing)

            :else
            (if-let [[_ key-name rest-of-line] (re-matches #"^\s*([A-Za-z0-9_.-]+):(.*)$" line)]
              (let [inline-comment? (str/includes? rest-of-line "#")
                    documented? (or prev-comment? inline-comment?)]
                (recur (inc idx)
                       false
                       (if documented?
                         missing
                         (conj missing {:line (inc idx) :key key-name}))))
              (recur (inc idx) false missing))))))))

(deftest shipped-defaults-completeness-test
  (testing "resources/norma/defaults.yaml parses via strict YAML 1.2 and matches closed schema 1:1"
    (let [res (io/resource defaults/defaults-resource-path)
          _ (is (some? res) "defaults.yaml resource must exist on classpath")
          raw-text (slurp res)
          parsed (yaml/parse-string raw-text)
          loaded (defaults/load-shipped-defaults)
          schema-top-keys (set (map first (m/children (m/schema defaults/config-schema))))]
      (is (result/ok? parsed))
      (is (result/ok? loaded))
      (is (= (:value parsed) (:value loaded)))
      (is (= schema-top-keys (set (keys (:value loaded)))))
      (is (empty? (uncommented-yaml-keys raw-text))
          "Every top-level and leaf mapping key in defaults.yaml must have a comment")))

  (testing "named stage and target definitions use alias keys with zero enabled booleans"
    (let [cfg (:value (defaults/load-shipped-defaults))]
      (is (every? #(not (contains? % "enabled")) (vals (get cfg "stages"))))
      (is (every? #(not (contains? % "enabled")) (vals (get cfg "targets"))))
      (is (every? #(not (contains? % "enabled")) (vals (get-in cfg ["compatibility" "modalities"])))))))

(deftest validate-config-diagnostics-test
  (let [base (:value (defaults/load-shipped-defaults))]
    (testing "enabled boolean on target or stage definitions is rejected by closed schema"
      (let [res (defaults/validate-config (assoc-in base ["targets" "clippy" "enabled"] false))]
        (is (result/err? res))
        (is (= :defaults/unknown-key (get-in res [:errors 0 :code])))
        (is (str/includes? (get-in res [:errors 0 :message]) "'enabled'"))))

    (testing "missing required leaf setting fails closed with missing-key"
      (let [res (defaults/validate-config (update base "limits" dissoc "max_parallel_tools"))]
        (is (result/err? res))
        (is (= :defaults/missing-key (get-in res [:errors 0 :code])))
        (is (= ["limits" "max_parallel_tools"] (get-in res [:errors 0 :path])))))

    (testing "unknown top-level and nested keys include quoted names and nearest-key suggestions"
      (let [res (defaults/validate-config (assoc base "limts" {}))]
        (is (result/err? res))
        (is (= :defaults/unknown-key (get-in res [:errors 0 :code])))
        (is (str/includes? (get-in res [:errors 0 :message]) "'limts'"))
        (is (str/includes? (get-in res [:errors 0 :message]) "did you mean 'limits'?")))

      (let [res (defaults/validate-config (assoc-in base ["limits" "max_paralel_tools"] 2))]
        (is (result/err? res))
        (is (= :defaults/unknown-key (get-in res [:errors 0 :code])))
        (is (str/includes? (get-in res [:errors 0 :message]) "'max_paralel_tools'"))
        (is (str/includes? (get-in res [:errors 0 :message]) "did you mean 'max_parallel_tools'?"))))

    (testing "invalid enum values include quoted value and nearest-value suggestion"
      (let [res (defaults/validate-config (assoc-in base ["output" "format"] "yamll"))]
        (is (result/err? res))
        (is (= :defaults/invalid-value (get-in res [:errors 0 :code])))
        (is (str/includes? (get-in res [:errors 0 :message]) "'yamll'"))
        (is (str/includes? (get-in res [:errors 0 :message]) "did you mean 'yaml'?"))))

    (testing "invalid alias syntax and unknown stage alias references are rejected with suggestions"
      (let [bad-syntax (defaults/validate-config
                        (assoc-in base ["targets" "Bad Target!"]
                                  (get-in base ["targets" "ruff"])))
            bad-ref (defaults/validate-config
                     (assoc-in base ["targets" "ruff" "default_stages"] ["pre-comit"]))]
        (is (result/err? bad-syntax))
        (is (= :defaults/schema-error (get-in bad-syntax [:errors 0 :code])))
        (is (result/err? bad-ref))
        (is (= :defaults/invalid-alias (get-in bad-ref [:errors 0 :code])))
        (is (str/includes? (get-in bad-ref [:errors 0 :message]) "'pre-comit'"))
        (is (str/includes? (get-in bad-ref [:errors 0 :message]) "did you mean 'pre-commit'?"))))))

(deftest untrusted-command-firewall-test
  (testing "repo and estate layers reject every forbidden command key at any nesting depth"
    (doseq [layer [:repo :estate]
            bad-key ["command" "cmd" "exec" "shell" "script" "run" "argv" "bin" "Command"]]
      (let [res (defaults/check-untrusted-commands
                 {:layer layer
                  :source (str (name layer) ".yaml")
                  :data {"targets" {"ruff" {bad-key "echo pwned"}}}})]
        (is (result/err? res) (str "Expected rejection for " layer " / " bad-key))
        (is (= :defaults/untrusted-command (get-in res [:errors 0 :code])))
        (is (= ["targets" "ruff" bad-key] (get-in res [:errors 0 :path])))
        (is (str/includes? (get-in res [:errors 0 :message]) (str "'" bad-key "'"))))))

  (testing "nested command keys inside vectors in repo layers are rejected"
    (let [res (defaults/check-untrusted-commands
               {:layer :repo
                :source "norma.yaml"
                :data {"targets" {"ruff" {"default_stages" [{"shell" "sh -c id"}]}}}})]
      (is (result/err? res))
      (is (= :defaults/untrusted-command (get-in res [:errors 0 :code])))
      (is (= ["targets" "ruff" "default_stages" 0 "shell"]
             (get-in res [:errors 0 :path]))))))
