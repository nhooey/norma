(ns norma.schema-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [norma.codec.json :as json]
   [norma.codec.yaml :as yaml]
   [norma.defaults :as defaults]
   [norma.result :as result]
   [norma.schema :as schema]
   [norma.schema.json-schema :as json-schema])
  (:import
   (com.networknt.schema InputFormat Schema SchemaRegistry SpecificationVersion)
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(def ^:private fixture-root
  (io/file "spec/fixtures/schemas"))

(def ^:private artifact-schema-names
  (remove #{"defs"} schema/schema-names))

(defn- parse-fixture-file
  [^File f]
  (let [content (slurp f)
        fname (.getName f)]
    (cond
      (or (str/ends-with? fname ".yaml") (str/ends-with? fname ".yml"))
      (yaml/parse-string content)

      (str/ends-with? fname ".json")
      (json/parse-string content)

      :else
      (result/err :test/unsupported-fixture (str "Unsupported fixture extension: " fname)))))

(defn- list-fixture-files
  [^File dir]
  (->> (.listFiles dir)
       (filter (fn [^File f]
                 (and (.isFile f)
                      (or (str/ends-with? (.getName f) ".yaml")
                          (str/ends-with? (.getName f) ".yml")
                          (str/ends-with? (.getName f) ".json")))))
       (sort-by (fn [^File f] (.getName f)))
       vec))

(defn- compile-networknt-schema
  ^Schema [^String schema-json]
  (let [^SchemaRegistry registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)]
    (.getSchema registry schema-json)))

(defn- validate-networknt
  [^Schema compiled-schema data]
  (let [json-res (json/emit-string data {:pretty? false})]
    (is (result/ok? json-res))
    (vec (.validate compiled-schema ^String (:value json-res) InputFormat/JSON))))

(deftest export-all-schemas-deterministically-test
  (testing "All 8 canonical schemas export as deterministic Draft 2020-12 JSON Schemas with zero remote $id"
    (let [first-run (json-schema/export-all-json)
          second-run (json-schema/export-all-json)]
      (is (result/ok? first-run))
      (is (= first-run second-run) "Schema export must be byte-for-byte deterministic")
      (let [files (:value first-run)]
        (is (= (set (map #(str % ".schema.json") schema/schema-names))
               (set (keys files))))
        (doseq [[filename content] files]
          (testing filename
            (is (str/ends-with? content "\n"))
            (let [parsed-res (json/parse-string content)]
              (is (result/ok? parsed-res))
              (let [parsed (:value parsed-res)]
                (is (= json-schema/draft-2020-12-uri (get parsed "$schema")))
                (is (string? (get parsed "$id")))
                (is (str/starts-with? (get parsed "$id") "urn:norma:schema:"))
                (is (not (str/includes? (get parsed "$id") "http://")))
                (is (not (str/includes? (get parsed "$id") "https://")))
                (is (result/ok? (json-schema/check-no-remote-ids parsed)))
                (is (nil? (get parsed "definitions"))
                    "Draft 2020-12 schemas must use $defs, not definitions")
                (is (map? (get parsed "$defs"))
                    "Exported schemas must expose #/$defs/")
                (is (some? (compile-networknt-schema content)))))))))))

(deftest remote-id-guard-test
  (testing "check-no-remote-ids fails closed on http:// and https:// $id values"
    (doseq [bad-schema [{"$id" "https://example.com/norma/check-fragments.schema.json"}
                        {"$id" "http://example.com/norma/config.schema.json"}
                        {"$defs" {"nested" {"$id" "https://evil.example/sub.json"}}}
                        {"id" "http://legacy.example/schema.json"}]]
      (let [res (json-schema/check-no-remote-ids bad-schema)]
        (is (result/err? res))
        (is (= :schema/remote-id-forbidden (-> res :errors first :code)))))))

(deftest unknown-schema-name-test
  (testing "Unknown schema names fail closed with :schema/unknown-schema"
    (let [val-res (schema/validate "nonexistent-schema" {})
          exp-res (json-schema/export-schema-map "nonexistent-schema")]
      (is (result/err? val-res))
      (is (= :schema/unknown-schema (-> val-res :errors first :code)))
      (is (result/err? exp-res))
      (is (= :schema/unknown-schema (-> exp-res :errors first :code))))))

(deftest shipped-defaults-matches-config-schema-test
  (testing "resources/norma/defaults.yaml validates against both Malli and Draft 2020-12 config.schema.json"
    (let [raw-res (defaults/load-shipped-defaults-raw)
          schema-res (json-schema/export-schema-json "config")]
      (is (result/ok? raw-res))
      (is (result/ok? schema-res))
      (is (result/ok? (schema/validate "config" (:value raw-res))))
      (let [compiled (compile-networknt-schema (:value schema-res))
            errs (validate-networknt compiled (:value raw-res))]
        (is (empty? errs) (str "Unexpected JSON Schema errors: " (pr-str (mapv str errs))))))))

(deftest golden-fixtures-dual-validation-test
  (testing "Every golden valid and invalid YAML 1.2 and JSON fixture validates consistently in Malli and Draft 2020-12"
    (is (.isDirectory ^File fixture-root) "spec/fixtures/schemas/ directory must exist")
    (let [exported (:value (json-schema/export-all-json))]
      (doseq [schema-name artifact-schema-names]
        (let [schema-dir (io/file fixture-root schema-name)
              valid-dir (io/file schema-dir "valid")
              invalid-dir (io/file schema-dir "invalid")
              valid-files (list-fixture-files valid-dir)
              invalid-files (list-fixture-files invalid-dir)
              compiled-js (compile-networknt-schema (get exported (str schema-name ".schema.json")))]
          (testing (str "schema " schema-name)
            (is (pos? (count valid-files))
                (str "Expected at least one valid fixture for " schema-name))
            (is (pos? (count invalid-files))
                (str "Expected at least one invalid fixture for " schema-name))
            (is (some #(str/ends-with? (.getName ^File %) ".yaml") valid-files)
                (str "Expected YAML valid fixture for " schema-name))
            (is (some #(str/ends-with? (.getName ^File %) ".json") valid-files)
                (str "Expected JSON valid fixture for " schema-name))
            (doseq [^File f valid-files]
              (testing (str "valid fixture " (.getPath f))
                (let [parsed-res (parse-fixture-file f)]
                  (is (result/ok? parsed-res) (str "Failed to parse " (.getPath f)))
                  (let [data (:value parsed-res)
                        malli-res (schema/validate schema-name data)
                        js-errs (validate-networknt compiled-js data)]
                    (is (result/ok? malli-res)
                        (str "Malli rejected valid fixture " (.getPath f) ": " (pr-str malli-res)))
                    (is (empty? js-errs)
                        (str "Draft 2020-12 rejected valid fixture " (.getPath f) ": "
                             (pr-str (mapv str js-errs))))))))
            (doseq [^File f invalid-files]
              (testing (str "invalid fixture " (.getPath f))
                (let [parsed-res (parse-fixture-file f)]
                  (is (result/ok? parsed-res) (str "Failed to parse " (.getPath f)))
                  (let [data (:value parsed-res)
                        malli-res (schema/validate schema-name data)
                        js-errs (validate-networknt compiled-js data)]
                    (is (result/err? malli-res)
                        (str "Malli unexpectedly accepted invalid fixture " (.getPath f)))
                    (is (seq js-errs)
                        (str "Draft 2020-12 unexpectedly accepted invalid fixture " (.getPath f)))))))))))))

(deftest write-schemas-to-directory-test
  (testing "write-schemas! writes all 8 .schema.json files matching export-all-json byte-for-byte"
    (let [tmp-path (Files/createTempDirectory "norma-schemas-test" (make-array FileAttribute 0))
          tmp-dir (.toFile tmp-path)]
      (try
        (let [write-res (json-schema/write-schemas! tmp-dir)
              expected (:value (json-schema/export-all-json))]
          (is (result/ok? write-res))
          (is (= (sort (keys expected)) (sort (:value write-res))))
          (doseq [[filename expected-content] expected]
            (let [out-file (io/file tmp-dir ^String filename)]
              (is (.isFile out-file))
              (is (= expected-content (slurp out-file))))))
        (finally
          (doseq [^File f (.listFiles tmp-dir)]
            (.delete f))
          (.delete tmp-dir))))))
