(ns norma.codec-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [norma.codec.edn :as edn-codec]
   [norma.codec.json :as json-codec]
   [norma.codec.toml :as toml-codec]
   [norma.codec.yaml :as yaml-codec]
   [norma.result :as result]))

;; ---------------------------------------------------------------------------
;; YAML 1.2 Core Schema unit tests
;; ---------------------------------------------------------------------------

(deftest yaml-core-schema-scalars-test
  (testing "preserves YAML 1.1 boolean traps and ISO-8601 values as strings"
    (let [src (str "a: on\n"
                   "b: off\n"
                   "c: yes\n"
                   "d: no\n"
                   "e: ON\n"
                   "f: OFF\n"
                   "g: YES\n"
                   "h: NO\n"
                   "date: 2026-04-12\n"
                   "ts: 2026-04-12T10:15:30Z\n"
                   "real_true: true\n"
                   "real_false: false\n"
                   "int_val: 42\n"
                   "null_val: null\n")
          res (yaml-codec/parse-string src)]
      (is (result/ok? res))
      (is (= {"a" "on"
              "b" "off"
              "c" "yes"
              "d" "no"
              "e" "ON"
              "f" "OFF"
              "g" "YES"
              "h" "NO"
              "date" "2026-04-12"
              "ts" "2026-04-12T10:15:30Z"
              "real_true" true
              "real_false" false
              "int_val" 42
              "null_val" nil}
             (:value res)))
      (is (instance? Long (get-in res [:value "int_val"]))))))

(deftest yaml-strict-rejections-test
  (testing "rejects duplicate keys"
    (let [res (yaml-codec/parse-string "a: 1\na: 2\n")]
      (is (result/err? res))
      (is (= :yaml/duplicate-key (get-in res [:errors 0 :code])))))

  (testing "rejects anchors and aliases with spans"
    (let [res (yaml-codec/parse-string "base: &defaults\n  mode: warn\nchild: *defaults\n")]
      (is (result/err? res))
      (let [codes (set (map :code (:errors res)))]
        (is (contains? codes :yaml/anchor-forbidden))
        (is (contains? codes :yaml/alias-forbidden)))
      (is (every? #(and (pos-int? (get-in % [:span :line]))
                        (pos-int? (get-in % [:span :column])))
                  (:errors res)))))

  (testing "rejects merge keys while allowing quoted '<<' keys and values"
    (let [bad (yaml-codec/parse-string "child:\n  <<: {a: 1}\n")
          good (yaml-codec/parse-string "op: '<<'\n'<<': ok\n")]
      (is (result/err? bad))
      (is (= :yaml/merge-key-forbidden (get-in bad [:errors 0 :code])))
      (is (= {:line 2 :column 3} (get-in bad [:errors 0 :span])))
      (is (= (result/ok {"op" "<<" "<<" "ok"}) good))))

  (testing "rejects NaN and Infinity floats on parse and emit"
    (let [p-nan (yaml-codec/parse-string "x: .nan\n")
          p-inf (yaml-codec/parse-string "x: .inf\n")
          p-ninf (yaml-codec/parse-string "x: -.inf\n")
          e-nan (yaml-codec/emit-string {"x" Double/NaN})
          e-inf (yaml-codec/emit-string {"x" Double/POSITIVE_INFINITY})]
      (is (= :yaml/non-finite-float (get-in p-nan [:errors 0 :code])))
      (is (= ["x"] (get-in p-nan [:errors 0 :path])))
      (is (= :yaml/non-finite-float (get-in p-inf [:errors 0 :code])))
      (is (= :yaml/non-finite-float (get-in p-ninf [:errors 0 :code])))
      (is (= :yaml/non-finite-float (get-in e-nan [:errors 0 :code])))
      (is (= :yaml/non-finite-float (get-in e-inf [:errors 0 :code])))))

  (testing "rejects oversized inputs"
    (let [res (yaml-codec/parse-string "a: 1234567890\n" {:max-bytes 8})]
      (is (result/err? res))
      (is (= :yaml/input-too-large (get-in res [:errors 0 :code])))))

  (testing "rejects multi-document YAML streams"
    (let [res (yaml-codec/parse-string "---\na: 1\n---\nb: 2\n")]
      (is (result/err? res))
      (is (= :yaml/multi-document-forbidden (get-in res [:errors 0 :code])))))

  (testing "reports exact 1-based line and column spans on syntax errors"
    (let [res (yaml-codec/parse-string "a: 1\nb: [1, 2}\n")]
      (is (result/err? res))
      (is (= :yaml/parse-error (get-in res [:errors 0 :code])))
      (is (= {:line 2 :column 9} (get-in res [:errors 0 :span]))))))

(deftest yaml-canonical-emission-test
  (testing "emits sorted-key block YAML with trailing newline"
    (let [res (yaml-codec/emit-string {"z" 1 "a" {"d" "off" "c" ["yes" "no"]}})]
      (is (result/ok? res))
      (is (str/ends-with? (:value res) "\n"))
      (is (< (str/index-of (:value res) "a:")
             (str/index-of (:value res) "z:")))
      (is (= (result/ok {"z" 1 "a" {"d" "off" "c" ["yes" "no"]}})
             (yaml-codec/parse-string (:value res)))))))

;; ---------------------------------------------------------------------------
;; JSON unit tests
;; ---------------------------------------------------------------------------

(deftest json-codec-test
  (testing "emits canonical sorted-key JSON with trailing newline"
    (let [res (json-codec/emit-string {"b" 2 "a" 1})]
      (is (result/ok? res))
      (is (str/ends-with? (:value res) "\n"))
      (is (< (str/index-of (:value res) "\"a\"")
             (str/index-of (:value res) "\"b\"")))
      (is (= (result/ok {"a" 1 "b" 2})
             (json-codec/parse-string (:value res))))))

  (testing "reports line/column span on malformed JSON"
    (let [res (json-codec/parse-string "{\n  \"a\": [1, ]\n}")]
      (is (result/err? res))
      (is (= :json/parse-error (get-in res [:errors 0 :code])))
      (is (= 2 (get-in res [:errors 0 :span :line])))
      (is (pos-int? (get-in res [:errors 0 :span :column])))))

  (testing "rejects non-finite floats and oversized inputs"
    (is (= :json/non-finite-float
           (get-in (json-codec/emit-string {"x" Double/NaN}) [:errors 0 :code])))
    (is (= :json/input-too-large
           (get-in (json-codec/parse-string "{\"a\": 1}" {:max-bytes 4}) [:errors 0 :code])))))

;; ---------------------------------------------------------------------------
;; TOML 1.0 unit tests
;; ---------------------------------------------------------------------------

(deftest toml-codec-test
  (testing "emits canonical [section] headers and round-trips through tomlj"
    (let [data {"line-length" 100
                "lint" {"select" ["E" "F" "UP007"]
                        "ignore" ["E501"]}
                "lints" {"clippy" {"all" "deny"}}
                "empty" {}}
          emitted (toml-codec/emit-string data)]
      (is (result/ok? emitted))
      (is (str/ends-with? (:value emitted) "\n"))
      (is (str/includes? (:value emitted) "[lint]\n"))
      (is (str/includes? (:value emitted) "[lints.clippy]\n"))
      (is (str/includes? (:value emitted) "[empty]"))
      (is (= (result/ok data) (toml-codec/parse-string (:value emitted))))))

  (testing "reports exact 1-based line and column spans on TOML syntax errors"
    (let [res (toml-codec/parse-string "ok = 1\nbad = = 2\n")]
      (is (result/err? res))
      (is (= :toml/parse-error (get-in res [:errors 0 :code])))
      (is (= {:line 2 :column 7} (get-in res [:errors 0 :span])))))

  (testing "rejects non-map root, nil values, non-finite floats, and oversized inputs"
    (is (= :toml/root-must-be-map
           (get-in (toml-codec/emit-string [1 2 3]) [:errors 0 :code])))
    (let [nil-res (toml-codec/emit-string {"a" {"b" nil}})]
      (is (= :toml/nil-not-supported (get-in nil-res [:errors 0 :code])))
      (is (= ["a" "b"] (get-in nil-res [:errors 0 :path]))))
    (is (= :toml/non-finite-float
           (get-in (toml-codec/parse-string "x = nan\n") [:errors 0 :code])))
    (is (= :toml/non-finite-float
           (get-in (toml-codec/emit-string {"x" Double/POSITIVE_INFINITY}) [:errors 0 :code])))
    (is (= :toml/input-too-large
           (get-in (toml-codec/parse-string "a = 123456\n" {:max-bytes 4}) [:errors 0 :code])))))

;; ---------------------------------------------------------------------------
;; EDN unit tests
;; ---------------------------------------------------------------------------

(deftest edn-codec-test
  (testing "emits canonical sorted-key EDN with trailing newline"
    (let [res (edn-codec/emit-string {:z 1 :a {:d "off" :c ["yes" "no"]}})]
      (is (result/ok? res))
      (is (str/ends-with? (:value res) "\n"))
      (is (< (str/index-of (:value res) ":a")
             (str/index-of (:value res) ":z")))
      (is (= (result/ok {:z 1 :a {:d "off" :c ["yes" "no"]}})
             (edn-codec/parse-string (:value res))))))

  (testing "rejects empty input, trailing forms, malformed syntax, and oversized inputs"
    (is (= :edn/empty-input (get-in (edn-codec/parse-string "   ") [:errors 0 :code])))
    (is (= :edn/trailing-data (get-in (edn-codec/parse-string "{:a 1} {:b 2}") [:errors 0 :code])))
    (is (= :edn/parse-error (get-in (edn-codec/parse-string "{:a [1 2}") [:errors 0 :code])))
    (is (= :edn/input-too-large (get-in (edn-codec/parse-string "{:a 12345}" {:max-bytes 4}) [:errors 0 :code])))))

;; ---------------------------------------------------------------------------
;; Property-based round-trip and canonical determinism tests
;; ---------------------------------------------------------------------------

(def ^:private tricky-string-gen
  (gen/one-of
   [(gen/elements ["on" "off" "yes" "no" "ON" "OFF" "YES" "NO"
                   "true" "false" "null" "~" "0" "42" "3.14"
                   "2026-04-12" "2026-04-12T10:15:30Z"
                   "" " " "  leading" "trailing  "
                   "quote \"here\" and 'single'"
                   "line1\nline2\nline3"
                   "tab\there\\slash"
                   "<<" "&anchor" "*alias" "---" "..."])
    gen/string-ascii]))

(def ^:private key-gen
  (gen/one-of
   [(gen/elements ["a" "b" "z" "on" "off" "yes" "no" "lint-rules" "a.b" "with space" "quote\"k"])
    (gen/not-empty gen/string-alphanumeric)]))

(def ^:private scalar-gen
  (gen/one-of
   [tricky-string-gen
    gen/small-integer
    gen/boolean]))

(def ^:private nested-value-gen
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of
      [(gen/vector inner 0 4)
       (gen/map key-gen inner {:max-elements 4})]))
   scalar-gen))

(def ^:private root-map-gen
  (gen/map key-gen nested-value-gen {:max-elements 5}))

(def ^:private edn-key-gen
  (gen/one-of [key-gen gen/keyword]))

(def ^:private edn-value-gen
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of
      [(gen/vector inner 0 4)
       (gen/map edn-key-gen inner {:max-elements 4})]))
   (gen/one-of [scalar-gen gen/keyword (gen/return nil)])))

(defn- round-trip-prop
  [emit-fn parse-fn value-gen]
  (prop/for-all [v value-gen]
                (let [emitted (emit-fn v)]
                  (and (result/ok? emitted)
                       (str/ends-with? (:value emitted) "\n")
                       (let [parsed (parse-fn (:value emitted))]
                         (and (result/ok? parsed)
                              (= v (:value parsed))
                              (= emitted (emit-fn (:value parsed)))))))))

(defspec yaml-round-trip-and-canonical-spec 60
  (round-trip-prop yaml-codec/emit-string yaml-codec/parse-string root-map-gen))

(defspec json-round-trip-and-canonical-spec 60
  (round-trip-prop json-codec/emit-string json-codec/parse-string root-map-gen))

(defspec toml-round-trip-and-canonical-spec 60
  (round-trip-prop toml-codec/emit-string toml-codec/parse-string root-map-gen))

(defspec edn-round-trip-and-canonical-spec 60
  (round-trip-prop edn-codec/emit-string edn-codec/parse-string edn-value-gen))
