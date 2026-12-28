(ns norma.result-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [norma.result :as result]))

(deftest constructors-and-predicates-test
  (testing "ok envelope"
    (let [r (result/ok {:a 1})]
      (is (= {:ok true :value {:a 1}} r))
      (is (result/ok? r))
      (is (not (result/err? r)))))

  (testing "error normalization"
    (is (= {:code :bad :message "nope" :path []}
           (result/error :bad "nope")))
    (is (= {:code :bad :message "nope" :path ["a" 0]}
           (result/error :bad "nope" ["a" 0])))
    (is (= {:code :bad :message "nope" :path ["a"] :span {:line 2 :column 5}}
           (result/error :bad "nope" ["a"] {:line 2 :column 5})))
    (is (= {:code :bad :message "nope" :path [] :detail "extra"}
           (result/error {:code :bad :message "nope" :detail "extra"}))))

  (testing "err and errors envelopes"
    (let [r1 (result/err :e/one "first" ["x"])
          r2 (result/errors [(result/error :e/one "first")
                             (result/error :e/two "second" ["y"] {:line 1 :column 3})])]
      (is (result/err? r1))
      (is (not (result/ok? r1)))
      (is (= {:ok false
              :errors [{:code :e/one :message "first" :path ["x"]}]}
             r1))
      (is (= 2 (count (:errors r2))))
      (is (= {:line 1 :column 3} (get-in r2 [:errors 1 :span]))))))

(deftest map-ok-and-bind-test
  (testing "map-ok transforms ok values and preserves errors"
    (is (= (result/ok 20) (result/map-ok (result/ok 10) #(* 2 %))))
    (let [e (result/err :fail "boom")]
      (is (= e (result/map-ok e #(* 2 %))))))

  (testing "bind chains results and short-circuits on error"
    (let [called (atom false)]
      (is (= (result/ok 42)
             (result/bind (result/ok 21) #(result/ok (* 2 %)))))
      (is (= (result/err :stop "halted")
             (result/bind (result/err :stop "halted")
                          (fn [_]
                            (reset! called true)
                            (result/ok 99)))))
      (is (false? @called)))))

(deftest let-ok-test
  (testing "threads ok bindings through body"
    (is (= (result/ok 30)
           (result/let-ok [a (result/ok 10)
                           b (result/ok (+ a 5))
                           c (result/ok (* b 2))]
                          (result/ok c)))))

  (testing "short-circuits at first error without evaluating later bindings"
    (let [later-ran (atom false)]
      (is (= (result/err :second "failed" ["b"])
             (result/let-ok [a (result/ok 10)
                             _ (result/err :second "failed" ["b"])
                             c (do (reset! later-ran true)
                                   (result/ok (+ a 1)))]
                            (result/ok c))))
      (is (false? @later-ran))))

  (testing "supports empty binding vector"
    (is (= (result/ok :done)
           (result/let-ok [] (result/ok :done))))))

(deftest collect-test
  (testing "collects values when all results succeed"
    (is (= (result/ok []) (result/collect [])))
    (is (= (result/ok [1 2 3])
           (result/collect [(result/ok 1) (result/ok 2) (result/ok 3)]))))

  (testing "accumulates all errors across multiple failing results in order"
    (let [r (result/collect
             [(result/ok 1)
              (result/err :e/a "first" ["a"])
              (result/ok 2)
              (result/errors [(result/error :e/b "second" ["b"])
                              (result/error :e/c "third" ["c"])])])]
      (is (result/err? r))
      (is (= [:e/a :e/b :e/c] (mapv :code (:errors r))))
      (is (= [["a"] ["b"] ["c"]] (mapv :path (:errors r)))))))

(deftest map-error-path-test
  (testing "prepends single segment or sequence of segments to all error paths"
    (let [e (result/errors [(result/error :e/a "a" ["leaf"])
                            (result/error :e/b "b" [])])]
      (is (= [["root" "leaf"] ["root"]]
             (mapv :path (:errors (result/map-error-path e "root")))))
      (is (= [["stages" "pre-commit" "leaf"] ["stages" "pre-commit"]]
             (mapv :path (:errors (result/map-error-path e ["stages" "pre-commit"])))))))

  (testing "leaves ok results unchanged"
    (let [r (result/ok {:x 1})]
      (is (= r (result/map-error-path r ["root"]))))))
