(ns census.data-test
  "Tests for the data call: the ordered header, the 204 outcome, the row
  builders, the chunk stitch, the derived GEOID column and the row metadata."
  (:require [census.client :as client]
            [census.data :as data]
            [census.helper :as helper]
            [clojure.data.json :as json]
            [clojure.datafy :as datafy]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk])
  (:import (clojure.lang ExceptionInfo IReduceInit)
           (java.time LocalDate)))

(def ^:private pl #:census{:dataset "dec/pl" :vintage 2020})
(def ^:private acs5 #:census{:dataset "acs/acs5" :vintage 2023})

;; ---------------------------------------------------------------------------
;; Stub responses

(def ^:private json-headers {"content-type" "application/json;charset=utf-8"})

(def ^:private stub-uri
  "https://api.census.gov/data/2020/dec/pl?get=NAME&key=REDACTED")

(defn- ok
  ([body] (ok body stub-uri))
  ([body uri]
   (helper/response {:status 200 :headers json-headers :body body :uri uri})))

(defn- ok-fixture
  [name]
  (ok (helper/fixture-string name)))

(def ^:private no-rows
  (helper/response {:status 204 :headers json-headers :body nil}))

(def ^:private not-found
  (helper/response {:status  404
                    :headers {"content-type" "text/html;charset=ISO-8859-1"}
                    :body    (helper/fixture-string "resp-404.html")}))

(defn- counting-fetcher
  "Returns [calls fetcher]: a stub dispatching on the request's path, counting
  every request it answers, so a test can assert that nothing was sent. A path
  ending in .json is a metadata document and must arrive unkeyed; every other
  path is a data query and must arrive keyed, which is where the client's own key
  check lives."
  [m]
  (let [calls (atom 0)]
    [calls (helper/fetcher
            (fn [request]
              (swap! calls inc)
              (let [p (:census/path request)]
                (is (= (not (str/ends-with? p ".json")) (:census/keyed? request))
                    (str "the :census/keyed? flag of a request for " p))
                (or (get m p)
                    (throw (ex-info (str "No stub response for path " p)
                                    {:census/path p :paths (vec (keys m))}))))))]))

(def ^:private tract-stubs
  {"2020/dec/pl/geography.json"          (ok-fixture "dec-pl-2020-geography.json")
   "2020/dec/pl"                         (ok-fixture "resp-dec-pl-2020-tract-06087.json")
   "2020/dec/pl.json"                    (ok-fixture "dec-pl-2020-catalog-entry.json")
   "2020/dec/pl/variables/P1_001N.json"  (ok-fixture "dec-pl-2020-variable-P1_001N.json")})

(def ^:private tract-request
  {:level :tract :within {:state "06" :county "087"} :variables ["NAME" "P1_001N"]})

(defn- tract-fetcher [] (second (counting-fetcher tract-stubs)))

(def ^:private tract-fixture (helper/fixture-json "resp-dec-pl-2020-tract-06087.json"))

;; ---------------------------------------------------------------------------
;; fetch

(deftest fetch-returns-the-ordered-header-and-the-api-s-own-rows
  (let [[header & served] tract-fixture
        r (data/fetch (tract-fetcher) pl tract-request)]
    (testing "the outcome and the request count"
      (is (= :rows (:census/outcome r)))
      (is (= 1 (:census/requests r))))
    (testing "the columns are the API's own, in order, with the derived GEOID last"
      (is (vector? (:census/columns r)))
      (is (= (conj (vec header) "GEOID") (:census/columns r))))
    (testing "the rows are the API's own vectors with the GEOID appended"
      (is (= (count served) (count (:census/rows r))))
      (is (= (conj (vec (first served)) "06087100100") (first (:census/rows r))))
      (is (every? string? (first (:census/rows r)))))
    (testing "no label row where the request did not ask for one"
      (is (nil? (:census/labels r))))
    (testing "the level, the vintage and the derived period ride along"
      (is (= "140" (-> r :census/level :census/sumlevel)))
      (is (= "tract" (-> r :census/level :census/name)))
      (is (= (LocalDate/parse "2020-01-01") (-> r :census/level :census/reference-date)))
      (is (= 2020 (:census/vintage r)))
      (is (= #:census{:kind :instant :at (LocalDate/parse "2020-04-01")} (:census/period r))))
    (testing "the plan says what was sent"
      (is (= "tract:*" (-> r :census/plan :census/for)))
      (is (= "state:06 county:087" (-> r :census/plan :census/in)))
      (is (= ["state" "county" "tract"] (-> r :census/plan :census/components))))))

(deftest fetch-keeps-a-column-the-api-served-twice
  (let [[header & served] (helper/fixture-json "resp-acs5-2023-duplicate-column.json")
        f (second (counting-fetcher
                   {"2023/acs/acs5/geography.json" (ok-fixture "acs5-2023-geography.json")
                    "2023/acs/acs5"                (ok-fixture "resp-acs5-2023-duplicate-column.json")}))
        r (data/fetch f acs5 {:census/sumlevel "050"
                              :within          {:state "06"}
                              :variables       ["NAME" "B19013_001E" "B19013_001E"]})]
    (testing "the repeated column is a column twice, because a header is not a set"
      (is (= 2 (count (filter #{"B19013_001E"} (:census/columns r)))))
      (is (= (conj (vec header) "GEOID") (:census/columns r)))
      (is (< (count (distinct (:census/columns r))) (count (:census/columns r)))))
    (testing "the row vectors carry the value twice"
      (is (= (conj (vec (first served)) "06081") (first (:census/rows r)))))))

(deftest fetch-surfaces-the-descriptive-label-row-and-never-as-data
  (let [[header labels & served] (helper/fixture-json "resp-dec-pl-2020-descriptive.json")
        f (second (counting-fetcher
                   {"2020/dec/pl/geography.json" (ok-fixture "dec-pl-2020-geography.json")
                    "2020/dec/pl"                (ok-fixture "resp-dec-pl-2020-descriptive.json")}))
        r (data/fetch f pl {:level       :county
                            :within      {:state "06"}
                            :descriptive true
                            :variables   ["NAME" "P1_001N"]})]
    (is (= (conj (vec header) "GEOID") (:census/columns r)))
    (is (= (conj (vec labels) "GEOID") (:census/labels r)))
    (is (= 1 (count (:census/rows r))))
    (is (= (conj (vec (first served)) "06087") (first (:census/rows r))))
    (testing "the label row is not among the rows"
      (is (not-any? #(= labels (vec (butlast %))) (:census/rows r))))))

(deftest fetch-derives-the-geoid-from-the-ucgid-column
  (let [f (second (counting-fetcher
                   {"2023/acs/acs5" (ok-fixture "resp-acs5-2023-ucgid.json")}))
        r (data/fetch f acs5 {:census/ucgid "0500000US06087"
                              :variables    ["NAME" "B19013_001E"]})]
    (testing "ucgid addressing returns no component column, so the GEOIDFQ is the source"
      (is (= ["NAME" "B19013_001E" "ucgid" "GEOID"] (:census/columns r)))
      (is (= ["Santa Cruz County, California" "109266" "0500000US06087" "06087"]
             (first (:census/rows r)))))
    (testing "the planner is not consulted, so no geography.json is fetched"
      (is (nil? (-> r :census/plan :census/components))))))

(deftest fetch-adds-nothing-under-a-verbatim-for-predicate
  (let [f (second (counting-fetcher
                   {"2020/dec/pl" (ok-fixture "resp-dec-pl-2020-tract-06087.json")}))
        r (data/fetch f pl {:census/for "tract:*"
                            :census/in  "state:06 county:087"
                            :variables  ["NAME" "P1_001N"]})]
    (is (= (first tract-fixture) (:census/columns r)))
    (is (not-any? #{"GEOID"} (:census/columns r)))
    (is (= (second tract-fixture) (first (:census/rows r))))))

(deftest fetch-holds-no-key-in-any-value-it-returns
  (let [secret "0123456789abcdef0123456789abcdef01234567"
        f (second (counting-fetcher
                   {"2020/dec/pl/geography.json" (ok-fixture "dec-pl-2020-geography.json")
                    "2020/dec/pl" (ok (helper/fixture-string "resp-dec-pl-2020-tract-06087.json")
                                      (str "https://api.census.gov/data/2020/dec/pl?get=NAME&key=" secret))}))
        r (data/fetch f pl tract-request)
        strings (atom [])]
    (walk/postwalk (fn [x] (when (string? x) (swap! strings conj x)) x) (into {} r))
    (is (not-any? #(str/includes? % secret) @strings))
    (is (str/includes? (:census/uri r) "key=REDACTED"))))

;; ---------------------------------------------------------------------------
;; The 204 outcome

(def ^:private absent-stubs
  {"2020/dec/pl/geography.json" (ok-fixture "dec-pl-2020-geography.json")
   "2020/dec/pl"                no-rows})

(deftest no-rows-is-a-value-on-fetch-and-a-refusal-on-rows
  (let [f (second (counting-fetcher absent-stubs))
        request {:level :county :within {:state "06"} :variables ["NAME" "P1_001N"]}]
    (testing "fetch names the outcome and never throws for it"
      (let [r (data/fetch f pl request)]
        (is (= :no-rows (:census/outcome r)))
        (is (nil? (:census/rows r)))
        (is (nil? (:census/columns r)))
        (is (= "county:*" (-> r :census/plan :census/for)))))
    (testing "rows throws, carrying the plan"
      (let [e (is (thrown? ExceptionInfo (data/rows f pl request)))]
        (is (= :no-rows (:census/kind (ex-data e))))
        (is (= "county:*" (-> (ex-data e) :census/plan :census/for)))))
    (testing "{:on-absent :nil} answers nil instead"
      (is (nil? (data/rows f pl (assoc request :on-absent :nil)))))
    (testing "a reducible over an absent geography reduces over nothing"
      (is (= 0 (reduce (fn [n _] (inc n)) 0
                       (data/reducible f pl (assoc request :on-absent :nil))))))))

;; ---------------------------------------------------------------------------
;; reducible and rows

(deftest reducible-sends-nothing-until-it-is-reduced
  (let [f (helper/fetcher (fn [request]
                            (throw (ex-info "a reducible sent a request before it was reduced"
                                            {:census/path (:census/path request)}))))
        r (data/reducible f pl tract-request)]
    (is (instance? IReduceInit r))
    (is (thrown? ExceptionInfo (reduce (fn [_ x] x) nil r)))))

(deftest rows-are-maps-keyed-by-the-api-s-own-column-names
  (let [rows (data/rows (tract-fetcher) pl tract-request)
        [_ & served] tract-fixture]
    (is (= (count served) (count rows)))
    (is (every? map? rows))
    (is (= #{"NAME" "P1_001N" "state" "county" "tract" "GEOID"} (set (keys (first rows)))))
    (is (= {"NAME"    "Census Tract 1001, Santa Cruz County, California"
            "P1_001N" "2294"
            "state"   "06"
            "county"  "087"
            "tract"   "100100"
            "GEOID"   "06087100100"}
           (into {} (first rows))))))

(deftest reducible-composes-with-transduce
  (let [f (tract-fetcher)
        total (transduce (map #(parse-long (get % "P1_001N")))
                         + 0
                         (data/reducible f pl tract-request))
        rows (data/rows (tract-fetcher) pl tract-request)]
    (is (= (reduce + 0 (map #(parse-long (get % "P1_001N")) rows)) total))))

;; ---------------------------------------------------------------------------
;; The row builders

(deftest keyword-keys-munges-and-refuses-a-collision
  (testing "spaces and parentheses become hyphens"
    (let [build (data/keyword-keys ["NAME" "block group" "county (or part)" "B19013_001E"])]
      (is (= {:NAME "n" :block-group "1" :county-or-part "2" :B19013_001E "3"}
             (build ["n" "1" "2" "3"])))))
  (testing "a column the API served twice under one name is one key"
    (let [[header & served] (helper/fixture-json "resp-acs5-2023-duplicate-column.json")
          build (data/keyword-keys header)]
      (is (= {:NAME "San Mateo County, California" :B19013_001E "156000"
              :state "06" :county "081"}
             (build (first served))))))
  (testing "two different names munging to one key are refused, naming both"
    (let [e (is (thrown? ExceptionInfo (data/keyword-keys ["county (or part)" "county-or-part"])))]
      (is (= :county-or-part (ffirst (:census/collisions (ex-data e)))))
      (is (str/includes? (ex-message e) "county (or part)"))))
  (testing "the builder is the :builder-fn option"
    (let [rows (data/rows (tract-fetcher) pl (assoc tract-request :builder-fn data/keyword-keys))]
      (is (= "06087100100" (:GEOID (first rows))))
      (is (= "2294" (:P1_001N (first rows)))))))

;; ---------------------------------------------------------------------------
;; Chunking and the stitch

(def ^:private wide-variables
  (mapv #(format "V%03d" %) (range 1 61)))

(def ^:private county-fixture (helper/fixture-json "resp-acs5-2023-county-06-moe.json"))

(def ^:private county-geography
  "The state and county of each row of the recorded county response."
  (mapv (fn [row] [(nth row 3) (nth row 4)]) (rest county-fixture)))

(defn- wide-body
  "One chunk of a table whose value columns are derived from the recorded county
  response's own geography. Every chunk after the first serves its rows in
  reverse order, so a recombination by position cannot pass."
  [gets reverse?]
  (let [rows (cond-> county-geography reverse? rseq)]
    (json/write-str
     (into [(into (vec gets) ["state" "county"])]
           (map (fn [[state county]]
                  (into (mapv #(str % "-" state county) gets) [state county])))
           rows))))

(defn- wide-fetcher
  "Returns [calls orders fetcher] over that table: the requests it answered, and
  the row order it served per data request."
  []
  (let [calls      (atom 0)
        data-calls (atom 0)
        orders     (atom [])]
    [calls orders
     (helper/fetcher
      (fn [{:census/keys [path query]}]
        (swap! calls inc)
        (if (str/ends-with? path "geography.json")
          (ok-fixture "acs5-2023-geography.json")
          (let [reverse? (< 1 (swap! data-calls inc))
                gets     (str/split (get query "get") #",")]
            (swap! orders conj (if reverse? (vec (rseq county-geography)) county-geography))
            (ok (wide-body gets reverse?))))))]))

(defn- wide-request
  [variables]
  {:census/sumlevel "050" :within {:state "06"} :variables variables})

(deftest the-get-list-alone-decides-the-chunk-count
  (testing "fifty variables are one request, because for and in do not count against the cap"
    (let [[calls _ f] (wide-fetcher)
          r (data/fetch f acs5 (wide-request (subvec wide-variables 0 50)))]
      (is (= 1 (:census/requests r)))
      (is (= 2 @calls) "one geography.json and one data request")))
  (testing "fifty one variables are two"
    (let [[_ _ f] (wide-fetcher)
          r (data/fetch f acs5 (wide-request (subvec wide-variables 0 51)))]
      (is (= 2 (:census/requests r))))))

(deftest a-straddling-get-list-is-stitched-on-the-columns-the-server-added
  (let [[_ orders f] (wide-fetcher)
        stitched (data/rows f acs5 (wide-request wide-variables))
        [_ _ f1] (wide-fetcher)
        first-chunk (data/rows f1 acs5 (wide-request (subvec wide-variables 0 50)))
        [_ _ f2] (wide-fetcher)
        second-chunk (data/rows f2 acs5 (wide-request (subvec wide-variables 50)))
        by-geoid (fn [rows column] (into {} (map (juxt #(get % "GEOID") #(get % column))) rows))]
    (testing "the second chunk came back in another row order, so a recombination by position
             cannot pass"
      (is (= 2 (count @orders)))
      (is (not= (first @orders) (second @orders)))
      (is (= (first @orders) (vec (rseq (second @orders))))))
    (testing "every variable's value is the one a single-chunk fetch of it gives, per geography"
      (doseq [v (subvec wide-variables 0 50)]
        (is (= (by-geoid first-chunk v) (by-geoid stitched v)) v))
      (doseq [v (subvec wide-variables 50)]
        (is (= (by-geoid second-chunk v) (by-geoid stitched v)) v)))
    (testing "a value from the second chunk follows its geography and not its position"
      (let [row (first (filter #(= "06001" (get % "GEOID")) stitched))]
        (is (= "V001-06001" (get row "V001")))
        (is (= "V051-06001" (get row "V051")))))
    (testing "the geography columns the server added are carried once"
      (is (= 1 (count (filter #{"state"} (keys (first stitched))))))
      (is (= (count county-geography) (count stitched)))
      (is (= (set (map (fn [[s c]] (str s c)) county-geography))
             (set (map #(get % "GEOID") stitched)))))
    (testing "every variable is a key of every row"
      (is (= (into #{"state" "county" "GEOID"} wide-variables) (set (keys (first stitched))))))))

;; ---------------------------------------------------------------------------
;; The margin of error expansion

(def ^:private moe-stubs
  {"2023/acs/acs5/geography.json"              (ok-fixture "acs5-2023-geography.json")
   "2023/acs/acs5/variables/B19013_001E.json"  (ok-fixture "acs5-2023-variable-B19013_001E.json")
   "2023/acs/acs5/variables/NAME.json"         not-found
   "2023/acs/acs5"                             (ok-fixture "resp-acs5-2023-county-06-moe.json")})

(deftest moe-reads-the-sibling-off-the-estimate-s-own-attributes
  (let [sent (atom [])
        base (second (counting-fetcher moe-stubs))
        f (helper/fetcher (fn [request]
                            (when-not (str/includes? (:census/path request) ".json")
                              (swap! sent conj (get (:census/query request) "get")))
                            (client/-fetch base request)))
        r (data/fetch f acs5 {:census/sumlevel "050"
                              :within          {:state "06"}
                              :variables       ["NAME" "B19013_001E"]
                              :moe             true})]
    (testing "the margin follows its estimate in the get list"
      (is (= ["NAME,B19013_001E,B19013_001M"] @sent)))
    (testing "a variable the dataset serves no definition for passes through unexpanded"
      (is (= ["NAME" "B19013_001E" "B19013_001M" "state" "county" "GEOID"]
             (:census/columns r))))))

(deftest moe-leaves-a-variable-with-no-margin-unexpanded
  (let [sent (atom [])
        base (second (counting-fetcher
                      (assoc tract-stubs
                             "2020/dec/pl/variables/NAME.json" not-found)))
        f (helper/fetcher (fn [request]
                            (when-not (str/includes? (:census/path request) ".json")
                              (swap! sent conj (get (:census/query request) "get")))
                            (client/-fetch base request)))]
    (data/fetch f pl (assoc tract-request :moe true))
    (testing "P1_001N carries P1_001NA and no M sibling, so nothing is added"
      (is (= ["NAME,P1_001N"] @sent)))))

;; ---------------------------------------------------------------------------
;; datafy and nav

(deftest a-row-carries-datafy-and-nav-and-stays-a-plain-map
  (let [[calls f] (counting-fetcher tract-stubs)
        rows (data/rows f pl tract-request)
        row (first rows)
        fetched @calls]
    (testing "a row is a map, and datafy gives the row back"
      (is (map? row))
      (is (= row (datafy/datafy row))))
    (testing "the metadata survives what a caller does to a row map"
      (is (every? #(contains? (meta %) 'clojure.core.protocols/nav)
                  (mapv #(assoc % "x" 1) rows)))
      (is (contains? (meta (select-keys row ["NAME" "GEOID"]))
                     'clojure.core.protocols/nav))
      (is (contains? (meta (first (into [] (filter map?) rows)))
                     'clojure.core.protocols/nav)))
    (testing "nothing is fetched until nav is called"
      (is (= 2 fetched) "one geography.json and one data request")
      (is (= fetched @calls)))
    (testing "a geography component column navigates to its level entry, from the registry"
      (let [county (datafy/nav row "county" (get row "county"))]
        (is (= "050" (:census/sumlevel county)))
        (is (= "county" (:census/name county)))
        (is (= fetched @calls) "the registry is already held")))
    (testing "the GEOID column navigates to its components"
      (is (= {"state" "06" "county" "087" "tract" "100100"}
             (datafy/nav row "GEOID" (get row "GEOID")))))
    (testing "a variable column navigates to its definition, fetched on demand"
      (let [v (datafy/nav row "P1_001N" (get row "P1_001N"))]
        (is (= "P1_001N" (get v "name")))
        (is (= "RACE" (get v "concept")))
        (is (= (inc fetched) @calls))))))

(deftest a-keyword-keyed-row-navigates-by-the-munged-key
  (let [[_ f] (counting-fetcher tract-stubs)
        row (first (data/rows f pl (assoc tract-request :builder-fn data/keyword-keys)))]
    (is (= "050" (:census/sumlevel (datafy/nav row :county (:county row)))))
    (is (= {"state" "06" "county" "087" "tract" "100100"}
           (datafy/nav row :GEOID (:GEOID row))))))

(deftest the-response-map-navigates-to-its-catalog-entry-and-its-level
  (let [[calls f] (counting-fetcher tract-stubs)
        r (data/fetch f pl tract-request)
        fetched @calls]
    (is (= ["dec" "pl"] (get (datafy/nav r :census/vintage (:census/vintage r)) "c_dataset")))
    (is (= "140" (:census/sumlevel (datafy/nav r :census/level (:census/level r)))))
    (is (< fetched @calls) "the catalog entry is fetched when nav asks for it")))

;; ---------------------------------------------------------------------------
;; Live, behind the guard

(deftest ^:live a-tract-query-returns-the-shape-the-design-names
  (if-let [c (helper/live-client)]
    (let [r (data/fetch c pl tract-request)]
      (is (= :rows (:census/outcome r)))
      (is (= ["NAME" "P1_001N" "state" "county" "tract" "GEOID"] (:census/columns r)))
      (is (< 1 (count (:census/rows r))))
      (is (= 11 (count (last (first (:census/rows r))))))
      (is (= "140" (-> r :census/level :census/sumlevel)))
      (is (= #:census{:kind :instant :at (LocalDate/parse "2020-04-01")} (:census/period r)))
      (is (str/includes? (:census/uri r) "key=REDACTED")))
    (is true "CENSUS_LIVE_TESTS is unset or no key is held")))

(deftest ^:live a-county-query-with-moe-returns-the-estimate-beside-its-margin
  (if-let [c (helper/live-client)]
    (let [rows (data/rows c acs5 {:census/sumlevel "050"
                                  :within          {:state "06"}
                                  :variables       ["NAME" "B19013_001E"]
                                  :moe             true})
          row (first rows)]
      (is (< 1 (count rows)))
      (is (contains? row "B19013_001E"))
      (is (contains? row "B19013_001M"))
      (is (= "06" (get row "state")))
      (is (= (str (get row "state") (get row "county")) (get row "GEOID")))
      (is (= "050" (:census/sumlevel (datafy/nav row "county" (get row "county"))))))
    (is true "CENSUS_LIVE_TESTS is unset or no key is held")))
