(ns norma.codec.json
  "Strict JSON parser and canonical sorted-key emitter backed by Cheshire."
  (:require
   [cheshire.core :as json]
   [norma.result :as result])
  (:import
   (com.fasterxml.jackson.core JsonLocation JsonProcessingException)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:const default-max-bytes
  "Default maximum JSON input size in UTF-8 bytes (4 MiB)."
  (* 4 1024 1024))

(defn- location->span
  [^JsonLocation loc]
  (when loc
    (let [line (.getLineNr loc)
          col (.getColumnNr loc)]
      (when (and (pos? line) (pos? col))
        {:line line
         :column col}))))

(defn parse-string
  "Parse a JSON string into Clojure data inside a result envelope.

  Options:
  - `:max-bytes` maximum UTF-8 byte length (default `default-max-bytes`)
  - `:keywordize?` convert object keys to keywords when true (default `false`)"
  ([s]
   (parse-string s {}))
  ([s {:keys [max-bytes keywordize?] :or {max-bytes default-max-bytes keywordize? false}}]
   (cond
     (not (string? s))
     (result/err :json/invalid-input "JSON input must be a string")

     (> (alength (.getBytes ^String s StandardCharsets/UTF_8)) (long max-bytes))
     (result/err :json/input-too-large
                 (str "JSON input exceeds maximum size of " max-bytes " bytes"))

     :else
     (try
       (let [parsed (json/parse-string s (boolean keywordize?))]
         (result/ok parsed))
       (catch JsonProcessingException e
         (result/err :json/parse-error
                     (or (.getOriginalMessage e) (.getMessage e) "JSON parse error")
                     []
                     (location->span (.getLocation e))))))))

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (if-let [ns-part (namespace k)]
                   (str ns-part "/" (name k))
                   (name k))
    :else (str k)))

(defn- canonicalize
  "Purely canonicalize Clojure data for sorted-key JSON emission, returning `[value errors]`."
  [x path]
  (cond
    (nil? x) [nil []]

    (map? x)
    (reduce-kv
     (fn [[acc errs] k v]
       (let [ks (key->str k)
             [v' v-errs] (canonicalize v (conj path ks))]
         [(assoc acc ks v') (into errs v-errs)]))
     [(sorted-map) []]
     x)

    (sequential? x)
    (reduce
     (fn [[acc errs] [idx elem]]
       (let [[v' v-errs] (canonicalize elem (conj path idx))]
         [(conj acc v') (into errs v-errs)]))
     [[] []]
     (map-indexed vector x))

    (set? x)
    (reduce
     (fn [[acc errs] [idx elem]]
       (let [[v' v-errs] (canonicalize elem (conj path idx))]
         [(conj acc v') (into errs v-errs)]))
     [[] []]
     (map-indexed vector (sort-by str compare x)))

    (keyword? x)
    [(key->str x) []]

    (or (instance? Double x) (instance? Float x))
    (let [d (double x)]
      (if (or (Double/isNaN d) (Double/isInfinite d))
        [nil [(result/error :json/non-finite-float
                            (str "Non-finite float value cannot be emitted as JSON: " d)
                            path)]]
        [d []]))

    :else [x []]))

(defn emit-string
  "Emit Clojure data as canonical sorted-key JSON with a trailing newline.

  Options:
  - `:pretty?` pretty-print with 2-space indentation when true (default `true`)"
  ([data]
   (emit-string data {}))
  ([data {:keys [pretty?] :or {pretty? true}}]
   (let [[canonical errs] (canonicalize data [])]
     (if (seq errs)
       (result/errors errs)
       (try
         (result/ok (str (json/generate-string canonical {:pretty (boolean pretty?)}) "\n"))
         (catch Exception e
           (result/err :json/emit-error (or (.getMessage e) "JSON emit error"))))))))
