(ns norma.baseline
  "Pure content-anchored fingerprinting, baseline diffing, and offline ratchet evaluation.

  Preserves upstream `partialFingerprints.primaryLocationLineHash` when present,
  otherwise computes deterministic `norma/v1/location_context` SHA-256 digests from
  `(rule_id, tool, posix_rel_path, trim(line), trim(prev_line), trim(next_line))`
  (or normalized message when line numbers are absent). Never performs I/O."
  (:require
   [clojure.string :as str]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.result :as result]
   [norma.sarif :as sarif])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)))

(set! *warn-on-reflection* true)

(def ^:const fingerprint-key
  "Canonical `partialFingerprints` key emitted by `norma.baseline`."
  "norma/v1/location_context")

(defn- sha256-hex
  ^String [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes s StandardCharsets/UTF_8))
        sb (StringBuilder. (* 2 (alength bs)))]
    (dotimes [i (alength bs)]
      (.append sb (format "%02x" (bit-and (aget bs i) 0xff))))
    (.toString sb)))

(defn normalize-posix-path
  "Normalize a relative file path to POSIX forward slashes with no leading `./`."
  [p]
  (when (and (string? p) (not (str/blank? p)))
    (let [s (-> (str/replace p "\\" "/")
                (str/replace #"^\./+" ""))]
      (when-not (str/blank? s) s))))

(defn- normalize-message
  [msg]
  (-> (str (or msg ""))
      (str/replace #"\(\d+(?:\.\d+)?\s*(?:ms|s)\)" "(<ms>)")
      str/trim
      (str/replace #"\s+" " ")))

(defn- line-at
  [lines idx]
  (if (and (vector? lines) (>= idx 0) (< idx (count lines)))
    (str/trim (str (nth lines idx)))
    ""))

(defn compute-fingerprint
  "Compute a deterministic content-anchored fingerprint for `finding`.

  Preserves `partial_fingerprints.primaryLocationLineHash` when present; otherwise
  computes `norma/v1/location_context` SHA-256 using `file-lines-fn` (`path -> [lines]`).
  Returns `{:fingerprint <hex> :partial_fingerprints {<key> <hex>}}`."
  ([finding]
   (compute-fingerprint finding (constantly nil)))
  ([finding file-lines-fn]
   (let [existing-fps (or (get finding "partial_fingerprints") {})
         upstream (get existing-fps "primaryLocationLineHash")]
     (if (and (string? upstream) (not (str/blank? upstream)))
       {:fingerprint upstream
        :partial_fingerprints (into (sorted-map) existing-fps)}
       (let [rule-id (str (get finding "rule_id" ""))
             tool (str (get finding "tool" ""))
             posix-path (or (normalize-posix-path (get finding "path")) "")
             line-num (get finding "line")
             lines (when (and (not (str/blank? posix-path)) (integer? line-num) file-lines-fn)
                     (file-lines-fn posix-path))
             digest (if (and (vector? lines) (integer? line-num) (pos? (long line-num)))
                      (let [idx (dec (long line-num))
                            curr (line-at lines idx)
                            prev (line-at lines (dec idx))
                            nxt (line-at lines (inc idx))]
                        (sha256-hex (str/join "\n" [rule-id tool posix-path curr prev nxt])))
                      (sha256-hex (str/join "\n" [rule-id tool posix-path
                                                  (normalize-message (get finding "message"))])))]
         {:fingerprint digest
          :partial_fingerprints (into (sorted-map)
                                      (assoc existing-fps fingerprint-key digest))})))))

(defn attach-fingerprints
  "Attach deterministic `fingerprint` and `partial_fingerprints` to each finding."
  ([findings]
   (attach-fingerprints findings (constantly nil)))
  ([findings file-lines-fn]
   (mapv (fn [f]
           (if (and (string? (get f "fingerprint"))
                    (not (str/blank? (get f "fingerprint"))))
             f
             (let [{:keys [fingerprint partial_fingerprints]} (compute-fingerprint f file-lines-fn)]
               (assoc f
                      "fingerprint" fingerprint
                      "partial_fingerprints" partial_fingerprints))))
         findings)))

(defn canonicalize-baseline
  "Build a canonically sorted, line-number-free `.norma/baseline.yaml` map from
  a `:stage-run` IR, `stage-report` map, or OASIS SARIF 2.1.0 map."
  ([report-or-sarif]
   (canonicalize-baseline report-or-sarif (constantly nil)))
  ([report-or-sarif file-lines-fn]
   (let [extracted
         (cond
           (= :stage-run (:report_type report-or-sarif))
           (let [sr (:stage_report report-or-sarif)]
             (result/ok {:findings (vec (get sr "findings" []))
                         :metrics (get sr "metrics")}))

           (and (map? report-or-sarif) (= "2.1.0" (get report-or-sarif "version"))
                (contains? report-or-sarif "runs"))
           (sarif/parse-sarif report-or-sarif)

           (and (map? report-or-sarif) (contains? report-or-sarif "findings"))
           (result/ok {:findings (vec (get report-or-sarif "findings" []))
                       :metrics (get report-or-sarif "metrics")})

           :else
           (result/err :baseline/invalid-source
                       "Baseline source must be a stage-report or SARIF 2.1.0 document"))]
     (result/map-ok
      extracted
      (fn [{:keys [findings metrics]}]
        (let [fingerprinted (attach-fingerprints findings file-lines-fn)
              entries (->> fingerprinted
                           (map (fn [f]
                                  (let [p (normalize-posix-path (get f "path"))]
                                    (cond-> {"fingerprint" (get f "fingerprint")
                                             "rule_id" (get f "rule_id")
                                             "tool" (get f "tool")
                                             "severity" (get f "severity" "error")}
                                      (some? p) (assoc "path" p)))))
                           distinct
                           (sort-by (juxt #(get % "rule_id")
                                          #(get % "tool")
                                          #(get % "path" "")
                                          #(get % "fingerprint")))
                           vec)]
          (cond-> {"schema_version" "1.0"
                   "findings" entries}
            (and (map? metrics) (seq metrics))
            (assoc "metrics" (into (sorted-map) metrics)))))))))

(defn parse-baseline-string
  "Parse a compact `.norma/baseline.yaml`/`.json` or SARIF 2.1.0 string into a
  normalized baseline map `{\"schema_version\" \"1.0\" \"findings\" [...] \"metrics\" {...}}`."
  [raw-str path-hint]
  (let [lower (str/lower-case (str (or path-hint "")))]
    (result/let-ok
     [parsed (if (or (str/ends-with? lower ".json")
                     (str/ends-with? lower ".sarif"))
               (json/parse-string raw-str)
               (yaml/parse-string raw-str))]
     (if (and (map? parsed) (= "2.1.0" (get parsed "version")) (contains? parsed "runs"))
       (canonicalize-baseline parsed)
       (if (and (map? parsed) (sequential? (get parsed "findings")))
         (result/ok (cond-> {"schema_version" (get parsed "schema_version" "1.0")
                             "findings" (vec (get parsed "findings"))}
                      (and (map? (get parsed "metrics")) (seq (get parsed "metrics")))
                      (assoc "metrics" (into (sorted-map) (get parsed "metrics")))))
         (result/err :baseline/invalid-format
                     "Baseline file must be a compact baseline YAML/JSON or SARIF 2.1.0 document"))))))

(defn compute-metric-deltas
  "Compute deterministic sorted `metric_deltas` (`current - baseline`) for numeric metrics."
  [current-metrics baseline-metrics]
  (let [cur (or current-metrics {})
        base (or baseline-metrics {})
        all-keys (sort (distinct (concat (keys cur) (keys base))))]
    (into (sorted-map)
          (keep (fn [k]
                  (let [cv (get cur k)
                        bv (get base k)]
                    (cond
                      (and (number? cv) (number? bv))
                      [k (- cv bv)]

                      (number? cv)
                      [k cv]

                      (number? bv)
                      [k (- 0 bv)]

                      :else nil))))
          all-keys)))

(defn diff-reports
  "Compare `current-findings` and `current-metrics` against `baseline-map`.

  Options:
  - `:ratchet` — `\"none\" | \"fail_on_new\" | \"fail_on_increase\"` (default `\"none\"`)
  - `:fail-on-stale-baseline` — boolean; emit `norma.baseline.stale` error when `resolved > 0`
  - `:file-lines-fn` — optional `path -> [lines]` function for fingerprinting

  Returns `{:findings [...] :resolved N :metric_deltas {...} :baseline_summary {...}}`."
  ([current-findings current-metrics baseline-map]
   (diff-reports current-findings current-metrics baseline-map {}))
  ([current-findings current-metrics baseline-map {:keys [ratchet fail-on-stale-baseline file-lines-fn]}]
   (let [ratchet-mode (or ratchet "none")
         fingerprinted (attach-fingerprints (or current-findings []) (or file-lines-fn (constantly nil)))
         base-findings (vec (or (get baseline-map "findings") []))
         base-by-fp (into {} (map (juxt #(get % "fingerprint") identity)) base-findings)
         annotated
         (mapv (fn [f]
                 (let [fp (get f "fingerprint")
                       prev (get base-by-fp fp)
                       bstate (cond
                                (nil? prev) "new"
                                (= (get prev "severity") (get f "severity")) "unchanged"
                                :else "updated")]
                   (assoc f "baseline_state" bstate)))
               fingerprinted)
         current-fps (set (map #(get % "fingerprint") annotated))
         absent-entries (remove #(contains? current-fps (get % "fingerprint")) base-findings)
         resolved-count (count absent-entries)
         metric-deltas (compute-metric-deltas current-metrics (get baseline-map "metrics"))
         counts (reduce (fn [acc f]
                          (update acc (get f "baseline_state") (fnil inc 0)))
                        {"new" 0 "unchanged" 0 "updated" 0 "absent" resolved-count}
                        annotated)
         any-metric-increased? (boolean (some #(pos? (double %)) (vals metric-deltas)))
         findings-increased? (> (count annotated) (count base-findings))
         ratcheted
         (case ratchet-mode
           "fail_on_new"
           (mapv (fn [f]
                   (if (= "unchanged" (get f "baseline_state"))
                     (assoc f "severity" "advisory" "kind" "review")
                     f))
                 annotated)

           "fail_on_increase"
           (if (or findings-increased? any-metric-increased?)
             annotated
             (mapv (fn [f]
                     (if (contains? #{"unchanged" "updated"} (get f "baseline_state"))
                       (assoc f "severity" "advisory" "kind" "review")
                       f))
                   annotated))

           annotated)
         final-findings
         (if (and (true? fail-on-stale-baseline) (pos? resolved-count))
           (conj ratcheted
                 {"rule_id" "norma.baseline.stale"
                  "tool" "norma"
                  "severity" "error"
                  "kind" "fail"
                  "message" (str "Baseline contains " resolved-count
                                 " resolved finding(s); run `norma baseline update` to refresh")
                  "enforcement_strength" "deterministic"})
           ratcheted)]
     {:findings final-findings
      :resolved resolved-count
      :metric_deltas metric-deltas
      :baseline_summary counts})))
