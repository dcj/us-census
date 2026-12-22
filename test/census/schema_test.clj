(ns census.schema-test
  "Tests for the Malli layer, against the geography, catalog, variable and group documents captured 2026-12-21."
  (:require [clojure.test :refer [deftest is testing]]
            [census.helper :as helper]
            [census.schema :as schema]
            [malli.core :as m]
            [malli.generator :as mg]))

;; ---------------------------------------------------------------------------
;; Fixtures

(def ^:private acs5-geography
  (delay (helper/fixture-json "acs5-2023-geography.json")))

(def ^:private dec-pl-geography
  (delay (helper/fixture-json "dec-pl-2020-geography.json")))

(defn- fips
  "Returns the `fips` entries of a geography.json document."
  [doc]
  (get doc "fips"))

(defn- fips-entry
  "Returns the one `fips` entry a geography.json document serves at a summary
  level."
  [doc sumlevel]
  (first (filter #(= sumlevel (get % "geoLevelDisplay")) (fips doc))))

(defn- level
  "Returns the registry entry `census.geography` builds from a `fips` entry,
  built here so this test requires nothing of the library but the schemas."
  [entry]
  (cond-> #:census{:sumlevel (get entry "geoLevelDisplay")
                   :name (get entry "name")}
    (get entry "requires") (assoc :census/requires (get entry "requires"))
    (get entry "wildcard") (assoc :census/wildcard (set (get entry "wildcard")))
    (get entry "optionalWithWCFor") (assoc :census/optional-with-wc-for
                                           (get entry "optionalWithWCFor"))
    (get entry "referenceDate") (assoc :census/reference-date
                                       (java.time.LocalDate/parse (get entry "referenceDate")))))

(defn- acs5-level [sumlevel] (level (fips-entry @acs5-geography sumlevel)))

(defn- date [s] (java.time.LocalDate/parse s))

;; ---------------------------------------------------------------------------
;; within-schema

(deftest within-schema-tract
  (let [tract (acs5-level "140")
        strict (schema/within-schema tract)]
    (testing "the fixture's tract entry is the one the four probed cases run against"
      (is (= ["state" "county"] (:census/requires tract)))
      (is (= #{"county"} (:census/wildcard tract)))
      (is (= "county" (:census/optional-with-wc-for tract))))
    (is (nil? (schema/explain strict {:state "06" :county "087"})))
    (is (nil? (schema/explain strict {:state "06" :county "*"}))
        "county is in the level's wildcard set")
    (testing "for=tract:*&in=state:* is refused, naming the offending parent"
      (is (= {:state ["wildcard not allowed for 'state' in geography hierarchy"]}
             (schema/explain strict {:state "*" :county "087"}))))
    (testing "for=tract:*&in=state:06 is permitted only because the for value is the wildcard"
      (is (= {:county ["missing required key"]} (schema/explain strict {:state "06"})))
      (is (nil? (schema/explain (schema/within-schema tract {:census/for-wildcard? true})
                                {:state "06"}))))
    (testing "a parent the level does not require is refused"
      (is (= {:place ["disallowed key"]}
             (schema/explain strict {:state "06" :county "087" :place "08098"}))))))

(deftest within-schema-block-group
  (let [bg (acs5-level "150")
        strict (schema/within-schema bg)
        with-wc (schema/within-schema bg {:census/for-wildcard? true})]
    (testing "for=block group:*&in=state:06 is refused because county is required and is not the optional parent"
      (is (= "tract" (:census/optional-with-wc-for bg)))
      (is (= {:county ["missing required key"]} (schema/explain with-wc {:state "06"}))))
    (testing "for=block group:*&in=state:06 county:* tract:* is permitted"
      (is (nil? (schema/explain strict {:state "06" :county "*" :tract "*"}))))
    (testing "the state is still not a wildcard here"
      (is (= {:state ["wildcard not allowed for 'state' in geography hierarchy"]}
             (schema/explain strict {:state "*" :county "*" :tract "*"}))))))

(deftest within-schema-non-nesting-level
  (testing "a level carrying neither requires nor wildcard accepts no parent"
    (let [zcta (acs5-level "860")
          s (schema/within-schema zcta)]
      (is (nil? (:census/requires zcta)))
      (is (nil? (schema/explain s {})))
      (is (= {:state ["disallowed key"]} (schema/explain s {:state "06"}))))))

(deftest within-schema-every-level-compiles
  (testing "every fips entry of both captured documents yields a usable schema"
    (doseq [doc [@acs5-geography @dec-pl-geography]
            entry (fips doc)
            :let [lv (level entry)
                  s (schema/within-schema lv)]]
      (is (m/schema? s) (get entry "geoLevelDisplay"))
      (is (= (count (:census/requires lv))
             (count (m/children s)))
          (str "one key per required parent at " (get entry "geoLevelDisplay"))))))

(deftest level-key-munging
  (is (= :state (schema/level-key "state")))
  (is (= :block-group (schema/level-key "block group")))
  (is (= :county-or-part (schema/level-key "county (or part)")))
  (is (= :metropolitan-statistical-area-micropolitan-statistical-area
         (schema/level-key "metropolitan statistical area/micropolitan statistical area")))
  (testing "every name both captured documents serve munges to a readable keyword"
    (doseq [doc [@acs5-geography @dec-pl-geography]
            nm (map #(get % "name") (fips doc))
            :let [k (schema/level-key nm)]]
      (is (keyword? k) nm)
      (is (nil? (namespace k)) nm)
      (is (= (str k) (pr-str (read-string (pr-str k)))) nm))))

(deftest attached-schemas-are-reused
  (let [tract (schema/attach-within-schema (acs5-level "140"))]
    (is (identical? (get-in tract [:census/within-schema :census/strict])
                    (schema/level-within-schema tract))
        "the attached schema is handed back rather than recompiled")
    (is (identical? (get-in tract [:census/within-schema :census/for-wildcard])
                    (schema/level-within-schema tract true)))
    (is (nil? (schema/explain (schema/level-within-schema tract true) {:state "06"})))
    (testing "a level with nothing attached compiles on demand"
      (is (m/schema? (schema/level-within-schema (acs5-level "140")))))))

;; ---------------------------------------------------------------------------
;; The values this library owns

(deftest request-schema
  (testing "the requests design.md names"
    (is (nil? (schema/explain schema/Request
                              {:level :tract :within {:state "06" :county "087"}
                               :variables ["NAME" "P1_001N"]})))
    (is (nil? (schema/explain schema/Request
                              {:level :county :within {:state "06"}
                               :variables ["NAME" "B19013_001E"] :moe true})))
    (is (nil? (schema/explain schema/Request
                              {:level :county :within {:state "06"} :variables ["NAME"]
                               :census/sumlevel "155" :validate false :descriptive true
                               :on-absent :nil :builder-fn identity}))))
  (testing "the verbatim escape hatches stand on their own"
    (is (nil? (schema/explain schema/Request
                              {:census/for "tract:*" :census/in "state:06"
                               :variables ["NAME"]})))
    (is (nil? (schema/explain schema/Request
                              {:census/ucgid "0400000US06" :variables ["NAME"]}))))
  (testing "a request names a geography one way or another"
    (is (some? (schema/explain schema/Request {:variables ["NAME"]}))))
  (testing "the request map is the one closed shape in the library"
    (is (= {:bogus ["disallowed key"]}
           (schema/explain schema/Request
                           {:level :tract :variables ["NAME"] :bogus true}))))
  (testing "variables are strings"
    (is (some? (schema/explain schema/Request {:level :tract :variables [:NAME]})))
    (is (some? (schema/explain schema/Request {:level :tract})))))

(deftest dataset-schema
  (is (nil? (schema/explain schema/Dataset #:census{:dataset "dec/pl" :vintage 2020})))
  (is (nil? (schema/explain schema/Dataset #:census{:dataset "timeseries/eits/ftd"}))
      "a timeseries dataset carries no vintage")
  (is (some? (schema/explain schema/Dataset #:census{:dataset "dec/pl" :vintage "2020"}))))

(deftest period-schema
  (is (nil? (schema/explain schema/Period
                            #:census{:kind :interval :from (date "2019-01-01") :to (date "2023-12-31")})))
  (is (nil? (schema/explain schema/Period #:census{:kind :instant :at (date "2020-04-01")})))
  (testing "both bounds are included, so one day is an interval"
    (is (nil? (schema/explain schema/Period
                              #:census{:kind :interval :from (date "2020-04-01") :to (date "2020-04-01")}))))
  (testing "the bounds are ordered"
    (is (some? (schema/explain schema/Period
                               #:census{:kind :interval :from (date "2024-01-01") :to (date "2023-12-31")}))))
  (testing "a kind carries its own keys and no others"
    (is (some? (schema/explain schema/Period #:census{:kind :interval :at (date "2020-04-01")})))
    (is (some? (schema/explain schema/Period #:census{:kind :span :from (date "2019-01-01") :to (date "2023-12-31")}))))
  (testing "an endpoint is a java.time.LocalDate"
    (is (some? (schema/explain schema/Period #:census{:kind :instant :at "2020-04-01"})))))

;; ---------------------------------------------------------------------------
;; The Bureau's documents, open

(defn- accepts-unknown-key?
  "True when schema accepts value both as served and with a key no version of
  the document has carried."
  [s value]
  (and (nil? (schema/explain s value))
       (nil? (schema/explain s (assoc value "aKeyTheBureauHasNotServed" "x")))))

(deftest geography-level-schema
  (testing "every fips entry of both captured documents, and each with an upstream addition"
    (doseq [doc [@acs5-geography @dec-pl-geography]
            entry (fips doc)]
      (is (accepts-unknown-key? schema/GeographyLevel entry)
          (get entry "geoLevelDisplay"))))
  (testing "optionalWithWCFor is served as a single string, not an array"
    (is (some? (schema/explain schema/GeographyLevel
                               (assoc (fips-entry @acs5-geography "140")
                                      "optionalWithWCFor" ["county"])))))
  (is (some? (schema/explain schema/GeographyLevel {"name" "tract"}))
      "a document that stops carrying the summary level is refused"))

(deftest catalog-entry-schema
  (testing "every entry of the trimmed data.json, and each with an upstream addition"
    (doseq [entry (get (helper/fixture-json "data-subset.json") "dataset")]
      (is (accepts-unknown-key? schema/CatalogEntry entry) (pr-str (get entry "c_dataset")))))
  (testing "every entry of one dataset's own document"
    (doseq [fixture ["dec-pl-2020-catalog-entry.json" "acs5-2023-catalog-entry.json"]
            entry (get (helper/fixture-json fixture) "dataset")]
      (is (accepts-unknown-key? schema/CatalogEntry entry) fixture)))
  (testing "c_dataset is what every lookup keys on"
    (is (some? (schema/explain schema/CatalogEntry {"c_vintage" 2020})))))

(deftest variable-schema
  (testing "one variable's own document, including the one carrying a value domain"
    (doseq [fixture ["acs5-2023-variable-B19013_001E.json"
                     "dec-pl-2020-variable-P1_001N.json"
                     "pums-acs1-2023-variable-SEX.json"]]
      (is (accepts-unknown-key? schema/Variable (helper/fixture-json fixture)) fixture)))
  (testing "a variable inside a group's document, where the name is the key rather than a field"
    (doseq [fixture ["acs5-2023-group-B19013.json" "dec-pl-2020-group-P1.json"]
            [vname v] (get (helper/fixture-json fixture) "variables")]
      (is (accepts-unknown-key? schema/Variable v) (str fixture " " vname))))
  (is (some? (schema/explain schema/Variable
                             (assoc-in (helper/fixture-json "pums-acs1-2023-variable-SEX.json")
                                       ["values" "item" "1"] 1)))
      "a value domain maps a code to its label, both strings"))

(deftest group-schemas
  (testing "every element of groups.json, which serves the universe key with a trailing space"
    (let [groups (get (helper/fixture-json "dec-pl-2020-groups.json") "groups")]
      (is (seq groups))
      (is (some #(contains? % "universe ") groups)
          "the trailing-space key is in the capture and passes through an open schema")
      (doseq [g groups]
        (is (accepts-unknown-key? schema/Group g) (get g "name")))))
  (testing "one group's own document"
    (doseq [fixture ["acs5-2023-group-B19013.json" "dec-pl-2020-group-P1.json"]]
      (is (accepts-unknown-key? schema/GroupVariables (helper/fixture-json fixture)) fixture))))

;; ---------------------------------------------------------------------------
;; validate

(deftest validate-returns-or-refuses
  (let [strict (schema/within-schema (acs5-level "140"))
        within {:state "06" :county "087"}]
    (is (identical? within (schema/validate strict within)))
    (testing "the refusal names the offending parent as the API's own message does"
      (let [e (is (thrown? clojure.lang.ExceptionInfo
                           (schema/validate strict {:state "*" :county "087"})))]
        (is (= "wildcard not allowed for 'state' in geography hierarchy" (ex-message e)))
        (is (= :schema (:census/kind (ex-data e))))
        (is (= {:state ["wildcard not allowed for 'state' in geography hierarchy"]}
               (:census/explain (ex-data e))))))
    (testing "a missing parent is named"
      (is (= "county: missing required key"
             (try (schema/validate strict {:state "06"})
                  (catch clojure.lang.ExceptionInfo e (ex-message e))))))
    (testing "the caller supplies its own kind"
      (is (= :geography
             (try (schema/validate strict {:state "*"} {:census/kind :geography})
                  (catch clojure.lang.ExceptionInfo e (:census/kind (ex-data e)))))))))

;; ---------------------------------------------------------------------------
;; The generative seam

(deftest generates-a-level-and-a-parent-chain
  (testing "a parent chain generates from the level's own schema"
    (let [bg (acs5-level "150")
          s (schema/within-schema bg)
          sample (mg/sample s {:size 100 :seed 1})]
      (is (every? #(m/validate s %) sample))
      (is (every? #(= #{:state :county :tract} (set (keys %))) sample))
      (is (some #(= "*" (:tract %)) sample)
          "the wildcard generates at a parent the level's wildcard set carries")
      (is (not-any? #(= "*" (:state %)) sample)
          "and never at one it does not")))
  (testing "a level generates from the registry's own schema"
    (let [lv (mg/generate schema/Level {:seed 1})]
      (is (nil? (schema/explain schema/Level lv)))
      (is (m/schema? (schema/within-schema lv)))))
  (testing "a period generates"
    (is (every? #(m/validate schema/Period %) (mg/sample schema/Period {:size 20 :seed 1})))))
