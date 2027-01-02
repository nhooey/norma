(ns norma.report
  "Pure structured report IR builders and decision-free humble renderers.

  Builds deterministic typed IR maps for `explain`, `diff`, `audit-wiring`,
  and `stage-run` results, and projects them through humble renderers for `human`, `yaml`, `json`, OASIS SARIF 2.1.0, `markdown-comment`,
  `--harness-protocol canonical-v1`, and native harness hook envelopes
  (`claude-code`, `antigravity-cli`, `codex`, `grok-build`)."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

(def ^:const sarif-schema-uri
  "Standard OASIS SARIF 2.1.0 JSON Schema URI."
  "https://json.schemastore.org/sarif-2.1.0.json")

(def ^:const sarif-version
  "OASIS SARIF specification version."
  "2.1.0")

(def ^:const norma-info-uri
  "Norma project information URI for SARIF tool driver metadata."
  "https://github.com/nhooey/norma")

(def ^:private norma-version-delay
  (delay
    (if-let [res (io/resource "norma/VERSION")]
      (str/trim (slurp res))
      "0.1.0")))

(defn norma-version
  "Return the packaged `norma` version string from `resources/norma/VERSION`."
  []
  @norma-version-delay)

(def ^:private severity->sarif-level
  {"error" "error"
   "warning" "warning"
   "advisory" "note"
   "info" "note"})

(def ^:private stage->native-hook-event
  {"pre-tool" "PreToolUse"
   "post-edit" "PostToolUse"
   "turn-end" "Stop"})

(def supported-formats
  "Ordered vector of supported report rendering formats."
  ["human"
   "yaml"
   "json"
   "sarif"
   "markdown-comment"
   "canonical-v1"
   "claude-code"
   "antigravity-cli"
   "codex"
   "grok-build"])

;; ---------------------------------------------------------------------------
;; Pure IR builders
;; ---------------------------------------------------------------------------

(defn build-explain-ir
  "Build a structured Explain report IR from a `norma.resolve` `:explain` map (or full resolution IR)."
  ([resolve-or-explain]
   (build-explain-ir resolve-or-explain {}))
  ([resolve-or-explain opts]
   (let [explain-map (if (contains? resolve-or-explain :explain)
                       (:explain resolve-or-explain)
                       resolve-or-explain)
         eff (or (:effective-enforcement opts)
                 (:effective-enforcement resolve-or-explain))
         rules-map (or (:rules explain-map) {})
         rule-rows (vec
                    (for [[rule-id entry] (sort-by key rules-map)
                          :let [eff-sum (get-in eff ["rule_summary" rule-id])]]
                      (cond-> {:rule_id rule-id
                               :mode (get-in entry [:decisions "mode" :value])
                               :stages (vec (map :stage (:placements entry)))
                               :wiring_status (or (get eff-sum "wiring_status")
                                                  (some :wiring_status (:placements entry))
                                                  "unverified")
                               :highest_strength (or (get eff-sum "highest_strength")
                                                     (some :enforcement_strength (:placements entry))
                                                     "inferential")
                               :has_non_bypassable_anchor (boolean (:has_non_bypassable_anchor entry))
                               :fallbacks (vec (or (:fallbacks entry) []))
                               :gaps (vec (or (:gaps entry) []))}
                        (seq (:decisions entry))
                        (assoc :decisions (:decisions entry)))))]
     {:report_type :explain
      :targets (or (:targets explain-map) {})
      :rules rule-rows
      :defense_in_depth (vec (or (:defense_in_depth explain-map) []))
      :shared_build_cache (or (:shared_build_cache explain-map) {:diagnostics [] :collapsed {}})})))

(defn build-diff-ir
  "Build a structured Diff report IR from a `norma.reconcile` Diff IR or apply plan."
  [diff-or-plan]
  (let [diff (if (contains? diff-or-plan :diff)
               (:diff diff-or-plan)
               diff-or-plan)]
    {:report_type :diff
     :out_dir (or (:out-dir diff) ".norma")
     :drift? (boolean (:drift? diff))
     :summary (or (:summary diff) {:create 0 :update 0 :delete 0 :unchanged 0 :total 0})
     :actions (mapv (fn [{:keys [op path scope]}]
                      {:op (name op)
                       :path path
                       :scope (name scope)})
                    (or (:actions diff) []))}))

(defn build-audit-wiring-ir
  "Build a structured Wiring Audit report IR from `norma.wiring/audit-wiring` output."
  [audit-ir]
  {:report_type :audit-wiring
   :all_verified? (boolean (:all_verified? audit-ir))
   :summary (or (:summary audit-ir) {:verified 0 :unverified 0 :missing 0 :total 0})
   :bindings (vec (or (:bindings audit-ir) []))
   :observed_wiring (or (:observed-wiring audit-ir) {})
   :parse_errors (vec (or (:parse_errors audit-ir) []))})

(defn- compute-stage-summary
  [findings]
  (let [raw (reduce
             (fn [acc f]
               (let [suppressed? (some? (get f "suppression"))
                     sev (get f "severity")
                     kind (get f "kind")
                     review? (= kind "review")
                     fixed? (true? (get f "autofix_applied"))]
                 (cond
                   suppressed?
                   (-> acc
                       (update "total" inc)
                       (update "suppressed" (fnil inc 0)))

                   :else
                   (cond-> (update acc "total" inc)
                     (and (not review?) (= sev "error")) (update "errors" inc)
                     (and (not review?) (= sev "warning")) (update "warnings" inc)
                     (or review? (= sev "advisory") (= sev "info")) (update "advisory" inc)
                     fixed? (update "fixed" inc)))))
             {"total" 0 "errors" 0 "warnings" 0 "advisory" 0 "fixed" 0 "skipped" 0}
             findings)]
    raw))

(defn build-stage-run-ir
  "Build/normalize a structured Stage Run report IR conforming to `:norma/StageReport`."
  [{:keys [stage status wiring_status fail_policy duration_ms findings summary
           metrics metric_deltas autofix_diff provenance_ref traces_to]
    :as input}]
  (let [raw-stage (or stage (get input "stage") "pre-commit")
        raw-findings (vec (or findings (get input "findings") []))
        raw-summary (or summary (get input "summary") (compute-stage-summary raw-findings))
        raw-metrics (or metrics (get input "metrics"))
        raw-deltas (or metric_deltas (get input "metric_deltas"))
        raw-status (or status
                       (get input "status")
                       (cond
                         (pos? (long (get raw-summary "errors" 0))) "fail"
                         (pos? (long (get raw-summary "warnings" 0))) "warn"
                         :else "pass"))
        raw-wiring (or wiring_status (get input "wiring_status") "unverified")
        raw-fp (or fail_policy (get input "fail_policy") "fail_closed")
        raw-dur (long (or duration_ms (get input "duration_ms") 0))
        payload (cond-> {"schema_version" "1.0"
                         "stage" raw-stage
                         "status" raw-status
                         "wiring_status" raw-wiring
                         "fail_policy" raw-fp
                         "duration_ms" raw-dur
                         "summary" raw-summary
                         "findings" raw-findings}
                  (and (map? raw-metrics) (seq raw-metrics))
                  (assoc "metrics" (into (sorted-map) raw-metrics))

                  (and (map? raw-deltas) (seq raw-deltas))
                  (assoc "metric_deltas" (into (sorted-map) raw-deltas))

                  (string? (or provenance_ref (get input "provenance_ref")))
                  (assoc "provenance_ref" (or provenance_ref (get input "provenance_ref")))

                  (some? (or traces_to (get input "traces_to")))
                  (assoc "traces_to" (or traces_to (get input "traces_to"))))]
    (cond-> {:report_type :stage-run
             :stage_report payload}
      (string? autofix_diff)
      (assoc :autofix_diff autofix_diff))))

;; ---------------------------------------------------------------------------
;; Serialization normalization for YAML / JSON
;; ---------------------------------------------------------------------------

(defn- ir->serializable-map
  [ir]
  (case (:report_type ir)
    :stage-run (:stage_report ir)
    :explain {"report_type" "explain"
              "targets" (:targets ir)
              "rules" (:rules ir)
              "defense_in_depth" (:defense_in_depth ir)
              "shared_build_cache" (:shared_build_cache ir)}
    :diff {"report_type" "diff"
           "out_dir" (:out_dir ir)
           "drift" (:drift? ir)
           "summary" (:summary ir)
           "actions" (:actions ir)}
    :audit-wiring {"report_type" "audit-wiring"
                   "all_verified" (:all_verified? ir)
                   "summary" (:summary ir)
                   "bindings" (:bindings ir)
                   "observed_wiring" (:observed_wiring ir)
                   "parse_errors" (:parse_errors ir)}
    ir))

(defn render-yaml
  "Render any structured report IR as canonical sorted-key YAML 1.2."
  [ir]
  (yaml/emit-string (ir->serializable-map ir)))

(defn render-json
  "Render any structured report IR as canonical sorted-key JSON."
  ([ir]
   (render-json ir {}))
  ([ir opts]
   (json/emit-string (ir->serializable-map ir) opts)))

;; ---------------------------------------------------------------------------
;; Humble human terminal renderer
;; ---------------------------------------------------------------------------

(defn- format-table
  [headers rows]
  (let [str-headers (mapv str headers)
        str-rows (mapv #(mapv str %) rows)
        all-rows (cons str-headers str-rows)
        widths (mapv (fn [col-idx]
                       (apply max (map #(count (nth % col-idx "")) all-rows)))
                     (range (count str-headers)))
        pad-row (fn [r]
                  (str/join "  "
                            (map-indexed (fn [i cell]
                                           (let [w (nth widths i)]
                                             (str cell (apply str (repeat (max 0 (- w (count cell))) " ")))))
                                         r)))
        sep (str/join "  " (map #(apply str (repeat % "-")) widths))]
    (str/join "\n" (concat [(pad-row str-headers) sep] (map pad-row str-rows)))))

(defn render-human
  "Render any structured report IR as deterministic, concise terminal output."
  [ir]
  (let [out
        (case (:report_type ir)
          :explain
          (let [rows (mapv (fn [r]
                             [(:rule_id r)
                              (or (:mode r) "error")
                              (str/join "," (:stages r))
                              (:wiring_status r)
                              (:highest_strength r)])
                           (:rules ir))
                header (str "norma explain (" (count rows) " rules)")
                table (if (seq rows)
                        (format-table ["RULE" "MODE" "STAGES" "WIRING" "STRENGTH"] rows)
                        "No rules resolved.")
                did (:defense_in_depth ir)
                did-block (when (seq did)
                            (str "\n\nDefense-in-depth diagnostics:\n"
                                 (str/join "\n" (map #(str "- [" (get % "code") "] " (get % "message")) did))))]
            (str header "\n\n" table (or did-block "") "\n"))

          :diff
          (let [{:keys [create update delete unchanged]} (:summary ir)
                rows (mapv (fn [{:keys [op scope path]}]
                             [(str/upper-case op) scope path])
                           (:actions ir))
                header (str "norma diff (" (:out_dir ir) "): "
                            (if (:drift? ir) "DRIFT" "CLEAN")
                            " [create=" create " update=" update " delete=" delete " unchanged=" unchanged "]")
                table (if (seq rows)
                        (format-table ["OP" "SCOPE" "PATH"] rows)
                        "No managed files.")]
            (str header "\n\n" table "\n"))

          :audit-wiring
          (let [{:keys [verified unverified missing]} (:summary ir)
                rows (mapv (fn [b]
                             [(:target b)
                              (:stage b)
                              (:wiring_status b)
                              (if (seq (:matched_files b))
                                (str/join "," (:matched_files b))
                                "-")])
                           (:bindings ir))
                header (str "norma audit-wiring: "
                            (if (:all_verified? ir) "ALL VERIFIED" "UNVERIFIED/MISSING")
                            " [verified=" verified " unverified=" unverified " missing=" missing "]")
                table (if (seq rows)
                        (format-table ["TARGET" "STAGE" "STATUS" "MATCHED FILES"] rows)
                        "No planned bindings.")]
            (str header "\n\n" table "\n"))

          :stage-run
          (let [sr (:stage_report ir)
                s (get sr "summary")
                findings (get sr "findings" [])
                rows (mapv (fn [f]
                             [(get f "severity")
                              (get f "rule_id")
                              (get f "tool")
                              (or (when-let [p (get f "path")]
                                    (if-let [ln (get f "line")]
                                      (str p ":" ln)
                                      p))
                                  "-")
                              (get f "message")])
                           findings)
                header (str "norma run --stage " (get sr "stage") ": "
                            (str/upper-case (get sr "status"))
                            " [errors=" (get s "errors" 0)
                            " warnings=" (get s "warnings" 0)
                            " advisory=" (get s "advisory" 0)
                            " fixed=" (get s "fixed" 0)
                            " duration_ms=" (get sr "duration_ms" 0) "]")
                table (if (seq rows)
                        (format-table ["SEVERITY" "RULE" "TOOL" "LOCATION" "MESSAGE"] rows)
                        "No findings.")]
            (str header "\n\n" table "\n"))

          (str (pr-str ir) "\n"))]
    (result/ok out)))

;; ---------------------------------------------------------------------------
;; OASIS SARIF 2.1.0 renderer
;; ---------------------------------------------------------------------------

(defn- finding->sarif-location
  [finding]
  (when-let [path (get finding "path")]
    (let [line (get finding "line")
          col (get finding "column")
          end-line (get finding "end_line")
          end-col (get finding "end_column")
          region (when (integer? line)
                   (cond-> {"startLine" (long line)}
                     (integer? col) (assoc "startColumn" (long col))
                     (integer? end-line) (assoc "endLine" (long end-line))
                     (integer? end-col) (assoc "endColumn" (long end-col))))
          phys (cond-> {"artifactLocation" {"uri" path}}
                 (some? region) (assoc "region" region))]
      [{"physicalLocation" phys}])))

(defn- finding->sarif-kind-and-level
  "Lower a normalized `norma` finding onto OASIS SARIF 2.1.0 `[kind level]`.

  - `review` findings lower to `kind: \"review\", level: \"none\"`.
  - `informational` findings lower to `kind: \"informational\", level: \"none\"`.
  - `block` (`error`) findings lower to `kind: \"fail\", level: \"error\"`.
  - `remind` (`warning`) findings lower to `kind: \"fail\", level: \"warning\"`."
  [f]
  (let [k (get f "kind")
        sev (get f "severity")]
    (cond
      (= k "review") ["review" "none"]
      (= k "informational") ["informational" "none"]
      (= sev "error") ["fail" "error"]
      (= sev "warning") ["fail" "warning"]
      (= sev "advisory") ["review" "none"]
      (= sev "info") ["informational" "none"]
      :else [(or k "fail") (get severity->sarif-level sev "warning")])))

(defn stage-run-ir->sarif-map
  "Project a `:stage-run` IR (or raw `stage-report` map) into an OASIS SARIF 2.1.0 map."
  [ir]
  (let [sr (if (= :stage-run (:report_type ir))
             (:stage_report ir)
             ir)
        findings (vec (or (get sr "findings") []))
        rule-ids (vec (sort (distinct (keep #(get % "rule_id") findings))))
        rules (mapv (fn [rid]
                      (let [first-f (first (filter #(= rid (get % "rule_id")) findings))
                            [_ lvl] (finding->sarif-kind-and-level first-f)]
                        {"id" rid
                         "name" rid
                         "defaultConfiguration" {"level" lvl}
                         "properties" {"tool" (get first-f "tool")
                                       "enforcement_strength" (get first-f "enforcement_strength")}}))
                    rule-ids)
        results (mapv (fn [f]
                        (let [locs (finding->sarif-location f)
                              [k lvl] (finding->sarif-kind-and-level f)
                              fps (or (get f "partial_fingerprints")
                                      (when-let [fp (get f "fingerprint")]
                                        {"norma/v1/location_context" fp}))
                              bstate (get f "baseline_state")
                              supp (get f "suppression")
                              sarif-supps (when (map? supp)
                                            [(cond-> {"kind" (get supp "kind" "external")
                                                      "status" (get supp "status" "accepted")
                                                      "justification" (get supp "justification" "Policy exception")}
                                               (string? (get supp "exception_id"))
                                               (assoc "properties" {"exception_id" (get supp "exception_id")}))])]
                          (cond-> {"ruleId" (get f "rule_id")
                                   "kind" k
                                   "level" lvl
                                   "message" {"text" (get f "message")}}
                            (seq locs) (assoc "locations" locs)
                            (and (map? fps) (seq fps)) (assoc "partialFingerprints" (into (sorted-map) fps))
                            (string? bstate) (assoc "baselineState" bstate)
                            (seq sarif-supps) (assoc "suppressions" sarif-supps))))
                      findings)
        metrics (get sr "metrics")
        run-obj (cond-> {"tool" {"driver" {"name" "norma"
                                           "version" (norma-version)
                                           "informationUri" norma-info-uri
                                           "rules" rules}}
                         "results" results}
                  (and (map? metrics) (seq metrics))
                  (assoc "properties" {"norma_metrics" (into (sorted-map) metrics)}))]
    {"$schema" sarif-schema-uri
     "version" sarif-version
     "runs" [run-obj]}))

(defn render-sarif
  "Render a `:stage-run` IR as canonical OASIS SARIF 2.1.0 JSON."
  ([ir]
   (render-sarif ir {}))
  ([ir opts]
   (if (or (= :stage-run (:report_type ir))
           (and (map? ir) (contains? ir "findings")))
     (json/emit-string (stage-run-ir->sarif-map ir) opts)
     (result/err :report/sarif-requires-stage-run
                 "SARIF 2.1.0 rendering requires a :stage-run report IR"))))

;; ---------------------------------------------------------------------------
;; GitHub / Forgejo PR Markdown comment renderer
;; ---------------------------------------------------------------------------

(defn- md-escape
  [s]
  (-> (str s)
      (str/replace "|" "\\|")
      (str/replace "\n" " ")))

(defn render-markdown-comment
  "Render any structured report IR as GitHub/Forgejo PR comment Markdown."
  [ir]
  (let [out
        (case (:report_type ir)
          :stage-run
          (let [sr (:stage_report ir)
                s (get sr "summary")
                status (get sr "status")
                badge (case status
                        "pass" "✅ PASS"
                        "warn" "⚠️ WARN"
                        "fail" "❌ FAIL"
                        "error" "❌ ERROR"
                        "⏭️ SKIPPED")
                findings (get sr "findings" [])
                header (str "### norma stage `" (get sr "stage") "` — " badge "\n\n"
                            "| Errors | Warnings | Advisory | Fixed | Duration (ms) |\n"
                            "| --- | --- | --- | --- | --- |\n"
                            "| " (get s "errors" 0)
                            " | " (get s "warnings" 0)
                            " | " (get s "advisory" 0)
                            " | " (get s "fixed" 0)
                            " | " (get sr "duration_ms" 0) " |\n")
                body (if (seq findings)
                       (str "\n| Severity | Rule | Tool | Location | Message |\n"
                            "| --- | --- | --- | --- | --- |\n"
                            (str/join "\n"
                                      (map (fn [f]
                                             (let [loc (if-let [p (get f "path")]
                                                         (if-let [ln (get f "line")]
                                                           (str "`" p ":" ln "`")
                                                           (str "`" p "`"))
                                                         "—")]
                                               (str "| `" (get f "severity") "` | `" (md-escape (get f "rule_id"))
                                                    "` | `" (md-escape (get f "tool")) "` | " loc
                                                    " | " (md-escape (get f "message")) " |")))
                                           findings))
                            "\n")
                       "\nNo findings.\n")]
            (str header body))

          :audit-wiring
          (let [bindings (:bindings ir)
                header (str "### norma wiring audit — "
                            (if (:all_verified? ir) "✅ ALL VERIFIED" "⚠️ UNVERIFIED/MISSING")
                            "\n\n| Target | Stage | Status | Matched Files |\n"
                            "| --- | --- | --- | --- |\n")
                rows (str/join "\n"
                               (map (fn [b]
                                      (str "| `" (:target b) "` | `" (:stage b) "` | `"
                                           (:wiring_status b) "` | "
                                           (if (seq (:matched_files b))
                                             (str/join ", " (map #(str "`" % "`") (:matched_files b)))
                                             "—")
                                           " |"))
                                    bindings))]
            (str header rows "\n"))

          :diff
          (let [actions (:actions ir)
                header (str "### norma diff (`" (:out_dir ir) "`) — "
                            (if (:drift? ir) "⚠️ DRIFT" "✅ CLEAN")
                            "\n\n| Operation | Scope | Path |\n"
                            "| --- | --- | --- |\n")
                rows (str/join "\n"
                               (map (fn [{:keys [op scope path]}]
                                      (str "| `" op "` | `" scope "` | `" path "` |"))
                                    actions))]
            (str header rows "\n"))

          :explain
          (let [rules (:rules ir)
                header (str "### norma explain (" (count rules) " rules)\n\n"
                            "| Rule | Mode | Stages | Wiring | Strength |\n"
                            "| --- | --- | --- | --- | --- |\n")
                rows (str/join "\n"
                               (map (fn [r]
                                      (str "| `" (:rule_id r) "` | `" (or (:mode r) "error")
                                           "` | `" (str/join ", " (:stages r))
                                           "` | `" (:wiring_status r)
                                           "` | `" (:highest_strength r) "` |"))
                                    rules))]
            (str header rows "\n"))

          (let [yaml-res (yaml/emit-string (ir->serializable-map ir))]
            (str "```yaml\n" (if (result/ok? yaml-res) (:value yaml-res) (pr-str ir)) "```\n")))]
    (result/ok out)))

;; ---------------------------------------------------------------------------
;; `--harness-protocol canonical-v1` and native harness hook envelopes
;; ---------------------------------------------------------------------------

(def ^:const default-max-hook-context-chars
  "Default upper bound for model-visible hook `additionalContext` strings."
  4000)

(def ^:const grok-max-hook-context-chars
  "Hard upper bound for `grok-build` `additionalContext` (strictly below 10,000 chars)."
  9999)

(defn- truncate-context
  [^String s max-chars]
  (when (and (string? s) (not (str/blank? s)))
    (let [limit (long (max 32 (or max-chars default-max-hook-context-chars)))
          suffix "\n...[truncated]"]
      (if (<= (count s) limit)
        s
        (str (subs s 0 (max 0 (- limit (count suffix)))) suffix)))))

(defn- format-finding-line
  [f]
  (let [sev (get f "severity" "advisory")
        kind (get f "kind")
        tag (if (and kind (not= kind "fail"))
              (str sev "/" kind)
              sev)
        loc (when-let [p (get f "path")]
              (if-let [ln (get f "line")]
                (str " (" p ":" ln ")")
                (str " (" p ")")))]
    (str "- [" tag "] [" (get f "rule_id") "]" (or loc "") " " (get f "message"))))

(defn- build-non-blocking-context
  [sr autofix-diff max-chars]
  (let [findings (get sr "findings" [])
        non-blocking (remove #(and (= "error" (get % "severity"))
                                   (not= "review" (get % "kind")))
                             findings)
        parts (cond-> []
                (seq non-blocking)
                (conj (str "norma stage '" (get sr "stage") "' non-blocking findings:\n"
                           (str/join "\n" (map format-finding-line non-blocking))))

                (and (string? autofix-diff) (not (str/blank? autofix-diff)))
                (conj autofix-diff))]
    (when (seq parts)
      (truncate-context (str/join "\n\n" parts) max-chars))))

(defn- stage-decision-summary
  [sr]
  (let [status (get sr "status")
        findings (get sr "findings" [])
        blocking? (or (= status "fail") (= status "error"))
        warn? (= status "warn")
        advisory? (and (not blocking?)
                       (pos? (long (get-in sr ["summary" "advisory"] 0))))
        decision (cond
                   blocking? "deny"
                   warn? "warn"
                   :else "allow")
        reason (when (or blocking? warn?)
                 (let [relevant (if blocking?
                                  (filter #(and (= "error" (get % "severity"))
                                                (not= "review" (get % "kind")))
                                          findings)
                                  findings)
                       msgs (keep (fn [f]
                                    (str "[" (get f "rule_id") "] " (get f "message")))
                                  (take 5 relevant))]
                   (if (seq msgs)
                     (str/join "; " msgs)
                     (str "norma stage '" (get sr "stage") "' returned status '" status "'"))))]
    {:decision decision
     :blocking? blocking?
     :warn? warn?
     :advisory? advisory?
     :reason reason}))

(defn render-canonical-v1
  "Render a `:stage-run` IR as the `--harness-protocol canonical-v1` stdin/stdout JSON envelope.

  Returns `(result/ok {:exit-code 0|2 :stdout <json> :stderr nil :envelope <map>})`."
  ([ir]
   (render-canonical-v1 ir {}))
  ([ir opts]
   (if-not (or (= :stage-run (:report_type ir))
               (and (map? ir) (contains? ir "stage")))
     (result/err :report/harness-envelope-requires-stage-run
                 "canonical-v1 envelope requires a :stage-run report IR")
     (let [sr (if (= :stage-run (:report_type ir)) (:stage_report ir) ir)
           autofix-diff (or (:autofix_diff opts) (:autofix_diff ir))
           max-chars (or (:max-hook-context-chars opts) default-max-hook-context-chars)
           {:keys [decision blocking? reason]} (stage-decision-summary sr)
           additional-ctx (when-not blocking?
                            (build-non-blocking-context sr autofix-diff max-chars))
           exit-code (if blocking? 2 0)
           envelope (cond-> {"schema_version" "1.0"
                             "protocol" "canonical-v1"
                             "stage" (get sr "stage")
                             "decision" decision
                             "exit_code" exit-code
                             "summary" (get sr "summary")
                             "findings" (get sr "findings" [])}
                      (some? reason) (assoc "reason" reason)
                      (string? additional-ctx) (assoc "additional_context" additional-ctx)
                      (string? autofix-diff) (assoc "autofix_diff" autofix-diff))]
       (result/map-ok
        (json/emit-string envelope {:pretty? (boolean (:pretty? opts))})
        (fn [stdout]
          {:exit-code exit-code
           :stdout stdout
           :stderr nil
           :envelope envelope}))))))

(defn render-harness-envelope
  "Render a `:stage-run` IR as a native harness hook envelope for `harness-id`.

  Supported `harness-id` values:
  - `\"claude-code\"` (exit `2` + stderr on deny, JSON stdout; bounded `additionalContext` on `PreToolUse`, `PostToolUse`, `Stop`)
  - `\"antigravity-cli\"` (exit `0` + `{\"decision\": \"deny\"}` JSON contract; NEVER non-zero on policy deny)
  - `\"codex\"` (exit `2` + stderr on deny, JSON stdout; `additionalContext` on `PreToolUse`/`PostToolUse`, non-veto `systemMessage` on `Stop`)
  - `\"grok-build\"` (exit `2` + stderr on deny, JSON stdout; `additionalContext` strictly below 10,000 chars)
  - `\"canonical-v1\"` (delegates to `render-canonical-v1`)

  Returns `(result/ok {:exit-code N :stdout <json> :stderr <str|nil> :envelope <map>})`."
  ([harness-id ir]
   (render-harness-envelope harness-id ir {}))
  ([harness-id ir opts]
   (if (= "canonical-v1" harness-id)
     (render-canonical-v1 ir opts)
     (if-not (or (= :stage-run (:report_type ir))
                 (and (map? ir) (contains? ir "stage")))
       (result/err :report/harness-envelope-requires-stage-run
                   "Harness envelope rendering requires a :stage-run report IR")
       (let [sr (if (= :stage-run (:report_type ir)) (:stage_report ir) ir)
             stage (get sr "stage")
             hook-event (or (:hook-event opts) (get stage->native-hook-event stage "PreToolUse"))
             autofix-diff (or (:autofix_diff opts) (:autofix_diff ir))
             max-chars (long (or (:max-hook-context-chars opts) default-max-hook-context-chars))
             {:keys [blocking? reason]} (stage-decision-summary sr)
             additional-ctx (when-not blocking?
                              (build-non-blocking-context sr autofix-diff max-chars))
             pretty? (boolean (:pretty? opts))]
         (case harness-id
           "claude-code"
           (let [exit-code (if blocking? 2 0)
                 envelope (if blocking?
                            {"continue" false
                             "decision" "block"
                             "reason" reason
                             "hookSpecificOutput" {"hookEventName" hook-event
                                                   "permissionDecision" "deny"
                                                   "permissionDecisionReason" reason}}
                            (cond-> {"continue" true}
                              (string? additional-ctx)
                              (assoc "hookSpecificOutput"
                                     {"hookEventName" hook-event
                                      "additionalContext" additional-ctx})))]
             (result/map-ok
              (json/emit-string envelope {:pretty? pretty?})
              (fn [stdout]
                {:exit-code exit-code
                 :stdout stdout
                 :stderr (when blocking? reason)
                 :envelope envelope})))

           "antigravity-cli"
           ;; Antigravity CLI contract: policy decisions apply ONLY on exit 0;
           ;; non-zero exit codes are execution failures, never policy blocks.
           (let [envelope (if blocking?
                            {"decision" "deny"
                             "reason" reason}
                            (cond-> {"decision" "allow"}
                              (and (string? additional-ctx) (= hook-event "PostToolUse")
                                   (true? (:native-overwrite? opts)))
                              (assoc "overwriteResult" additional-ctx)

                              (and (string? additional-ctx) (= hook-event "PostToolUse")
                                   (not (true? (:native-overwrite? opts))))
                              (assoc "additionalContext" additional-ctx)

                              (and (string? additional-ctx) (not= hook-event "PostToolUse"))
                              (assoc "systemMessage" additional-ctx)))]
             (result/map-ok
              (json/emit-string envelope {:pretty? pretty?})
              (fn [stdout]
                {:exit-code 0
                 :stdout stdout
                 :stderr nil
                 :envelope envelope})))

           "codex"
           ;; Codex Stop lacks non-veto inject_context: never emit continue=false or decision=block for non-blocking findings.
           (let [exit-code (if blocking? 2 0)
                 envelope (if blocking?
                            {"continue" false
                             "decision" "block"
                             "stopReason" reason
                             "hookSpecificOutput" {"hookEventName" hook-event
                                                   "permissionDecision" "deny"
                                                   "permissionDecisionReason" reason}}
                            (cond-> {"continue" true}
                              (and (string? additional-ctx) (= hook-event "Stop"))
                              (assoc "systemMessage" additional-ctx)

                              (and (string? additional-ctx) (not= hook-event "Stop"))
                              (assoc "hookSpecificOutput"
                                     {"hookEventName" hook-event
                                      "additionalContext" additional-ctx})))]
             (result/map-ok
              (json/emit-string envelope {:pretty? pretty?})
              (fn [stdout]
                {:exit-code exit-code
                 :stdout stdout
                 :stderr (when blocking? reason)
                 :envelope envelope})))

           "grok-build"
           (let [exit-code (if blocking? 2 0)
                 grok-ctx (when-not blocking?
                            (build-non-blocking-context sr autofix-diff
                                                        (min max-chars grok-max-hook-context-chars)))
                 envelope (if blocking?
                            {"continue" false
                             "decision" "deny"
                             "reason" reason
                             "hookSpecificOutput" {"hookEventName" hook-event
                                                   "permissionDecision" "deny"
                                                   "permissionDecisionReason" reason}}
                            (cond-> {"continue" true}
                              (string? grok-ctx)
                              (assoc "hookSpecificOutput"
                                     {"hookEventName" hook-event
                                      "additionalContext" grok-ctx})))]
             (result/map-ok
              (json/emit-string envelope {:pretty? pretty?})
              (fn [stdout]
                {:exit-code exit-code
                 :stdout stdout
                 :stderr (when blocking? reason)
                 :envelope envelope})))

           (result/err :report/unsupported-harness
                       (str "Unsupported harness envelope target '" harness-id "'"))))))))

;; ---------------------------------------------------------------------------
;; Unified format dispatcher
;; ---------------------------------------------------------------------------

(defn render
  "Render structured report `ir` using `format`.

  Text formats (`human`, `yaml`, `json`, `sarif`, `markdown-comment`) return `(result/ok string)`.
  Harness protocol formats (`canonical-v1`, `claude-code`, `antigravity-cli`, `codex`, `grok-build`)
  return `(result/ok {:exit-code :stdout :stderr :envelope})`."
  ([ir format]
   (render ir format {}))
  ([ir format opts]
   (let [fmt (if (keyword? format) (name format) (str format))]
     (case fmt
       "human" (render-human ir)
       "yaml" (render-yaml ir)
       "json" (render-json ir opts)
       "sarif" (render-sarif ir opts)
       "markdown-comment" (render-markdown-comment ir)
       "canonical-v1" (render-canonical-v1 ir opts)
       ("claude-code" "antigravity-cli" "codex" "grok-build")
       (render-harness-envelope fmt ir opts)
       (result/err :report/unsupported-format
                   (str "Unsupported report format '" fmt "'; expected one of: "
                        (str/join ", " supported-formats)))))))
