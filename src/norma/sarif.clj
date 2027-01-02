(ns norma.sarif
  "Pure OASIS SARIF 2.1.0 ingester for trusted SARIF adapters and `--ingest-sarif`.

  Parses `runs[].results[]` (preserving `ruleId`, `kind`, `level`, `message.text`,
  `locations`, `partialFingerprints`, `baselineState`, and `suppressions`) and
  optional scalar `runs[].properties.norma_metrics` into normalized `norma`
  findings and top-level stage metrics with zero I/O."
  (:require
   [clojure.string :as str]
   [norma.codec.json :as json]
   [norma.result :as result]))

(set! *warn-on-reflection* true)

(def ^:private sarif-level->severity
  {"error" "error"
   "warning" "warning"
   "note" "advisory"
   "none" "advisory"})

(defn- normalize-sarif-kind
  [raw-kind level]
  (cond
    (= raw-kind "review") "review"
    (= raw-kind "informational") "informational"
    (= raw-kind "fail") "fail"
    (contains? #{"notApplicable" "pass" "open"} raw-kind) "informational"
    (= level "note") "review"
    (= level "none") "review"
    :else "fail"))

(defn- normalize-sarif-severity
  [kind level]
  (cond
    (= kind "review") "advisory"
    (= kind "informational") "info"
    :else (get sarif-level->severity level "warning")))

(defn- extract-location
  [sarif-result]
  (let [locs (get sarif-result "locations")
        phys (when (and (sequential? locs) (map? (first locs)))
               (get (first locs) "physicalLocation"))
        uri (when (map? phys)
              (get-in phys ["artifactLocation" "uri"]))
        region (when (map? phys)
                 (get phys "region"))]
    (cond-> {}
      (and (string? uri) (not (str/blank? uri)))
      (assoc "path" uri)

      (and (map? region) (integer? (get region "startLine")) (pos? (long (get region "startLine"))))
      (assoc "line" (long (get region "startLine")))

      (and (map? region) (integer? (get region "startColumn")) (pos? (long (get region "startColumn"))))
      (assoc "column" (long (get region "startColumn")))

      (and (map? region) (integer? (get region "endLine")) (pos? (long (get region "endLine"))))
      (assoc "end_line" (long (get region "endLine")))

      (and (map? region) (integer? (get region "endColumn")) (pos? (long (get region "endColumn"))))
      (assoc "end_column" (long (get region "endColumn"))))))

(defn- normalize-fingerprints
  [raw-fps]
  (when (and (map? raw-fps) (seq raw-fps))
    (into (sorted-map)
          (keep (fn [[k v]]
                  (when (and (string? k) (not (str/blank? k))
                             (string? v) (not (str/blank? v)))
                    [k v])))
          raw-fps)))

(defn- extract-run-metrics
  [run-idx run]
  (let [raw-metrics (get-in run ["properties" "norma_metrics"])]
    (cond
      (nil? raw-metrics)
      (result/ok {})

      (not (map? raw-metrics))
      (result/err :sarif/invalid-metrics
                  (str "runs[" run-idx "].properties.norma_metrics must be a map of metric names to numbers")
                  ["runs" run-idx "properties" "norma_metrics"])

      :else
      (let [bad (keep (fn [[k v]]
                        (when-not (and (string? k) (not (str/blank? k)) (number? v))
                          (result/error :sarif/invalid-metrics
                                        (str "Metric '" k "' in runs[" run-idx
                                             "].properties.norma_metrics must have a numeric scalar value")
                                        ["runs" run-idx "properties" "norma_metrics" (str k)])))
                      raw-metrics)]
        (if (seq bad)
          (result/errors (vec bad))
          (result/ok (into (sorted-map) raw-metrics)))))))

(defn- parse-sarif-result
  [tool strength sarif-result]
  (let [rule-id (let [r (get sarif-result "ruleId")]
                  (if (and (string? r) (not (str/blank? r)))
                    r
                    (str tool ".finding")))
        level (get sarif-result "level")
        raw-kind (get sarif-result "kind")
        kind (normalize-sarif-kind raw-kind level)
        sev (normalize-sarif-severity kind level)
        msg (let [t (get-in sarif-result ["message" "text"])]
              (if (and (string? t) (not (str/blank? t)))
                t
                (str tool " reported finding for " rule-id)))
        loc (extract-location sarif-result)
        fps (normalize-fingerprints (get sarif-result "partialFingerprints"))
        bstate (get sarif-result "baselineState")
        supps (get sarif-result "suppressions")]
    (cond-> (merge {"rule_id" rule-id
                    "tool" tool
                    "severity" sev
                    "kind" kind
                    "message" msg
                    "enforcement_strength" strength}
                   loc)
      (seq fps)
      (assoc "partial_fingerprints" fps)

      (contains? #{"new" "unchanged" "updated" "absent"} bstate)
      (assoc "baseline_state" bstate)

      (and (sequential? supps) (seq supps))
      (assoc "suppressions" (vec supps)))))

(defn merge-metrics
  "Deterministically merge two scalar metric maps in sorted-key order."
  [m1 m2]
  (into (sorted-map) (merge (or m1 {}) (or m2 {}))))

(defn parse-sarif
  "Pure OASIS SARIF 2.1.0 parser.

  Accepts either a parsed SARIF map or a JSON string, plus optional `opts`:
  - `:tool` — tool alias override (defaults to `run.tool.driver.name` or `\"sarif\"`)
  - `:enforcement-strength` — strength string (default `\"deterministic\"`)

  Returns `(result/ok {:findings [...] :metrics {...}})` or `(result/errors [...])`."
  ([sarif-or-json]
   (parse-sarif sarif-or-json {}))
  ([sarif-or-json opts]
   (result/let-ok
    [doc (cond
           (string? sarif-or-json) (json/parse-string sarif-or-json)
           (map? sarif-or-json) (result/ok sarif-or-json)
           :else (result/err :sarif/invalid-payload
                             "SARIF input must be a JSON string or map"))]
    (cond
      (not (map? doc))
      (result/err :sarif/invalid-payload "SARIF root document must be a JSON object")

      (not= "2.1.0" (get doc "version"))
      (result/err :sarif/unsupported-version
                  (str "SARIF version must be \"2.1.0\" (got " (pr-str (get doc "version")) ")")
                  ["version"])

      (not (and (sequential? (get doc "runs")) (seq (get doc "runs"))))
      (result/err :sarif/invalid-payload
                  "SARIF document must contain a non-empty 'runs' array"
                  ["runs"])

      :else
      (let [strength (or (:enforcement-strength opts) "deterministic")
            runs (vec (get doc "runs"))]
        (loop [idx 0
               all-findings []
               all-metrics (sorted-map)]
          (if (= idx (count runs))
            (result/ok {:findings all-findings
                        :metrics all-metrics})
            (let [run (nth runs idx)]
              (if-not (map? run)
                (result/err :sarif/invalid-payload
                            (str "runs[" idx "] must be a JSON object")
                            ["runs" idx])
                (let [metrics-res (extract-run-metrics idx run)]
                  (if (result/err? metrics-res)
                    metrics-res
                    (let [results-raw (get run "results" [])]
                      (if-not (sequential? results-raw)
                        (result/err :sarif/invalid-payload
                                    (str "runs[" idx "].results must be an array")
                                    ["runs" idx "results"])
                        (let [driver-name (get-in run ["tool" "driver" "name"])
                              tool (or (:tool opts)
                                       (when (and (string? driver-name) (not (str/blank? driver-name)))
                                         driver-name)
                                       "sarif")
                              parsed-findings (mapv (partial parse-sarif-result tool strength)
                                                    (filter map? results-raw))]
                          (recur (inc idx)
                                 (into all-findings parsed-findings)
                                 (merge-metrics all-metrics (:value metrics-res)))))))))))))))))
