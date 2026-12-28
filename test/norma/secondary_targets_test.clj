(ns norma.secondary-targets-test
  (:require
   [babashka.process :as proc]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [norma.codec.json :as json]
   [norma.codec.toml :as toml]
   [norma.codec.yaml :as yaml]
   [norma.compose :as compose]
   [norma.result :as result]
   [norma.targets.clippy :as clippy]
   [norma.targets.command-guard :as command-guard]
   [norma.targets.shellcheck :as shellcheck]
   [norma.targets.statix :as statix]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- resolved-entry
  ([rule-id tool fragment]
   (resolved-entry rule-id tool fragment "error"))
  ([rule-id tool fragment mode]
   {:rule_id rule-id
    :mode mode
    :autofix "none"
    :rule {"rule_id" rule-id
           "modality" "deterministic"
           "kind" (if (= tool "command-guard") "command_guard" "linter_rule")
           "tool" tool
           "determinism" "deterministic"
           "sandbox_safe" true
           "cost_class" "fast"
           "scope" "file"
           "supports_scopes" ["file" "changed_files" "package" "repo"]
           "fragment" fragment}}))

(defn- parse-shell-ast
  "Invoke Nix-pinned `shfmt --to-json` on `script` and parse the resulting JSON AST."
  [script]
  (let [{:keys [exit out err]} (proc/shell {:in script :out :string :err :string :continue true}
                                           "shfmt" "--to-json")]
    (if (zero? (long exit))
      (json/parse-string out)
      (result/err :shfmt/parse-failed (str "shfmt --to-json failed: " err)))))

;; ---------------------------------------------------------------------------
;; 1. Unit tests for clippy, shellcheck, statix, and command-guard
;; ---------------------------------------------------------------------------

(deftest clippy-composer-test
  (is (true? (:shared-build-cache? clippy/target-spec)))
  (let [rules [(resolved-entry "rs/no-unwrap" "clippy"
                               {"lints" {"unwrap_used" "deny"
                                         "pedantic" {"level" "warn" "priority" -1}}
                                "flags" ["--all-targets"]
                                "config" {"cognitive-complexity-threshold" 20
                                          "msrv" "1.80.0"}})
               (resolved-entry "rs/expect" "clippy"
                               {"deny" ["expect_used"]
                                "options" {"msrv" "1.80.0"}})]
        res (clippy/compose-stage {:stage "nix-check"} rules)]
    (is (result/ok? res) (str "Errors: " (:errors res)))
    (let [files (:value res)
          lints-toml (get files "clippy-lints.toml")
          cfg-toml (get files "clippy.toml")
          flags-str (get files "clippy.flags")
          parsed-lints (toml/parse-string lints-toml)
          parsed-cfg (toml/parse-string cfg-toml)]
      (is (= ["clippy-lints.toml" "clippy.flags" "clippy.toml"] (vec (keys files))))
      (is (str/includes? lints-toml "[lints.clippy]"))
      (is (result/ok? parsed-lints))
      (is (= {"lints" {"clippy" {"expect_used" "deny"
                                 "pedantic" {"level" "warn" "priority" -1}
                                 "unwrap_used" "deny"}}}
             (:value parsed-lints)))
      (is (result/ok? parsed-cfg))
      (is (= {"cognitive-complexity-threshold" 20
              "msrv" "1.80.0"}
             (:value parsed-cfg)))
      (is (= "--all-targets\n-D clippy::expect_used\n-W clippy::pedantic\n-D clippy::unwrap_used\n"
             flags-str)))))

(deftest shellcheck-composer-test
  (let [rules [(resolved-entry "sh/strict-braces" "shellcheck"
                               {"enable" ["require-variable-braces" "quote-safe-variables"]
                                "options" {"shell" "bash"
                                           "severity" "warning"
                                           "external-sources" true}})
               (resolved-entry "sh/allow-unused" "shellcheck"
                               {"disable" ["SC2034" "SC2154"]
                                "options" {"shell" "bash"
                                           "source-path" "SCRIPTDIR"}
                                "flags" ["--format=gcc"]})]
        res (shellcheck/compose-stage {:stage "pre-commit"} rules)]
    (is (result/ok? res) (str "Errors: " (:errors res)))
    (let [files (:value res)
          rc (get files ".shellcheckrc")
          flags (get files "shellcheck.flags")]
      (is (= [".shellcheckrc" "shellcheck.flags"] (vec (keys files))))
      (is (= (str "disable=SC2034,SC2154\n"
                  "enable=quote-safe-variables,require-variable-braces\n"
                  "external-sources=true\n"
                  "shell=bash\n"
                  "source-path=SCRIPTDIR\n")
             rc))
      (is (str/includes? flags "--severity=warning"))
      (is (str/includes? flags "--shell=bash"))
      (is (str/includes? flags "--enable=quote-safe-variables,require-variable-braces"))
      (is (str/includes? flags "--exclude=SC2034,SC2154"))
      (is (str/includes? flags "--format=gcc")))))

(deftest statix-composer-test
  (let [rules [(resolved-entry "nix/core-lints" "statix"
                               {"enable" ["bool_comparison" "empty_let_in"]
                                "disabled" ["repeated_keys"]
                                "ignore" [".direnv" "result"]
                                "options" {"nix_version" "2.4"}})
               (resolved-entry "nix/more-ignores" "statix"
                               {"disable" ["manual_inherit"]
                                "ignore" ["target"]
                                "options" {"nix_version" "2.4"}})]
        res (statix/compose-stage {:stage "pre-commit"} rules)]
    (is (result/ok? res) (str "Errors: " (:errors res)))
    (let [content (get-in res [:value "statix.toml"])
          parsed (toml/parse-string content)]
      (is (string? content))
      (is (result/ok? parsed))
      (is (= {"disabled" ["manual_inherit" "repeated_keys"]
              "ignore" [".direnv" "result" "target"]
              "nix_version" "2.4"}
             (:value parsed))))))

(deftest command-guard-composer-test
  (let [rules [(resolved-entry "sec/no-rm-rf-root" "command-guard"
                               {"parser" "shell_ast"
                                "action" "deny"
                                "match" {"command" "rm"
                                         "flags_all" ["-r" "-f"]
                                         "args_any" ["/" "~"]}
                                "message" "Destructive recursive rm on root/home is forbidden"})
               (resolved-entry "sec/no-git-force-push" "command-guard"
                               {"parser" "shell_ast"
                                "action" "deny"
                                "match" {"command" "git"
                                         "subcommand" "push"
                                         "flags_any" ["-f" "--force"]}
                                "message" "Force push is forbidden"})]
        res (command-guard/compose-stage {:stage "pre-tool"} rules)]
    (is (result/ok? res) (str "Errors: " (:errors res)))
    (let [content (get-in res [:value "command-guard.yaml"])
          parsed (yaml/parse-string content)]
      (is (result/ok? parsed))
      (is (= "shell_ast" (get-in parsed [:value "parser"])))
      (is (= "1.0" (get-in parsed [:value "schema_version"])))
      (is (= ["sec/no-git-force-push" "sec/no-rm-rf-root"]
             (mapv #(get % "rule_id") (get-in parsed [:value "rules"])))))))

;; ---------------------------------------------------------------------------
;; 2. Fail-closed conflict detection & regex-only rejection
;; ---------------------------------------------------------------------------

(deftest secondary-targets-conflict-detection-test
  (testing "clippy conflicting lint levels name both rule_ids"
    (let [res (clippy/compose-stage
               {:stage "nix-check"}
               [(resolved-entry "rs/deny-unwrap" "clippy" {"lints" {"unwrap_used" "deny"}})
                (resolved-entry "rs/allow-unwrap" "clippy" {"lints" {"unwrap_used" "allow"}})])]
      (is (result/err? res))
      (let [err (first (:errors res))]
        (is (= :compose/conflict (:code err)))
        (is (= ["rs/allow-unwrap" "rs/deny-unwrap"] (:rule_ids err)))
        (is (str/includes? (:message err) "rs/allow-unwrap"))
        (is (str/includes? (:message err) "rs/deny-unwrap")))))

  (testing "clippy conflicting scalar clippy.toml options name both rule_ids"
    (let [res (clippy/compose-stage
               {:stage "nix-check"}
               [(resolved-entry "rs/msrv-175" "clippy" {"options" {"msrv" "1.75.0"}})
                (resolved-entry "rs/msrv-180" "clippy" {"options" {"msrv" "1.80.0"}})])]
      (is (result/err? res))
      (let [err (first (:errors res))]
        (is (= :compose/conflict (:code err)))
        (is (= ["rs/msrv-175" "rs/msrv-180"] (:rule_ids err))))))

  (testing "shellcheck enable/disable overlap and scalar option conflict name both rule_ids"
    (let [res (shellcheck/compose-stage
               {:stage "pre-commit"}
               [(resolved-entry "sh/en-braces" "shellcheck"
                                {"enable" ["require-variable-braces"]
                                 "options" {"shell" "bash"}})
                (resolved-entry "sh/dis-braces" "shellcheck"
                                {"disable" ["require-variable-braces"]
                                 "options" {"shell" "sh"}})])]
      (is (result/err? res))
      (is (= 2 (count (:errors res))))
      (is (every? #(= :compose/conflict (:code %)) (:errors res)))
      (is (every? #(= ["sh/dis-braces" "sh/en-braces"] (:rule_ids %)) (:errors res)))))

  (testing "statix enable/disabled overlap and scalar option conflict name both rule_ids"
    (let [res (statix/compose-stage
               {:stage "pre-commit"}
               [(resolved-entry "nix/require-empty" "statix"
                                {"enable" ["empty_let_in"]
                                 "options" {"nix_version" "2.4"}})
                (resolved-entry "nix/disable-empty" "statix"
                                {"disabled" ["empty_let_in"]
                                 "options" {"nix_version" "2.3"}})])]
      (is (result/err? res))
      (is (= 2 (count (:errors res))))
      (is (every? #(= :compose/conflict (:code %)) (:errors res)))
      (is (every? #(= ["nix/disable-empty" "nix/require-empty"] (:rule_ids %)) (:errors res)))))

  (testing "command-guard fails closed on parser: regex, missing parser, and regex keys"
    (doseq [bad-frag [{"parser" "regex" "match" {"command" "rm"}}
                      {"match" {"command" "rm"}}
                      {"parser" "shell_ast" "match" {"command" "rm" "regex" "^rm -rf"}}
                      {"parser" "shell_ast" "pattern" "rm -rf"}]]
      (let [res (command-guard/compose-stage
                 {:stage "pre-tool"}
                 [(resolved-entry "sec/bad-guard" "command-guard" bad-frag)])]
        (is (result/err? res))
        (is (= :command-guard/regex-parser-forbidden (:code (first (:errors res))))))))

  (testing "command-guard evaluate-ast rejects regex-only config maps"
    (let [ast (:value (parse-shell-ast "echo hi"))
          res (command-guard/evaluate-ast {"parser" "regex" "rules" []} ast)]
      (is (result/err? res))
      (is (= :command-guard/regex-parser-forbidden (:code (first (:errors res))))))))

;; ---------------------------------------------------------------------------
;; 3. Compound-shell evasion tests over real `shfmt --to-json` JSON ASTs
;; ---------------------------------------------------------------------------

(deftest command-guard-compound-shell-evasions-test
  (let [composed (command-guard/compose-stage
                  {:stage "pre-tool"}
                  [(resolved-entry "sec/no-rm-rf-root" "command-guard"
                                   {"parser" "shell_ast"
                                    "action" "deny"
                                    "match" {"command" "rm"
                                             "flags_all" ["-r" "-f"]
                                             "args_any" ["/" "~"]}
                                    "message" "No rm -rf /"})
                   (resolved-entry "sec/no-git-force-push" "command-guard"
                                   {"parser" "shell_ast"
                                    "action" "deny"
                                    "match" {"command" "git"
                                             "subcommand" "push"
                                             "flags_any" ["-f" "--force"]}
                                    "message" "No git force push"})
                   (resolved-entry "sec/no-git-reset-hard" "command-guard"
                                   {"parser" "shell_ast"
                                    "action" "deny"
                                    "match" {"command" "git"
                                             "subcommand" "reset"
                                             "flags_any" ["--hard"]}
                                    "message" "No git reset --hard"})
                   (resolved-entry "sec/no-redirect-etc" "command-guard"
                                   {"parser" "shell_ast"
                                    "action" "deny"
                                    "match" {"redirect_ops" [">" ">>"]
                                             "command" "tee"}
                                    "message" "No redirected tee"})])
        _ (is (result/ok? composed))
        cfg (:value (yaml/parse-string (get-in composed [:value "command-guard.yaml"])))
        eval-script (fn [script]
                      (let [ast-res (parse-shell-ast script)]
                        (is (result/ok? ast-res) (str "Failed to parse script: " script))
                        (command-guard/evaluate-ast cfg (:value ast-res)
                                                    {:parse-shell-fn parse-shell-ast})))]

    (testing "evasion attempts are all caught and denied"
      (doseq [[label script expected-rule]
              [["simple command" "rm -rf /" "sec/no-rm-rf-root"]
               ["split flags" "rm -r -f /" "sec/no-rm-rf-root"]
               ["pipeline" "echo hi | rm -rf /" "sec/no-rm-rf-root"]
               ["boolean AND" "true && rm -rf /" "sec/no-rm-rf-root"]
               ["boolean OR + subshell" "false || (git push --force origin main)" "sec/no-git-force-push"]
               ["command substitution $()" "echo $(rm -rf /)" "sec/no-rm-rf-root"]
               ["double-quoted command substitution" "echo \"$(rm -rf /)\"" "sec/no-rm-rf-root"]
               ["backtick substitution" "echo `rm -rf /`" "sec/no-rm-rf-root"]
               ["quoted/concatenated command word" "'r'\"m\" -rf /" "sec/no-rm-rf-root"]
               ["backslash-escaped command word" "\\r\\m -rf /" "sec/no-rm-rf-root"]
               ["absolute path binary" "/bin/rm -rf /" "sec/no-rm-rf-root"]
               ["env wrapper" "env FOO=1 rm -rf /" "sec/no-rm-rf-root"]
               ["command builtin wrapper" "command rm -rf /" "sec/no-rm-rf-root"]
               ["sudo wrapper" "sudo -u root rm -rf /" "sec/no-rm-rf-root"]
               ["sh -c nested shell" "sh -c 'rm -rf /'" "sec/no-rm-rf-root"]
               ["bash -lc nested shell" "bash -lc \"git reset --hard HEAD~1\"" "sec/no-git-reset-hard"]
               ["eval nested shell" "eval \"git push -f origin main\"" "sec/no-git-force-push"]
               ["assignment command substitution" "X=$(rm -rf /) echo ok" "sec/no-rm-rf-root"]
               ["redirect operator match" "tee /tmp/out > /dev/null" "sec/no-redirect-etc"]]]
        (let [res (eval-script script)]
          (is (result/ok? res) (str label ": unexpected error " (:errors res)))
          (is (false? (get-in res [:value :allowed?]))
              (str label " (" script ") should be DENIED, findings=" (get-in res [:value :findings])))
          (is (some #(= expected-rule (:rule_id %)) (get-in res [:value :findings]))
              (str label " expected rule " expected-rule ", got " (get-in res [:value :findings]))))))

    (testing "benign commands are allowed"
      (doseq [safe-script ["echo hello world"
                           "git status"
                           "git push origin feature-branch"
                           "rm -f /tmp/scratch.txt"
                           "sh -c 'echo safe'"]]
        (let [res (eval-script safe-script)]
          (is (result/ok? res))
          (is (true? (get-in res [:value :allowed?]))
              (str "Safe script '" safe-script "' was unexpectedly denied: "
                   (get-in res [:value :findings]))))))))

;; ---------------------------------------------------------------------------
;; 4. Registry integration: all 10 built-in targets + custom target descriptors
;; ---------------------------------------------------------------------------

(deftest default-registry-all-10-targets-and-custom-test
  (testing "default-registry contains all 10 built-in targets"
    (is (= #{"ast-grep"
             "clippy"
             "clj-kondo"
             "command-guard"
             "golangci-lint"
             "rubric-bundle"
             "ruff"
             "rumdl"
             "shellcheck"
             "statix"}
           (set (keys compose/default-registry))))
    (is (true? (get-in compose/default-registry ["clippy" :shared-build-cache?]))))

  (testing "compose-stage-buckets merges declarative custom targets via :custom-targets"
    (let [custom-descs {"my-custom-tool" {"format" "toml"
                                          "filename" "my-tool.toml"
                                          "merge_strategy" "append_unique_sorted"}}
          buckets {"pre-commit"
                   {"statix" [(resolved-entry "nix/s1" "statix" {"disabled" ["repeated_keys"]})]
                    "my-custom-tool" [(resolved-entry "custom/1" "my-custom-tool" {"rules" ["R2" "R1"]})]}}
          res (compose/compose-stage-buckets buckets {:custom-targets custom-descs})]
      (is (result/ok? res) (str "Errors: " (:errors res)))
      (let [files (get-in res [:value :files])]
        (is (contains? files ".norma/stages/pre-commit/statix.toml"))
        (is (contains? files ".norma/stages/pre-commit/my-tool.toml"))
        (is (= {"rules" ["R1" "R2"]}
               (:value (toml/parse-string (get files ".norma/stages/pre-commit/my-tool.toml"))))))))

  (testing "compose-resolution forwards custom targets from Resolution IR"
    (let [resolution {:stage-buckets
                      {"pre-commit"
                       {"acme-lint" [(resolved-entry "acme/1" "acme-lint" {"strict" true})]}}
                      :policy {"targets" {"custom_targets"
                                          {"acme-lint" {"format" "yaml"
                                                        "filename" "acme.yaml"
                                                        "merge_strategy" "deep_merge_strict"}}}}}
          res (compose/compose-resolution resolution)]
      (is (result/ok? res) (str "Errors: " (:errors res)))
      (is (= {"strict" true}
             (:value (yaml/parse-string (get-in res [:value :files ".norma/stages/pre-commit/acme.yaml"]))))))))

;; ---------------------------------------------------------------------------
;; 5. Property-based tests: state-level associativity, commutativity,
;;    idempotence, and codec round-trip for all 4 secondary targets
;; ---------------------------------------------------------------------------

(defn- round-trip-all-files?
  [files]
  (every?
   (fn [[path content]]
     (cond
       (str/ends-with? path ".toml") (result/ok? (toml/parse-string content))
       (or (str/ends-with? path ".yml") (str/ends-with? path ".yaml")) (result/ok? (yaml/parse-string content))
       :else (string? content)))
   files))

(defn- check-algebraic-laws
  [{:keys [compose-stage rules->state combine-states emit-state]} rules shuffled]
  (let [r1 (compose-stage {:stage "pre-commit"} rules)
        r-shuf (compose-stage {:stage "pre-commit"} shuffled)
        r-idem (compose-stage {:stage "pre-commit"} (into rules rules))
        n (count rules)
        a (subvec rules 0 (quot n 3))
        b (subvec rules (quot n 3) (quot (* 2 n) 3))
        c (subvec rules (quot (* 2 n) 3))
        sa (rules->state a)
        sb (rules->state b)
        sc (rules->state c)
        r-assoc-l (emit-state (combine-states (combine-states sa sb) sc))
        r-assoc-r (emit-state (combine-states sa (combine-states sb sc)))]
    (and (result/ok? r1)
         (= r1 r-shuf)
         (= r1 r-idem)
         (= r1 r-assoc-l)
         (= r-assoc-l r-assoc-r)
         (round-trip-all-files? (:value r1)))))

(defn- gen-with-shuffle
  [g]
  (gen/let [xs g
            shuf (gen/shuffle xs)]
    [xs shuf]))

(def ^:private gen-clippy-rules
  (gen/let [lints (gen/vector-distinct
                   (gen/elements ["unwrap_used" "expect_used" "panic" "todo" "dbg_macro" "pedantic"])
                   {:min-elements 1 :max-elements 6})
            lvl (gen/elements ["allow" "warn" "deny" "forbid"])
            msrv (gen/elements ["1.75.0" "1.80.0" "1.82.0"])]
    (mapv (fn [idx l]
            (resolved-entry
             (str "rs/rule-" idx)
             "clippy"
             {"lints" {l lvl}
              "flags" ["--all-targets"]
              "options" {"msrv" msrv}}))
          (range)
          lints)))

(def ^:private gen-shellcheck-rules
  (gen/let [n (gen/choose 1 6)
            codes (gen/vector-distinct
                   (gen/elements ["SC2034" "SC2086" "SC2154" "SC2155" "require-variable-braces" "quote-safe-variables"])
                   {:min-elements 2 :max-elements 6})
            split-idx (gen/choose 1 (dec (count codes)))
            sh (gen/elements ["bash" "sh" "dash"])]
    (let [en-pool (subvec codes 0 split-idx)
          dis-pool (subvec codes split-idx)]
      (mapv (fn [idx]
              (resolved-entry
               (str "sh/rule-" idx)
               "shellcheck"
               {"enable" [(nth en-pool (mod idx (count en-pool)))]
                "disable" [(nth dis-pool (mod idx (count dis-pool)))]
                "options" {"shell" sh}}))
            (range n)))))

(def ^:private gen-statix-rules
  (gen/let [n (gen/choose 1 6)
            lints (gen/vector-distinct
                   (gen/elements ["bool_comparison" "empty_let_in" "empty_pattern"
                                  "manual_inherit" "repeated_keys" "useless_parens"])
                   {:min-elements 2 :max-elements 6})
            split-idx (gen/choose 1 (dec (count lints)))
            nix-ver (gen/elements ["2.3" "2.4"])]
    (let [en-pool (subvec lints 0 split-idx)
          dis-pool (subvec lints split-idx)]
      (mapv (fn [idx]
              (resolved-entry
               (str "nix/rule-" idx)
               "statix"
               {"enable" [(nth en-pool (mod idx (count en-pool)))]
                "disabled" [(nth dis-pool (mod idx (count dis-pool)))]
                "ignore" [".direnv" (str "gen-" idx)]
                "options" {"nix_version" nix-ver}}))
            (range n)))))

(def ^:private gen-command-guard-rules
  (gen/let [n (gen/choose 1 5)
            cmds (gen/vector-distinct
                  (gen/elements ["rm" "git" "chmod" "chown" "dd" "mkfs"])
                  {:min-elements 1 :max-elements 6})]
    (mapv (fn [idx]
            (let [c (nth cmds (mod idx (count cmds)))]
              (resolved-entry
               (str "sec/guard-" idx)
               "command-guard"
               {"parser" "shell_ast"
                "action" "deny"
                "match" {"command" c
                         "flags_any" ["-f" "--force"]}
                "message" (str "Guard " c)})))
          (range n))))

(defspec clippy-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-clippy-rules)]
                (check-algebraic-laws {:compose-stage clippy/compose-stage
                                       :rules->state clippy/rules->state
                                       :combine-states clippy/combine-states
                                       :emit-state clippy/emit-state}
                                      rules
                                      shuffled)))

(defspec shellcheck-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-shellcheck-rules)]
                (check-algebraic-laws {:compose-stage shellcheck/compose-stage
                                       :rules->state shellcheck/rules->state
                                       :combine-states shellcheck/combine-states
                                       :emit-state shellcheck/emit-state}
                                      rules
                                      shuffled)))

(defspec statix-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-statix-rules)]
                (check-algebraic-laws {:compose-stage statix/compose-stage
                                       :rules->state statix/rules->state
                                       :combine-states statix/combine-states
                                       :emit-state statix/emit-state}
                                      rules
                                      shuffled)))

(defspec command-guard-composer-laws-and-roundtrip 50
  (prop/for-all [[rules shuffled] (gen-with-shuffle gen-command-guard-rules)]
                (check-algebraic-laws {:compose-stage command-guard/compose-stage
                                       :rules->state command-guard/rules->state
                                       :combine-states command-guard/combine-states
                                       :emit-state command-guard/emit-state}
                                      rules
                                      shuffled)))
