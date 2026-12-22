(ns census.catalog-test
  "Tests for the catalog, against data.json and the per-dataset documents captured 2026-12-21."
  (:require [census.cache :as cache]
            [census.catalog :as catalog]
            [census.helper :as helper]
            [census.schema :as schema]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fixtures and stubs

(def ^:private subset
  (delay (helper/fixture-json "data-subset.json")))

(defn- subset-entries []
  (get @subset "dataset"))

(defn- fixture-entry
  "Returns the one entry of data-subset.json keyed by the pair (c_dataset,
  c_vintage)."
  [segments vintage]
  (first (filter #(and (= segments (get % "c_dataset"))
                       (= vintage (get % "c_vintage")))
                 (subset-entries))))

(def ^:private json-headers {"content-type" "application/json;charset=utf-8"})

(defn- json-response
  [fixture]
  (helper/response {:status  200
                    :headers json-headers
                    :body    (helper/fixture-string fixture)}))

(defn- stub-paths []
  {"data.json"             (json-response "data-subset.json")
   "2020/dec/pl.json"      (json-response "dec-pl-2020-catalog-entry.json")
   "2023/acs/acs5.json"    (json-response "acs5-2023-catalog-entry.json")})

(defn- counting-fetcher
  "Returns [fetcher counts], counts being an atom of request path to the number
  of times it was fetched. cache-spec reaches census.cache/cache."
  ([] (counting-fetcher nil))
  ([cache-spec]
   (let [counts (atom {})
         m      (stub-paths)]
     [(helper/fetcher {:census/cache (cache/cache cache-spec)}
                      (fn [request]
                        (let [p (:census/path request)]
                          (swap! counts update p (fnil inc 0))
                          (or (get m p)
                              (throw (ex-info (str "No stub response for path " p)
                                              {:census/path p}))))))
      counts])))

(defn- fetcher [] (first (counting-fetcher)))

(defn- date [s] (java.time.LocalDate/parse s))

(defn- kind-of
  [f]
  (-> (try (f) (catch clojure.lang.ExceptionInfo e e)) ex-data :census/kind))

;; ---------------------------------------------------------------------------
;; dataset-path

(deftest dataset-path-joins-the-vintage
  (is (= "2020/dec/pl" (catalog/dataset-path #:census{:dataset "dec/pl" :vintage 2020})))
  (is (= "2023/acs/acs5" (catalog/dataset-path #:census{:dataset "acs/acs5" :vintage 2023})))
  (testing "a timeseries dataset carries no vintage and addresses its path alone"
    (is (= "timeseries/eits/ftd"
           (catalog/dataset-path #:census{:dataset "timeseries/eits/ftd"}))))
  (testing "a value that is not a dataset is refused"
    (is (= :catalog (kind-of #(catalog/dataset-path {}))))
    (is (= :catalog (kind-of #(catalog/dataset-path #:census{:dataset "dec/pl" :vintage "2020"}))))))

;; ---------------------------------------------------------------------------
;; catalog and entry

(deftest catalog-is-the-parsed-envelope
  (let [[f counts] (counting-fetcher)
        doc        (catalog/catalog f)]
    (is (= {"data.json" 1} @counts) "the catalog is read from data.json")
    (is (seq (get doc "dataset")))
    (is (every? #(contains? % "c_dataset") (get doc "dataset")))))

(deftest catalog-is-cached
  (testing "the in-memory cache reads data.json once"
    (let [[f counts] (counting-fetcher)]
      (catalog/catalog f)
      (catalog/catalog f)
      (is (= {"data.json" 1} @counts))))
  (testing "a cache of false reads it every time"
    (let [[f counts] (counting-fetcher false)]
      (catalog/catalog f)
      (catalog/catalog f)
      (is (= {"data.json" 2} @counts)))))

(deftest entry-reads-the-per-dataset-document
  (let [[f counts] (counting-fetcher)
        e          (catalog/entry f #:census{:dataset "dec/pl" :vintage 2020})]
    (is (= {"2020/dec/pl.json" 1} @counts)
        "the per-dataset document answers, and the whole catalog is never read")
    (is (= ["dec" "pl"] (get e "c_dataset")))
    (is (= 2020 (get e "c_vintage")))
    (is (string? (get e "modified")) "the field the cache keys on")))

(deftest entry-selects-on-the-pair
  (let [f (fetcher)
        e (catalog/entry f #:census{:dataset "acs/acs5" :vintage 2023})]
    (testing "the document carries the sub-products beside the dataset asked for"
      (is (< 1 (count (get (helper/fixture-json "acs5-2023-catalog-entry.json") "dataset")))))
    (is (= ["acs" "acs5"] (get e "c_dataset")))
    (is (= 2023 (get e "c_vintage"))))
  (testing "a document carrying no entry for the path is refused, naming the document"
    (let [f  (helper/stub-fetcher {"2020/dec/pl.json" (json-response "acs5-2023-catalog-entry.json")})
          ds #:census{:dataset "dec/pl" :vintage 2020}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"2020/dec/pl\.json"
                            (catalog/entry f ds)))
      (is (= :catalog (kind-of #(catalog/entry f ds)))))))

(deftest entry-is-cached
  (let [[f counts] (counting-fetcher)
        ds         #:census{:dataset "dec/pl" :vintage 2020}]
    (is (= (catalog/entry f ds) (catalog/entry f ds)))
    (is (= {"2020/dec/pl.json" 1} @counts))))

;; ---------------------------------------------------------------------------
;; vintages and latest

(deftest the-key-is-the-pair-and-not-the-path
  (let [f (fetcher)]
    (testing "the first catalog match for acs/acs5 is the oldest entry"
      (is (= 2009 (-> (filter #(= ["acs" "acs5"] (get % "c_dataset")) (subset-entries))
                      first
                      (get "c_vintage")))))
    (is (= 2024 (catalog/latest f "acs/acs5"))
        "latest groups before it picks")))

(deftest vintages-for-an-exact-path
  (let [f (fetcher)]
    (testing "acs/acs1 runs 2005 through 2025 and has no 2020"
      (let [vs (catalog/vintages f "acs/acs1")]
        (is (= 2005 (first vs)))
        (is (= 2025 (last vs)))
        (is (not (contains? (set vs) 2020)))
        (is (= (remove #{2020} (range (first vs) (inc (last vs)))) (seq vs))
            "2020 is the only year missing from the run")))
    (testing "acs/acs5 runs 2009 through 2024 with no gap"
      (let [vs (catalog/vintages f "acs/acs5")]
        (is (= 2009 (first vs)))
        (is (= 2024 (last vs)))
        (is (= (range (first vs) (inc (last vs))) (seq vs)))))
    (testing "dec/pl exists for three vintages"
      (is (= [2000 2010 2020] (catalog/vintages f "dec/pl"))))
    (testing "the latest of one product is not the latest of another"
      (is (not= (catalog/latest f "acs/acs1") (catalog/latest f "acs/acs5"))))
    (testing "a single-segment legacy path is its own path"
      (is (= [2009] (catalog/vintages f "acs5"))))
    (testing "a path the catalog does not carry is refused, naming it"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"acs/acs4"
                            (catalog/vintages f "acs/acs4")))
      (is (= :catalog (kind-of #(catalog/latest f "acs/acs4")))))))

(deftest timeseries-carries-no-vintage
  (let [es         (subset-entries)
        no-vintage (set (remove #(get % "c_vintage") es))
        timeseries (set (filter #(get % "c_isTimeseries") es))]
    (is (seq timeseries))
    (is (= timeseries no-vintage)
        "the entries with no c_vintage are exactly those carrying c_isTimeseries"))
  (let [f (fetcher)]
    (is (= [] (catalog/vintages f "timeseries/eits/ftd")))
    (is (nil? (catalog/latest f "timeseries/eits/ftd")))))

;; ---------------------------------------------------------------------------
;; period

(deftest period-is-derived-from-the-product
  (testing "a five-year estimate labeled v covers the five years ending with v"
    (is (= #:census{:kind :interval :from (date "2019-01-01") :to (date "2023-12-31")}
           (catalog/period #:census{:dataset "acs/acs5" :vintage 2023}))))
  (testing "a one-year estimate labeled v covers v"
    (is (= #:census{:kind :interval :from (date "2023-01-01") :to (date "2023-12-31")}
           (catalog/period #:census{:dataset "acs/acs1" :vintage 2023}))))
  (testing "a decennial census is an instant on April 1"
    (is (= #:census{:kind :instant :at (date "2020-04-01")}
           (catalog/period #:census{:dataset "dec/pl" :vintage 2020}))))
  (testing "the product is read from the segment that names it, at any depth"
    (is (= (catalog/period #:census{:dataset "acs/acs5" :vintage 2023})
           (catalog/period #:census{:dataset "acs/acs5/profile" :vintage 2023})))
    (is (= #:census{:kind :interval :from (date "2005-01-01") :to (date "2009-12-31")}
           (catalog/period #:census{:dataset "acs5" :vintage 2009}))
        "the legacy single-segment path, whose segment zero is the product"))
  (testing "a product the rule does not cover gives nil"
    (is (nil? (catalog/period #:census{:dataset "cbp" :vintage 1986})))
    (is (nil? (catalog/period #:census{:dataset "cps/basic/jan" :vintage 1990}))))
  (testing "a dataset carrying no vintage gives nil"
    (is (nil? (catalog/period #:census{:dataset "timeseries/eits/ftd"})))))

(deftest every-period-conforms-to-the-schema
  (doseq [ds [#:census{:dataset "acs/acs5" :vintage 2023}
              #:census{:dataset "acs/acs1" :vintage 2023}
              #:census{:dataset "dec/pl" :vintage 2020}
              #:census{:dataset "acs5" :vintage 2009}]]
    (is (nil? (schema/explain schema/Period (catalog/period ds)))
        (str "the period of " (catalog/dataset-path ds)))))

(deftest the-catalogs-own-temporal-is-not-the-period
  (let [e (fixture-entry ["acs" "acs5"] 2023)]
    (is (= "2023/2023" (get-in e ["temporal" 0 "description"]))
        "the field the catalog serves for a five-year estimate")
    (is (= (date "2019-01-01")
           (:census/from (catalog/period #:census{:dataset "acs/acs5" :vintage 2023})))))
  (testing "most of the catalog carries no temporal field at all"
    (is (seq (remove #(contains? % "temporal") (subset-entries))))))

;; ---------------------------------------------------------------------------
;; family

(deftest family-reads-the-flags
  (is (= #{:aggregate :cube :available} (catalog/family (fixture-entry ["dec" "pl"] 2020))))
  (testing "a single-segment path, where segment zero is the product"
    (let [e (fixture-entry ["acs5"] 2009)]
      (is (= ["acs5"] (get e "c_dataset")))
      (is (= #{:aggregate :available} (catalog/family e)))))
  (testing "the other families the catalog declares"
    (is (contains? (catalog/family (fixture-entry ["timeseries" "eits" "ftd"] nil)) :timeseries))
    (is (contains? (catalog/family (fixture-entry ["cps" "basic" "jan"] 1990)) :microdata)))
  (testing "an entry declaring no flag gives the empty set"
    (is (= #{} (catalog/family {"c_dataset" ["dec" "pl"]})))))

(deftest family-of-every-fixture-entry-is-a-subset-of-the-five
  (let [families #{:aggregate :timeseries :microdata :cube :available}]
    (doseq [e (subset-entries)]
      (is (every? families (catalog/family e))))))
