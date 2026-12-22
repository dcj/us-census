(ns census.smoke-test
  "The corpus is examples.json, which carries an exampleValue and a parent chain
  per geography level, so every entry is a query the Bureau asserts should work.
  The registry is built from geography.json, a document the Bureau publishes
  separately, so an entry here is an outside check of the registry rather than a
  restatement of it. Captured 2026-12-21."
  (:require [census.data :as d]
            [census.geography :as geo]
            [census.helper :as helper]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private datasets
  "The datasets whose geography and examples documents are both captured."
  [{:ds        #:census{:dataset "dec/pl" :vintage 2020}
    :geography "dec-pl-2020-geography.json"
    :examples  "dec-pl-2020-examples.json"}
   {:ds        #:census{:dataset "acs/acs5" :vintage 2023}
    :geography "acs5-2023-geography.json"
    :examples  "acs5-2023-examples.json"}])

(defn- corpus
  "Returns [registry examples-entries] for one dataset."
  [{:keys [geography examples]}]
  [(geo/registry (helper/fixture-json geography))
   (get (helper/fixture-json examples) "fips")])

(defn- parent-chain
  "Returns an example's parent chain as the API writes it, outermost first."
  [example]
  (get example "in" []))

;; ---------------------------------------------------------------------------
;; The registry against the Bureau's other document

(deftest every-example-level-is-in-the-registry
  (doseq [{:keys [examples] :as dataset} datasets
          :let [[reg entries] (corpus dataset)]]
    (testing examples
      (is (seq entries))
      (doseq [example entries
              :let [sumlevel (get example "geoLevelDisplay")
                    level    (get reg sumlevel)]]
        (is (some? level) (str "summary level " sumlevel " is in the registry"))
        (is (= (get example "name") (:census/name level))
            (str "the name at summary level " sumlevel))))))

(deftest the-requires-chain-agrees-with-the-example-chain
  (doseq [{:keys [examples] :as dataset} datasets
          :let [[reg entries] (corpus dataset)]]
    (testing examples
      (doseq [example entries
              :let [level (get reg (get example "geoLevelDisplay"))]]
        (is (= (mapv #(get % "name") (parent-chain example))
               (vec (:census/requires level)))
            (str "the requires chain at summary level " (get example "geoLevelDisplay")))))))

(deftest the-wildcard-set-agrees-with-the-example-flags
  (doseq [{:keys [examples] :as dataset} datasets
          :let [[reg entries] (corpus dataset)]]
    (testing examples
      (doseq [example entries
              :let [level (get reg (get example "geoLevelDisplay"))
                    flagged (into #{} (comp (filter #(get % "wildcard"))
                                            (map #(get % "name")))
                                  (parent-chain example))]]
        (is (= flagged (set (:census/wildcard level)))
            (str "the wildcard set at summary level " (get example "geoLevelDisplay"))))
      (doseq [example entries
              :let [level (get reg (get example "geoLevelDisplay"))
                    flagged (some #(when (get % "isOptionalWithWCFor") (get % "name"))
                                  (parent-chain example))]]
        (is (= flagged (:census/optional-with-wc-for level))
            (str "the optional parent at summary level " (get example "geoLevelDisplay")))))))

;; ---------------------------------------------------------------------------
;; The planner over the whole corpus

(defn- example-request
  "Returns the request an example entry describes: its own summary level, and its
  parent chain keyed as :within takes it."
  [reg example]
  (let [level (get reg (get example "geoLevelDisplay"))]
    {:census/sumlevel (:census/sumlevel level)
     :within          (into {} (map (fn [p] [(-> (get p "name")
                                                 (str/replace #"[()]" "")
                                                 (str/replace #"[\s/]+" "-")
                                                 (str/replace #"-{2,}" "-")
                                                 (str/replace #"^-|-$" "")
                                                 keyword)
                                             (get p "exampleValue")]))
                            (parent-chain example))
     :variables       ["NAME"]}))

(deftest the-planner-accepts-every-example
  (doseq [{:keys [examples] :as dataset} datasets
          :let [[reg entries] (corpus dataset)]]
    (testing examples
      (doseq [example entries
              :let [request (example-request reg example)
                    plan    (geo/plan reg request)]]
        (is (= (str (get example "name") ":*") (:census/for plan))
            (str "the for predicate at summary level " (get example "geoLevelDisplay")))
        (is (= (vec (concat (mapv #(get % "name") (parent-chain example))
                            [(get example "name")]))
               (:census/components plan))
            (str "the component order at summary level " (get example "geoLevelDisplay")))))))

;; ---------------------------------------------------------------------------
;; Live

(deftest ^:live the-api-answers-every-sampled-example
  (if-not (helper/live?)
    (is true "live tests are behind CENSUS_LIVE_TESTS")
    (let [client (helper/live-client)]
      (doseq [{:keys [ds] :as dataset} datasets
              :let [[reg entries] (corpus dataset)
                    ;; One query per level is the whole corpus, which is a sweep.
                    ;; Every fourth entry covers the nesting shapes without one.
                    sampled (take-nth 4 entries)]]
        (testing (:census/dataset ds)
          (is (seq sampled))
          (doseq [example sampled
                  :let [request (example-request reg example)
                        result  (try (d/fetch client ds request)
                                     (catch clojure.lang.ExceptionInfo e e))]]
            (if (instance? Throwable result)
              (is (not= :bad-query (:census/kind (ex-data result)))
                  (str "summary level " (get example "geoLevelDisplay") ": " (ex-message result)))
              (is (#{:rows :no-rows} (:census/outcome result))
                  (str "summary level " (get example "geoLevelDisplay"))))))))))
