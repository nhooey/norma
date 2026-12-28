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

  (testing "merging shipped defaults with an empty override map yields identical values"
    (let [shipped (defaults/load-shipped-defaults)
          resolved (defaults/resolve-config [{:layer :repo :source "norma.yaml" :data {}}])]
      (is (result/ok? shipped))
      (is (result/ok? resolved))
      (is (= (:value shipped) (get-in resolved [:value :config])))
      (is (every? #(= :shipped (:layer %))
                  (defaults/flatten-provenance (get-in resolved [:value :provenance]))))))

  (testing "named stage and target definitions use alias keys with zero enabled booleans"
    (let [cfg (:value (defaults/load-shipped-defaults))]
      (is (every? #(not (contains? % "enabled")) (vals (get cfg "stages"))))
      (is (every? #(not (contains? % "enabled")) (vals (get cfg "targets"))))
      (is (every? #(not (contains? % "enabled")) (vals (get-in cfg ["compatibility" "modalities"])))))))

(deftest recursive-map-merge-and-list-replacement-test
  (testing "maps merge recursively while preserving untouched sibling keys and provenance"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"limits" {"max_parallel_tools" 8}
                        "stages" {"pre-commit" {"timeout_ms" 15000}}}}])]
      (is (result/ok? res))
      (let [{:keys [config provenance]} (:value res)]
        (is (= 8 (get-in config ["limits" "max_parallel_tools"])))
        (is (= 1048576 (get-in config ["limits" "max_input_bytes"])))
        (is (= 15000 (get-in config ["stages" "pre-commit" "timeout_ms"])))
        (is (= "fast" (get-in config ["stages" "pre-commit" "max_cost_class"])))
        (is (= {:value 8 :layer :repo :source "norma.yaml"}
               (defaults/provenance-at provenance ["limits" "max_parallel_tools"])))
        (is (= {:value 1048576 :layer :shipped :source "resources/norma/defaults.yaml"}
               (defaults/provenance-at provenance ["limits" "max_input_bytes"]))))))

  (testing "lists replace whole rather than concatenating"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"fallback_ladders" {"security_anchors" ["nix-check"]}
                        "targets" {"ruff" {"default_stages" ["pre-commit"]}}}}])]
      (is (result/ok? res))
      (let [{:keys [config provenance]} (:value res)]
        (is (= ["nix-check"] (get-in config ["fallback_ladders" "security_anchors"])))
        (is (= ["pre-commit"] (get-in config ["targets" "ruff" "default_stages"])))
        (is (= {:value ["nix-check"] :layer :repo :source "norma.yaml"}
               (defaults/provenance-at provenance ["fallback_ladders" "security_anchors"])))))))

(deftest alias-keyed-definitions-and-null-unset-test
  (testing "explicit null unsets a named target definition and records unset provenance"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"targets" {"clippy" nil}}}])]
      (is (result/ok? res))
      (let [{:keys [config provenance]} (:value res)]
        (is (not (contains? (get config "targets") "clippy")))
        (is (contains? (get config "targets") "ruff"))
        (is (= {:value nil :layer :repo :source "norma.yaml" :unset? true}
               (defaults/provenance-at provenance ["targets" "clippy"]))))))

  (testing "higher layer can re-introduce a definition unset by a lower layer"
    (let [custom-clippy {"modality" "deterministic"
                         "config_format" "toml"
                         "config_file" "clippy.toml"
                         "shared_build_cache" true
                         "sandbox_safe" true
                         "supports_root_projection" false
                         "default_stages" ["nix-check"]}
          res (defaults/resolve-config
               [{:layer :repo :source "norma.yaml" :data {"targets" {"clippy" nil}}}
                {:layer :flags :source "cli" :data {"targets" {"clippy" custom-clippy}}}])]
      (is (result/ok? res))
      (is (= ["nix-check"] (get-in res [:value :config "targets" "clippy" "default_stages"])))
      (is (= {:value ["nix-check"] :layer :flags :source "cli"}
             (defaults/provenance-at (get-in res [:value :provenance])
                                     ["targets" "clippy" "default_stages"])))))

  (testing "adding a custom alias-keyed target works without enabled booleans"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"targets" {"biome" {"modality" "deterministic"
                                            "config_format" "json"
                                            "config_file" "biome.json"
                                            "shared_build_cache" false
                                            "sandbox_safe" true
                                            "supports_root_projection" true
                                            "default_stages" ["post-edit" "pre-commit"]}}}}])]
      (is (result/ok? res))
      (is (= "biome.json" (get-in res [:value :config "targets" "biome" "config_file"])))))

  (testing "enabled boolean on target or stage definitions is rejected by closed schema"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"targets" {"clippy" {"enabled" false}}}}])]
      (is (result/err? res))
      (is (= :defaults/unknown-key (get-in res [:errors 0 :code])))
      (is (str/includes? (get-in res [:errors 0 :message]) "'enabled'"))))

  (testing "explicit null on a required leaf setting fails closed with missing-key"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"limits" {"max_parallel_tools" nil}}}])]
      (is (result/err? res))
      (is (= :defaults/missing-key (get-in res [:errors 0 :code])))
      (is (= ["limits" "max_parallel_tools"] (get-in res [:errors 0 :path]))))))

(deftest unknown-key-and-invalid-alias-diagnostics-test
  (testing "unknown top-level and nested keys include quoted names and nearest-key suggestions"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"limts" {"max_parallel_tools" 2}}}])]
      (is (result/err? res))
      (is (= :defaults/unknown-key (get-in res [:errors 0 :code])))
      (is (str/includes? (get-in res [:errors 0 :message]) "'limts'"))
      (is (str/includes? (get-in res [:errors 0 :message]) "did you mean 'limits'?")))

    (let [res (defaults/resolve-config
               [{:layer :user
                 :source "user.yaml"
                 :data {"limits" {"max_paralel_tools" 2}}}])]
      (is (result/err? res))
      (is (= :defaults/unknown-key (get-in res [:errors 0 :code])))
      (is (str/includes? (get-in res [:errors 0 :message]) "'max_paralel_tools'"))
      (is (str/includes? (get-in res [:errors 0 :message]) "did you mean 'max_parallel_tools'?"))))

  (testing "unknown key set to explicit null is still caught with nearest-key suggestion"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"limts" nil}}])]
      (is (result/err? res))
      (is (= :defaults/unknown-key (get-in res [:errors 0 :code])))
      (is (str/includes? (get-in res [:errors 0 :message]) "did you mean 'limits'?"))))

  (testing "invalid enum values include quoted value and nearest-value suggestion"
    (let [res (defaults/resolve-config
               [{:layer :flags
                 :source "cli"
                 :data {"output" {"format" "yamll"}}}])]
      (is (result/err? res))
      (is (= :defaults/invalid-value (get-in res [:errors 0 :code])))
      (is (str/includes? (get-in res [:errors 0 :message]) "'yamll'"))
      (is (str/includes? (get-in res [:errors 0 :message]) "did you mean 'yaml'?"))))

  (testing "invalid alias syntax and unknown stage alias references are rejected with suggestions"
    (let [bad-syntax (defaults/resolve-config
                      [{:layer :repo
                        :source "norma.yaml"
                        :data {"targets" {"Bad Target!" {"modality" "deterministic"}}}}])
          bad-ref (defaults/resolve-config
                   [{:layer :repo
                     :source "norma.yaml"
                     :data {"targets" {"ruff" {"default_stages" ["pre-comit"]}}}}])]
      (is (result/err? bad-syntax))
      (is (= :defaults/invalid-alias (get-in bad-syntax [:errors 0 :code])))
      (is (str/includes? (get-in bad-syntax [:errors 0 :message]) "'Bad Target!'"))
      (is (result/err? bad-ref))
      (is (= :defaults/invalid-alias (get-in bad-ref [:errors 0 :code])))
      (is (str/includes? (get-in bad-ref [:errors 0 :message]) "'pre-comit'"))
      (is (str/includes? (get-in bad-ref [:errors 0 :message]) "did you mean 'pre-commit'?"))))

  (testing "unknown layer keyword is rejected with nearest-layer suggestion"
    (let [res (defaults/resolve-config
               [{:layer :reop :source "norma.yaml" :data {}}])]
      (is (result/err? res))
      (is (= :defaults/unknown-layer (get-in res [:errors 0 :code])))
      (is (str/includes? (get-in res [:errors 0 :message]) "'reop'"))
      (is (str/includes? (get-in res [:errors 0 :message]) "did you mean 'repo'?")))))

(deftest untrusted-command-firewall-test
  (testing "repo and estate layers reject every forbidden command key at any nesting depth"
    (doseq [layer [:repo :estate]
            bad-key ["command" "cmd" "exec" "shell" "script" "run" "argv" "bin" "Command"]]
      (let [res (defaults/resolve-config
                 [{:layer layer
                   :source (str (name layer) ".yaml")
                   :data {"targets" {"ruff" {bad-key "echo pwned"}}}}])]
        (is (result/err? res) (str "Expected rejection for " layer " / " bad-key))
        (is (= :defaults/untrusted-command (get-in res [:errors 0 :code])))
        (is (= ["targets" "ruff" bad-key] (get-in res [:errors 0 :path])))
        (is (str/includes? (get-in res [:errors 0 :message]) (str "'" bad-key "'"))))))

  (testing "nested command keys inside vectors in repo layers are rejected"
    (let [res (defaults/resolve-config
               [{:layer :repo
                 :source "norma.yaml"
                 :data {"targets" {"ruff" {"default_stages" [{"shell" "sh -c id"}]}}}}])]
      (is (result/err? res))
      (is (= :defaults/untrusted-command (get-in res [:errors 0 :code])))
      (is (= ["targets" "ruff" "default_stages" 0 "shell"]
             (get-in res [:errors 0 :path]))))))

(deftest six-layer-precedence-and-provenance-test
  (testing "strict precedence shipped -> estate -> repo -> user -> env -> flags holds even when passed out of order"
    (let [res (defaults/resolve-config
               ;; Intentionally shuffled order to prove layer-order sorting.
               [{:layer :flags
                 :source "cli:--max-parallel-tools"
                 :data {"limits" {"max_parallel_tools" 16}
                        "output" {"report_format" "sarif"}}}
                {:layer :user
                 :source "~/.config/norma/config.yaml"
                 :data {"limits" {"max_parallel_tools" 6
                                  "hook_stage_timeout_ms" 4000}
                        "output" {"report_format" "json"
                                  "root_projection" "extend"}}}
                {:layer :estate
                 :source "org-policy.yaml"
                 :data {"limits" {"max_parallel_tools" 2
                                  "max_fallback_hops" 6}
                        "policy" {"shared_build_cache_policy" "error"}}}
                {:layer :env
                 :source "NORMA_OUTPUT_FORMAT"
                 :data {"limits" {"max_parallel_tools" 12}
                        "output" {"format" "json"}}}
                {:layer :repo
                 :source "norma.yaml"
                 :data {"limits" {"max_parallel_tools" 3
                                  "default_turn_end_max_vetoes" 3}
                        "policy" {"default_autofix" "safe"}}}])]
      (is (result/ok? res))
      (let [{:keys [config provenance]} (:value res)]
        ;; Highest layer (:flags) wins on contested key max_parallel_tools.
        (is (= 16 (get-in config ["limits" "max_parallel_tools"])))
        (is (= {:value 16 :layer :flags :source "cli:--max-parallel-tools"}
               (defaults/provenance-at provenance ["limits" "max_parallel_tools"])))

        ;; Exact provenance across all 6 distinct layers.
        (is (= {:value 1048576 :layer :shipped :source "resources/norma/defaults.yaml"}
               (defaults/provenance-at provenance ["limits" "max_input_bytes"])))
        (is (= {:value "error" :layer :estate :source "org-policy.yaml"}
               (defaults/provenance-at provenance ["policy" "shared_build_cache_policy"])))
        (is (= {:value "safe" :layer :repo :source "norma.yaml"}
               (defaults/provenance-at provenance ["policy" "default_autofix"])))
        (is (= {:value "extend" :layer :user :source "~/.config/norma/config.yaml"}
               (defaults/provenance-at provenance ["output" "root_projection"])))
        (is (= {:value "json" :layer :env :source "NORMA_OUTPUT_FORMAT"}
               (defaults/provenance-at provenance ["output" "format"])))
        (is (= {:value "sarif" :layer :flags :source "cli:--max-parallel-tools"}
               (defaults/provenance-at provenance ["output" "report_format"])))

        ;; Flattened provenance is deterministically sorted lexicographically by path.
        (let [flat (defaults/flatten-provenance provenance)
              dotted-paths (mapv #(str/join "." (:path %)) flat)]
          (is (= dotted-paths (vec (sort dotted-paths))))
          (is (= #{:shipped :estate :repo :user :env :flags}
                 (set (map :layer flat)))))))))