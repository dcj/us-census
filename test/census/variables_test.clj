(ns census.variables-test
  "The variable and group metadata, against the recorded documents."
  (:require [census.cache :as cache]
            [census.helper :as h]
            [census.variables :as v]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.util.zip GZIPOutputStream)))

(def ^:private acs5 #:census{:dataset "acs/acs5" :vintage 2023})
(def ^:private pl #:census{:dataset "dec/pl" :vintage 2020})
(def ^:private pums #:census{:dataset "acs/acs1/pums" :vintage 2023})
(def ^:private ftd #:census{:dataset "timeseries/eits/ftd"})

(def ^:private json-headers {"content-type" "application/json;charset=utf-8"})

(defn- json-response
  "A 200 response whose body is one recorded document."
  [fixture]
  (h/response {:status 200 :headers json-headers :body (h/fixture-string fixture)}))

(defn- stream-response
  "A 200 response carrying an open stream over bytes, whose body delay throws if
   anything forces it. Reading the body rather than the stream is the failure
   this guards."
  [bytes]
  (assoc (h/response {:status 200
                      :headers json-headers
                      :body (fn [] (throw (ex-info "the body was materialized as a String" {})))})
         :census/stream (ByteArrayInputStream. bytes)))

(defn- gzipped
  "The bytes of s, gzipped."
  ^bytes [^String s]
  (let [out (ByteArrayOutputStream.)]
    (with-open [gz (GZIPOutputStream. out)]
      (.write gz (.getBytes s "UTF-8")))
    (.toByteArray out)))

(def ^:private metadata-fetcher
  (h/stub-fetcher
   {"2023/acs/acs5/variables/B19013_001E.json" (json-response "acs5-2023-variable-B19013_001E.json")
    "2020/dec/pl/variables/P1_001N.json"       (json-response "dec-pl-2020-variable-P1_001N.json")
    "2023/acs/acs1/pums/variables/SEX.json"    (json-response "pums-acs1-2023-variable-SEX.json")
    "2020/dec/pl/groups.json"                  (json-response "dec-pl-2020-groups.json")
    "2023/acs/acs5/groups/B19013.json"         (json-response "acs5-2023-group-B19013.json")
    "2020/dec/pl/groups/P1.json"               (json-response "dec-pl-2020-group-P1.json")}))

;; ---------------------------------------------------------------------------
;; One variable

(deftest variable-test
  (let [vdef (v/variable metadata-fetcher acs5 "B19013_001E")]
    (testing "the fields the API served"
      (is (= "B19013_001E" (get vdef "name")))
      (is (= "B19013" (get vdef "group")))
      (is (= "B19013_001EA,B19013_001M,B19013_001MA" (get vdef "attributes")))))
  (testing "the path carries the vintage before the dataset path"
    (let [paths (atom [])
          f (h/fetcher (fn [request]
                         (swap! paths conj (:census/path request))
                         (json-response "dec-pl-2020-variable-P1_001N.json")))]
      (v/variable f pl "P1_001N")
      (is (= ["2020/dec/pl/variables/P1_001N.json"] @paths))))
  (testing "a dataset with no vintage addresses the path alone"
    (let [paths (atom [])
          f (h/fetcher (fn [request]
                         (swap! paths conj (:census/path request))
                         (json-response "dec-pl-2020-variable-P1_001N.json")))]
      (v/variable f ftd "SOME_VAR")
      (is (= ["timeseries/eits/ftd/variables/SOME_VAR.json"] @paths))))
  (testing "refusals"
    (is (thrown? clojure.lang.ExceptionInfo (v/variable metadata-fetcher acs5 "")))
    (is (thrown? clojure.lang.ExceptionInfo (v/variable metadata-fetcher acs5 nil)))
    (is (thrown? clojure.lang.ExceptionInfo (v/variable metadata-fetcher {} "B19013_001E")))))

(deftest attributes-test
  (testing "the attributes field split on comma"
    (is (= ["B19013_001EA" "B19013_001M" "B19013_001MA"]
           (v/attributes (v/variable metadata-fetcher acs5 "B19013_001E"))))
    (is (= ["P1_001NA"]
           (v/attributes (v/variable metadata-fetcher pl "P1_001N")))))
  (testing "a variable carrying no attributes"
    (is (= [] (v/attributes (v/variable metadata-fetcher pums "SEX"))))))

(deftest variable-groups-test
  (is (= ["B19013"] (v/variable-groups (v/variable metadata-fetcher acs5 "B19013_001E"))))
  (testing "a variable in more than one group, as 2020/dec/pl serves GEO_ID (measured 2026-12-21)"
    (is (= ["P1" "P2" "P3" "P4" "P5" "H1"]
           (v/variable-groups {"group" "P1,P2,P3,P4,P5,H1"})))))

;; ---------------------------------------------------------------------------
;; The margin of error sibling

(deftest moe-sibling-test
  (testing "the M sibling comes off the variable's own attributes"
    (is (= "B19013_001M" (v/moe-sibling metadata-fetcher acs5 "B19013_001E"))))
  (testing "a variable whose attributes carry no M sibling yields nil"
    (is (nil? (v/moe-sibling metadata-fetcher pl "P1_001N")))
    (is (nil? (v/moe-sibling metadata-fetcher pums "SEX"))))
  (testing "one per-variable document is fetched, and variables.json is not"
    (let [paths (atom [])
          f (h/fetcher (fn [request]
                         (swap! paths conj (:census/path request))
                         (json-response "acs5-2023-variable-B19013_001E.json")))]
      (is (= "B19013_001M" (v/moe-sibling f acs5 "B19013_001E")))
      (is (= ["2023/acs/acs5/variables/B19013_001E.json"] @paths)))))

;; ---------------------------------------------------------------------------
;; Value domains

(deftest values-test
  (is (= {"1" "Male" "2" "Female"}
         (v/values (v/variable metadata-fetcher pums "SEX"))))
  (testing "a variable carrying no domain"
    (is (nil? (v/values (v/variable metadata-fetcher acs5 "B19013_001E"))))))

;; ---------------------------------------------------------------------------
;; Groups

(deftest groups-test
  (let [raw (get (h/fixture-json "dec-pl-2020-groups.json") "groups")
        gs (v/groups metadata-fetcher pl)]
    (testing "the document serves the key with a trailing space"
      (is (every? #(contains? % "universe ") raw)))
    (testing "and every entry comes back carrying the trimmed key"
      (is (every? #(contains? % "universe") gs))
      (is (not-any? #(contains? % "universe ") gs))
      (is (= (count raw) (count gs))))
    (testing "the rest of each entry is untouched"
      (is (= (map #(get % "name") raw) (map #(get % "name") gs)))
      (is (= "TOTAL_POP" (get (first (filter #(= "P1" (get % "name")) gs)) "universe"))))))

(deftest group-test
  (let [fixture (get (h/fixture-json "acs5-2023-group-B19013.json") "variables")
        g (v/group metadata-fetcher acs5 "B19013")]
    (is (= (set (keys fixture)) (set (keys g))))
    (testing "an entry's own concept arrives whole, however long it is"
      (is (= (get-in fixture ["NAME" "concept"]) (get-in g ["NAME" "concept"]))))
    (testing "a group document's variables carry no attributes field"
      (is (not (contains? (get g "B19013_001E") "attributes")))))
  (testing "refusals"
    (is (thrown? clojure.lang.ExceptionInfo (v/group metadata-fetcher acs5 "")))))

;; ---------------------------------------------------------------------------
;; The whole variables.json, through a Reader

(deftest variables-test
  ;; variables.json carries the same {"variables": {...}} envelope a group
  ;; document does, confirmed against 2020/dec/pl/variables.json 2026-12-21, so
  ;; the recorded group document exercises the streaming read.
  (let [text (h/fixture-string "dec-pl-2020-group-P1.json")
        expected (get (h/fixture-json "dec-pl-2020-group-P1.json") "variables")]
    (testing "read through the stream, never as a String"
      (let [f (h/fetcher (fn [_] (stream-response (.getBytes text "UTF-8"))))
            vars (v/variables f pl)]
        (is (= (set (keys expected)) (set (keys vars))))
        (is (= " !!Total:" (get-in vars ["P1_001N" "label"])))))
    (testing "a stream still carrying gzip is inflated"
      (let [f (h/fetcher (fn [_] (stream-response (gzipped text))))]
        (is (= (set (keys expected)) (set (keys (v/variables f pl)))))))
    (testing "the path is the dataset's own variables.json"
      (let [paths (atom [])
            f (h/fetcher (fn [request]
                           (swap! paths conj (:census/path request))
                           (stream-response (.getBytes text "UTF-8"))))]
        (v/variables f pl)
        (is (= ["2020/dec/pl/variables.json"] @paths))))))

;; ---------------------------------------------------------------------------
;; Caching

(defn- counting-fetcher
  "Returns a fetcher over the catalog entries carrying `modified` and the named
  documents, counting what it answers by path."
  [cache-spec documents counts]
  (h/fetcher
   #:census{:cache (cache/cache cache-spec)}
   (fn [request]
     (let [p (:census/path request)]
       (swap! counts update p (fnil inc 0))
       (if-some [fixture (get documents p)]
         (json-response fixture)
         (json-response (case p
                          "2023/acs/acs5.json" "acs5-2023-catalog-entry.json"
                          "2020/dec/pl.json"   "dec-pl-2020-catalog-entry.json")))))))

(deftest cache-test
  (testing "an unset cache holds a variable for the life of the client"
    (let [counts (atom {})
          path   "2023/acs/acs5/variables/B19013_001E.json"
          f      (counting-fetcher nil {path "acs5-2023-variable-B19013_001E.json"} counts)]
      (is (= "B19013_001M" (v/moe-sibling f acs5 "B19013_001E")))
      (is (= "B19013_001M" (v/moe-sibling f acs5 "B19013_001E")))
      (is (= 1 (get @counts path)))
      (testing "and holds the catalog entry its key comes from"
        (is (= 1 (get @counts "2023/acs/acs5.json"))))))
  (testing "a cache of false fetches every time and asks the catalog for nothing"
    (let [counts (atom {})
          path   "2023/acs/acs5/variables/B19013_001E.json"
          f      (counting-fetcher false {path "acs5-2023-variable-B19013_001E.json"} counts)]
      (v/variable f acs5 "B19013_001E")
      (v/variable f acs5 "B19013_001E")
      (is (= 2 (get @counts path)))
      (is (nil? (get @counts "2023/acs/acs5.json")))))
  (testing "a group is cached too"
    (let [counts (atom {})
          path   "2020/dec/pl/groups/P1.json"
          f      (counting-fetcher nil {path "dec-pl-2020-group-P1.json"} counts)]
      (v/group f pl "P1")
      (v/group f pl "P1")
      (is (= 1 (get @counts path))))))
