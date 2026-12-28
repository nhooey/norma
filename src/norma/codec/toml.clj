(ns norma.codec.toml
  "Strict TOML 1.0 parser via `org.tomlj/tomlj` paired with a bounded canonical
  `[section]` TOML 1.0 emitter verified on every emission by `tomlj` round-trip."
  (:require
   [clojure.string :as str]
   [norma.result :as result])
  (:import
   (java.nio.charset StandardCharsets)
   (java.time LocalDate LocalDateTime LocalTime OffsetDateTime)
   (java.util Collections)
   (org.tomlj Toml TomlArray TomlParseError TomlParseResult TomlPosition TomlTable)))

(set! *warn-on-reflection* true)

(def ^:const default-max-bytes
  "Default maximum TOML input size in UTF-8 bytes (1 MiB)."
  (* 1024 1024))

(defn- pos->span
  [^TomlPosition pos]
  (when pos
    {:line (.line pos)
     :column (.column pos)}))

(defn- toml-val->clj
  [v path keywordize? errs-atom]
  (cond
    (instance? TomlTable v)
    (let [^TomlTable tbl v]
      (reduce
       (fn [acc ^String k]
         (let [k' (if keywordize? (keyword k) k)
               elem (.get tbl (Collections/singletonList k))]
           (assoc acc k' (toml-val->clj elem (conj path k) keywordize? errs-atom))))
       {}
       (sort (.keySet tbl))))

    (instance? TomlArray v)
    (let [^TomlArray arr v
          n (.size arr)]
      (mapv (fn [i]
              (toml-val->clj (.get arr (int i)) (conj path i) keywordize? errs-atom))
            (range n)))

    (or (instance? Double v) (instance? Float v))
    (let [d (double v)]
      (if (or (Double/isNaN d) (Double/isInfinite d))
        (do
          (swap! errs-atom conj
                 (result/error :toml/non-finite-float
                               (str "Non-finite float value is not allowed: " d)
                               path))
          nil)
        d))

    (or (instance? OffsetDateTime v)
        (instance? LocalDateTime v)
        (instance? LocalDate v)
        (instance? LocalTime v))
    (str v)

    :else v))

(defn parse-string
  "Parse and validate a TOML 1.0 string via `org.tomlj/tomlj`.

  Options:
  - `:max-bytes` maximum UTF-8 byte length (default `default-max-bytes`)
  - `:keywordize?` convert table keys to keywords when true (default `false`)"
  ([s]
   (parse-string s {}))
  ([s {:keys [max-bytes keywordize?] :or {max-bytes default-max-bytes keywordize? false}}]
   (cond
     (not (string? s))
     (result/err :toml/invalid-input "TOML input must be a string")

     (> (alength (.getBytes ^String s StandardCharsets/UTF_8)) (long max-bytes))
     (result/err :toml/input-too-large
                 (str "TOML input exceeds maximum size of " max-bytes " bytes"))

     :else
     (let [^TomlParseResult parsed (Toml/parse ^String s)]
       (if (.hasErrors parsed)
         (result/errors
          (mapv (fn [^TomlParseError e]
                  (result/error :toml/parse-error
                                (.getMessage e)
                                []
                                (pos->span (.position e))))
                (.errors parsed)))
         (let [errs (atom [])
               value (toml-val->clj parsed [] keywordize? errs)]
           (if (seq @errs)
             (result/errors @errs)
             (result/ok value))))))))

;; ---------------------------------------------------------------------------
;; Bounded canonical [section] TOML 1.0 emitter
;; ---------------------------------------------------------------------------

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (if-let [ns-part (namespace k)]
                   (str ns-part "/" (name k))
                   (name k))
    :else (str k)))

(defn- escape-basic-string
  ^String [^String s]
  (let [sb (StringBuilder. (+ 2 (.length s)))]
    (.append sb \")
    (dotimes [i (.length s)]
      (let [ch (.charAt s i)
            code (int ch)]
        (case ch
          \\ (.append sb "\\\\")
          \" (.append sb "\\\"")
          \backspace (.append sb "\\b")
          \tab (.append sb "\\t")
          \newline (.append sb "\\n")
          \formfeed (.append sb "\\f")
          \return (.append sb "\\r")
          (if (or (< code 0x20) (= code 0x7f))
            (.append sb (format "\\u%04X" code))
            (.append sb ch)))))
    (.append sb \")
    (.toString sb)))

(defn- format-key
  ^String [^String k]
  (if (re-matches #"[A-Za-z0-9_-]+" k)
    k
    (escape-basic-string k)))

(declare format-inline-value)

(defn- format-inline-table
  [m path errs-atom]
  (let [entries (sort-by (comp key->str key) compare m)
        parts (mapv (fn [[k v]]
                      (let [ks (key->str k)]
                        (str (format-key ks) " = " (format-inline-value v (conj path ks) errs-atom))))
                    entries)]
    (str "{" (str/join ", " parts) "}")))

(defn- format-inline-value
  [v path errs-atom]
  (cond
    (nil? v)
    (do (swap! errs-atom conj (result/error :toml/nil-not-supported "TOML does not support null values" path))
        "")

    (string? v)
    (escape-basic-string v)

    (keyword? v)
    (escape-basic-string (key->str v))

    (boolean? v)
    (if v "true" "false")

    (integer? v)
    (str v)

    (or (instance? Double v) (instance? Float v))
    (let [d (double v)]
      (if (or (Double/isNaN d) (Double/isInfinite d))
        (do (swap! errs-atom conj
                   (result/error :toml/non-finite-float
                                 (str "Non-finite float value cannot be emitted as TOML: " d)
                                 path))
            "")
        (str d)))

    (or (sequential? v) (set? v))
    (let [xs (if (set? v) (sort-by str compare v) v)]
      (str "["
           (str/join ", "
                     (map-indexed
                      (fn [idx elem]
                        (format-inline-value elem (conj path idx) errs-atom))
                      xs))
           "]"))

    (map? v)
    (format-inline-table v path errs-atom)

    :else
    (do (swap! errs-atom conj
               (result/error :toml/unsupported-type
                             (str "Unsupported TOML value type: " (type v))
                             path))
        "")))

(defn- emit-table-blocks
  [m path errs-atom]
  (let [entries (sort-by (comp key->str key) compare m)
        direct (remove (comp map? val) entries)
        subtables (filter (comp map? val) entries)
        own-lines (cond-> []
                    (and (seq path) (or (seq direct) (empty? subtables)))
                    (conj (str "[" (str/join "." (map format-key path)) "]"))

                    (seq direct)
                    (into (map (fn [[k v]]
                                 (let [ks (key->str k)]
                                   (str (format-key ks) " = "
                                        (format-inline-value v (conj path ks) errs-atom))))
                               direct)))
        child-blocks (mapcat (fn [[k v]]
                               (emit-table-blocks v (conj path (key->str k)) errs-atom))
                             subtables)]
    (cond-> []
      (seq own-lines) (conj (str/join "\n" own-lines))
      (seq child-blocks) (into child-blocks))))

(defn emit-string
  "Emit a Clojure map as canonical `[section]` TOML 1.0 with a trailing newline.

  Every emitted document is verified by round-tripping through `org.tomlj/tomlj`."
  [data]
  (if-not (map? data)
    (result/err :toml/root-must-be-map "TOML root document must be a map")
    (let [errs (atom [])
          blocks (emit-table-blocks data [] errs)]
      (if (seq @errs)
        (result/errors @errs)
        (let [out (if (seq blocks)
                    (str (str/join "\n\n" blocks) "\n")
                    "\n")
              verified (parse-string out)]
          (if (result/ok? verified)
            (result/ok out)
            (result/err :toml/emit-roundtrip-failed
                        (str "Emitted TOML failed tomlj round-trip validation: "
                             (str/join "; " (map :message (:errors verified)))))))))))
