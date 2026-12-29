(ns norma.codec.yaml
  "Strict YAML 1.2 Core Schema parser and canonical block emitter.

  Uses `org.snakeyaml/snakeyaml-engine` with `CoreSchema` in a single parse pass
  (`Parse` -> pure event validation -> `Composer` -> `StandardConstructor`) so
  `on`/`off`/`yes`/`no` and ISO-8601 values stay strings while duplicate keys,
  anchors, aliases, merge keys, non-finite floats, multi-document streams, and
  oversized inputs are rejected with exact spans."
  (:require
   [clojure.string :as str]
   [norma.result :as result])
  (:import
   (java.nio.charset StandardCharsets)
   (java.util ArrayList LinkedHashMap List Map Optional)
   (org.snakeyaml.engine.v2.api Dump DumpSettings LoadSettings)
   (org.snakeyaml.engine.v2.api.lowlevel Parse)
   (org.snakeyaml.engine.v2.common Anchor FlowStyle)
   (org.snakeyaml.engine.v2.composer Composer)
   (org.snakeyaml.engine.v2.constructor StandardConstructor)
   (org.snakeyaml.engine.v2.events AliasEvent DocumentStartEvent Event
                                   MappingEndEvent MappingStartEvent NodeEvent
                                   ScalarEvent SequenceEndEvent SequenceStartEvent)
   (org.snakeyaml.engine.v2.exceptions Mark MarkedYamlEngineException YamlEngineException)
   (org.snakeyaml.engine.v2.nodes Node)
   (org.snakeyaml.engine.v2.parser Parser)
   (org.snakeyaml.engine.v2.schema CoreSchema)))

(set! *warn-on-reflection* true)

(def ^:const default-max-bytes
  "Default maximum YAML input size in UTF-8 bytes (1 MiB)."
  (* 1024 1024))

(defn- mark->span
  [^Optional opt-mark]
  (when (and opt-mark (.isPresent opt-mark))
    (let [^Mark m (.get opt-mark)]
      {:line (inc (.getLine m))
       :column (inc (.getColumn m))})))

(defn- load-settings
  ^LoadSettings [max-bytes]
  (-> (LoadSettings/builder)
      (.setSchema (CoreSchema.))
      (.setAllowDuplicateKeys false)
      (.setAllowNonScalarKeys false)
      (.setAllowRecursiveKeys false)
      (.setMaxAliasesForCollections 0)
      (.setUseMarks true)
      (.setCodePointLimit (int max-bytes))
      (.build)))

(defn- dump-settings
  ^DumpSettings []
  (-> (DumpSettings/builder)
      (.setSchema (CoreSchema.))
      (.setDefaultFlowStyle FlowStyle/BLOCK)
      (.setIndent 2)
      (.setBestLineBreak "\n")
      (.setSplitLines false)
      (.setUseUnicodeEncoding true)
      (.build)))

(defn- flip-map-state
  [stack]
  (case (peek stack)
    :map-key (conj (pop stack) :map-val)
    :map-val (conj (pop stack) :map-key)
    stack))

(defn- validate-events
  "Purely validate an already-parsed sequence of SnakeYAML `Event`s for forbidden
  multi-document streams, anchors, aliases, and `<<` merge keys."
  [events]
  (let [{:keys [errors]}
        (reduce
         (fn [{:keys [stack docs] :as acc} ^Event ev]
           (let [span (mark->span (.getStartMark ev))]
             (cond
               (instance? DocumentStartEvent ev)
               (let [docs' (inc docs)]
                 (cond-> (assoc acc :docs docs')
                   (> docs' 1)
                   (update :errors conj
                           (result/error :yaml/multi-document-forbidden
                                         "Multi-document YAML streams are not allowed"
                                         []
                                         span))))

               (instance? AliasEvent ev)
               (-> acc
                   (update :stack flip-map-state)
                   (update :errors conj
                           (result/error :yaml/alias-forbidden
                                         (str "YAML alias '*"
                                              (.getValue (.getAlias ^AliasEvent ev))
                                              "' is not allowed")
                                         []
                                         span)))

               (instance? MappingStartEvent ev)
               (let [anchor (.getAnchor ^NodeEvent ev)]
                 (cond-> (update acc :stack conj :map-key)
                   (.isPresent anchor)
                   (update :errors conj
                           (result/error :yaml/anchor-forbidden
                                         (str "YAML anchor '&"
                                              (.getValue ^Anchor (.get anchor))
                                              "' is not allowed")
                                         []
                                         span))))

               (instance? SequenceStartEvent ev)
               (let [anchor (.getAnchor ^NodeEvent ev)]
                 (cond-> (update acc :stack conj :seq)
                   (.isPresent anchor)
                   (update :errors conj
                           (result/error :yaml/anchor-forbidden
                                         (str "YAML anchor '&"
                                              (.getValue ^Anchor (.get anchor))
                                              "' is not allowed")
                                         []
                                         span))))

               (or (instance? MappingEndEvent ev)
                   (instance? SequenceEndEvent ev))
               (update acc :stack (fn [st]
                                    (if (seq st)
                                      (flip-map-state (pop st))
                                      st)))

               (instance? ScalarEvent ev)
               (let [^ScalarEvent sev ev
                     anchor (.getAnchor sev)
                     tag (.orElse (.getTag sev) nil)
                     is-key? (= :map-key (peek stack))
                     is-merge? (and is-key?
                                    (or (= "tag:yaml.org,2002:merge" tag)
                                        (and (.isPlain sev)
                                             (= "<<" (.getValue sev)))))]
                 (cond-> (update acc :stack flip-map-state)
                   (.isPresent anchor)
                   (update :errors conj
                           (result/error :yaml/anchor-forbidden
                                         (str "YAML anchor '&"
                                              (.getValue ^Anchor (.get anchor))
                                              "' is not allowed")
                                         []
                                         span))

                   is-merge?
                   (update :errors conj
                           (result/error :yaml/merge-key-forbidden
                                         "YAML merge key '<<' is not allowed"
                                         []
                                         span))))

               :else acc)))
         {:stack [] :docs 0 :errors []}
         events)]
    (if (seq errors)
      (result/errors errors)
      (result/ok events))))

(defn- events->parser
  "Adapt a pre-parsed vector of `Event` objects to SnakeYAML's `Parser` interface
  so `Composer` consumes them directly without re-lexing or re-parsing the input."
  ^Parser [events]
  (let [n (count events)
        idx (volatile! 0)]
    (reify Parser
      (hasNext [_] (< (long @idx) n))
      (peekEvent [_]
        (let [i (long @idx)]
          (when (< i n)
            (nth events i))))
      (checkEvent [_ choice]
        (let [i (long @idx)]
          (if (< i n)
            (= choice (.getEventId ^Event (nth events i)))
            false)))
      (next [_]
        (let [i (long @idx)]
          (vswap! idx inc)
          (nth events i))))))

(defn- java->clj
  "Purely convert a SnakeYAML-constructed Java value into Clojure data, returning `[value errors]`."
  [x path keywordize?]
  (cond
    (nil? x) [nil []]

    (instance? Map x)
    (reduce-kv
     (fn [[m errs] k v]
       (let [k' (cond
                  (and keywordize? (string? k)) (keyword k)
                  (instance? Integer k) (long ^Integer k)
                  :else k)
             seg (if (keyword? k') (name k') (str k'))
             [v' v-errs] (java->clj v (conj path seg) keywordize?)]
         [(assoc m k' v') (into errs v-errs)]))
     [{} []]
     x)

    (instance? List x)
    (reduce
     (fn [[acc errs] [idx elem]]
       (let [[v' v-errs] (java->clj elem (conj path idx) keywordize?)]
         [(conj acc v') (into errs v-errs)]))
     [[] []]
     (map-indexed vector x))

    (instance? Integer x)
    [(long ^Integer x) []]

    (or (instance? Double x) (instance? Float x))
    (let [d (double x)]
      (if (or (Double/isNaN d) (Double/isInfinite d))
        [nil [(result/error :yaml/non-finite-float
                            (str "Non-finite float value is not allowed: " d)
                            path)]]
        [d []]))

    :else [x []]))

(defn- classify-yaml-exception
  [^Throwable e]
  (let [msg (or (.getMessage e) "YAML parse error")
        span (when (instance? MarkedYamlEngineException e)
               (let [^MarkedYamlEngineException me e]
                 (or (mark->span (.getProblemMark me))
                     (mark->span (.getContextMark me)))))
        code (if (str/includes? (str/lower-case msg) "duplicate key")
               :yaml/duplicate-key
               :yaml/parse-error)]
    (result/err code msg [] span)))

(defn parse-string
  "Parse a YAML 1.2 Core Schema string into Clojure data inside a result envelope.

  Options:
  - `:max-bytes` maximum UTF-8 byte length (default `default-max-bytes`)
  - `:keywordize?` convert string map keys to keywords when true (default `false`)"
  ([s]
   (parse-string s {}))
  ([s {:keys [max-bytes keywordize?] :or {max-bytes default-max-bytes keywordize? false}}]
   (cond
     (not (string? s))
     (result/err :yaml/invalid-input "YAML input must be a string")

     (> (alength (.getBytes ^String s StandardCharsets/UTF_8)) (long max-bytes))
     (result/err :yaml/input-too-large
                 (str "YAML input exceeds maximum size of " max-bytes " bytes"))

     :else
     (let [settings (load-settings max-bytes)]
       (try
         (let [events (vec (.parseString (Parse. settings) ^String s))]
           (result/let-ok [_ (validate-events events)]
                          (let [composer (Composer. settings (events->parser events))
                                ^Optional root-opt (.getSingleNode composer)]
                            (if-not (.isPresent root-opt)
                              (result/ok nil)
                              (let [ctor (StandardConstructor. settings)
                                    raw (.constructSingleDocument ctor (Optional/of ^Node (.get root-opt)))
                                    [value val-errs] (java->clj raw [] keywordize?)]
                                (if (seq val-errs)
                                  (result/errors val-errs)
                                  (result/ok value)))))))
         (catch MarkedYamlEngineException e
           (classify-yaml-exception e))
         (catch YamlEngineException e
           (classify-yaml-exception e)))))))

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (if-let [ns-part (namespace k)]
                   (str ns-part "/" (name k))
                   (name k))
    :else (str k)))

(defn- clj->java-canonical
  "Purely convert Clojure data into sorted Java collections for SnakeYAML dumping,
  returning `[java-val errors]`."
  [x path]
  (cond
    (nil? x) [nil []]

    (map? x)
    (let [entries (sort-by (comp key->str key) compare x)
          ^LinkedHashMap m (LinkedHashMap. (count entries))
          errs (reduce
                (fn [acc [k v]]
                  (let [ks (key->str k)
                        [v' v-errs] (clj->java-canonical v (conj path ks))]
                    (.put m ks v')
                    (into acc v-errs)))
                []
                entries)]
      [m errs])

    (or (sequential? x) (set? x))
    (let [xs (if (set? x) (sort-by str compare x) x)
          ^ArrayList l (ArrayList. (count xs))
          errs (reduce
                (fn [acc [idx elem]]
                  (let [[v' v-errs] (clj->java-canonical elem (conj path idx))]
                    (.add l v')
                    (into acc v-errs)))
                []
                (map-indexed vector xs))]
      [l errs])

    (keyword? x)
    [(key->str x) []]

    (or (instance? Double x) (instance? Float x))
    (let [d (double x)]
      (if (or (Double/isNaN d) (Double/isInfinite d))
        [nil [(result/error :yaml/non-finite-float
                            (str "Non-finite float value cannot be emitted: " d)
                            path)]]
        [d []]))

    :else [x []]))

(defn emit-string
  "Emit Clojure data as canonical sorted-key block YAML 1.2 Core Schema with a trailing newline."
  [data]
  (let [[canonical errs] (clj->java-canonical data [])]
    (if (seq errs)
      (result/errors errs)
      (try
        (let [dumper (Dump. (dump-settings))
              ^String raw (.dumpToString dumper canonical)
              out (if (str/ends-with? raw "\n") raw (str raw "\n"))]
          (result/ok out))
        (catch YamlEngineException e
          (result/err :yaml/emit-error (or (.getMessage e) "YAML emit error")))))))
