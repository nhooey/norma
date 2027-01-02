(ns norma.suppress
  "Pure scoped exception overlay, deterministic `--as-of` expiry evaluation,
  stale-suppression auditing, broad-vs-scoped classification, and opt-in
  line-leading inline directive extraction.

  Never reads the ambient wall clock and never performs I/O."
  (:require
   [clojure.string :as str]
   [norma.baseline :as baseline]
   [norma.schema :as schema])
  (:import
   (java.nio.file FileSystems Path Paths)
   (java.time Instant LocalDate ZoneOffset)
   (java.time.format DateTimeParseException)))

(set! *warn-on-reflection* true)

(def ^:private universal-globs
  #{"*" "**" "**/*" "./**/*" "./*"})

;; ---------------------------------------------------------------------------
;; Pure ISO-8601 date/instant parsing & expiry evaluation (zero clock reads)
;; ---------------------------------------------------------------------------

(defn parse-iso-instant
  "Parse an ISO-8601 date (`YYYY-MM-DD`, interpreted as `23:59:59Z` for expiry
  or `00:00:00Z` when `start-of-day?` is true) or instant (`YYYY-MM-DDTHH:MM:SSZ`)
  into a `java.time.Instant`, or return nil when invalid."
  ([s]
   (parse-iso-instant s false))
  ([s start-of-day?]
   (when (and (string? s) (not (str/blank? s)))
     (let [trimmed (str/trim s)]
       (try
         (Instant/parse trimmed)
         (catch DateTimeParseException _
           (try
             (let [ld (LocalDate/parse trimmed)]
               (if start-of-day?
                 (.toInstant (.atStartOfDay ld ZoneOffset/UTC))
                 (.toInstant (.atTime ld 23 59 59) ZoneOffset/UTC)))
             (catch DateTimeParseException _
               nil))))))))

(defn valid-iso-timestamp?
  "Return true when `s` is a valid ISO-8601 date (`YYYY-MM-DD`) or instant."
  [s]
  (some? (parse-iso-instant s)))

(defn exception-expired?
  "Return true when `exc` has an `expires_at` strictly before `as-of`.

  When `as-of` is nil, returns false without reading the ambient wall clock
  (preserving hermetic determinism for `nix-check` and `norma check`)."
  [exc as-of]
  (let [exp (get exc "expires_at")]
    (if (or (nil? exp) (nil? as-of))
      false
      (let [exp-inst (parse-iso-instant exp false)
            as-of-inst (parse-iso-instant as-of true)]
        (if (and exp-inst as-of-inst)
          (.isAfter ^Instant as-of-inst ^Instant exp-inst)
          false)))))

;; ---------------------------------------------------------------------------
;; Broad vs. scoped exception classification
;; ---------------------------------------------------------------------------

(defn broad-exception?
  "Return true when `exc` is broad (`scope: repo`, omitted `paths` without
  `fingerprint`, or universal globs `*`, `**`, `**/*`)."
  [exc]
  (let [scope (get exc "scope")
        paths (get exc "paths")
        fp (get exc "fingerprint")]
    (cond
      (= scope "repo") true
      (and (string? fp) (not (str/blank? fp))) false
      (empty? paths) true
      (some #(contains? universal-globs (str/trim (str %))) paths) true
      :else false)))

(defn scoped-exception?
  "Return true when `exc` is narrowed to literal paths, subtrees, or a fingerprint."
  [exc]
  (not (broad-exception? exc)))

;; ---------------------------------------------------------------------------
;; Pure glob & finding matching
;; ---------------------------------------------------------------------------

(defn- glob-matches?
  [^String pattern ^String file-path]
  (let [norm-path (or (baseline/normalize-posix-path file-path) "")
        norm-pat (str/replace (or pattern "") "\\" "/")
        fs-default (FileSystems/getDefault)
        ^Path p (Paths/get norm-path (into-array String []))]
    (or (= norm-pat norm-path)
        (.matches (.getPathMatcher fs-default (str "glob:" norm-pat)) p)
        (when (str/starts-with? norm-pat "**/")
          (.matches (.getPathMatcher fs-default (str "glob:" (subs norm-pat 3))) p)))))

(defn- exception-specificity
  [exc]
  (cond
    (and (string? (get exc "fingerprint")) (not (str/blank? (get exc "fingerprint")))) 0
    (and (seq (get exc "paths")) (map? (get exc "lines"))) 1
    (seq (get exc "paths")) 2
    :else 3))

(defn exception-matches-finding?
  "Return true when active exception `exc` matches `finding`."
  [exc finding]
  (let [rule-ok? (= (get exc "rule_id") (get finding "rule_id"))
        exc-fp (get exc "fingerprint")
        fp-ok? (if (and (string? exc-fp) (not (str/blank? exc-fp)))
                 (or (= exc-fp (get finding "fingerprint"))
                     (boolean (some #(= exc-fp %) (vals (get finding "partial_fingerprints" {})))))
                 true)
        exc-paths (get exc "paths")
        f-path (get finding "path")
        path-ok? (if (seq exc-paths)
                   (and (string? f-path)
                        (boolean (some #(glob-matches? % f-path) exc-paths)))
                   true)
        exc-lines (get exc "lines")
        f-line (get finding "line")
        line-ok? (if (map? exc-lines)
                   (and (integer? f-line)
                        (>= (long f-line) (long (get exc-lines "start" 1)))
                        (<= (long f-line) (long (get exc-lines "end" Long/MAX_VALUE))))
                   true)]
    (and rule-ok? fp-ok? path-ok? line-ok?)))

(defn- mode->severity-and-kind
  [mode]
  (case (schema/canonicalize-enforcement-mode mode)
    "block" ["error" "fail"]
    "remind" ["warning" "fail"]
    "review" ["advisory" "review"]
    nil))

(defn- exception-applies-to-scanned-files?
  [exc scanned-files]
  (let [exc-paths (get exc "paths")]
    (if (or (empty? scanned-files) (empty? exc-paths))
      true
      (boolean
       (some (fn [sf]
               (some #(glob-matches? % sf) exc-paths))
             scanned-files)))))

;; ---------------------------------------------------------------------------
;; Pure overlay application (`apply-exceptions`)
;; ---------------------------------------------------------------------------

(defn apply-exceptions
  "Apply scoped `exceptions` onto `findings` deterministically.

  Options:
  - `:as-of` — explicit ISO-8601 date/instant string (nil skips expiry checks without reading clock)
  - `:scanned-files` — optional seq of scanned relative file paths (prevents false stale reports on unscanned files)
  - `:expired-exception-mode` — canonical/legacy mode for `norma.exception.expired` (default `\"block\"`)
  - `:stale-suppression-mode` — canonical/legacy mode for `norma.suppression.stale` (default `\"remind\"`)

  Returns `{:findings [...] :suppressed-count N :expired-exceptions [...] :stale-exceptions [...]}`."
  ([findings exceptions]
   (apply-exceptions findings exceptions {}))
  ([findings exceptions {:keys [as-of scanned-files expired-exception-mode stale-suppression-mode]}]
   (let [excs (vec (or exceptions []))
         exp-mode (or expired-exception-mode "block")
         stale-mode (or stale-suppression-mode "remind")
         expired (vec (filter #(exception-expired? % as-of) excs))
         active (->> (remove #(exception-expired? % as-of) excs)
                     (sort-by exception-specificity)
                     vec)
         matched-exc-ids (atom #{})
         processed
         (mapv (fn [f]
                 (if-let [exc (first (filter #(exception-matches-finding? % f) active))]
                   (let [exc-key (or (get exc "id") exc)
                         _ (swap! matched-exc-ids conj exc-key)
                         action (get exc "action" "suppress")]
                     (if (= action "relax")
                       (let [tmode (schema/canonicalize-enforcement-mode (or (get exc "target_mode") "review"))
                             [new-sev new-kind] (or (mode->severity-and-kind tmode) ["advisory" "review"])]
                         (assoc f
                                "relaxed_from" (get f "severity" "error")
                                "severity" new-sev
                                "kind" new-kind))
                       (let [supp (cond-> {"kind" "external"
                                           "status" "accepted"
                                           "justification" (get exc "reason" "Policy exception")}
                                    (string? (get exc "id"))
                                    (assoc "exception_id" (get exc "id")))]
                         (assoc f "suppression" supp))))
                   f))
               (or findings []))
         suppressed-count (count (filter #(some? (get % "suppression")) processed))
         expired-findings
         (if-let [[sev kind] (mode->severity-and-kind exp-mode)]
           (mapv (fn [exc]
                   {"rule_id" "norma.exception.expired"
                    "tool" "norma"
                    "severity" sev
                    "kind" kind
                    "message" (str "Exception"
                                   (when-let [eid (get exc "id")] (str " '" eid "'"))
                                   " for rule '" (get exc "rule_id")
                                   "' expired on " (get exc "expires_at")
                                   " (as-of " as-of ")")
                    "enforcement_strength" "deterministic"})
                 expired)
           [])
         stale-excs
         (vec (filter (fn [exc]
                        (and (scoped-exception? exc)
                             (not (contains? @matched-exc-ids (or (get exc "id") exc)))
                             (exception-applies-to-scanned-files? exc scanned-files)))
                      active))
         stale-findings
         (if-let [[sev kind] (mode->severity-and-kind stale-mode)]
           (mapv (fn [exc]
                   {"rule_id" "norma.suppression.stale"
                    "tool" "norma"
                    "severity" sev
                    "kind" kind
                    "message" (str "Scoped exception"
                                   (when-let [eid (get exc "id")] (str " '" eid "'"))
                                   " for rule '" (get exc "rule_id")
                                   "' matched zero findings")
                    "enforcement_strength" "deterministic"})
                 stale-excs)
           [])]
     {:findings (vec (concat processed expired-findings stale-findings))
      :suppressed-count suppressed-count
      :expired-exceptions expired
      :stale-exceptions stale-excs})))

;; ---------------------------------------------------------------------------
;; Opt-in line-leading inline directive scanner (~80 LOC)
;; ---------------------------------------------------------------------------

(def ^:private directive-regex
  #"^\s*(?:#|//|--|;|<!--|/\*)\s*norma:(relax|region-start|region-end)\s+(\S+)(.*)$")

(def ^:private reason-regex
  #"reason=\"([^\"]+)\"")

(defn extract-directives
  "Pure line-leading comment scanner for opt-in `norma:relax` / `norma:region-*` directives.

  Enforces mandatory `reason=\"...\"`, rejects wildcard rule IDs (`*`), rejects
  unclosed `region-start` blocks, and emits `norma.directive.forbidden` findings
  for rules not present in `allowed-rule-ids`.
  Returns `{:directives [...] :findings [...]}`."
  ([file-path content]
   (extract-directives file-path content #{}))
  ([file-path content allowed-rule-ids]
   (let [allowed (set (or allowed-rule-ids #{}))
         lines (vec (str/split-lines (or content "")))]
     (loop [idx 0
            open-regions {}
            directives []
            findings []]
       (if (= idx (count lines))
         (let [unclosed-findings
               (mapv (fn [[rule-id {:keys [start-line]}]]
                       {"rule_id" "norma.directive.unclosed"
                        "tool" "norma"
                        "severity" "error"
                        "kind" "fail"
                        "path" file-path
                        "line" start-line
                        "message" (str "Unclosed norma:region-start directive for rule '" rule-id "'")
                        "enforcement_strength" "deterministic"})
                     (sort-by key open-regions))]
           {:directives directives
            :findings (into findings unclosed-findings)})
         (let [line-num (inc idx)
               line-text (nth lines idx)]
           (if-let [[_ kind rule-id rest-str] (re-matches directive-regex line-text)]
             (let [reason (second (re-find reason-regex (or rest-str "")))]
               (cond
                 (str/includes? rule-id "*")
                 (recur (inc idx) open-regions directives
                        (conj findings {"rule_id" "norma.directive.forbidden"
                                        "tool" "norma"
                                        "severity" "error"
                                        "kind" "fail"
                                        "path" file-path
                                        "line" line-num
                                        "message" (str "Wildcard rule_id '" rule-id "' is forbidden in inline norma directives")
                                        "enforcement_strength" "deterministic"}))

                 (and (not= kind "region-end") (not (contains? allowed rule-id)))
                 (recur (inc idx) open-regions directives
                        (conj findings {"rule_id" "norma.directive.forbidden"
                                        "tool" "norma"
                                        "severity" "error"
                                        "kind" "fail"
                                        "path" file-path
                                        "line" line-num
                                        "message" (str "Inline directive forbidden for rule '" rule-id
                                                       "' (allow_inline_directives is false)")
                                        "enforcement_strength" "deterministic"}))

                 (and (not= kind "region-end") (str/blank? reason))
                 (recur (inc idx) open-regions directives
                        (conj findings {"rule_id" "norma.directive.missing-reason"
                                        "tool" "norma"
                                        "severity" "error"
                                        "kind" "fail"
                                        "path" file-path
                                        "line" line-num
                                        "message" (str "Inline norma:" kind " for rule '" rule-id
                                                       "' requires mandatory reason=\"...\"")
                                        "enforcement_strength" "deterministic"}))

                 (= kind "relax")
                 (recur (inc idx) open-regions
                        (conj directives {:kind :relax
                                          :rule_id rule-id
                                          :path file-path
                                          :start-line line-num
                                          :end-line (inc line-num)
                                          :reason reason})
                        findings)

                 (= kind "region-start")
                 (recur (inc idx)
                        (assoc open-regions rule-id {:start-line line-num :reason reason})
                        directives
                        findings)

                 (= kind "region-end")
                 (if-let [{:keys [start-line reason]} (get open-regions rule-id)]
                   (recur (inc idx)
                          (dissoc open-regions rule-id)
                          (conj directives {:kind :region
                                            :rule_id rule-id
                                            :path file-path
                                            :start-line start-line
                                            :end-line line-num
                                            :reason reason})
                          findings)
                   (recur (inc idx) open-regions directives findings))

                 :else
                 (recur (inc idx) open-regions directives findings)))
             (recur (inc idx) open-regions directives findings))))))))
