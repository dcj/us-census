(ns census.geography-test
  "Tests for the registry, the planner and the identifier parsers, against the geography documents and the block group GEO_ID captured 2026-12-21."
  (:require [census.cache :as cache]
            [census.geography :as geo]
            [census.helper :as helper]
            [census.schema :as schema]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malli.core :as m])
  (:import (clojure.lang ExceptionInfo)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.time LocalDate)))

;; ---------------------------------------------------------------------------
;; Fixtures

(def ^:private acs5-doc (delay (helper/fixture-json "acs5-2023-geography.json")))
(def ^:private dec-pl-doc (delay (helper/fixture-json "dec-pl-2020-geography.json")))

(def ^:private acs5 (delay (geo/registry @acs5-doc)))
(def ^:private dec-pl (delay (geo/registry @dec-pl-doc)))

(defn- fips-sumlevels
  "Returns the summary levels a geography.json document serves under one name,
  read from the document rather than from the registry."
  [doc level-name]
  (into #{} (comp (filter #(= level-name (get % "name")))
                  (map #(get % "geoLevelDisplay")))
        (get doc "fips")))

(defn- refusal
  "Returns the ex-info a thunk throws with :census/kind :geography, or nil."
  [f]
  (try (f) nil
       (catch ExceptionInfo e
         (when (= :geography (:census/kind (ex-data e))) e))))

;; ---------------------------------------------------------------------------
;; The registry

(deftest registry-is-keyed-on-summary-level
  (let [reg @acs5]
    (is (= (count (get @acs5-doc "fips")) (count reg)))
    (is (= (into #{} (map #(get % "geoLevelDisplay")) (get @acs5-doc "fips"))
           (set (keys reg))))
    (is (every? (fn [[k level]] (= k (:census/sumlevel level))) reg))))

(deftest registry-carries-the-fields-the-planner-reads
  (let [tract (get @acs5 "140")]
    (is (= "tract" (:census/name tract)))
    (is (= ["state" "county"] (:census/requires tract)))
    (is (= #{"county"} (:census/wildcard tract)))
    (testing "optionalWithWCFor is served as a single String"
      (is (= "county" (:census/optional-with-wc-for tract))))
    (testing "referenceDate is parsed"
      (is (= (LocalDate/parse "2023-01-01") (:census/reference-date tract))))
    (testing "the compiled :within schemas are cached beside the level"
      (is (m/schema? (get-in tract [:census/within-schema :census/strict])))
      (is (m/schema? (get-in tract [:census/within-schema :census/for-wildcard]))))))

(deftest a-name-is-not-a-key
  (let [collisions (fips-sumlevels @acs5-doc "county")]
    (is (> (count collisions) 1))
    (is (= collisions
           (into #{} (comp (filter #(= "county" (:census/name %)))
                           (map :census/sumlevel))
                 (vals @acs5))))))

(deftest registry-refuses-a-document-without-fips
  (is (thrown-with-msg? ExceptionInfo #"under `fips` as an array"
                        (geo/registry {"levels" []}))))

(def ^:private acs5-ds #:census{:dataset "acs/acs5" :vintage 2023})

(defn- entry-with-modified
  "Returns the acs5 catalog entry document with every entry's `modified` field set
  to m, which is how a reissued document reaches the cache."
  [m]
  (let [doc (helper/fixture-json "acs5-2023-catalog-entry.json")]
    (update doc "dataset" (partial mapv #(assoc % "modified" m)))))

(defn- document-fetcher
  "Returns a fetcher serving the acs5 catalog entry under `modified` m and the
  named geography document, counting what it answers by path."
  [cache-spec m geography counts]
  (helper/fetcher
   {:census/cache (cache/cache cache-spec)}
   (fn [request]
     (let [p (:census/path request)]
       (swap! counts update p (fnil inc 0))
       (is (false? (:census/keyed? request)))
       (helper/response
        {:status 200
         :headers {"content-type" "application/json;charset=utf-8"}
         :body (case p
                 "2023/acs/acs5.json"           (json/write-str (entry-with-modified m))
                 "2023/acs/acs5/geography.json" (helper/fixture-string geography))})))))

(deftest levels-fetches-once-and-caches-the-document
  (let [counts (atom {})
        f      (document-fetcher nil "2024-10-29 10:45:52.0" "acs5-2023-geography.json" counts)]
    (is (= (keys @acs5) (keys (geo/levels f acs5-ds))))
    (geo/levels f acs5-ds)
    (testing "the geography document is fetched once and served from the cache after"
      (is (= 1 (get @counts "2023/acs/acs5/geography.json"))))
    (testing "the catalog entry carrying `modified` is fetched once and held for the client"
      (is (= 1 (get @counts "2023/acs/acs5.json"))))))

(deftest within-naming-the-level-itself-says-where-the-code-goes
  (let [reg @acs5]
    (testing "a specific code is pointed at :census/for, by the spelling that works"
      (let [e (is (thrown? ExceptionInfo
                           (geo/plan reg {:level :county :within {:state "06" :county "087"}})))]
        (is (= :geography (:census/kind (ex-data e))))
        (is (str/includes? (ex-message e) ":within names 'county' itself"))
        (is (str/includes? (ex-message e) "{:census/for \"county:087\"}"))))
    (testing "a wildcard is pointed at dropping the key, since the level already wildcards"
      (let [e (is (thrown? ExceptionInfo
                           (geo/plan reg {:level :county :within {:state "06" :county "*"}})))]
        (is (str/includes? (ex-message e) "drop :county"))))
    (testing "a level that is not ambiguous reaches the same refusal"
      (let [e (is (thrown? ExceptionInfo
                           (geo/plan reg {:level :tract
                                          :within {:state "06" :county "087" :tract "010101"}})))]
        (is (str/includes? (ex-message e) ":within names 'tract' itself"))))
    (testing "and so does a request addressed by summary level"
      (let [e (is (thrown? ExceptionInfo
                           (geo/plan reg {:census/sumlevel "050"
                                          :within {:state "06" :county "087"}})))]
        (is (str/includes? (ex-message e) ":within names 'county' itself"))))
    (testing "the spellings it points at are the ones that plan"
      (is (= "state:06" (:census/in (geo/plan reg {:level :county :within {:state "06"}}))))
      (is (= "county:087" (:census/for (geo/plan reg {:census/for "county:087"
                                                      :census/in  "state:06"})))))))

(deftest a-reissued-document-replaces-the-one-on-disk
  (let [dir (str (Files/createTempDirectory "census-levels" (make-array FileAttribute 0)))]
    (testing "a persistent cache serves a second client over the same directory"
      (let [a (atom {})
            b (atom {})]
        (geo/levels (document-fetcher dir "2024-10-29 10:45:52.0" "acs5-2023-geography.json" a) acs5-ds)
        (geo/levels (document-fetcher dir "2024-10-29 10:45:52.0" "acs5-2023-geography.json" b) acs5-ds)
        (is (= 1 (get @a "2023/acs/acs5/geography.json")))
        (is (nil? (get @b "2023/acs/acs5/geography.json")))))
    (testing "a changed `modified` refetches, and the registry is the document served second"
      (let [c (atom {})
            reg (geo/levels (document-fetcher dir "2026-12-21 00:00:00.0"
                                              "dec-pl-2020-geography.json" c)
                            acs5-ds)]
        (is (= 1 (get @c "2023/acs/acs5/geography.json")))
        (is (= (keys (geo/registry (helper/fixture-json "dec-pl-2020-geography.json")))
               (keys reg)))))))

;; ---------------------------------------------------------------------------
;; resolve-level

(deftest resolve-level-munges-a-keyword-to-a-name
  (is (= "150" (:census/sumlevel (geo/resolve-level @acs5 :block-group))))
  (is (= "150" (:census/sumlevel (geo/resolve-level @acs5 :block_group))))
  (is (= "795" (:census/sumlevel (geo/resolve-level @acs5 :public-use-microdata-area))))
  (is (= "860" (:census/sumlevel (geo/resolve-level @acs5 :zip-code-tabulation-area)))))

(deftest resolve-level-refuses-an-unknown-level
  (let [e (refusal #(geo/resolve-level @acs5 :borough))]
    (is (some? e))
    (is (contains? (set (:census/levels (ex-data e))) :tract))))

(deftest resolve-level-refuses-an-ambiguous-level
  (let [e (refusal #(geo/resolve-level @acs5 :county))
        candidates (:census/candidates (ex-data e))]
    (is (some? e))
    (is (= (fips-sumlevels @acs5-doc "county")
           (into #{} (map :census/sumlevel) candidates)))
    (testing "every candidate is named with its requires chain"
      (is (every? #(re-find (re-pattern (:census/sumlevel %)) (ex-message e)) candidates))
      (is (every? (fn [{:census/keys [requires]}]
                    (every? #(str/includes? (ex-message e) %) requires))
                  candidates)))
    (testing "the caller answers with a summary level"
      (is (= "050" (get-in (geo/plan @acs5 #:census{:sumlevel "050"})
                           [:census/level :census/sumlevel])))))
  (let [e (refusal #(geo/resolve-level @acs5 :county-or-part))]
    (is (some? e))))

;; ---------------------------------------------------------------------------
;; The planner, and the four cases the live API decided 2026-12-21

(deftest planner-agrees-with-the-api-on-tract-in-state-wildcard
  (let [e (refusal #(geo/plan @acs5 {:level :tract :within {:state "*"}}))]
    (is (some? e))
    (testing "the refusal names the offending parent as the API's own message does"
      (is (str/includes? (ex-message e)
                         "wildcard not allowed for 'state' in geography hierarchy")))))

(deftest planner-agrees-with-the-api-on-tract-in-one-state
  (is (= #:census{:for "tract:*" :in "state:06" :components ["state" "county" "tract"]}
         (-> (geo/plan @acs5 {:level :tract :within {:state "06"}})
             (dissoc :census/level)))))

(deftest planner-agrees-with-the-api-on-block-group-missing-county
  (let [e (refusal #(geo/plan @acs5 {:level :block-group :within {:state "06"}}))]
    (is (some? e))
    (is (str/includes? (ex-message e) "county"))
    (is (str/includes? (ex-message e) "block group"))
    (testing "the dataset's own candidate hierarchies ride in ex-data"
      (is (= [#:census{:sumlevel "150" :requires ["state" "county" "tract"]}]
             (:census/candidates (ex-data e)))))))

(deftest planner-agrees-with-the-api-on-block-group-with-both-parents-wildcarded
  (is (= #:census{:for "block group:*"
                  :in "state:06 county:* tract:*"
                  :components ["state" "county" "tract" "block group"]}
         (-> (geo/plan @acs5 {:level :block-group
                              :within {:state "06" :county "*" :tract "*"}})
             (dissoc :census/level)))))

(deftest plan-orders-in-and-components-by-the-requires-chain
  (let [{:census/keys [in components level]}
        (geo/plan @dec-pl {:level :block :within {:tract "100100" :state "06" :county "087"}})]
    (is (= "state:06 county:087 tract:100100" in))
    (is (= ["state" "county" "tract" "block"] components))
    (is (= "100" (:census/sumlevel level)))
    (testing "the compiled schemas stay in the registry"
      (is (nil? (:census/within-schema level))))))

(deftest plan-refuses-a-parent-the-level-does-not-require
  (let [e (refusal #(geo/plan @acs5 {:level :tract :within {:state "06" :place "61042"}}))]
    (is (some? e))
    (is (str/includes? (ex-message e) "place"))))

(deftest plan-refuses-a-non-nesting-level-inside-a-parent
  (doseq [sumlevel ["860" "310"]]
    (let [level (get @acs5 sumlevel)
          e (refusal #(geo/plan @acs5 {:census/sumlevel sumlevel :within {:state "06"}}))]
      (is (nil? (:census/requires level)))
      (is (nil? (:census/wildcard level)))
      (is (some? e))
      (is (str/includes? (ex-message e) "relationship file"))))
  (testing "and permits it nationally"
    (is (= #:census{:for "zip code tabulation area:*"
                    :in nil
                    :components ["zip code tabulation area"]}
           (-> (geo/plan @acs5 {:level :zip-code-tabulation-area})
               (dissoc :census/level))))))

(deftest plan-refuses-an-unknown-summary-level
  (is (some? (refusal #(geo/plan @acs5 #:census{:sumlevel "999"})))))

(deftest validate-false-forwards-what-the-api-would-refuse
  (is (= #:census{:for "tract:*" :in "state:*" :components ["state" "county" "tract"]}
         (-> (geo/plan @acs5 {:level :tract :within {:state "*"} :validate false})
             (dissoc :census/level))))
  (is (= #:census{:for "zip code tabulation area:*"
                  :in nil
                  :components ["zip code tabulation area"]}
         (-> (geo/plan @acs5 {:level :zip-code-tabulation-area
                              :within {:state "06"}
                              :validate false})
             (dissoc :census/level)))))

(deftest plan-passes-verbatim-addressing-through-untouched
  (testing ":census/for and :census/in"
    (is (= #:census{:for "tract:010100" :in "state:06 county:075" :components nil}
           (geo/plan @acs5 #:census{:for "tract:010100" :in "state:06 county:075"}))))
  (testing ":census/ucgid, which returns no component columns"
    (is (= #:census{:ucgid "0500000US06087" :components nil}
           (geo/plan @acs5 #:census{:ucgid "0500000US06087"}))))
  (testing "neither is validated"
    (is (= #:census{:for "nonesuch:*" :in "state:*" :components nil}
           (geo/plan @acs5 #:census{:for "nonesuch:*" :in "state:*"})))))

;; ---------------------------------------------------------------------------
;; The planner against a model, generated from the registry's own levels

(defn- model-refuses?
  "What the model says of a :within map: a level that does not nest refuses every
  parent, a parent outside the requires chain is refused, a required parent other
  than the one optional under a wildcard `for` may not be omitted, and the
  wildcard is a value only at a parent in the level's wildcard set."
  [level within]
  (let [{:census/keys [requires wildcard optional-with-wc-for]} level
        by-key (into {} (map (juxt schema/level-key identity)) requires)]
    (boolean
     (or (and (seq within) (empty? requires) (empty? wildcard))
         (some #(not (contains? by-key %)) (keys within))
         (some (fn [nm] (and (not= nm optional-with-wc-for)
                             (not (contains? within (schema/level-key nm)))))
               requires)
         (some (fn [[k v]] (and (= "*" v) (not (contains? (set wildcard) (get by-key k)))))
               within)))))

(defn- within-gen
  "Generates a :within map for one level: every parent in its requires chain is
  absent, the wildcard, or a code, and a level with no chain is offered a parent
  it does not carry."
  [level]
  (let [requires (:census/requires level)]
    (if (empty? requires)
      (gen/elements [{} {:state "06"}])
      (gen/fmap (fn [choices]
                  (into {}
                        (keep (fn [[nm c]] (when c [(schema/level-key nm) c])))
                        (map vector requires choices)))
                (apply gen/tuple (repeat (count requires)
                                         (gen/elements [nil "*" "06"])))))))

(deftest planner-refusal-agrees-with-the-model
  (doseq [reg [@acs5 @dec-pl]]
    (let [result (tc/quick-check
                  200
                  (prop/for-all
                   [[level within] (gen/let [level (gen/elements (vals reg))
                                             within (within-gen level)]
                                     [level within])]
                   (= (model-refuses? level within)
                      (some? (refusal #(geo/plan reg {:census/sumlevel (:census/sumlevel level)
                                                      :within within}))))))]
      (is (:pass? result) (pr-str result)))))

;; ---------------------------------------------------------------------------
;; Identifiers

(deftest parse-geoid-by-the-published-widths
  (is (= {"state" "06"} (geo/parse-geoid "040" "06")))
  (is (= {"state" "06" "county" "087"} (geo/parse-geoid "050" "06087")))
  (is (= {"state" "06" "county" "087" "tract" "100100"}
         (geo/parse-geoid "140" "06087100100")))
  (is (= {"state" "06" "county" "087" "tract" "100100" "block group" "1"}
         (geo/parse-geoid "150" "060871001001")))
  (testing "a 15-digit block GEOID"
    (is (= {"state" "06" "county" "087" "tract" "100100" "block" "1001"}
           (geo/parse-geoid "100" "060871001001001"))))
  (testing "the one-character block suffix rides on the block field"
    (is (= {"state" "06" "county" "087" "tract" "100100" "block" "1001A"}
           (geo/parse-geoid "100" "060871001001001A"))))
  (is (= {"state" "06" "congressional district" "01"} (geo/parse-geoid "500" "0601"))))

(deftest parse-geoid-returns-nil-rather-than-guessing
  (testing "a summary level the width table does not carry"
    (is (nil? (geo/parse-geoid "740" "06087")))
    (is (nil? (geo/parse-geoid "155" "0608761042"))))
  (testing "a GEOID whose length is not that level's own"
    (is (nil? (geo/parse-geoid "050" "0608")))
    (is (nil? (geo/parse-geoid "050" "060871")))
    (is (nil? (geo/parse-geoid "100" "06087100100100A1")))))

(deftest parse-geoidfq-keeps-the-variant
  (is (= #:census{:sumlevel "050"
                  :variant "00"
                  :component "00"
                  :geoid "06087"
                  :components {"state" "06" "county" "087"}}
         (geo/parse-geoidfq "0500000US06087")))
  (is (= #:census{:sumlevel "150"
                  :variant "00"
                  :component "00"
                  :geoid "060871001001"
                  :components {"state" "06" "county" "087"
                               "tract" "100100" "block group" "1"}}
         (geo/parse-geoidfq "1500000US060871001001")))
  (testing "the variant says which boundary set a congressional district belongs to"
    (is (= #:census{:sumlevel "500"
                    :variant "19"
                    :component "00"
                    :geoid "0601"
                    :components {"state" "06" "congressional district" "01"}}
           (geo/parse-geoidfq "5001900US0601")))))

(deftest parse-geoidfq-agrees-with-the-geo-id-the-api-served
  (let [[columns row] (helper/fixture-json "resp-acs5-2023-blockgroup-geoid.json")
        cells (zipmap columns row)
        parsed (geo/parse-geoidfq (get cells "GEO_ID"))]
    (is (= (select-keys cells ["state" "county" "tract" "block group"])
           (:census/components parsed)))
    (is (= "150" (:census/sumlevel parsed)))))

(deftest parse-geoidfq-returns-nil-on-a-prefix-it-does-not-recognize
  (is (nil? (geo/parse-geoidfq "060871001001")))
  (is (nil? (geo/parse-geoidfq "US06087")))
  (is (nil? (geo/parse-geoidfq nil))))
