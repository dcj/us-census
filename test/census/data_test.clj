(ns census.data-test
  "Tests for the data call: the ordered header, the 204 outcome, the row
  builders, the chunk stitch, the derived GEOID column and the row metadata."
  (:require [census.client :as client]
            [census.data :as data]
            [census.helper :as helper]
            [census.variables :as variables]
            [clojure.data.json :as json]
            [clojure.datafy :as datafy]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk])
  (:import (clojure.lang ExceptionInfo IReduceInit)
           (java.time LocalDate)
           (java.util.concurrent CountDownLatch TimeUnit)))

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

(defn- table-body
  "One chunk of a table whose value columns are derived from the recorded county
  response's own geography, over the columns named. Every chunk after the first
  serves its rows in reverse order, so a recombination by position cannot pass."
  [columns reverse?]
  (let [rows (cond-> county-geography reverse? rseq)]
    (json/write-str
     (into [(into (vec columns) ["state" "county"])]
           (map (fn [[state county]]
                  (into (mapv #(str % "-" state county) columns) [state county])))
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
            (ok (table-body gets reverse?))))))]))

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
;; A group in the get list

(def ^:private group-item "group(P1)")

(def ^:private group-columns
  "The variables 2020/dec/pl's own groups/P1.json carries, in the order the
  recorded response to get=group(P1) serves them."
  (let [named (set (keys (get (helper/fixture-json "dec-pl-2020-group-P1.json") "variables")))]
    (filterv named (first (helper/fixture-json "resp-dec-pl-2020-group-P1.json")))))

(defn- group-request
  [variables]
  {:level :county :within {:state "06"} :variables variables})

(defn- group-fetcher
  "Returns [calls fetcher] over the same table as `wide-fetcher`, where a get
  item addressing P1 is served as every variable that group's own document
  carries, which is how the API answers one."
  []
  (let [calls      (atom 0)
        data-calls (atom 0)]
    [calls
     (helper/fetcher
      (fn [{:census/keys [path query]}]
        (swap! calls inc)
        (cond
          (str/ends-with? path "geography.json") (ok-fixture "dec-pl-2020-geography.json")
          (str/ends-with? path "groups/P1.json") (ok-fixture "dec-pl-2020-group-P1.json")
          :else
          (let [reverse? (< 1 (swap! data-calls inc))
                columns  (into [] (mapcat #(if (= group-item %) group-columns [%]))
                               (str/split (get query "get") #","))]
            (ok (table-body columns reverse?))))))]))

(deftest a-group-is-read-before-the-request-and-answers-the-group-s-own-columns
  (let [log  (atom [])
        base (second (counting-fetcher
                      {"2020/dec/pl/geography.json" (ok-fixture "dec-pl-2020-geography.json")
                       "2020/dec/pl/groups/P1.json" (ok-fixture "dec-pl-2020-group-P1.json")
                       "2020/dec/pl"                (ok-fixture "resp-dec-pl-2020-group-P1.json")}))
        f    (helper/fetcher (fn [request]
                               (swap! log conj [(:census/path request)
                                                (get (:census/query request) "get")])
                               (client/-fetch base request)))
        r    (data/fetch f pl (group-request [group-item]))
        [header served] (helper/fixture-json "resp-dec-pl-2020-group-P1.json")]
    (testing "the group document is read first, and the group is one item of the get list"
      (is (= ["2020/dec/pl/groups/P1.json" nil] (first @log)))
      (is (= ["2020/dec/pl" group-item] (last @log))))
    (testing "the columns are the group's own, then the geography, then the derived GEOID"
      (is (= (conj (vec header) "GEOID") (:census/columns r)))
      (is (= group-columns (vec (take (count group-columns) (:census/columns r)))))
      (is (= ["state" "county" "GEOID"] (vec (take-last 3 (:census/columns r))))))
    (testing "the rows are the API's own, with the GEOID appended"
      (is (= (conj (vec served) "06087") (first (:census/rows r))))
      (is (some nil? (first (:census/rows r))) "a JSON null in an annotation column stays nil"))))

(deftest a-group-beside-a-plain-variable-is-one-chunk
  (let [[_ f] (group-fetcher)
        r     (data/fetch f pl (group-request [group-item "V001"]))]
    (is (= 1 (:census/requests r)))
    (is (= (into (vec group-columns) ["V001" "state" "county" "GEOID"]) (:census/columns r)))
    (is (= "V001-06001" (get (zipmap (:census/columns r) (first (:census/rows r))) "V001")))))

(deftest a-group-beside-enough-variables-to-chunk-is-stitched-on-the-group-document
  (let [asked        (into [group-item] wide-variables)
        [_ f]        (group-fetcher)
        stitched     (data/rows f pl (group-request asked))
        [_ f1]       (group-fetcher)
        first-chunk  (data/rows f1 pl (group-request (subvec asked 0 50)))
        [_ f2]       (group-fetcher)
        second-chunk (data/rows f2 pl (group-request (subvec asked 50)))
        by-geoid     (fn [rows column]
                       (into {} (map (juxt #(get % "GEOID") #(get % column))) rows))]
    (testing "every column of either chunk carries what a single-chunk fetch of it gives,
             per geography"
      (doseq [v (into (vec group-columns) (subvec asked 1 50))]
        (is (= (by-geoid first-chunk v) (by-geoid stitched v)) v))
      (doseq [v (subvec asked 50)]
        (is (= (by-geoid second-chunk v) (by-geoid stitched v)) v)))
    (testing "the geography columns the server added are carried once, and join the chunks"
      (is (= (count county-geography) (count stitched)))
      (is (= (into (set group-columns) (into #{"state" "county" "GEOID"} wide-variables))
             (set (keys (first stitched)))))
      (is (= (set (map (fn [[s c]] (str s c)) county-geography))
             (set (map #(get % "GEOID") stitched)))))))

(deftest the-get-cap-counts-a-group-as-the-one-item-it-is
  (testing "a group and forty nine variables are one request"
    (let [[_ f] (group-fetcher)
          r (data/fetch f pl (group-request (into [group-item] (subvec wide-variables 0 49))))]
      (is (= 1 (:census/requests r)))))
  (testing "a group and fifty are two"
    (let [[_ f] (group-fetcher)
          r (data/fetch f pl (group-request (into [group-item] (subvec wide-variables 0 50))))]
      (is (= 2 (:census/requests r))))))

(deftest two-groups-are-refused-before-anything-is-sent
  (let [[calls f] (counting-fetcher {})
        e (is (thrown? ExceptionInfo
                       (data/fetch f pl (group-request [group-item "group(P2)"]))))]
    (is (= ["P1" "P2"] (:census/groups (ex-data e))))
    (is (str/includes? (ex-message e) "\"P1\" and \"P2\""))
    (is (= 0 @calls))
    (testing "and on the reducible, which sends nothing either"
      (is (thrown? ExceptionInfo
                   (into [] (data/reducible f pl (group-request [group-item "group(P2)"])))))
      (is (= 0 @calls)))))

(deftest a-group-the-dataset-serves-no-document-for-is-refused-naming-it
  (let [[calls f] (counting-fetcher {"2020/dec/pl/groups/NOPE.json" not-found})
        e (is (thrown? ExceptionInfo (data/fetch f pl (group-request ["group(NOPE)"]))))]
    (is (= "NOPE" (:census/group (ex-data e))))
    (is (str/includes? (ex-message e) "2020/dec/pl"))
    (is (str/includes? (ex-message e) "\"NOPE\""))
    (is (= 1 @calls) "the group document, and no data request")))

;; ---------------------------------------------------------------------------
;; Splitting a deep geography

(def ^:private split-state "06")

(def ^:private split-counties ["001" "003" "005"])

(def ^:private split-position
  "Where each county falls in the order the enumeration serves them."
  (into {} (map-indexed (fn [i c] [c i])) split-counties))

(def ^:private split-tracts ["000100" "000200"])

(def ^:private enumeration-requests
  "The one request listing the counties, sent before any tract request."
  1)

(def ^:private split-request
  {:level     :tract
   :within    {:state split-state}
   :variables ["NAME" "P1_001N"]
   :chunk-by  :county})

(defn- enumeration-body
  []
  (json/write-str
   (into [["NAME" "state" "county"]]
         (map (fn [c] [(str "County " c) split-state c]))
         split-counties)))

(defn- split-body
  "The tracts of each county named, over whatever get list arrived, each value
  naming its own variable and its own tract, so a recombination by position
  cannot pass."
  [gets counties reverse?]
  (json/write-str
   (into [(into (vec gets) ["state" "county" "tract"])]
         (for [county counties
               tract  (cond-> split-tracts reverse? rseq)]
           (into (mapv #(str % "-" split-state county tract) gets)
                 [split-state county tract])))))

(defn- county-of
  "Returns the county code an `in` predicate pins."
  [in-pred]
  (second (re-find #"county:(\S+)" (str in-pred))))

(def ^:private serial
  "What a client built with {:concurrency 1} carries: one geography chunk request
  in flight, which is the interleaving a test of the chunk-by-chunk handover
  asserts."
  #:census{:concurrency 1})

(def ^:private bounds
  "The bounds every test of the bound runs under: the serial case, one below the
  chunk count and one above it."
  [1 2 4])

(defn- split-fetcher
  "Returns [log fetcher] over one state whose counties each serve their own
  tracts: a county request enumerates them, a tract request pinned to a county
  answers that county's rows over whatever get list arrived, and an unpinned one
  answers every county's, which is the query a split replaces. Every variable
  chunk after an `in` predicate's first serves its rows reversed, so a stitch by
  position cannot pass. `absent` names the counties that answer 204, and `base`
  is merged into the fetcher, which is how a test pins the concurrency bound. The
  log carries one entry per data request, in the order they were sent."
  ([] (split-fetcher #{} {}))
  ([absent] (split-fetcher absent {}))
  ([absent base]
   (let [log    (atom [])
         chunks (atom {})]
     [log
      (helper/fetcher
       base
       (fn [{:census/keys [path query]}]
         (if (str/ends-with? path "geography.json")
           (ok-fixture "dec-pl-2020-geography.json")
           (let [gets (str/split (get query "get") #",")
                 in   (get query "in")]
             (swap! log conj {:for (get query "for") :in in :get gets})
             (if (= "county:*" (get query "for"))
               (ok (enumeration-body))
               (let [county   (county-of in)
                     counties (if county [county] split-counties)
                     n        (get (swap! chunks update in (fnil inc 0)) in)]
                 (if (every? absent counties)
                   no-rows
                   (ok (split-body gets (remove absent counties) (< 1 n))))))))))])))

(defn- gated-fetcher
  "Returns [state fetcher] over the same state, where every tract request reports
  itself in flight and then waits until `overlap` of them are, the last of which
  opens the gate for all. That is what makes an overlap observable without a
  clock: the first batch of requests one execution starts is the bound itself, so
  the batch releases itself and nothing waits on timing. :peak is the most that
  were ever in flight at one time and :sent is every county asked."
  [overlap base]
  (let [state (atom {:in-flight 0 :peak 0 :sent []})
        gate  (CountDownLatch. 1)
        enter (fn [county]
                (let [{:keys [in-flight]}
                      (swap! state (fn [{:keys [in-flight peak sent]}]
                                     {:in-flight (inc in-flight)
                                      :peak      (max peak (inc in-flight))
                                      :sent      (conj sent county)}))]
                  (when (<= overlap in-flight) (.countDown gate))))]
    [state
     (helper/fetcher
      base
      (fn [{:census/keys [path query]}]
        (cond
          (str/ends-with? path "geography.json") (ok-fixture "dec-pl-2020-geography.json")
          (= "county:*" (get query "for"))       (ok (enumeration-body))
          :else
          (let [county (county-of (get query "in"))]
            (try
              (enter county)
              ;; The timeout is a bound on a failing run and not a wait any
              ;; passing run reaches: an execution that does not overlap leaves
              ;; the peak below the bound and the assertion says so.
              (.await gate 10 TimeUnit/SECONDS)
              (ok (split-body (str/split (get query "get") #",") [county] false))
              (finally
                (swap! state update :in-flight dec)))))))]))

(defn- counting-builder
  "A :builder-fn counting the rows built, which happens on the thread reducing."
  [built]
  (fn [columns]
    (let [build (data/string-keys columns)]
      (fn [row] (swap! built inc) (build row)))))

(defn- refusing-fetcher
  "A fetcher that fails the test if any request at all reaches it."
  []
  (helper/fetcher (fn [request]
                    (throw (ex-info "a request was sent for a query that is refused locally"
                                    #:census{:kind :sent :path (:census/path request)})))))

(deftest reducible-hands-a-chunk-over-before-the-rest-of-the-query-is-sent
  (let [[log f]  (split-fetcher #{} serial)
        at-first (volatile! nil)
        counted  (reduce (fn [n row]
                           (when-not @at-first
                             (vreset! at-first {:sent (count @log) :county (get row "county")}))
                           (inc n))
                         0
                         (data/reducible f pl split-request))]
    (is (= (* (count split-counties) (count split-tracts)) counted))
    (is (= (+ enumeration-requests (count split-counties)) (count @log))
        "the enumeration and one request per county")
    (testing "the step function saw a row before the whole query had been sent"
      (is (= (first split-counties) (:county @at-first)))
      (is (= (inc enumeration-requests) (:sent @at-first)))
      (is (< (:sent @at-first) (count @log))))))

(deftest one-geography-chunk-is-held-at-a-time-at-a-bound-of-one
  (let [[log f] (split-fetcher #{} serial)
        seen    (atom [])]
    (reduce (fn [_ row] (swap! seen conj [(get row "county") (count @log)]) nil)
            nil
            (data/reducible f pl split-request))
    (is (= (* (count split-counties) (count split-tracts)) (count @seen)))
    (testing "a row arrives with its own county's request the last one sent, so no later county's
             rows have been built"
      (doseq [[county sent] @seen]
        (is (= (+ enumeration-requests (inc (split-position county))) sent)
            (str "a row of county " county))))))

(deftest a-geography-chunk-s-variable-chunks-are-all-sent-before-its-first-row
  (let [variables (mapv #(format "V%03d" %) (range 1 52))
        [log f]   (split-fetcher #{} serial)
        at-first  (volatile! nil)
        rows      (into [] (map (fn [row]
                                  (when-not @at-first (vreset! at-first (count @log)))
                                  row))
                        (data/reducible f pl (assoc split-request :variables variables)))]
    (testing "a straddling get list is two requests per county, both sent before that county's rows"
      (is (= (+ enumeration-requests (* 2 (count split-counties))) (count @log)))
      (is (= (+ enumeration-requests 2) @at-first)))
    (testing "every variable follows its own geography across the stitch"
      (is (= (* (count split-counties) (count split-tracts)) (count rows)))
      (doseq [row rows
              v   variables]
        (is (= (str v "-" (get row "GEOID")) (get row v)))))))

(deftest a-chunk-answering-204-contributes-no-rows-and-stops-nothing
  (doseq [bound bounds]
    (testing (str "at a bound of " bound)
      (let [absent  (first split-counties)
            [log f] (split-fetcher #{absent} #:census{:concurrency bound})
            rows    (data/rows f pl split-request)]
        (is (= (+ enumeration-requests (count split-counties)) (count @log))
            "every county was still asked")
        (is (= (rest split-counties) (distinct (map #(get % "county") rows)))
            "and the counties that answered rows are in the order they were enumerated")
        (is (= (* (dec (count split-counties)) (count split-tracts)) (count rows)))))))

(deftest every-chunk-answering-204-is-the-no-rows-outcome
  (let [[_ f] (split-fetcher (set split-counties))
        e     (is (thrown? ExceptionInfo (data/rows f pl split-request)))]
    (is (= :no-rows (:census/kind (ex-data e))))
    (is (= "tract:*" (-> (ex-data e) :census/plan :census/for))))
  (let [[log f] (split-fetcher (set split-counties))]
    (is (nil? (data/rows f pl (assoc split-request :on-absent :nil))))
    (is (= (+ enumeration-requests (count split-counties)) (count @log)))))

(deftest the-request-count-is-what-was-sent
  (testing "fetch counts the variable chunks of its one geography"
    (let [[log f] (split-fetcher)
          r (data/fetch f pl {:level     :tract
                              :within    {:state split-state :county (first split-counties)}
                              :variables ["NAME" "P1_001N"]})]
      (is (= 1 (count @log)))
      (is (= (count @log) (:census/requests r)))))
  (testing "a split execution counts the enumeration with the chunks"
    (let [[log f] (split-fetcher (set split-counties))
          e (is (thrown? ExceptionInfo (data/rows f pl split-request)))]
      (is (= (+ enumeration-requests (count split-counties)) (count @log)))
      (is (= (count @log) (:census/requests (ex-data e)))))))

(deftest chunk-by-refuses-what-this-library-cannot-split
  (testing "a parent outside the level's requires chain, before a data request"
    (let [[log f] (split-fetcher)
          e (is (thrown? ExceptionInfo (data/rows f pl (assoc split-request :chunk-by :place))))]
      (is (= :data (:census/kind (ex-data e))))
      (is (str/includes? (ex-message e) ":chunk-by :place"))
      (is (str/includes? (ex-message e) "\"state\", \"county\""))
      (is (empty? @log))))
  (testing "a parent :within already pins, before anything is sent"
    (let [e (is (thrown? ExceptionInfo
                         (data/rows (refusing-fetcher) pl
                                    (assoc split-request
                                           :within {:state split-state :county "001"}))))]
      (is (= :data (:census/kind (ex-data e))))
      (is (str/includes? (ex-message e) "already pinned to \"001\""))))
  (testing "a parent named as the wildcard is every one of them, so it splits"
    (let [[log f] (split-fetcher)
          rows    (data/rows f pl (assoc split-request
                                         :within {:state split-state :county "*"}))]
      (is (seq rows))
      (is (= (set (map #(get % "county") (data/rows (second (split-fetcher)) pl split-request)))
             (set (map #(get % "county") rows)))
          "the wildcard split covers the same counties the unpinned split does")
      (is (< 1 (count @log)) "and it is more than one request")))
  (testing "a verbatim for predicate, whose hierarchy this library does not know"
    (let [e (is (thrown? ExceptionInfo
                         (data/rows (refusing-fetcher) pl
                                    {:census/for "tract:*" :census/in "state:06"
                                     :variables  ["NAME"]  :chunk-by  :county})))]
      (is (= :data (:census/kind (ex-data e))))
      (is (str/includes? (ex-message e) ":census/for"))))
  (testing "a ucgid request, for the same reason"
    (let [e (is (thrown? ExceptionInfo
                         (data/rows (refusing-fetcher) pl
                                    {:census/ucgid "0500000US06087"
                                     :variables    ["NAME"] :chunk-by :county})))]
      (is (= :data (:census/kind (ex-data e))))
      (is (str/includes? (ex-message e) ":census/ucgid")))))

(deftest fetch-refuses-chunk-by-and-names-the-calls-that-take-it
  (let [e (is (thrown? ExceptionInfo
                       (data/fetch (refusing-fetcher) pl (assoc tract-request :chunk-by :county))))]
    (is (= :data (:census/kind (ex-data e))))
    (is (str/includes? (ex-message e) "census.data/reducible"))
    (is (str/includes? (ex-message e) "census.data/rows"))))

;; ---------------------------------------------------------------------------
;; The concurrency bound

(deftest the-bound-is-how-many-chunk-requests-are-in-flight
  (doseq [bound bounds]
    (testing (str "at a bound of " bound)
      (let [overlap   (min bound (count split-counties))
            [state f] (gated-fetcher overlap #:census{:concurrency bound})
            rows      (data/rows f pl split-request)]
        (is (= overlap (:peak @state))
            "the most in flight at once is the bound, or every chunk where there are fewer")
        (is (= (< 1 bound) (< 1 (:peak @state)))
            "a bound above one overlaps its requests and a bound of one does not")
        (is (= (count split-counties) (count (:sent @state))) "every county was asked")
        (is (= (* (count split-counties) (count split-tracts)) (count rows)))))))

(deftest the-chunk-threads-are-daemons-and-the-pool-does-not-outlive-the-fold
  (let [named?  (fn [^Thread t] (str/starts-with? (.getName t) "census-chunk"))
        threads #(filterv named? (keys (Thread/getAllStackTraces)))
        [_ f]   (split-fetcher #{} #:census{:concurrency 4})
        rows    (data/rows f pl split-request)]
    (is (seq rows))
    (testing "a thread the fold started holds no JVM open: clojure.core/future would
             run these on the agent send-off pool, whose threads are not daemons"
      (is (every? #(.isDaemon ^Thread %) (threads))))
    (testing "and the pool is shut down, so the threads it started are on their way out"
      (is (not-any? #(= Thread$State/RUNNABLE (.getState ^Thread %)) (threads))))))

(deftest every-bound-gives-the-same-rows-in-the-same-order
  (let [unsplit  (data/rows (second (split-fetcher)) pl (dissoc split-request :chunk-by))
        by-bound (mapv (fn [bound]
                         (data/rows (second (split-fetcher #{} #:census{:concurrency bound}))
                                    pl split-request))
                       bounds)]
    (is (= (* (count split-counties) (count split-tracts)) (count unsplit)))
    (testing "a bound of one gives the rows of the query the split replaces, in that order"
      (is (= unsplit (first by-bound))))
    (testing "and every other bound gives those, because the chunks are consumed in plan order"
      (is (apply = unsplit by-bound)))))

(deftest a-chunk-that-throws-reaches-the-caller-and-the-rest-are-abandoned
  (let [bound    2
        failing  (first split-counties)
        arrived  (CountDownLatch. 1)
        blocked  (CountDownLatch. 1)
        released (CountDownLatch. 1)
        log      (atom [])
        f (helper/fetcher
           #:census{:concurrency bound}
           (fn [{:census/keys [path query]}]
             (cond
               (str/ends-with? path "geography.json") (ok-fixture "dec-pl-2020-geography.json")
               (= "county:*" (get query "for"))       (ok (enumeration-body))
               :else
               (let [county (county-of (get query "in"))]
                 (swap! log conj county)
                 (if (= failing county)
                   ;; Answered only once the chunk behind it is in flight, so what
                   ;; the reduce abandons is a request that had already started.
                   (do (.await arrived 10 TimeUnit/SECONDS) not-found)
                   (try
                     (.countDown arrived)
                     ;; Nothing opens this gate: only an interrupt leaves it, and
                     ;; the timeout is a bound on a failing run.
                     (.await blocked 10 TimeUnit/SECONDS)
                     (ok (split-body (str/split (get query "get") #",") [county] false))
                     (catch InterruptedException e
                       (.countDown released)
                       (throw e))))))))
        e (is (thrown? ExceptionInfo (data/rows f pl split-request)))]
    (testing "the chunk's own exception reaches the caller, not one wrapping it"
      (is (= :not-found (:census/kind (ex-data e)))))
    (testing "the chunk still in flight was canceled rather than left running"
      (is (.await released 10 TimeUnit/SECONDS)))
    (testing "and the chunks behind the bound were never sent"
      (is (= bound (count @log)))
      (is (= (set (take bound split-counties)) (set @log))))))

(deftest reduced-sends-as-many-chunk-requests-as-the-bound-and-no-more
  (doseq [bound bounds]
    (testing (str "at a bound of " bound)
      (let [overlap   (min bound (count split-counties))
            [state f] (gated-fetcher overlap #:census{:concurrency bound})
            rows      (into [] (take 1) (data/reducible f pl split-request))]
        (is (= 1 (count rows)))
        (is (= (first split-counties) (get (first rows) "county"))
            "the first row is the first chunk's, whatever answered first")
        (is (= overlap (count (:sent @state)))
            "the requests already in flight went out and the chunks behind them did not")))))

(deftest no-row-of-a-chunk-the-fold-never-reaches-is-built
  (doseq [bound bounds]
    (testing (str "at a bound of " bound)
      (let [built   (atom 0)
            overlap (min bound (count split-counties))
            [state f] (gated-fetcher overlap #:census{:concurrency bound})
            rows    (into [] (take 1)
                          (data/reducible f pl (assoc split-request
                                                      :builder-fn (counting-builder built))))]
        (is (= 1 (count rows)))
        (is (= overlap (count (:sent @state))) "the chunks the bound fetched ahead")
        (is (<= 1 @built (count split-tracts))
            "a row was built for the chunk the fold reached and for no chunk behind it")))))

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

(deftest ^:live geoinfo-answers-area-and-a-representative-point
  (if-let [c (helper/live-client)]
    ;; geoinfo is a dataset of its own at <vintage>/geoinfo, so the attributes
    ;; design.md section 8 rests the no-shapefile argument on need no geometry
    ;; code: they are columns of an ordinary data call.
    (let [gi   #:census{:dataset "geoinfo" :vintage 2023}
          cols ["NAME" "AREALAND" "AREAWATR" "INTPTLAT" "INTPTLON"]
          row  (first (filter #(= "087" (get % "county"))
                              (data/rows c gi {:level   :county
                                               :within  {:state "06"}
                                               :variables cols})))]
      (is (some? row) "Santa Cruz County is among the counties geoinfo serves")
      (doseq [col cols]
        (is (some? (get row col)) (str "geoinfo serves " col)))
      (is (= "06087" (get row "GEOID"))))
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

(deftest ^:live a-group-beside-enough-variables-to-chunk-answers-rows
  (if-let [c (helper/live-client)]
    (let [expansion (keys (variables/group c pl "P1"))
          ;; Enough plain variables beside the group to force a second chunk,
          ;; taken from the group's own document so no count is written down.
          names     (into [] (comp (filter #(re-matches #"P1_\d+N" %)) (take 60))
                          (sort expansion))
          request   {:level :county :within {:state "06"}}
          r         (data/fetch c pl (assoc request :variables (into ["group(P1)"] names)))
          cols      (:census/columns r)
          ;; One value per name per row, read positionally, so a name the request
          ;; asked for twice is checked for agreeing with itself.
          values-of (fn [row nm]
                      (into #{} (keep-indexed (fn [i col] (when (= nm col) (nth row i)))) cols))
          geoid-at  (fn [row] (nth row (.indexOf ^java.util.List cols "GEOID")))]
      (is (< 50 (count names)) "more plain variables than the get cap, so the request chunks")
      (is (= :rows (:census/outcome r)))
      (is (= 2 (:census/requests r)))
      (is (< 1 (count (:census/rows r))) "more than one geography, so a positional join cannot pass")
      (testing "every variable the group document carries is a column"
        (is (every? (set cols) expansion)))
      (testing "a name asked for twice carries one value in every row"
        (doseq [row (:census/rows r)
                nm  names]
          (is (= 2 (count (filter #{nm} cols))) nm)
          (is (= 1 (count (values-of row nm))) (str nm " of " (geoid-at row)))))
      (testing "and each group variable equals what a fetch of that variable alone gives"
        (let [sample (into [] (comp (filter #(re-matches #"P1_\d+N" %)) (take 3)) (sort expansion))
              alone  (data/rows c pl (assoc request :variables (into ["NAME"] sample)))
              by-geoid (into {} (map (juxt #(get % "GEOID") identity)) alone)]
          (doseq [row (:census/rows r)
                  nm  sample]
            (is (= (get (by-geoid (geoid-at row)) nm) (first (values-of row nm)))
                (str nm " of " (geoid-at row)))))))
    (is true "CENSUS_LIVE_TESTS is unset or no key is held")))

(deftest ^:live a-split-query-returns-what-the-unsplit-query-returns
  (if-let [c (helper/live-client)]
    (let [request {:level :tract :within {:state "10"} :variables ["NAME" "P1_001N"]}
          whole   (data/rows c pl request)
          split   (data/rows c pl (assoc request :chunk-by :county))]
      (is (< 1 (count whole)))
      (is (= (count whole) (count split)))
      (is (= (into {} (map (juxt #(get % "GEOID") #(get % "P1_001N"))) whole)
             (into {} (map (juxt #(get % "GEOID") #(get % "P1_001N"))) split))))
    (is true "CENSUS_LIVE_TESTS is unset or no key is held")))
