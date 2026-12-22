(ns census.dataset-test
  "Tests for the tablecloth adapter. The dataset it builds is exercised with
  tablecloth on the classpath, which is the :dataset alias: clojure -M:test:dataset
  --focus census.dataset-test. The refusal a caller without it meets needs no
  alias and runs under :test alone."
  (:require [census.data :as data]
            [census.dataset :as dataset]
            [census.helper :as helper]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo IReduceInit)))

(def ^:private pl #:census{:dataset "dec/pl" :vintage 2020})

(def ^:private tract-request
  {:level :tract :within {:state "06" :county "087"} :variables ["NAME" "P1_001N"]})

(defn- ok
  [name]
  (helper/response {:status  200
                    :headers {"content-type" "application/json;charset=utf-8"}
                    :body    (helper/fixture-string name)}))

(defn- tract-fetcher
  []
  (helper/stub-fetcher
   {"2020/dec/pl/geography.json" (ok "dec-pl-2020-geography.json")
    "2020/dec/pl"                (ok "resp-dec-pl-2020-tract-06087.json")
    "2020/dec/pl.json"           (ok "dec-pl-2020-catalog-entry.json")}))

(def ^:private tract-fixture
  (helper/fixture-json "resp-dec-pl-2020-tract-06087.json"))

(def ^:private duplicated
  "A response whose header carries one predicate's column twice, which
  &B19013_001E=150000:300000 against 2023/acs/acs5 answers with, recorded in
  doc/design.md with its date."
  #:census{:outcome :rows
           :columns ["NAME" "B19013_001E" "B19013_001E" "state" "county"]
           :rows    [["Solano County, California" "99994" "99994" "06" "095"]]})

;; ---------------------------------------------------------------------------
;; What a caller holding no tablecloth sees

(deftest an-absent-tablecloth-is-refused-by-coordinate
  ;; requiring-resolve is the only way in, so making it answer nil is what a
  ;; consumer who does not hold tablecloth actually has.
  (with-redefs [requiring-resolve (constantly nil)]
    (is (false? (dataset/available?)))
    (let [e (is (thrown? ExceptionInfo (dataset/as-dataset duplicated)))]
      (is (= :dataset (:census/kind (ex-data e))))
      (is (= dataset/coordinate (:census/coordinate (ex-data e))))
      (is (str/includes? (ex-message e) dataset/coordinate)))))

(deftest a-reducible-is-not-reduced-by-a-call-that-will-be-refused
  (let [reduced? (atom false)
        source   (reify IReduceInit
                   (reduce [_ _ _] (reset! reduced? true) []))]
    (with-redefs [requiring-resolve (constantly nil)]
      (is (thrown? ExceptionInfo (dataset/as-dataset source))))
    (testing "the refusal comes before the requests a reducible would send"
      (is (false? @reduced?)))))

;; ---------------------------------------------------------------------------
;; The dataset itself, which needs tablecloth on the classpath

(when (dataset/available?)

  (defn- column-names [ds] (vec (@(requiring-resolve 'tablecloth.api/column-names) ds)))
  (defn- shape [ds] (@(requiring-resolve 'tablecloth.api/shape) ds))
  (defn- row-maps [ds] (vec (@(requiring-resolve 'tablecloth.api/rows) ds :as-maps)))

  (deftest a-response-arrives-in-the-order-the-request-asked-for
    (let [response (data/fetch (tract-fetcher) pl tract-request)
          ds       (dataset/as-dataset response)]
      (testing "the response's own :census/columns, the derived GEOID among them"
        (is (= (vec (:census/columns response)) (column-names ds))))
      (is (= [(count (:census/rows response)) (count (:census/columns response))]
             (shape ds)))
      (testing "the API's own strings, which this namespace coerces none of"
        (is (= (mapv (data/string-keys (:census/columns response))
                     (:census/rows response))
               (row-maps ds))))))

  (deftest rows-and-a-reducible-reach-the-same-dataset-as-the-response
    (let [response (data/fetch (tract-fetcher) pl tract-request)
          columns  (:census/columns response)
          from     (fn [source] (dataset/as-dataset source {:columns columns}))
          expected (dataset/as-dataset response)]
      (doseq [[what source] [["rows" (data/rows (tract-fetcher) pl tract-request)]
                             ["reducible" (data/reducible (tract-fetcher) pl tract-request)]]]
        (testing what
          (let [ds (from source)]
            (is (= (column-names expected) (column-names ds)))
            (is (= (row-maps expected) (row-maps ds))))))))

  (deftest row-maps-without-columns-carry-every-column-and-no-order
    (let [ds (dataset/as-dataset (data/rows (tract-fetcher) pl tract-request))]
      (is (= (set (rest (first tract-fixture))) (disj (set (column-names ds)) "NAME" "GEOID")))
      (is (= (count (rest tract-fixture)) (first (shape ds))))))

  (deftest columns-orders-and-does-not-invent
    (let [rows [{"NAME" "Solano County, California" "state" "06" "county" "095"}]]
      (testing "a column no row carries is not a column of the dataset"
        (is (= ["state" "NAME" "county"]
               (column-names (dataset/as-dataset rows {:columns ["state" "NAME" "B19013_001E"
                                                                 "county"]})))))
      (testing "a column the rows carry that :columns does not name follows the ones it does"
        (is (= ["county" "state"]
               (take 2 (column-names (dataset/as-dataset rows {:columns ["county" "state"]})))))
        (is (= #{"NAME" "county" "state"}
               (set (column-names (dataset/as-dataset rows {:columns ["county" "state"]}))))))))

  (deftest columns-leads-a-response-s-own-order-rather-than-replacing-it
    ;; A row map iterates in hash order past eight keys, so a tail taken from the
    ;; rows rather than from :census/columns is silently width-dependent.
    (let [cols     ["NAME" "P1_001N" "P2_001N" "P3_001N" "P4_001N" "P5_001N"
                    "state" "county" "tract" "GEOID"]
          row      (zipmap cols (map str (range (count cols))))
          response #:census{:outcome :rows
                            :columns cols
                            :rows    [(mapv #(get row %) cols)]}]
      (is (not= cols (vec (keys row)))
          "the row map does not iterate in the asked-for order, which is the point")
      (testing "with no :columns at all"
        (is (= cols (column-names (dataset/as-dataset response)))))
      (testing "and with :columns naming only the first two"
        (is (= cols (column-names (dataset/as-dataset response {:columns ["NAME" "P1_001N"]})))
            "the columns it does not name keep the response's own order"))
      (testing "and with :columns naming them out of the response's order"
        (is (= (into ["GEOID" "tract"] (remove #{"GEOID" "tract"}) cols)
               (column-names (dataset/as-dataset response {:columns ["GEOID" "tract"]})))
            "the named ones lead and the rest follow in the response's order"))))

  (deftest a-column-the-api-served-twice-reaches-the-dataset-once
    (let [ds (dataset/as-dataset duplicated)]
      (is (= ["NAME" "B19013_001E" "state" "county"] (column-names ds)))
      (testing "keyed as census.data/rows keys the same row"
        (is (= (mapv (data/string-keys (:census/columns duplicated))
                     (:census/rows duplicated))
               (row-maps ds))))))

  (deftest a-no-rows-response-gives-the-empty-dataset
    (let [ds (dataset/as-dataset #:census{:outcome :no-rows :columns nil :rows nil})]
      (is (= [] (column-names ds)))
      (is (= [0 0] (shape ds)))))

  (deftest the-dataset-carries-the-name-it-was-given
    (let [ds (dataset/as-dataset duplicated {:dataset-name "solano"})]
      (is (= "solano" (@(requiring-resolve 'tablecloth.api/dataset-name) ds))))))
