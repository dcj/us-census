(ns census.timeseries-test
  "The timeseries request kind: the predicate declaration a dataset serves, the
  refusals it settles before a request is sent, and a timeseries fetch."
  (:require [census.cache :as cache]
            [census.data :as data]
            [census.helper :as h]
            [census.schema :as schema]
            [census.variables :as v]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)))

(def ^:private saipe #:census{:dataset "timeseries/poverty/saipe"})
(def ^:private ftd #:census{:dataset "timeseries/eits/ftd"})
(def ^:private qtax #:census{:dataset "timeseries/eits/qtax"})
(def ^:private acs5 #:census{:dataset "acs/acs5" :vintage 2023})

(def ^:private json-headers {"content-type" "application/json;charset=utf-8"})

(defn- ok
  [fixture]
  (h/response {:status  200
               :headers json-headers
               :body    (h/fixture-string fixture)
               :uri     "https://api.census.gov/data/timeseries/poverty/saipe?get=NAME&key=REDACTED"}))

(def ^:private documents
  {"timeseries/poverty/saipe/variables.json" "saipe-variables.json"
   "timeseries/poverty/saipe/geography.json" "saipe-geography.json"
   "timeseries/poverty/saipe.json"           "saipe-catalog-entry.json"
   "timeseries/eits/ftd/variables.json"      "ftd-variables.json"
   "timeseries/eits/ftd.json"                "ftd-catalog-entry.json"
   "timeseries/eits/qtax/variables.json"     "qtax-variables.json"
   "timeseries/eits/qtax/geography.json"     "qtax-geography.json"
   "timeseries/eits/qtax.json"               "qtax-catalog-entry.json"
   "2023/acs/acs5/geography.json"            "acs5-2023-geography.json"
   "2023/acs/acs5.json"                      "acs5-2023-catalog-entry.json"})

(defn- recording-fetcher
  "Returns [queries fetcher]: a stub over the recorded metadata documents and the
  named data responses, recording every request's path and query so a test can
  assert what was sent and what was not."
  ([data-responses] (recording-fetcher nil data-responses))
  ([cache-spec data-responses]
   (let [queries (atom [])]
     [queries (h/fetcher
               #:census{:cache (cache/cache cache-spec)}
               (fn [request]
                 (swap! queries conj (select-keys request [:census/path :census/query]))
                 (let [p (:census/path request)]
                   (or (some-> (get documents p) ok)
                       (some-> (get data-responses p) ok)
                       (throw (ex-info (str "No stub response for path " p)
                                       {:census/path p}))))))])))

(defn- paths [queries] (mapv :census/path @queries))

(defn- refusal
  "Returns the message of the ExceptionInfo f throws, and fails where it throws
  nothing."
  [f]
  (try (f) (is false "no refusal") (catch ExceptionInfo e (ex-message e))))

;; ---------------------------------------------------------------------------
;; The declaration

(deftest predicates-are-read-from-the-dataset-s-own-variables-json
  (let [[_ f] (recording-fetcher nil)]
    (testing "a dataset requiring time alone"
      (let [d (v/predicates f saipe)]
        (is (= #{"time"} (:census/required d)))
        (is (= {"time" {"year" true}} (:census/datetime d)))
        (is (= #{"for" "in" "time"} (:census/predicate-only d)))
        (is (contains? (:census/names d) "SAEPOVALL_PT"))))
    (testing "a dataset requiring several, where the date accepts a month as well"
      (let [d (v/predicates f ftd)]
        (is (= #{"time" "data_type_code" "time_slot_id" "seasonally_adj" "category_code"
                 "cell_value"}
               (:census/required d)))
        (is (= {"time" {"year" true "month" true}} (:census/datetime d)))
        (testing "and the second value of the required field is not required"
          (is (= "default displayed"
                 (get-in (h/fixture-json "ftd-variables.json")
                         ["variables" "program_code" "required"])))
          (is (not (contains? (:census/required d) "program_code")))
          (is (contains? (:census/names d) "program_code")))))))

(deftest the-declaration-is-held-for-the-life-of-the-client
  (let [[queries f] (recording-fetcher nil nil)]
    (dotimes [_ 2] (v/predicates f saipe))
    (is (= 1 (count (filter #{"timeseries/poverty/saipe/variables.json"} (paths queries))))))
  (testing "a cache of false reads it every time"
    (let [[queries f] (recording-fetcher false nil)]
      (dotimes [_ 2] (v/predicates f saipe))
      (is (= 2 (count (filter #{"timeseries/poverty/saipe/variables.json"} (paths queries))))))))

(deftest the-variable-schema-carries-the-two-fields-the-declaration-reads
  (doseq [fixture ["saipe-variables.json" "ftd-variables.json"]
          [nm vdef] (get (h/fixture-json fixture) "variables")]
    (is (nil? (schema/explain schema/Variable vdef)) (str fixture " " nm)))
  (testing "the required field is a String and not a boolean"
    (is (some? (schema/explain schema/Variable {"label" "x" "required" true})))))

;; ---------------------------------------------------------------------------
;; The fetch

(deftest a-timeseries-request-sends-its-predicates-and-carries-no-vintage
  (let [[queries f] (recording-fetcher {"timeseries/poverty/saipe"
                                        "resp-saipe-state-06-2022.json"})
        r (data/fetch f saipe {:level      :state
                               :variables  ["NAME" "SAEPOVALL_PT"]
                               :predicates {"time" "2022"}})]
    (testing "the predicate rides in the query beside the planner's own for"
      (is (= {"get" "NAME,SAEPOVALL_PT" "time" "2022" "for" "state:*"}
             (:census/query (last @queries)))))
    (testing "time comes back as a column of the response"
      (is (= ["NAME" "SAEPOVALL_PT" "time" "state" "GEOID"] (:census/columns r)))
      (is (= [["California" "4673718" "2022" "06" "06"]] (:census/rows r))))
    (testing "a dataset with no vintage reports neither a vintage nor a period"
      (is (nil? (:census/vintage r)))
      (is (nil? (:census/period r))))
    (testing "the dataset's own path addresses it, with no vintage before it"
      (is (= "timeseries/poverty/saipe" (:census/path (last @queries)))))))

(deftest a-range-answers-one-row-per-period
  (let [[_ f] (recording-fetcher {"timeseries/poverty/saipe"
                                  "resp-saipe-state-06-2020-2022.json"})
        rs (data/rows f saipe {:level      :state
                               :within     {}
                               :variables  ["NAME" "SAEPOVALL_PT"]
                               :predicates {"time" "from 2020 to 2022"}})]
    (is (= ["2020" "2021" "2022"] (mapv #(get % "time") rs)))
    (is (= ["06" "06" "06"] (mapv #(get % "state") rs)))))

(deftest a-request-naming-no-geography-sends-no-for-and-reads-no-geography-json
  (let [[queries f] (recording-fetcher {"timeseries/eits/ftd" "resp-ftd-2024-01.json"})
        r (data/fetch f ftd {:variables  ["cell_value" "data_type_code" "time_slot_id"
                                          "seasonally_adj" "category_code"]
                             :predicates {"time" "2024-01"}})]
    (testing "the catalog entry keying the declaration's cache, the declaration, the query"
      (is (= ["timeseries/eits/ftd.json" "timeseries/eits/ftd/variables.json" "timeseries/eits/ftd"]
             (paths queries))))
    (is (= {"get" "cell_value,data_type_code,time_slot_id,seasonally_adj,category_code"
            "time" "2024-01"}
           (:census/query (last @queries))))
    (testing "no component column, so no GEOID is derived"
      (is (= ["cell_value" "data_type_code" "time_slot_id" "seasonally_adj" "category_code" "time"]
             (:census/columns r)))
      (is (nil? (-> r :census/plan :census/components))))))

;; ---------------------------------------------------------------------------
;; The refusals the declaration settles

(deftest within-without-a-level-is-refused-rather-than-answered-nationally
  ;; A timeseries dataset answers a query naming no geography, so an unrefused
  ;; :within reaches no `in` predicate and the nation comes back for a request
  ;; that named a state.
  (let [[queries f] (recording-fetcher {"timeseries/poverty/saipe"
                                        "resp-saipe-state-06-2022.json"})
        msg (refusal #(data/fetch f saipe {:variables  ["NAME" "SAEPOVALL_PT"]
                                           :predicates {"time" "2022"}
                                           :within     {:state "06"}}))]
    (is (str/includes? msg ":within names the parents a level sits inside"))
    (is (str/includes? msg ":state"))
    (testing "and nothing was sent"
      (is (not-any? #(= "timeseries/poverty/saipe" %) (paths queries))))
    (testing "while naming the level those parents sit inside answers"
      (let [[_ g] (recording-fetcher {"timeseries/poverty/saipe"
                                      "resp-saipe-state-06-2022.json"})]
        (is (= :rows (:census/outcome (data/fetch g saipe {:level      :state
                                                           :variables  ["NAME" "SAEPOVALL_PT"]
                                                           :predicates {"time" "2022"}}))))))))

(deftest every-missing-required-predicate-is-named-in-one-refusal
  (let [[queries f] (recording-fetcher nil)
        msg (refusal #(data/fetch f ftd {:variables ["cell_value"]}))]
    (doseq [nm ["time" "data_type_code" "time_slot_id" "seasonally_adj" "category_code"]]
      (is (str/includes? msg (pr-str nm)) nm))
    (testing "a predicate the request did satisfy is not named"
      (is (not (str/includes? msg (pr-str "cell_value")))))
    (testing "nor is one whose required field reads \"default displayed\""
      (is (not (str/includes? msg (pr-str "program_code")))))
    (testing "the dataset is named, and nothing was sent"
      (is (str/includes? msg "timeseries/eits/ftd"))
      (is (= ["timeseries/eits/ftd.json" "timeseries/eits/ftd/variables.json"]
             (paths queries))))))

(deftest the-api-answers-one-missing-predicate-at-a-time
  (testing "which is why the declaration is read: {:validate false} sends it anyway"
    (let [queries     (atom [])
          bad-query   (h/response {:status  400
                                   :headers {"content-type" "text/plain;charset=utf-8"}
                                   :body    (h/fixture-string "resp-400-missing-time.txt")})
          f           (h/fetcher #:census{:cache (cache/cache nil)}
                                 (fn [request]
                                   (swap! queries conj (select-keys request [:census/path]))
                                   (if (= "timeseries/poverty/saipe/geography.json"
                                          (:census/path request))
                                     (ok "saipe-geography.json")
                                     bad-query)))
          e           (is (thrown? ExceptionInfo
                                   (data/fetch f saipe {:level     :state
                                                        :variables ["NAME" "SAEPOVALL_PT"]
                                                        :validate  false})))]
      (is (= "error: missing required variable/predicate: time" (ex-message e)))
      (is (= :bad-query (:census/kind (ex-data e))))
      (testing "and no declaration was read"
        (is (not-any? #{"timeseries/poverty/saipe/variables.json"} (paths queries)))))))

(deftest a-predicate-the-dataset-does-not-declare-is-refused
  (let [[_ f] (recording-fetcher nil)
        msg (refusal #(data/fetch f saipe {:level      :state
                                           :variables  ["NAME"]
                                           :predicates {"time" "2022" "tyme" "2022"}}))]
    (is (str/includes? msg "declares no predicate named \"tyme\""))))

(deftest a-date-outside-the-components-the-dataset-accepts-is-refused
  (let [[_ f] (recording-fetcher nil)]
    (testing "a dataset accepting a year refuses a month"
      (let [msg (refusal #(data/fetch f saipe {:level      :state
                                               :variables  ["NAME"]
                                               :predicates {"time" "2022-01"}}))]
        (is (str/includes? msg "it accepts time as year"))
        (is (str/includes? msg "2022-01 names a month"))))
    (testing "and so refuses a month at either end of a range"
      (is (str/includes? (refusal #(data/fetch f saipe {:level      :state
                                                        :variables  ["NAME"]
                                                        :predicates {"time" "from 2020 to 2022-01"}}))
                         "names a month")))
    (testing "a form the API does not read is refused for its form"
      (doseq [value ["*" "2020 to 2022" "last year" "20225" "from" ""]]
        (is (str/includes? (refusal #(data/fetch f saipe {:level      :state
                                                          :variables  ["NAME"]
                                                          :predicates {"time" value}}))
                           "time")
            (pr-str value))))))

(deftest the-components-are-read-from-the-declaration-and-not-from-a-vocabulary
  ;; Nine timeseries datasets declare a quarter and none declares a day
  ;; (surveyed 2026-12-22), so a fixed year-month-day vocabulary refuses a date
  ;; the API reads.
  (let [[_ f] (recording-fetcher {"timeseries/eits/qtax" "resp-qtax-2024-q1.json"})
        fetch (fn [value] (data/fetch f qtax {:census/for "us:*"
                                              :variables  ["CELL_VALUE"]
                                              :predicates {"time" value}}))
        ask   (fn [value] (refusal #(fetch value)))]
    (testing "a dataset declaring a quarter accepts one, in the capital Q the API reads"
      (doseq [value ["2024-Q1" "from 2023-Q1 to 2024-Q1" "2024"]]
        (is (= :rows (:census/outcome (fetch value))) value)))
    (testing "and refuses a month, naming what it does accept"
      (let [msg (ask "2024-01")]
        (is (str/includes? msg "it accepts time as year and quarter"))
        (is (str/includes? msg "names a month"))))
    (testing "a lower-case q is not a form the API reads"
      (is (str/includes? (ask "2024-q1") "2024-q1")))
    (testing "while a dataset declaring only a year refuses a quarter"
      (let [[_ g] (recording-fetcher nil)]
        (is (str/includes? (refusal #(data/fetch g saipe {:level      :state
                                                          :variables  ["NAME"]
                                                          :predicates {"time" "2022-Q1"}}))
                           "it accepts time as year"))))))

(deftest the-forms-the-api-reads-are-accepted
  (doseq [value ["2022" "from 2021" "to 2000" "from 2020 to 2022"]]
    (let [[queries f] (recording-fetcher {"timeseries/poverty/saipe"
                                          "resp-saipe-state-06-2022.json"})]
      (data/fetch f saipe {:level :state :variables ["NAME"] :predicates {"time" value}})
      (is (= value (get (:census/query (last @queries)) "time")) (pr-str value))))
  (testing "an integer value is sent as the digits it prints"
    (let [[queries f] (recording-fetcher {"timeseries/poverty/saipe"
                                          "resp-saipe-state-06-2022.json"})]
      (data/fetch f saipe {:level :state :variables ["NAME"] :predicates {"time" 2022}})
      (is (= "2022" (get (:census/query (last @queries)) "time")))))
  (testing "a month where the dataset's own declaration accepts one"
    (let [[queries f] (recording-fetcher {"timeseries/eits/ftd" "resp-ftd-2024-01.json"})]
      (data/fetch f ftd {:variables  ["cell_value" "data_type_code" "time_slot_id"
                                      "seasonally_adj" "category_code"]
                         :predicates {"time" "from 2024-01 to 2024-02"}})
      (is (= "from 2024-01 to 2024-02" (get (:census/query (last @queries)) "time"))))))

(deftest the-geography-is-not-a-predicate-and-a-predicate-only-variable-is-not-a-variable
  (let [[_ f] (recording-fetcher nil)]
    (testing "for and in are declared variables, and they are still refused there"
      (is (str/includes? (refusal #(data/fetch f saipe {:level      :state
                                                        :variables  ["NAME"]
                                                        :predicates {"time" "2022"
                                                                     "for"  "state:06"}}))
                         "names the geography")))
    (testing "a predicateOnly variable in the get list is the API's unknown variable"
      (is (str/includes? (refusal #(data/fetch f saipe {:level      :state
                                                        :variables  ["NAME" "time"]
                                                        :predicates {"time" "2022"}}))
                         "as a predicate only")))))

;; ---------------------------------------------------------------------------
;; The aggregate path

(deftest an-aggregate-request-is-unchanged
  (testing "it carries no :predicates"
    (let [[_ f] (recording-fetcher nil)
          msg (refusal #(data/fetch f acs5 {:level      :county
                                            :within     {:state "06"}
                                            :variables  ["NAME"]
                                            :predicates {"time" "2022"}}))]
      (is (str/includes? msg "predicates"))))
  (testing "and reads no variables.json"
    (let [[queries f] (recording-fetcher {"2023/acs/acs5" "resp-acs5-2023-county-06-moe.json"})]
      (data/fetch f acs5 {:level :county :within {:state "06"} :variables ["NAME"]})
      (is (not-any? #{"2023/acs/acs5/variables.json"} (paths queries)))))
  (testing "a request addressing no geography at all is still refused"
    (let [[_ f] (recording-fetcher nil)]
      (is (str/includes? (refusal #(data/fetch f acs5 {:variables ["NAME"]}))
                         ":census/ucgid")))))

;; ---------------------------------------------------------------------------
;; Live

(deftest ^:live live-timeseries
  (if-let [f (h/live-client)]
    (do
      (testing "a year, against the dataset the fixtures were recorded from"
        (let [r (data/fetch f saipe {:level      :state
                                     :within     {}
                                     :variables  ["NAME" "SAEPOVALL_PT"]
                                     :predicates {"time" "2022"}})]
          (is (= :rows (:census/outcome r)))
          (is (some #{"time"} (:census/columns r)))
          (is (= "2022" (get (zipmap (:census/columns r) (first (:census/rows r))) "time")))))
      (testing "a range answers one row per year per geography"
        (let [rs (data/rows f saipe {:level      :county
                                     :within     {:state "06"}
                                     :variables  ["NAME" "SAEPOVALL_PT"]
                                     :predicates {"time" "from 2020 to 2022"}})]
          (is (= ["2020" "2021" "2022"] (vec (sort (distinct (map #(get % "time") rs))))))
          (is (= (* 3 (count (distinct (map #(get % "county") rs)))) (count rs)))))
      (testing "the API refuses the month this library refuses, under {:validate false}"
        (let [e (is (thrown? ExceptionInfo
                             (data/fetch f saipe {:level      :state
                                                  :variables  ["NAME"]
                                                  :predicates {"time" "2022-01"}
                                                  :validate   false})))]
          (is (= :bad-query (:census/kind (ex-data e))))
          (is (str/includes? (ex-message e) "month")))))
    (is true "CENSUS_LIVE_TESTS is unset or no key is held")))
