(ns norma.targets.command-guard
  "Pure staged config composer and shell AST matcher for `command-guard`.

  Emits pure-data `command-guard.yaml` configured strictly with `parser: \"shell_ast\"`
  and evaluates structured shell ASTs produced by Nix-pinned `shfmt --to-json`
  (parsed via `cheshire` / `norma.codec.json`). Fails closed on regex-only shell
  matching so compound-shell evasions (pipelines, boolean lists, subshells,
  command substitutions, backticks, quoting, and `eval`/`sh -c`/`bash -c`
  wrappers) cannot bypass guards."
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

(def ^:private shell-interpreters
  #{"sh" "bash" "zsh" "dash" "ksh" "ash" "mksh" "fish"})

(def ^:private transparent-wrappers
  #{"command" "builtin" "exec" "nohup" "time" "nice"})

(def ^:private default-max-wrapper-depth 8)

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
                   (if (= mode "error") "deny" "warn"))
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

;; ---------------------------------------------------------------------------
;; Pure shell AST extractor & evaluator over `shfmt --to-json` AST maps
;; ---------------------------------------------------------------------------

(defn- unescape-shell-lit
  "Unescape backslash-escaped literal characters in an unquoted shell word."
  ^String [^String s]
  (if-not (str/includes? s "\\")
    s
    (let [n (.length s)
          sb (StringBuilder. n)]
      (loop [i 0]
        (if (< i n)
          (let [ch (.charAt s i)]
            (if (and (= ch \\) (< (inc i) n))
              (do (.append sb (.charAt s (inc i)))
                  (recur (+ i 2)))
              (do (.append sb ch)
                  (recur (inc i)))))
          (.toString sb))))))

(defn- basename
  ^String [^String s]
  (if-let [idx (str/last-index-of s "/")]
    (subs s (inc idx))
    s))

(defn- env-assignment-token?
  [tok]
  (boolean (and (string? tok)
                (re-matches #"[A-Za-z_][A-Za-z0-9_]*=.*" tok))))

(declare walk-node)

(defn- word-parts->str-and-nested
  [parts ctx]
  (reduce
   (fn [{:keys [text nested]} part]
     (case (get part "Type")
       "Lit"
       {:text (str text (unescape-shell-lit (or (get part "Value") "")))
        :nested nested}

       "SglQuoted"
       {:text (str text (or (get part "Value") ""))
        :nested nested}

       "DblQuoted"
       (let [sub (word-parts->str-and-nested (get part "Parts" []) ctx)]
         {:text (str text (:text sub))
          :nested (into nested (:nested sub))})

       ("CmdSubst" "ProcSubst")
       (let [sub-cmds (into [] (mapcat #(walk-node % ctx)) (get part "Stmts" []))]
         {:text (str text "$(...)")
          :nested (into nested sub-cmds)})

       "ParamExp"
       (let [param-name (or (get-in part ["Param" "Value"]) "")]
         {:text (str text "$" param-name)
          :nested nested})

       {:text text :nested nested}))
   {:text "" :nested []}
   parts))

(defn- word->str-and-nested
  [word ctx]
  (if (map? word)
    (word-parts->str-and-nested (get word "Parts" []) ctx)
    {:text "" :nested []}))

(defn- unwrap-transparent-argv
  "Strip leading transparent wrappers (`command`, `env`, `sudo`, `exec`, `nohup`, etc.)
  to uncover the effective invoked command and its args."
  [argv]
  (loop [tokens (vec argv)]
    (if (empty? tokens)
      []
      (let [head (first tokens)
            base (basename head)
            rest-toks (subvec tokens 1)]
        (cond
          (= base "env")
          (let [after (vec (drop-while #(or (str/starts-with? % "-")
                                            (env-assignment-token? %))
                                       rest-toks))]
            (if (seq after) (recur after) tokens))

          (contains? transparent-wrappers base)
          (let [after (vec (drop-while #(str/starts-with? % "-") rest-toks))]
            (if (seq after) (recur after) tokens))

          (= base "sudo")
          (let [after (loop [ts rest-toks]
                        (if (empty? ts)
                          []
                          (let [t (first ts)]
                            (cond
                              (= t "--") (subvec ts 1)
                              (#{"-u" "-g" "-C" "-h" "-p" "-r" "-t"} t) (recur (vec (drop 2 ts)))
                              (str/starts-with? t "-") (recur (subvec ts 1))
                              (env-assignment-token? t) (recur (subvec ts 1))
                              :else ts))))]
            (if (seq after) (recur after) tokens))

          :else
          tokens)))))

(defn- shell-dash-c-flag?
  [tok]
  (and (string? tok)
       (str/starts-with? tok "-")
       (not (str/starts-with? tok "--"))
       (str/includes? (subs tok 1) "c")))

(defn- extract-wrapper-script
  "If `argv` invokes `eval` or `<shell> -c <script>`, return `{:wrapper <base> :script <str>}`."
  [argv]
  (when (seq argv)
    (let [base (basename (first argv))
          args (subvec (vec argv) 1)]
      (cond
        (= base "eval")
        (when (seq args)
          {:wrapper "eval"
           :script (str/join " " args)})

        (contains? shell-interpreters base)
        (loop [i 0]
          (when (< i (count args))
            (let [tok (nth args i)]
              (if (or (= tok "-c") (shell-dash-c-flag? tok))
                (when (< (inc i) (count args))
                  {:wrapper base
                   :script (nth args (inc i))})
                (recur (inc i))))))

        :else nil))))

(defn- parse-nested-shell-script
  [script {:keys [parse-shell-fn depth max-depth] :as ctx}]
  (when (and (ifn? parse-shell-fn)
             (string? script)
             (not (str/blank? script))
             (< (long depth) (long max-depth)))
    (let [parsed (parse-shell-fn script)
          ast (cond
                (and (map? parsed) (true? (:ok parsed))) (:value parsed)
                (and (map? parsed) (contains? parsed "Type")) parsed
                :else nil)]
      (when (map? ast)
        (walk-node ast (update ctx :depth inc))))))

(defn- extract-call-expr
  [node redirs ctx]
  (let [assign-nested (into []
                            (mapcat (fn [assign]
                                      (:nested (word->str-and-nested (get assign "Value") ctx))))
                            (get node "Assigns" []))
        arg-results (mapv #(word->str-and-nested % ctx) (get node "Args" []))
        argv (mapv :text arg-results)
        arg-nested (into [] (mapcat :nested) arg-results)
        redir-ops (->> redirs (keep #(get % "Op")) distinct sort vec)
        redir-nested (into []
                           (mapcat (fn [r]
                                     (concat (:nested (word->str-and-nested (get r "Word") ctx))
                                             (:nested (word->str-and-nested (get r "Hdoc") ctx)))))
                           redirs)
        effective-argv (unwrap-transparent-argv argv)
        raw-cmd (first effective-argv)
        cmd-name (when (string? raw-cmd) (basename raw-cmd))
        cmd-args (if (seq effective-argv) (subvec effective-argv 1) [])
        wrapper-info (extract-wrapper-script effective-argv)
        wrapper-nested (if wrapper-info
                         (or (parse-nested-shell-script (:script wrapper-info) ctx) [])
                         [])
        own-cmd (when (and (string? cmd-name) (not (str/blank? cmd-name)))
                  [(cond-> {:command cmd-name
                            :raw-command raw-cmd
                            :args cmd-args
                            :argv effective-argv
                            :redirect-ops redir-ops}
                     wrapper-info (assoc :wrapper wrapper-info))])]
    (vec (concat assign-nested arg-nested redir-nested own-cmd wrapper-nested))))

(defn- walk-stmt
  [stmt ctx]
  (when (map? stmt)
    (let [cmd (get stmt "Cmd")
          redirs (get stmt "Redirs" [])]
      (if (and (map? cmd) (= "CallExpr" (get cmd "Type")))
        (extract-call-expr cmd redirs ctx)
        (let [cmd-res (if (map? cmd) (walk-node cmd ctx) [])
              redir-nested (into []
                                 (mapcat (fn [r]
                                           (concat (:nested (word->str-and-nested (get r "Word") ctx))
                                                   (:nested (word->str-and-nested (get r "Hdoc") ctx)))))
                                 redirs)]
          (vec (concat cmd-res redir-nested)))))))

(defn- walk-node
  [node ctx]
  (if-not (map? node)
    []
    (case (get node "Type")
      "File"
      (into [] (mapcat #(walk-stmt % ctx)) (get node "Stmts" []))

      "CallExpr"
      (extract-call-expr node [] ctx)

      "BinaryCmd"
      (vec (concat (walk-stmt (get node "X") ctx)
                   (walk-stmt (get node "Y") ctx)))

      ("Subshell" "Block")
      (into [] (mapcat #(walk-stmt % ctx)) (get node "Stmts" []))

      "IfClause"
      (vec (concat (mapcat #(walk-stmt % ctx) (get node "Cond" []))
                   (mapcat #(walk-stmt % ctx) (get node "Then" []))
                   (when-let [el (get node "Else")]
                     (walk-node el ctx))))

      "WhileClause"
      (vec (concat (mapcat #(walk-stmt % ctx) (get node "Cond" []))
                   (mapcat #(walk-stmt % ctx) (get node "Do" []))))

      "ForClause"
      (let [loop-node (get node "Loop")
            loop-nested (if (and (map? loop-node) (= "WordIter" (get loop-node "Type")))
                          (into [] (mapcat #(:nested (word->str-and-nested % ctx))) (get loop-node "Items" []))
                          [])]
        (vec (concat loop-nested
                     (mapcat #(walk-stmt % ctx) (get node "Do" [])))))

      "CaseClause"
      (let [word-nested (:nested (word->str-and-nested (get node "Word") ctx))
            item-cmds (mapcat (fn [item]
                                (mapcat #(walk-stmt % ctx) (get item "Stmts" [])))
                              (get node "Items" []))]
        (vec (concat word-nested item-cmds)))

      "FuncDecl"
      (walk-stmt (get node "Body") ctx)

      ("TimeClause" "CoprocClause")
      (walk-stmt (get node "Stmt") ctx)

      "DeclClause"
      (into []
            (mapcat (fn [assign]
                      (:nested (word->str-and-nested (get assign "Value") ctx))))
            (get node "Args" []))

      ;; Fallback for raw Stmt maps passed directly
      (if (contains? node "Cmd")
        (walk-stmt node ctx)
        []))))

(defn extract-commands
  "Purely extract all shell command invocations from a parsed `shfmt --to-json` AST map.

  Handles simple commands, pipelines, boolean lists (`&&`/`||`), subshells `(...)`,
  command substitutions `$(...)` and backticks, quoted/concatenated words, redirects,
  and transparent wrappers (`env`, `command`, `sudo`, `exec`).

  Options:
  - `:parse-shell-fn` — optional function `(fn [script-str] ast-or-result)` used to
    recursively parse `eval` and `sh -c` / `bash -c` payloads
  - `:max-depth` — maximum wrapper recursion depth (default 8)"
  ([ast]
   (extract-commands ast {}))
  ([ast {:keys [parse-shell-fn max-depth] :or {max-depth default-max-wrapper-depth}}]
   (walk-node ast {:parse-shell-fn parse-shell-fn
                   :depth 0
                   :max-depth max-depth})))

(defn- expand-flags
  "Expand CLI flags in `args` into a set containing both literal flags (e.g. `\"-rf\"`,
  `\"--force\"`) and individual short flags (`\"-r\"`, `\"-f\"`) before `--`."
  [args]
  (loop [xs args
         acc #{}]
    (if (empty? xs)
      acc
      (let [tok (first xs)]
        (cond
          (= tok "--")
          acc

          (str/starts-with? tok "--")
          (let [flag-name (first (str/split tok #"=" 2))]
            (recur (rest xs) (conj acc tok flag-name)))

          (and (str/starts-with? tok "-") (> (count tok) 1))
          (let [chars (subs tok 1)
                singles (map #(str "-" %) chars)]
            (recur (rest xs) (into (conj acc tok) singles)))

          :else
          (recur (rest xs) acc))))))

(defn- positional-args
  "Extract positional (non-flag) arguments from `args`."
  [args]
  (loop [xs args
         after-dd? false
         acc []]
    (if (empty? xs)
      acc
      (let [tok (first xs)]
        (cond
          after-dd? (recur (rest xs) true (conj acc tok))
          (= tok "--") (recur (rest xs) true acc)
          (and (str/starts-with? tok "-") (> (count tok) 1)) (recur (rest xs) false acc)
          :else (recur (rest xs) false (conj acc tok)))))))

(defn- command-matches-rule?
  [{:keys [command raw-command args redirect-ops]} match-spec]
  (let [cmds (get match-spec "commands")
        subcmds (get match-spec "subcommands")
        flags-any (get match-spec "flags_any")
        flags-all (get match-spec "flags_all")
        args-any (get match-spec "args_any")
        args-prefix (get match-spec "args_prefix")
        req-redirs (get match-spec "redirect_ops")
        expanded-flags (expand-flags args)
        pos-args (positional-args args)
        first-pos (first pos-args)
        redir-set (set redirect-ops)]
    (and
     (or (empty? cmds)
         (some #(or (= % command) (= % raw-command)) cmds))
     (or (empty? subcmds)
         (some #(= % first-pos) subcmds))
     (or (empty? flags-any)
         (some #(contains? expanded-flags %) flags-any))
     (or (empty? flags-all)
         (every? #(contains? expanded-flags %) flags-all))
     (or (empty? args-any)
         (some (fn [needle] (some #(= % needle) pos-args)) args-any))
     (or (empty? args-prefix)
         (some (fn [prefix] (some #(str/starts-with? % prefix) pos-args)) args-prefix))
     (or (empty? req-redirs)
         (some #(contains? redir-set %) req-redirs)))))

(defn- rule-matches-command?
  [cmd rule]
  (let [allow-cmds (set (get rule "allow_commands" []))
        deny-patterns (get rule "deny_patterns" [])
        match-spec (get rule "match")
        argv-str (str/join " " (:argv cmd))]
    (and (not (or (contains? allow-cmds (:command cmd))
                  (contains? allow-cmds (:raw-command cmd))))
         (or (and (seq match-spec) (command-matches-rule? cmd match-spec))
             (boolean (some #(= % argv-str) deny-patterns))))))

(defn evaluate-ast
  "Purely evaluate a parsed `command-guard.yaml` config map against a parsed
  `shfmt --to-json` JSON AST map.

  Fails closed with `:command-guard/regex-parser-forbidden` if `config` does not
  declare `parser: \"shell_ast\"`.

  Returns `{:ok true :value {:allowed? bool :findings [...] :commands [...]}}`."
  ([config ast]
   (evaluate-ast config ast {}))
  ([config ast opts]
   (cond
     (not (map? config))
     (result/err :command-guard/invalid-config "command-guard config must be a map")

     (not= "shell_ast" (get config "parser"))
     (result/err :command-guard/regex-parser-forbidden
                 (str "command-guard requires parser: \"shell_ast\" (got "
                      (pr-str (get config "parser")) "); regex-only matching is forbidden")
                 ["parser"])

     (not (map? ast))
     (result/err :command-guard/invalid-ast "Shell AST must be a parsed shfmt --to-json map")

     :else
     (let [commands (extract-commands ast opts)
           rules (vec (get config "rules" []))
           findings
           (into []
                 (for [rule rules
                       cmd commands
                       :when (rule-matches-command? cmd rule)]
                   {:rule_id (get rule "rule_id")
                    :action (get rule "action" "deny")
                    :mode (get rule "mode" "error")
                    :message (get rule "message")
                    :command (:command cmd)
                    :argv (:argv cmd)}))
           denied? (boolean (some #(= "deny" (:action %)) findings))]
       (result/ok {:allowed? (not denied?)
                   :findings findings
                   :commands commands})))))
