(ns census.geometry-test
  "Tests for TIGERweb service and layer resolution, the GeoJSON reads and the GEOID attach, against manifests and FeatureCollections recorded 2026-12-22."
  (:require [census.client :as client]
            [census.data :as data]
            [census.geometry :as geometry]
            [census.helper :as helper]
            [clojure.data.json :as json]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo ILookup)))

;; ---------------------------------------------------------------------------
;; Fixtures and a recording fetcher

(def ^:private services-doc (delay (helper/fixture-json "tiger" "services.json")))
(def ^:private tracts-blocks-doc (delay (helper/fixture-json "tiger" "tracts-blocks-layers.json")))
(def ^:private state-county-doc (delay (helper/fixture-json "tiger" "state-county-layers.json")))

(def ^:private json-headers {"content-type" "application/json;charset=UTF-8"})
(def ^:private geojson-headers {"content-type" "application/geo+json;charset=UTF-8"})

(defn- ok
  [headers body]
  (helper/response {:status  200
                    :headers headers
                    :body    body
                    :uri     (str geometry/services-root "/recorded")}))

(def ^:private manifests
  "The three recorded manifests, by the path census.geometry asks for each
  under."
  {""                        "services.json"
   "Tracts_Blocks/MapServer" "tracts-blocks-layers.json"
   "State_County/MapServer"  "state-county-layers.json"})

(defn- recording
  "Returns [fetcher sent]: a Fetcher answering the manifest paths from the
  recorded documents and every other path from q, and an atom holding every
  request it was given."
  ([] (recording (fn [request]
                   (throw (ex-info (str "No recorded response for " (:census/path request))
                                   {:request request})))))
  ([q]
   (let [sent (atom [])]
     [(helper/fetcher
       (fn [request]
         (swap! sent conj request)
         (if-let [fixture (get manifests (:census/path request))]
           (ok json-headers (helper/fixture-string "tiger" fixture))
           (q request))))
      sent])))

(defn- fetcher
  []
  (first (recording)))

(defn- refusal
  "Returns the ex-info a thunk throws with :census/kind :geometry, or nil."
  [f]
  (try (f) nil
       (catch ExceptionInfo e
         (when (= :geometry (:census/kind (ex-data e))) e))))

(defn- group-id
  "Returns the id the manifest document gives the group layer of that name, or -1
  for no group, so a test asserts against the document."
  [doc group]
  (if group
    (some #(when (and (= group (get % "name")) (= "Group Layer" (get % "type")))
             (get % "id"))
          (get doc "layers"))
    -1))

(defn- doc-candidates
  "Returns the manifest document's own entries for one (group, name)."
  [doc group nm]
  (let [parent (group-id doc group)]
    (filterv #(and (= nm (get % "name")) (= parent (get % "parentLayerId")))
             (get doc "layers"))))

;; ---------------------------------------------------------------------------
;; The client

(deftest the-client-is-the-library-s-own-seam-and-holds-no-key
  (let [c (geometry/client {:key "a key TIGERweb has no use for"})]
    (is (= geometry/services-root (:census/base-uri c)))
    (is (nil? (client/key-of c)))
    (testing "and it carries the seam's own -fetch, so a test stubs it as it stubs every other"
      (is (contains? (meta c) `client/-fetch)))))

;; ---------------------------------------------------------------------------
;; The manifests

(deftest services-are-read-and-never-enumerated
  (let [names (geometry/services (fetcher))]
    (is (= (count (get @services-doc "services")) (count names)))
    (testing "the folder prefix the manifest writes each under is stripped"
      (is (every? #(not (str/includes? % "/")) names))
      (is (some #{"Tracts_Blocks"} names)))
    (testing "a range that looks contiguous and is not"
      (is (some #{"tigerWMS_ACS2019"} names))
      (is (some #{"tigerWMS_ACS2021"} names))
      (is (not (some #{"tigerWMS_ACS2020"} names))))))

(deftest layers-carry-the-id-the-name-the-group-and-the-band
  (let [ls (geometry/layers (fetcher) "Tracts_Blocks")]
    (testing "a group layer carries no features and is not among them"
      (is (= (count (remove #(= "Group Layer" (get % "type")) (get @tracts-blocks-doc "layers")))
             (count ls))))
    (is (every? #(and (int? (:census/id %)) (string? (:census/layer %))) ls))
    (testing "the group is the name of the parent group layer"
      (is (= "ACS 2026" (:census/group (first (filter #(= 4 (:census/id %)) ls))))))
    (testing "and nil for a layer whose parentLayerId is -1"
      (is (nil? (:census/group (first (filter #(= 0 (:census/id %)) ls))))))
    (testing "the scale pair is the band it draws at"
      (is (every? #(and (int? (:census/min-scale %)) (int? (:census/max-scale %))) ls)))))

;; ---------------------------------------------------------------------------
;; Resolving a layer

(deftest a-grouped-layer-resolves-by-its-group-and-its-name
  (let [f (fetcher)]
    (doseq [group ["ACS 2026" "ACS 2025" "Census 2020"]]
      (let [[entry :as cands] (doc-candidates @tracts-blocks-doc group "Census Tracts")]
        (is (= 1 (count cands)))
        (is (= (get entry "id")
               (geometry/resolve-layer f #:census{:service "Tracts_Blocks"
                                                  :group   group
                                                  :layer   "Census Tracts"})))))))

(deftest the-ungrouped-layer-resolves-under-no-group
  (let [f     (fetcher)
        entry (first (doc-candidates @tracts-blocks-doc nil "Census Tracts"))]
    (is (= -1 (get entry "parentLayerId")))
    (is (= (get entry "id")
           (geometry/resolve-layer f #:census{:service "Tracts_Blocks"
                                              :layer   "Census Tracts"})))
    (testing "an explicit nil group names the same layer"
      (is (= (get entry "id")
             (geometry/resolve-layer f #:census{:service "Tracts_Blocks"
                                                :group   nil
                                                :layer   "Census Tracts"}))))))

(deftest a-scale-banded-name-resolves-to-the-most-detailed-band
  (let [f      (fetcher)
        cands  (doc-candidates @state-county-doc "ACS 2026" "States")
        id     (geometry/resolve-layer f #:census{:service "State_County"
                                                  :group   "ACS 2026"
                                                  :layer   "States"})
        chosen (first (filter #(= id (get % "id")) cands))]
    (testing "the group carries more than one band of that name"
      (is (< 1 (count cands))))
    (testing "and the band resolved is the one drawn furthest in"
      (is (some? chosen))
      (is (= (apply min (map #(get % "maxScale") cands)) (get chosen "maxScale"))))))

(deftest resolution-refuses-a-name-no-layer-carries
  (let [e (refusal #(geometry/resolve-layer (fetcher)
                                            #:census{:service "Tracts_Blocks"
                                                     :group   "Census 2020"
                                                     :layer   "Parcels"}))]
    (is (some? e))
    (testing "naming the service's own layers with their ids and groups"
      (is (str/includes? (ex-message e) "Census Tracts"))
      (is (str/includes? (ex-message e) "Census 2020"))
      (is (= (count (geometry/layers (fetcher) "Tracts_Blocks"))
             (count (:census/layers (ex-data e))))))))

(deftest resolution-refuses-candidates-that-are-not-bands-of-one-another
  (let [doc  {"layers" [{"id" 0 "name" "Group" "type" "Group Layer" "parentLayerId" -1
                         "minScale" 0 "maxScale" 0}
                        {"id" 1 "name" "Tracts" "type" "Feature Layer" "parentLayerId" 0
                         "minScale" 42000 "maxScale" 1001}
                        {"id" 2 "name" "Tracts" "type" "Feature Layer" "parentLayerId" 0
                         "minScale" 42000 "maxScale" 1001}]}
        f    (helper/fetcher (fn [_] (ok json-headers (json/write-str doc))))
        e    (refusal #(geometry/resolve-layer f #:census{:service "Whatever"
                                                          :group   "Group"
                                                          :layer   "Tracts"}))]
    (is (some? e))
    (is (= 2 (count (:census/candidates (ex-data e)))))
    (is (str/includes? (ex-message e) "at id 1"))
    (is (str/includes? (ex-message e) "at id 2"))))

(deftest resolution-refuses-a-layer-value-this-library-does-not-own
  (let [e (refusal #(geometry/resolve-layer (fetcher)
                                            #:census{:service "Tracts_Blocks"
                                                     :layer   "Census Tracts"
                                                     :id      4}))]
    (is (some? e) "a layer carrying :census/id is refused")
    (is (str/includes? (ex-message e) "id") "and the message names the key it does not own")))

;; ---------------------------------------------------------------------------
;; A 200 carrying an error

(def ^:private tracts-2020
  #:census{:service "Tracts_Blocks" :group "Census 2020" :layer "Census Tracts"})

(def ^:private santa-cruz {:state "06" :county "087"})

(defn- arcgis-error-fetcher
  "Answers every query path with the error object TIGERweb serves at HTTP 200,
  under the content type the requested format carries."
  []
  (recording (fn [request]
               (ok (if (= "geojson" (get (:census/query request) "f"))
                     geojson-headers
                     json-headers)
                   (helper/fixture-string "tiger" "query-error.json")))))

(deftest a-200-carrying-an-error-never-reaches-a-caller
  (let [[f] (arcgis-error-fetcher)
        err (get (helper/fixture-json "tiger" "query-error.json") "error")]
    (doseq [call [#(geometry/geojson f tracts-2020 {:within santa-cruz})
                  #(geometry/features f tracts-2020 {:within santa-cruz})
                  #(geometry/count-features f tracts-2020 {:within santa-cruz})]]
      (let [e (refusal call)]
        (is (some? e))
        (is (= (get err "code") (:census/code (ex-data e))))
        (is (= (get err "message") (:census/message (ex-data e))))
        (is (= 200 (:census/status (ex-data e))))
        (is (some? (:census/uri (ex-data e))))
        (is (str/includes? (ex-message e) (get err "message")))))))

(deftest a-404-is-a-missing-service-or-layer-and-keeps-the-client-s-own-kind
  (let [[f] (recording (fn [_] (helper/response {:status  404
                                                 :headers {"content-type" "text/html;charset=utf-8"}
                                                 :body    "<html lang=\"en\">"})))
        e   (try (geometry/geojson f tracts-2020 {:within santa-cruz}) nil
                 (catch ExceptionInfo ex ex))]
    (is (= :not-found (:census/kind (ex-data e))))
    (is (= 404 (:census/status (ex-data e))))
    (is (str/includes? (ex-message e) "service or a layer"))))

;; ---------------------------------------------------------------------------
;; The query, as data

(defn- collection-fetcher
  "Answers every query path with the recorded FeatureCollection of 06087's
  tracts."
  []
  (recording (fn [_] (ok geojson-headers (helper/fixture-string "tiger" "tracts-06087.geojson")))))

(defn- query-request
  [sent]
  (first (filter #(str/ends-with? (:census/path %) "/query") @sent)))

(deftest the-query-is-built-from-the-geography-s-own-components
  (let [[f sent] (collection-fetcher)]
    (geometry/geojson f tracts-2020 {:within santa-cruz :max-allowable-offset 0.001})
    (let [{:census/keys [path query]} (query-request sent)]
      (is (= (str "Tracts_Blocks/MapServer/"
                  (get (first (doc-candidates @tracts-blocks-doc "Census 2020" "Census Tracts")) "id")
                  "/query")
             path))
      (testing "clauses in field-name order, so one :within gives one predicate"
        (is (= "COUNTY='087' AND STATE='06'" (get query "where"))))
      (is (= "GEOID,NAME" (get query "outFields")))
      (is (= "true" (get query "returnGeometry")))
      (is (= "0.001" (get query "maxAllowableOffset")))
      (is (= "geojson" (get query "f"))))))

(deftest a-verbatim-where-passes-through-untouched
  (let [[f sent] (collection-fetcher)]
    (geometry/geojson f tracts-2020 #:census{:where "GEOID LIKE '06087%'"})
    (is (= "GEOID LIKE '06087%'" (get (:census/query (query-request sent)) "where")))))

(deftest a-query-naming-no-geography-matches-every-feature
  (let [[f sent] (collection-fetcher)]
    (geometry/geojson f tracts-2020 nil)
    (is (= "1=1" (get (:census/query (query-request sent)) "where")))))

(deftest a-within-value-carrying-the-quote-the-clause-quotes-with-is-refused
  (let [[f] (collection-fetcher)
        e   (refusal #(geometry/geojson f tracts-2020 {:within {:state "06' OR '1'='1"}}))]
    (is (some? e))
    (is (= "STATE" (:census/field (ex-data e))))))

(deftest a-query-key-this-library-does-not-own-is-refused
  (let [[f] (collection-fetcher)
        e   (refusal #(geometry/geojson f tracts-2020 {:outfields ["GEOID"]}))]
    (is (some? e) "the misspelled :outfields is refused rather than dropped")
    (is (str/includes? (ex-message e) "outfields") "and the message names it")))

(deftest a-query-naming-its-features-twice-is-refused
  (doseq [[what call] [["geojson"        geometry/geojson]
                       ["features"       geometry/features]
                       ["count-features" geometry/count-features]]]
    (testing what
      (let [[f sent] (collection-fetcher)
            e (refusal #(call f tracts-2020 {:within       {:state "06" :county "087"}
                                             :census/where "STATE='06'"}))]
        (is (some? e) "a query carrying both :within and :census/where is refused")
        (is (str/includes? (ex-message e) ":within") "and the message names both")
        (is (str/includes? (ex-message e) ":census/where"))
        (is (empty? @sent) "before a manifest or a page is asked for")))))

(deftest a-repeated-page-is-refused-rather-than-returned-short
  ;; A server that stops honoring resultOffset serves the same page forever, and
  ;; a collection short of what the query matched is the failure a caller cannot
  ;; see in the value.
  (let [page    (helper/fixture-json "tiger" "tracts-06087-page-1.json")
        calls   (atom 0)
        f       (helper/fetcher
                 (fn [request]
                   (if (str/ends-with? (:census/path request) "/query")
                     (do (swap! calls inc)
                         (helper/response {:status 200
                                           :headers {"content-type" "application/geo+json"}
                                           :body (json/write-str page)}))
                     (helper/response {:status 200
                                       :headers {"content-type" "application/json"}
                                       :body (helper/fixture-string "tiger"
                                                                    "tracts-blocks-layers.json")}))))
        e       (refusal #(geometry/features f tracts-2020 {:page-size 40}))]
    (is (some? e) "the loop stops rather than running forever")
    (is (str/includes? (ex-message e) "repeats the page before it"))
    (is (= 2 @calls) "after exactly one repeat")))

(deftest geojson-parses-nothing-it-returns
  (let [[f] (collection-fetcher)]
    (is (= (helper/fixture-string "tiger" "tracts-06087.geojson")
           (geometry/geojson f tracts-2020 {:within santa-cruz})))))

(deftest count-features-sizes-a-query-before-it-is-asked-for
  (let [[f sent] (recording (fn [_] (ok json-headers
                                        (helper/fixture-string "tiger" "tracts-06087-count.json"))))]
    (is (= (get (helper/fixture-json "tiger" "tracts-06087-count.json") "count")
           (geometry/count-features f tracts-2020 {:within santa-cruz})))
    (let [query (:census/query (query-request sent))]
      (is (= "true" (get query "returnCountOnly")))
      (is (= "COUNTY='087' AND STATE='06'" (get query "where")))
      (is (= "json" (get query "f")))
      (testing "and asks for no field and no geometry"
        (is (nil? (get query "outFields")))
        (is (nil? (get query "returnGeometry")))))))

;; ---------------------------------------------------------------------------
;; Pagination

(defn- geoids
  [collection]
  (into #{} (map #(get (get % "properties") "GEOID")) (get collection "features")))

(defn- paged-fetcher
  "Answers the query path from the two recorded pages, by the resultOffset the
  request carries."
  []
  (recording (fn [request]
               ;; `features` names every page's own offset; `geojson` asks for
               ;; one page and names none.
               (let [offset (get (:census/query request) "resultOffset" "0")]
                 (ok geojson-headers
                     (helper/fixture-string "tiger" (if (= "0" offset)
                                                      "tracts-06087-page-1.json"
                                                      "tracts-06087-page-2.json")))))))

(deftest features-follows-exceeded-transfer-limit
  (let [[f sent] (paged-fetcher)
        page-1   (helper/fixture-json "tiger" "tracts-06087-page-1.json")
        page-2   (helper/fixture-json "tiger" "tracts-06087-page-2.json")
        all      (geometry/features f tracts-2020 {:within santa-cruz :page-size 40})]
    (testing "the first page says there are more and the last one does not"
      (is (true? (get page-1 "exceededTransferLimit")))
      (is (nil? (get page-2 "exceededTransferLimit"))))
    (is (= 2 (count (filter #(str/ends-with? (:census/path %) "/query") @sent))))
    (testing "the window moves by the features the page carried"
      (is (= ["0" (str (count (get page-1 "features")))]
             (mapv #(get (:census/query %) "resultOffset")
                   (filter #(str/ends-with? (:census/path %) "/query") @sent)))))
    (testing "and the pages together are the collection the query matched"
      (is (= (+ (count (get page-1 "features")) (count (get page-2 "features")))
             (count (get all "features"))))
      (is (= (geoids (helper/fixture-json "tiger" "tracts-06087.geojson")) (geoids all)))
      (is (nil? (get all "exceededTransferLimit"))))))

(deftest one-page-is-one-request
  (let [[f sent] (paged-fetcher)
        page     (geometry/features f tracts-2020 {:within santa-cruz :page-size 40 :one-page true})]
    (is (= 1 (count (filter #(str/ends-with? (:census/path %) "/query") @sent))))
    (is (= (geoids (helper/fixture-json "tiger" "tracts-06087-page-1.json")) (geoids page)))
    (testing "and it says it is short of the rest, as served"
      (is (true? (get page "exceededTransferLimit"))))))

(deftest geojson-refuses-a-page-short-of-the-features-the-query-matched
  (let [[f] (paged-fetcher)
        e   (refusal #(geometry/geojson f tracts-2020 {:within santa-cruz :page-size 40}))]
    (is (some? e))
    (is (str/includes? (ex-message e) "exceededTransferLimit"))
    (testing "unless the caller asked for that one page"
      (is (= (helper/fixture-string "tiger" "tracts-06087-page-1.json")
             (geometry/geojson f tracts-2020 {:within santa-cruz :page-size 40 :one-page true}))))))

;; ---------------------------------------------------------------------------
;; The join

(deftest attach-puts-a-geoid-keyed-value-into-each-feature-s-properties
  (let [collection (helper/fixture-json "tiger" "tracts-06087.geojson")
        present    (vec (sort (geoids collection)))
        by-geoid   (zipmap (butlast present) (map #(str "value for " %) (butlast present)))
        attached   (geometry/attach collection "P1_001N" by-geoid)
        properties (fn [c geoid]
                     (some #(when (= geoid (get (get % "properties") "GEOID"))
                              (get % "properties"))
                           (get c "features")))]
    (is (= (count (get collection "features")) (count (get attached "features"))))
    (doseq [geoid (butlast present)]
      (is (= (get by-geoid geoid) (get (properties attached geoid) "P1_001N"))))
    (testing "a GEOID the map does not carry leaves its feature untouched"
      (let [geoid (last present)]
        (is (not (contains? (properties attached geoid) "P1_001N")))
        (is (identical? (some #(when (= geoid (get (get % "properties") "GEOID")) %)
                              (get collection "features"))
                        (some #(when (= geoid (get (get % "properties") "GEOID")) %)
                              (get attached "features"))))))))

(deftest attach-refuses-a-value-that-is-not-a-feature-collection
  (let [e (refusal #(geometry/attach {"type" "FeatureCollection"} "P1_001N" {}))]
    (is (some? e) "a collection carrying no features vector is refused")
    (is (str/includes? (ex-message e) "features") "and the message names what it wanted")))

(def ^:private unreadable-geometry
  "A geometry that throws if anything looks inside it. This library knows where
  Census polygons live and not what a polygon is, so a value in this slot is
  carried and never read."
  (reify ILookup
    (valAt [_ k] (throw (ex-info (str "something read the geometry at " (pr-str k)) {})))
    (valAt [_ k _] (throw (ex-info (str "something read the geometry at " (pr-str k)) {})))))

(deftest nothing-reads-a-coordinate
  (let [collection {"type"     "FeatureCollection"
                    "features" [{"type"       "Feature"
                                 "geometry"   unreadable-geometry
                                 "properties" {"GEOID" "06087100100"}}]}
        attached   (geometry/attach collection "P1_001N" {"06087100100" "2294"})]
    (is (= "2294" (get-in attached ["features" 0 "properties" "P1_001N"])))
    (testing "and the geometry comes out the object that went in"
      (is (identical? unreadable-geometry (get-in attached ["features" 0 "geometry"]))))))

;; ---------------------------------------------------------------------------
;; Live: the join the design rests on

(deftest ^:live the-geoid-join-is-exact
  (if-not (helper/live?)
    (is true "live tests are behind CENSUS_LIVE_TESTS")
    (let [tiger  (geometry/client)
          layer  #:census{:service "Tracts_Blocks" :group "Census 2020" :layer "Census Tracts"}
          polys  (geoids (geometry/features tiger layer
                                            {:within santa-cruz
                                             :max-allowable-offset 0.01
                                             :out-fields ["GEOID"]}))
          served (into #{}
                       (map #(get % "GEOID"))
                       (data/rows #:census{:dataset "dec/pl" :vintage 2020}
                                  {:level :tract :within santa-cruz :variables ["NAME"]}))]
      (is (seq polys))
      (is (= polys served))
      (is (empty? (set/difference polys served)))
      (is (empty? (set/difference served polys))))))
