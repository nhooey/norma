(ns norma.schema.json-schema
  "Deterministic offline Draft 2020-12 JSON Schema exporter backed by Malli.

  Transforms closed Malli definitions from `norma.schema` into self-contained
  Draft 2020-12 JSON Schemas with `#/$defs/` references, deep-sorted keys,
  trailing newlines, and a fail-closed guard rejecting any `http://` or
  `https://` `$id` URI."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.json-schema :as mjs]
   [norma.codec.json :as json]
   [norma.result :as result]
   [norma.schema :as schema])
  (:import
   (java.io File)
   (java.nio.charset StandardCharsets)
   (java.nio.file AtomicMoveNotSupportedException CopyOption Files Path StandardCopyOption)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

(def ^:const draft-2020-12-uri
  "Standard JSON Schema Draft 2020-12 meta-schema dialect URI."
  "https://json-schema.org/draft/2020-12/schema")

(defn- key->str
  [k]
  (cond
    (string? k) k
    (keyword? k) (if-let [ns-part (namespace k)]
                   (str ns-part "/" (name k))
                   (name k))
    :else (str k)))

(defn- strip-def-prefix
  [s]
  (cond
    (str/starts-with? s "norma.defs.") (subs s (count "norma.defs."))
    (str/starts-with? s "norma.schema.") (subs s (count "norma.schema."))
    :else s))

(defn- rewrite-ref
  [s]
  (if (str/starts-with? s "#/definitions/")
    (str "#/$defs/" (strip-def-prefix (subs s (count "#/definitions/"))))
    s))

(defn- normalize-json-schema-node
  "Recursively normalize Malli's JSON Schema output to Draft 2020-12 conventions."
  [node]
  (cond
    (instance? Pattern node)
    (str node)

    (map? node)
    (reduce-kv
     (fn [acc k v]
       (let [ks (key->str k)]
         (cond
           (= ks "definitions")
           (let [defs-map (reduce-kv
                           (fn [d dk dv]
                             (assoc d (strip-def-prefix (key->str dk))
                                    (normalize-json-schema-node dv)))
                           (sorted-map)
                           v)]
             (assoc acc "$defs" defs-map))

           (and (= ks "$ref") (string? v))
           (assoc acc "$ref" (rewrite-ref v))

           :else
           (assoc acc ks (normalize-json-schema-node v)))))
     (sorted-map)
     node)

    (sequential? node)
    (mapv normalize-json-schema-node node)

    (keyword? node)
    (key->str node)

    :else node))

(defn- tool-def-name
  [tool-name]
  (str "tool_fragment_" (str/replace tool-name "-" "_")))

(defn- builtin-tool-defs-and-allof
  "Return `{:defs <map> :all-of <vec>}` encoding closed built-in tool fragment schemas
  for Draft 2020-12 `if`/`then` validation while leaving custom tools open."
  []
  (let [entries (sort-by key schema/builtin-tool-fragment-schemas)]
    (reduce
     (fn [{:keys [defs all-of]} [tool-name malli-schema]]
       (let [compiled (m/schema malli-schema {:registry schema/registry})
             raw (mjs/transform compiled)
             norm (normalize-json-schema-node raw)
             nested-defs (get norm "$defs")
             body (dissoc norm "$defs")
             def-name (tool-def-name tool-name)
             if-then (sorted-map
                      "if" (sorted-map
                            "properties" (sorted-map
                                          "tool" (sorted-map "const" tool-name)))
                      "then" (sorted-map
                              "properties" (sorted-map
                                            "fragment" (sorted-map
                                                        "$ref" (str "#/$defs/" def-name)))))]
         {:defs (cond-> (assoc defs def-name body)
                  (seq nested-defs) (merge nested-defs))
          :all-of (conj all-of if-then)}))
     {:defs (sorted-map) :all-of []}
     entries)))

(defn- enrich-check-fragments-schema
  "Attach closed built-in tool fragment `$defs` and `if`/`then` rules onto the
  deterministic modality branch of `check-fragments`."
  [norm-schema]
  (let [{:keys [defs all-of]} (builtin-tool-defs-and-allof)
        merged-defs (into (sorted-map) (merge (get norm-schema "$defs" {}) defs))]
    (-> norm-schema
        (assoc "$defs" merged-defs)
        (update-in ["properties" "checks" "items" "oneOf"]
                   (fn [branches]
                     (mapv (fn [branch]
                             (if (= "deterministic"
                                    (get-in branch ["properties" "modality" "const"]))
                               (assoc branch "allOf" all-of)
                               branch))
                           branches))))))

(defn- export-all-defs-map
  "Transform every entry in `norma.schema/defs-registry` into a sorted `$defs` map."
  []
  (reduce-kv
   (fn [acc k s]
     (let [compiled (m/schema s {:registry schema/registry})
           raw (mjs/transform compiled)
           norm (normalize-json-schema-node raw)
           nested-defs (get norm "$defs")
           body (dissoc norm "$defs")
           def-name (name k)]
       (cond-> (assoc acc def-name body)
         (seq nested-defs) (merge nested-defs))))
   (sorted-map)
   schema/defs-registry))

;; ---------------------------------------------------------------------------
;; Remote `$id` guard
;; ---------------------------------------------------------------------------

(defn- remote-uri?
  [s]
  (and (string? s)
       (let [lower (str/lower-case (str/trim s))]
         (or (str/includes? lower "http://")
             (str/includes? lower "https://")))))

(defn- scan-remote-ids
  [node path]
  (cond
    (map? node)
    (reduce-kv
     (fn [errs k v]
       (let [ks (key->str k)
             child-path (conj path ks)
             errs' (if (and (#{"$id" "id"} ks) (remote-uri? v))
                     (conj errs
                           (result/error
                            :schema/remote-id-forbidden
                            (str "Remote URI '" v "' is forbidden in '" ks
                                 "'; exported schemas must be strictly offline")
                            child-path))
                     errs)]
         (into errs' (scan-remote-ids v child-path))))
     []
     node)

    (sequential? node)
    (into []
          (mapcat (fn [idx elem]
                    (scan-remote-ids elem (conj path idx)))
                  (range)
                  node))

    :else []))

(defn check-no-remote-ids
  "Validate that a JSON Schema map contains zero `http://` or `https://` `$id` values."
  [schema-map]
  (let [errs (scan-remote-ids schema-map [])]
    (if (seq errs)
      (result/errors errs)
      (result/ok schema-map))))

;; ---------------------------------------------------------------------------
;; Pure export API
;; ---------------------------------------------------------------------------

(defn export-schema-map
  "Export the Draft 2020-12 JSON Schema map for `schema-name` inside a result envelope."
  [schema-name]
  (let [canonical-name (if (keyword? schema-name) (name schema-name) (str schema-name))]
    (if-let [compiled (schema/get-schema canonical-name)]
      (let [raw (mjs/transform compiled)
            norm (normalize-json-schema-node raw)
            enriched (cond
                       (= "defs" canonical-name)
                       (assoc norm "$defs" (export-all-defs-map))

                       (= "check-fragments" canonical-name)
                       (enrich-check-fragments-schema norm)

                       :else norm)
            final-map (into (sorted-map)
                            (assoc enriched
                                   "$schema" draft-2020-12-uri
                                   "$id" (str "urn:norma:schema:" canonical-name ":1.0")
                                   "title" (str "norma " canonical-name " schema")))]
        (check-no-remote-ids final-map))
      (result/err :schema/unknown-schema
                  (str "Unknown schema '" canonical-name "'; expected one of: "
                       (str/join ", " schema/schema-names))))))

(defn export-schema-json
  "Export the deterministic sorted-key Draft 2020-12 JSON Schema string for `schema-name`."
  [schema-name]
  (result/let-ok [schema-map (export-schema-map schema-name)]
                 (json/emit-string schema-map {:pretty? true})))

(defn export-all-json
  "Export all canonical schemas as a sorted map of `{filename json-string}`."
  []
  (result/let-ok
   [pairs (result/collect
           (map (fn [schema-name]
                  (result/map-ok (export-schema-json schema-name)
                                 (fn [content]
                                   [(str schema-name ".schema.json") content])))
                schema/schema-names))]
   (result/ok (into (sorted-map) pairs))))

;; ---------------------------------------------------------------------------
;; Thin shell: write schemas to a directory / CLI entrypoint
;; ---------------------------------------------------------------------------

(defn- atomic-write-file!
  [^File dir ^String filename ^String content]
  (let [^Path dir-path (.toPath dir)
        ^Path target (.resolve dir-path filename)
        ^Path tmp (Files/createTempFile dir-path ".norma-schema-" ".tmp"
                                        (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (Files/writeString tmp content StandardCharsets/UTF_8 (make-array java.nio.file.OpenOption 0))
      (try
        (Files/move tmp target
                    (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                            StandardCopyOption/REPLACE_EXISTING]))
        (catch AtomicMoveNotSupportedException _
          (Files/move tmp target
                      (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))
      (catch Throwable t
        (Files/deleteIfExists tmp)
        (throw t)))))

(defn write-schemas!
  "Write all exported `.schema.json` files deterministically and atomically into `out-dir`."
  [out-dir]
  (result/let-ok [files (export-all-json)]
                 (let [^File dir (io/file out-dir)]
                   (.mkdirs dir)
                   (doseq [[filename content] files]
                     (atomic-write-file! dir filename content))
                   (result/ok (vec (keys files))))))

(defn- parse-out-dir
  [args]
  (cond
    (and (= 2 (count args)) (#{"--out" "-o"} (first args)))
    (second args)

    (= 1 (count args))
    (first args)

    :else nil))

(defn -main
  "CLI entrypoint for offline schema export (`--out <dir>` or `<dir>`)."
  [& args]
  (if-let [out-dir (parse-out-dir args)]
    (let [res (write-schemas! out-dir)]
      (if (result/ok? res)
        (do
          (println (str "Exported " (count (:value res)) " Draft 2020-12 schemas to " out-dir))
          (System/exit 0))
        (do
          (binding [*out* *err*]
            (doseq [e (:errors res)]
              (println (str "error: " (:message e)))))
          (System/exit 1))))
    (do
      (binding [*out* *err*]
        (println "Usage: clojure -M -m norma.schema.json-schema --out <dir>"))
      (System/exit 2))))
