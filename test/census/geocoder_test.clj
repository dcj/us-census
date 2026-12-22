(ns census.geocoder-test
  "Tests for the geocoder's benchmarks and vintages, the address and point lookups, and the GEOID convenience, against documents recorded 2026-12-22."
  (:require [census.cache :as cache]
            [census.client :as client]
            [census.geocoder :as geocoder]
            [census.helper :as helper]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)))

;; ---------------------------------------------------------------------------
;; Fixtures and a recording fetcher

(defn- doc
  [name]
  (helper/fixture-json "geocoder" name))

(def ^:private json-headers {"content-type" "application/json;charset=UTF-8"})

(defn- ok
  [body]
  (helper/response {:status  200
                    :headers json-headers
                    :body    body
                    :uri     (str geocoder/geocoder-root "/recorded")}))

(def ^:private documents
  "The recorded documents, by the path `census.geocoder` asks each under."
  {"benchmarks"                 "benchmarks.json"
   "vintages"                   "vintages-public-ar-current.json"
   "geographies/onelineaddress" "onelineaddress-1600-pennsylvania.json"
   "geographies/address"        "address-4600-silver-hill.json"
   "geographies/coordinates"    "coordinates-06087.json"})

(defn- recording
  "Returns [fetcher sent]: a Fetcher answering each path from its recorded
  document, with `by-path` overriding whichever of them a test is about, and an
  atom holding every request it was given."
  ([] (recording {}))
  ([by-path]
   (let [sent (atom [])
         docs (merge documents by-path)]
     [(helper/fetcher
       ;; A memory cache, as a real client carries, so a test sees what is held
       ;; for the life of the client and what is asked for again.
       #:census{:cache (cache/cache nil)}
       (fn [request]
         (swap! sent conj request)
         (let [p (:census/path request)]
           (if-let [fixture (get docs p)]
             (ok (helper/fixture-string "geocoder" fixture))
             (throw (ex-info (str "No recorded response for " p) {:request request}))))))
      sent])))

(defn- fetcher
  []
  (first (recording)))

(defn- refusal
  "Returns the ex-info a thunk throws, or nil."
  [f]
  (try (f) nil (catch ExceptionInfo e e)))

(def ^:private census-2020
  {:benchmark "Public_AR_Current" :vintage "Census2020_Current"})

(def ^:private one-line
  "1600 Pennsylvania Ave NW, Washington, DC 20500")

(def ^:private santa-cruz-interior-point
  "The representative point `geoinfo` serves for 06087, as INTPTLON and INTPTLAT
  (verified 2026-12-21 and carried in doc/design.md)."
  {:x -122.0077889 :y 37.0123466})

(defn- request-for
  [sent path]
  (first (filter #(= path (:census/path %)) @sent)))

;; ---------------------------------------------------------------------------
;; The client

(deftest the-client-is-the-library-s-own-seam-and-holds-no-key
  (let [c (geocoder/client {:key "a key the geocoder has no use for"})]
    (is (= geocoder/geocoder-root (:census/base-uri c)))
    (is (nil? (client/key-of c)))
    (testing "and it carries the seam's own -fetch, so a test stubs it as it stubs every other"
      (is (contains? (meta c) `client/-fetch)))))

(deftest format-json-rides-on-every-request
  (let [[f sent] (recording)]
    (geocoder/benchmarks f)
    (geocoder/vintages f "Public_AR_Current")
    (geocoder/address f one-line census-2020)
    (geocoder/point f santa-cruz-interior-point census-2020)
    (is (seq @sent))
    (is (every? #(= "json" (get (:census/query %) "format")) @sent))
    (testing "and none of them is keyed"
      (is (every? #(false? (:census/keyed? %)) @sent)))))

;; ---------------------------------------------------------------------------
;; What the geocoder carries

(deftest benchmarks-are-read-and-more-than-one-of-them-is-default
  (let [served (get (doc "benchmarks.json") "benchmarks")
        bs     (geocoder/benchmarks (fetcher))]
    (is (= served bs) "the geocoder's own entries, with its own string keys")
    (testing "so a lookup names the benchmark it wants"
      (is (< 1 (count (filter #(true? (get % "isDefault")) bs)))))
    (is (some #(= "Public_AR_Current" (get % "benchmarkName")) bs))))

(deftest vintages-belong-to-the-benchmark-they-are-asked-under
  (let [[f sent] (recording)
        vs       (geocoder/vintages f "Public_AR_Current")
        served   (doc "vintages-public-ar-current.json")]
    (is (= "Public_AR_Current" (get (:census/query (request-for sent "vintages")) "benchmark")))
    (is (= (get served "vintages") vs))
    (testing "and not the benchmark list the same document also carries"
      (is (not= (get served "benchmarks") vs)))
    (is (some #(= "Census2020_Current" (get % "vintageName")) vs))))

(deftest the-two-lists-are-held-for-the-life-of-the-client
  (let [[f sent] (recording)]
    (dotimes [_ 2]
      (geocoder/benchmarks f)
      (geocoder/vintages f "Public_AR_Current"))
    (is (= 1 (count (filter #(= "benchmarks" (:census/path %)) @sent))))
    (is (= 1 (count (filter #(= "vintages" (:census/path %)) @sent))))
    (testing "and a second benchmark's vintages are a second request, because the pair is the key"
      (geocoder/vintages f "Public_AR_LUCA")
      (is (= 2 (count (filter #(= "vintages" (:census/path %)) @sent)))))))

;; ---------------------------------------------------------------------------
;; The address lookup

(deftest an-address-match-is-the-geocoder-s-own-data
  (let [[f sent] (recording)
        served   (get-in (doc "onelineaddress-1600-pennsylvania.json") ["result" "addressMatches"])
        r        (geocoder/address f one-line census-2020)]
    (is (= :match (:census/outcome r)))
    (is (= served (:census/matches r)))
    (is (= "Public_AR_Current" (:census/benchmark r)))
    (is (= "Census2020_Current" (:census/vintage r)))
    (is (some? (:census/input r)))
    (is (some? (:census/uri r)))
    (testing "asked for under the one line, the benchmark and the vintage the caller named"
      (let [query (:census/query (request-for sent "geographies/onelineaddress"))]
        (is (= one-line (get query "address")))
        (is (= "Public_AR_Current" (get query "benchmark")))
        (is (= "Census2020_Current" (get query "vintage")))))))

(deftest an-unmatched-address-is-a-named-outcome-and-not-an-error
  (let [[f] (recording {"geographies/onelineaddress" "onelineaddress-no-match.json"})
        r   (geocoder/address f "99999 Nowhere Street, Nowhereville, ZZ 00000" census-2020)]
    (is (= :no-match (:census/outcome r))
        "absence is at the top of the value, so nothing nested is inspected to find it")
    (is (= [] (:census/matches r)))
    (is (some? (:census/input r)) "and the geocoder's own echo of the request is still there")))

(deftest address-components-go-to-the-endpoint-that-takes-them-separately
  (let [[f sent] (recording)
        r        (geocoder/address f {:street "4600 Silver Hill Rd" :city "Washington"
                                      :state  "DC" :zip "20233"}
                                   census-2020)]
    (is (= :match (:census/outcome r)))
    (let [query (:census/query (request-for sent "geographies/address"))]
      (is (= "4600 Silver Hill Rd" (get query "street")))
      (is (= "Washington" (get query "city")))
      (is (= "DC" (get query "state")))
      (is (= "20233" (get query "zip"))))))

;; ---------------------------------------------------------------------------
;; The point lookup

(deftest a-point-answers-geographies-and-no-matches
  (let [[f sent] (recording)
        served   (get-in (doc "coordinates-06087.json") ["result" "geographies"])
        r        (geocoder/point f santa-cruz-interior-point census-2020)]
    (is (= :match (:census/outcome r)))
    (is (= served (:census/geographies r)))
    (is (not (contains? r :census/matches)) "a point is matched to nothing and carries no matches")
    (testing "sent as the geocoder names the pair, longitude under x"
      (let [query (:census/query (request-for sent "geographies/coordinates"))]
        (is (= (str (:x santa-cruz-interior-point)) (get query "x")))
        (is (= (str (:y santa-cruz-interior-point)) (get query "y")))))))

(deftest a-point-outside-every-boundary-is-no-match
  (let [[f] (recording {"geographies/coordinates" "coordinates-no-match.json"})
        r   (geocoder/point f {:x -150.0 :y 30.0} census-2020)]
    (is (= :no-match (:census/outcome r)))
    (is (empty? (:census/geographies r)))))

(deftest the-layer-set-differs-between-the-two-lookups
  ;; Nothing in this namespace encodes a layer list, because the two hosts' own
  ;; answers do not agree on one.
  (let [f        (fetcher)
        by-point (set (keys (geocoder/geoids (geocoder/point f santa-cruz-interior-point
                                                             census-2020))))
        matched  (first (:census/matches (geocoder/address f one-line census-2020)))
        by-addr  (set (keys (geocoder/geoids matched)))]
    (is (seq (set/difference by-point by-addr)))
    (is (seq (set/difference by-addr by-point)))))

;; ---------------------------------------------------------------------------
;; The GEOID convenience, beside the geocoder's own data and not in place of it

(deftest geoids-reads-the-server-s-own-layer-names
  (let [served (get-in (doc "coordinates-06087.json") ["result" "geographies"])
        by-layer (geocoder/geoids (geocoder/point (fetcher) santa-cruz-interior-point census-2020))]
    (is (= (set (keys served)) (set (keys by-layer)))
        "the layer names are the geocoder's own, spaces and years and all")
    (doseq [[layer entries] served]
      (is (= (mapv #(get % "GEOID") entries) (get by-layer layer))))
    (testing "and the GEOIDs the Santa Cruz County interior point sits in"
      (is (= ["06087"] (get by-layer "Counties")))
      (is (= ["06087121200"] (get by-layer "Census Tracts"))))))

(deftest geoids-reads-one-address-match
  (let [matched (first (:census/matches (geocoder/address (fetcher) one-line census-2020)))]
    (is (= (set (keys (get matched "geographies"))) (set (keys (geocoder/geoids matched)))))
    (is (= ["11001"] (get (geocoder/geoids matched) "Counties")))
    (testing "and everything else the match carries stays on the match"
      (is (some? (get matched "coordinates")))
      (is (some? (get matched "matchedAddress")))
      (is (some? (get matched "tigerLine")))
      (is (some? (get matched "addressComponents"))))))

(deftest geoids-refuses-an-address-response-by-naming-where-its-matches-are
  (let [r (geocoder/address (fetcher) one-line census-2020)
        e (refusal #(geocoder/geoids r))]
    (is (some? e) "an address response carries one set of geographies per match")
    (is (str/includes? (ex-message e) ":census/matches"))
    (is (= :geocoder (:census/kind (ex-data e))))))

;; ---------------------------------------------------------------------------
;; Refusals

(deftest a-400-carries-the-geocoder-s-own-sentence
  (let [served (doc "error-400-benchmark.json")
        bad    (helper/fetcher
                (fn [_] (helper/response
                         {:status  400
                          :headers json-headers
                          :body    (helper/fixture-string "geocoder" "error-400-benchmark.json")
                          :uri     (str geocoder/geocoder-root "/geographies/onelineaddress")})))
        e      (refusal #(geocoder/address bad one-line
                                           {:benchmark "NoSuchBenchmark"
                                            :vintage   "Census2020_Current"}))]
    (is (some? e))
    (is (= (get served "errors") (:census/errors (ex-data e))))
    (is (str/includes? (ex-message e) (first (get served "errors")))
        "the server's own sentence, not a paraphrase of it")
    (testing "classified by status, as everywhere in this library"
      (is (= :bad-query (:census/kind (ex-data e))))
      (is (= 400 (:census/status (ex-data e)))))))

(deftest a-failure-carrying-no-errors-array-keeps-the-client-s-own-kind
  (let [f (helper/fetcher
           (fn [_] (helper/response {:status  404
                                     :headers {"content-type" "text/html;charset=utf-8"}
                                     :body    "<html lang=\"en\">"})))
        e (refusal #(geocoder/benchmarks f))]
    (is (= :not-found (:census/kind (ex-data e))))
    (is (nil? (:census/errors (ex-data e))))))

(deftest a-lookup-names-its-benchmark-and-its-vintage
  (doseq [[what query] [["no benchmark" {:vintage "Census2020_Current"}]
                        ["no vintage"   {:benchmark "Public_AR_Current"}]
                        ["a key this library does not own"
                         (assoc census-2020 :benchmarks "Public_AR_Current")]]]
    (testing what
      (let [[f sent] (recording)
            e        (refusal #(geocoder/address f one-line query))]
        (is (some? e) "more than one benchmark is default, so neither is filled in here")
        (is (= :geocoder (:census/kind (ex-data e))))
        (is (empty? @sent) "and it is refused before a request is sent")))))

(deftest an-address-and-a-point-this-library-does-not-own-are-refused
  (let [[f sent] (recording)]
    (is (some? (refusal #(geocoder/address f {:city "Washington"} census-2020)))
        "components with no street")
    (is (some? (refusal #(geocoder/address f "" census-2020))))
    (is (some? (refusal #(geocoder/point f {:x -122.0} census-2020))))
    (is (some? (refusal #(geocoder/point f {:x "-122.0" :y "37.0"} census-2020))))
    (is (empty? @sent))))

;; ---------------------------------------------------------------------------
;; Live

(deftest ^:live the-interior-point-of-santa-cruz-county-is-06087
  (if-not (helper/live?)
    (is true "live tests are behind CENSUS_LIVE_TESTS")
    (let [g (geocoder/client)
          r (geocoder/point g santa-cruz-interior-point census-2020)]
      (is (= :match (:census/outcome r)))
      (testing "which is what geoinfo's own INTPTLON and INTPTLAT for 06087 should answer"
        (is (= ["06087"] (get (geocoder/geoids r) "Counties")))))))

(deftest ^:live the-default-is-not-one-thing
  (if-not (helper/live?)
    (is true "live tests are behind CENSUS_LIVE_TESTS")
    (let [g  (geocoder/client)
          bs (geocoder/benchmarks g)]
      (is (< 1 (count (filter #(true? (get % "isDefault")) bs))))
      (testing "and a vintage belongs to a benchmark"
        (is (some #(= "Census2020_Current" (get % "vintageName"))
                  (geocoder/vintages g "Public_AR_Current")))))))
