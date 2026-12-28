(ns norma.codec.edn
  "Strict EDN parser and canonical sorted-key emitter using `clojure.edn` and `clojure.pprint`."
  (:require
   [clojure.edn :as edn]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [norma.result :as result])
  (:import
   (java.io PushbackReader StringReader)
   (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:const default-max-bytes
  "Default maximum EDN input size in UTF-8 bytes (4 MiB)."
  (* 4 1024 1024))

(defn parse-string
  "Parse a single EDN value from `s` into a result envelope.

  Rejects empty input, trailing unread forms, and malformed EDN."
  ([s]
   (parse-string s {}))
  ([s {:keys [max-bytes readers] :or {max-bytes default-max-bytes}}]
   (cond
     (not (string? s))
     (result/err :edn/invalid-input "EDN input must be a string")

     (> (alength (.getBytes ^String s StandardCharsets/UTF_8)) (long max-bytes))
     (result/err :edn/input-too-large
                 (str "EDN input exceeds maximum size of " max-bytes " bytes"))

     :else
     (try
       (let [opts (cond-> {:eof ::eof}
                    readers (assoc :readers readers))
             rdr (PushbackReader. (StringReader. ^String s))
             val (edn/read opts rdr)]
         (if (identical? val ::eof)
           (result/err :edn/empty-input "EDN input is empty")
           (let [trailing (edn/read opts rdr)]
             (if (identical? trailing ::eof)
               (result/ok val)
               (result/err :edn/trailing-data "EDN input contains more than one top-level form")))))
       (catch Exception e
         (result/err :edn/parse-error (or (.getMessage e) "EDN parse error")))))))

(defn- type-rank
  [x]
  (cond
    (nil? x) 0
    (boolean? x) 1
    (number? x) 2
    (string? x) 3
    (keyword? x) 4
    (symbol? x) 5
    :else 6))

(defn- canonical-compare
  [a b]
  (let [ra (type-rank a)
        rb (type-rank b)]
    (if (not= ra rb)
      (compare ra rb)
      (if (< ra 6)
        (compare a b)
        (compare (pr-str a) (pr-str b))))))

(defn- canonicalize
  [x]
  (cond
    (map? x)
    (reduce-kv
     (fn [acc k v]
       (assoc acc (canonicalize k) (canonicalize v)))
     (sorted-map-by canonical-compare)
     x)

    (set? x)
    (into (sorted-set-by canonical-compare) (map canonicalize) x)

    (vector? x)
    (mapv canonicalize x)

    (seq? x)
    (apply list (map canonicalize x))

    :else x))

(defn emit-string
  "Emit Clojure data as canonical sorted-key EDN via `clojure.pprint/pprint` with a trailing newline."
  [data]
  (try
    (let [canonical (canonicalize data)
          raw (binding [pprint/*print-right-margin* 100]
                (with-out-str (pprint/pprint canonical)))
          out (if (str/ends-with? raw "\n") raw (str raw "\n"))]
      (result/ok out))
    (catch Exception e
      (result/err :edn/emit-error (or (.getMessage e) "EDN emit error")))))
