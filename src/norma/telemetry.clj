(ns norma.telemetry
  "Pure metadata-only telemetry projection, privacy-safe repo_id hashing,
  monthly shard naming, gating predicates, and summary aggregation.

  Enforces the strict `:norma/TelemetryEvent` allowlist with zero file contents,
  code snippets, local home paths, raw shell commands, prompts, transcripts, or
  environment variable values. Performs zero I/O and never reads the ambient clock."
  (:require
   [clojure.string :as str]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.schema :as schema])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)))

(set! *warn-on-reflection* true)

(def ^:private safe-slug-pattern
  #"^[a-zA-Z0-9][a-zA-Z0-9._-]*(?:/[a-zA-Z0-9._-]+)?$")

(def ^:private sha-repo-id-pattern
  #"^sha256:[0-9a-f]{16,64}$")

(def ^:private alias-pattern
  #"^[a-z][a-z0-9_-]*$")

(defn- sha256-hex
  ^String [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes s StandardCharsets/UTF_8))
        sb (StringBuilder. (* 2 (alength bs)))]
    (dotimes [i (alength bs)]
      (.append sb (format "%02x" (bit-and (aget bs i) 0xff))))
    (.toString sb)))

(defn canonical-repo-id
  "Return a privacy-safe `repo_id` (`owner/repo` slug or salted `sha256:<hex>`).

  Never returns local filesystem paths, home directory prefixes, or `~`."
  ([repo-slug repo-dir]
   (canonical-repo-id repo-slug repo-dir "norma-telemetry-v1"))
  ([repo-slug repo-dir salt]
   (let [trimmed (when (string? repo-slug) (str/trim repo-slug))]
     (cond
       (and (string? trimmed)
            (re-matches sha-repo-id-pattern trimmed))
       trimmed

       (and (string? trimmed)
            (re-matches safe-slug-pattern trimmed)
            (not (str/starts-with? (str/lower-case trimmed) "users/"))
            (not (str/starts-with? (str/lower-case trimmed) "home/")))
       trimmed

       :else
       (let [seed (str (or salt "norma-telemetry-v1") ":" (or repo-dir "unknown"))]
         (str "sha256:" (subs (sha256-hex seed) 0 24)))))))

(defn- normalize-alias
  [v default-val]
  (let [s (when (string? v) (str/lower-case (str/trim v)))]
    (if (and (string? s) (re-matches alias-pattern s))
      s
      default-val)))

(defn- normalize-nullable-string
  [v]
  (when (and (string? v) (not (str/blank? v)))
    (str/trim v)))

(defn- normalize-traces-to
  [v]
  (cond
    (string? v) (if (str/blank? v) [] [(str/trim v)])
    (sequential? v) (->> v
                         (filter #(and (string? %) (not (str/blank? %))))
                         (mapv str/trim))
    :else []))

(defn- finding->canonical-mode
  [finding rule-modes]
  (let [rid (get finding "rule_id")
        from-plan (when (map? rule-modes)
                    (some-> (get rule-modes rid) schema/canonicalize-enforcement-mode))]
    (if (contains? schema/canonical-enforcement-modes from-plan)
      from-plan
      (let [kind (get finding "kind")
            sev (get finding "severity")]
        (cond
          (= kind "review") "review"
          (= sev "error") "block"
          (= sev "warning") "remind"
          :else "review")))))

(defn- finding->check-kind
  [finding]
  (let [strength (get finding "enforcement_strength")
        tool (get finding "tool")]
    (if (or (= tool "rubric-bundle")
            (contains? #{"inferential" "hybrid" "human_gate"} strength))
      "inferential"
      "deterministic")))

(defn shard-filename
  "Compute monthly shard filename `events-YYYY-MM.jsonl` from a UTC ISO-8601 timestamp."
  [timestamp-iso]
  (let [ym (if (and (string? timestamp-iso) (>= (count timestamp-iso) 7))
             (subs timestamp-iso 0 7)
             "1970-01")]
    (str "events-" ym ".jsonl")))

(defn telemetry-disabled?
  "Return true when `stage` is `\"nix-check\"` or `NORMA_TELEMETRY=off` in `env`."
  [stage env]
  (or (= stage "nix-check")
      (= "off" (str/lower-case (str/trim (str (or (get env "NORMA_TELEMETRY") "")))))))

(defn should-emit?
  "Return true iff telemetry should be written for this stage execution."
  [{:keys [stage env events]}]
  (and (not (telemetry-disabled? stage env))
       (boolean (seq events))))

(defn stage-report->telemetry-events
  "Project a `:stage-run` IR or raw `stage-report` map into strictly allowlisted
  `:norma/TelemetryEvent` maps.

  Skips suppressed findings and `mode: \"off\"` rules. Never copies finding
  `message`, `path`, `line`, code snippets, or environment values."
  [stage-ir-or-report {:keys [timestamp rule-modes harness model-id repo-id
                              skill skill-revision]}]
  (let [sr (if (= :stage-run (:report_type stage-ir-or-report))
             (:stage_report stage-ir-or-report)
             stage-ir-or-report)
        layer (normalize-alias (get sr "stage") "pre-commit")
        norm-harness (when-let [h (normalize-nullable-string harness)]
                       (when (re-matches alias-pattern (str/lower-case h))
                         (str/lower-case h)))
        norm-model (normalize-nullable-string model-id)
        norm-skill (normalize-nullable-string skill)
        norm-rev (normalize-nullable-string skill-revision)
        norm-repo (canonical-repo-id repo-id nil)
        findings (vec (or (get sr "findings") []))]
    (vec
     (keep
      (fn [f]
        (when-not (some? (get f "suppression"))
          (let [mode (finding->canonical-mode f rule-modes)]
            (when (not= mode "off")
              (let [bstate (let [bs (get f "baseline_state")]
                             (when (contains? #{"new" "unchanged" "updated" "absent"} bs)
                               bs))]
                {"schema_version" "1.0"
                 "timestamp" timestamp
                 "rule_id" (get f "rule_id" "norma.unknown")
                 "traces_to" (normalize-traces-to (or (get f "traces_to") (get sr "traces_to")))
                 "skill" norm-skill
                 "skill_revision" norm-rev
                 "tool" (normalize-alias (get f "tool") "norma")
                 "layer" layer
                 "harness" norm-harness
                 "model_id" norm-model
                 "check_kind" (finding->check-kind f)
                 "mode" mode
                 "baseline_state" bstate
                 "repo_id" norm-repo})))))
      findings))))

(defn- inc-bucket
  [m k]
  (if (some? k)
    (update m (str k) (fnil inc 0))
    m))

(defn summarize-events
  "Pure aggregation of parsed `:norma/TelemetryEvent` records."
  ([events]
   (summarize-events events {}))
  ([events {:keys [shards malformed-lines]}]
   (let [init {"total_events" 0
               "by_mode" (sorted-map)
               "by_rule" (sorted-map)
               "by_tool" (sorted-map)
               "by_layer" (sorted-map)
               "by_harness" (sorted-map)
               "by_check_kind" (sorted-map)
               "by_baseline_state" (sorted-map)
               "by_repo" (sorted-map)}
         agg (reduce
              (fn [acc ev]
                (-> acc
                    (update "total_events" inc)
                    (update "by_mode" inc-bucket (get ev "mode"))
                    (update "by_rule" inc-bucket (get ev "rule_id"))
                    (update "by_tool" inc-bucket (get ev "tool"))
                    (update "by_layer" inc-bucket (get ev "layer"))
                    (update "by_harness" inc-bucket (or (get ev "harness") "none"))
                    (update "by_check_kind" inc-bucket (get ev "check_kind"))
                    (update "by_baseline_state" inc-bucket (get ev "baseline_state"))
                    (update "by_repo" inc-bucket (get ev "repo_id"))))
              init
              (or events []))]
     (cond-> agg
       (sequential? shards) (assoc "shards" (vec (sort shards)))
       (and (integer? malformed-lines) (pos? (long malformed-lines)))
       (assoc "malformed_lines" (long malformed-lines))))))

(defn- format-kv-section
  [title m]
  (if (seq m)
    (str title ":\n"
         (str/join "\n" (map (fn [[k v]] (str "  " k ": " v)) m)))
    (str title ": none")))

(defn render-summary
  "Render a telemetry summary map as `human`, `json`, or `yaml`."
  [summary fmt]
  (case (str (or fmt "human"))
    "json" (json/emit-string summary {:pretty? true})
    "yaml" (yaml/emit-string summary)
    "human"
    (result/ok
     (str "norma telemetry summary (" (get summary "total_events" 0) " events)\n\n"
          (format-kv-section "By mode" (get summary "by_mode")) "\n"
          (format-kv-section "By layer" (get summary "by_layer")) "\n"
          (format-kv-section "By tool" (get summary "by_tool")) "\n"
          (format-kv-section "By rule" (get summary "by_rule")) "\n"
          (format-kv-section "By check_kind" (get summary "by_check_kind")) "\n"
          (format-kv-section "By harness" (get summary "by_harness")) "\n"))
    (result/err :report/unsupported-format
                (str "Unsupported telemetry summary format '" fmt "'; expected human, json, or yaml"))))
