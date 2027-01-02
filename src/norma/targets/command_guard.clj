(ns norma.targets.command-guard
  "Pure staged config composer for `command-guard`.

  Emits pure-data `command-guard.yaml` configured strictly with `parser: \"shell_ast\"`
  for execution by external standalone command-guard hook binaries, failing closed on
  regex-only shell matching so compound-shell evasions cannot bypass guards."
  (:require
   [clojure.string :as str]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.targets.common :as common]))

(set! *warn-on-reflection* true)

(def ^:const output-filename
  "Canonical output filename under `.norma/stages/<stage>/`."
  "command-guard.yaml")

(def ^:private forbidden-regex-keys
  #{"regex" "regexp" "pattern" "regex_pattern" "match_regex"})

(def ^:private valid-actions
  #{"deny" "warn" "allow"})

;; ---------------------------------------------------------------------------
;; Pure composer helpers & validation
;; ---------------------------------------------------------------------------

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (name k)
    :else (str k)))

(defn- scan-forbidden-regex-keys
  [x path]
  (cond
    (map? x)
    (reduce-kv
     (fn [errs k v]
       (let [ks (key->str k)
             child-path (conj path ks)
             errs' (if (contains? forbidden-regex-keys (str/lower-case ks))
                     (conj errs
                           (result/error :command-guard/regex-parser-forbidden
                                         (str "Regex-only shell matching key '" ks
                                              "' is forbidden in command-guard; use parser: shell_ast with structured AST match predicates")
                                         child-path))
                     errs)]
         (into errs' (scan-forbidden-regex-keys v child-path))))
     []
     x)

    (sequential? x)
    (into []
          (mapcat (fn [idx elem]
                    (scan-forbidden-regex-keys elem (conj path idx)))
                  (range)
                  x))

    :else []))

(defn- normalize-string-vec
  [xs]
  (when (sequential? xs)
    (->> xs (map str) distinct sort vec)))

(defn- normalize-match-spec
  [match-raw]
  (when (map? match-raw)
    (let [cmds (cond-> []
                 (some? (get match-raw "command")) (conj (str (get match-raw "command")))
                 (sequential? (get match-raw "commands")) (into (map str) (get match-raw "commands")))
          subcmds (cond-> []
                    (some? (get match-raw "subcommand")) (conj (str (get match-raw "subcommand")))
                    (sequential? (get match-raw "subcommands")) (into (map str) (get match-raw "subcommands")))
          flags-any (normalize-string-vec (get match-raw "flags_any"))
          flags-all (normalize-string-vec (get match-raw "flags_all"))
          args-any (normalize-string-vec (get match-raw "args_any"))
          args-prefix (normalize-string-vec (get match-raw "args_prefix"))
          redirect-ops (normalize-string-vec (get match-raw "redirect_ops"))]
      (cond-> {}
        (seq cmds) (assoc "commands" (vec (sort (distinct cmds))))
        (seq subcmds) (assoc "subcommands" (vec (sort (distinct subcmds))))
        (seq flags-any) (assoc "flags_any" flags-any)
        (seq flags-all) (assoc "flags_all" flags-all)
        (seq args-any) (assoc "args_any" args-any)
        (seq args-prefix) (assoc "args_prefix" args-prefix)
        (seq redirect-ops) (assoc "redirect_ops" redirect-ops)
        (contains? match-raw "inspect_wrappers")
        (assoc "inspect_wrappers" (boolean (get match-raw "inspect_wrappers")))))))

(defn- validate-and-normalize-rule
  [{:keys [rule-id mode fragment]}]
  (let [path ["rules" (or rule-id "<unknown>")]
        parser (get fragment "parser")
        regex-errs (scan-forbidden-regex-keys fragment path)
        action (or (get fragment "action")
                   (if (contains? #{"block" "error"} mode) "deny" "warn"))
        deny-cmds (normalize-string-vec (get fragment "deny_commands"))
        deny-patterns (normalize-string-vec (get fragment "deny_patterns"))
        allow-cmds (normalize-string-vec (get fragment "allow_commands"))
        base-match (or (normalize-match-spec (get fragment "match")) {})
        merged-cmds (normalize-string-vec (concat (get base-match "commands") deny-cmds))
        match-spec (cond-> base-match
                     (seq merged-cmds) (assoc "commands" merged-cmds))
        message (get fragment "message")]
    (cond
      (seq regex-errs)
      {:errors regex-errs}

      (not= "shell_ast" parser)
      {:errors [(result/error :command-guard/regex-parser-forbidden
                              (str "Rule '" rule-id "' must declare parser: \"shell_ast\" (got "
                                   (pr-str parser) "); regex-only or untyped command matching is forbidden")
                              (conj path "parser"))]}

      (not (contains? valid-actions action))
      {:errors [(result/error :command-guard/invalid-action
                              (str "Rule '" rule-id "' has unsupported action '" action "'")
                              (conj path "action"))]}

      (and (empty? match-spec) (empty? deny-patterns))
      {:errors [(result/error :command-guard/missing-match
                              (str "Rule '" rule-id "' requires a non-empty structured AST match, deny_commands, or deny_patterns")
                              (conj path "match"))]}

      :else
      {:rule (cond-> {"rule_id" rule-id
                      "action" action
                      "mode" mode
                      "match" match-spec}
               (seq deny-patterns) (assoc "deny_patterns" deny-patterns)
               (seq allow-cmds) (assoc "allow_commands" allow-cmds)
               (and (string? message) (not (str/blank? message)))
               (assoc "message" message))})))

;; ---------------------------------------------------------------------------
;; Pure immutable state & algebraic composer API
;; ---------------------------------------------------------------------------

(def empty-state
  "Identity state for `command-guard` composition."
  {:empty? true
   :rules (common/empty-tracked-map)
   :errors []})

(defn combine-states
  "Associatively combine two intermediate `command-guard` composer states."
  [s1 s2]
  (cond
    (:empty? s1) s2
    (:empty? s2) s1
    :else
    {:empty? false
     :rules (common/combine-tracked-maps (:rules s1) (:rules s2) ["rules"] "command-guard")
     :errors (into (vec (:errors s1)) (:errors s2))}))

(defn rules->state
  "Fold resolved `command-guard` rules into an immutable intermediate composer state."
  [rules]
  (let [active (common/active-rules rules)]
    (reduce
     (fn [acc entry]
       (let [{:keys [rule errors]} (validate-and-normalize-rule entry)]
         (combine-states
          acc
          (if (seq errors)
            {:empty? false
             :rules (common/empty-tracked-map)
             :errors errors}
            {:empty? false
             :rules (common/merge-tracked-map (common/empty-tracked-map)
                                              {(:rule-id entry) rule}
                                              (:rule-id entry)
                                              ["rules"]
                                              "command-guard"
                                              true)
             :errors []}))))
     empty-state
     active)))

(defn emit-state
  "Emit canonical `command-guard.yaml` from an intermediate `command-guard` composer state."
  [{:keys [empty? rules errors]}]
  (if empty?
    (result/ok (sorted-map))
    (let [all-errs (into (vec errors) (:errors rules))]
      (if (seq all-errs)
        (result/errors all-errs)
        (let [ordered-rules (->> (:data rules)
                                 (sort-by key)
                                 (mapv val))
              doc {"schema_version" "1.0"
                   "parser" "shell_ast"
                   "rules" ordered-rules}]
          (result/let-ok [content (yaml/emit-string doc)]
                         (result/ok (sorted-map output-filename content))))))))

(defn compose-stage
  "Compose resolved `command-guard` rules for one stage into `{:ok true :value {\"command-guard.yaml\" ...}}`."
  [_stage-ctx rules]
  (emit-state (rules->state rules)))

(def target-spec
  "Pure target specification for `command-guard`."
  {:id "command-guard"
   :shared-build-cache? false
   :compose compose-stage})
