(ns census.geocoder
  "One address or one point to the geographies the Census Bureau's geocoder puts it in, and the benchmarks and vintages that name which boundaries answered."
  (:require [census.cache :as cache]
            [census.client :as client]
            [census.schema :as schema]
            [clojure.data.json :as json]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; The client

(def geocoder-root
  "The Census Geocoder root. A separate host from the Data API, and it takes no
  key, so every request this namespace sends is unkeyed."
  "https://geocoding.geo.census.gov/geocoder")

(defn client
  "Returns a fetcher for the geocoder: `census.client/client` with :base-uri at
  `geocoder-root` and no key, so these requests travel the one Fetcher seam the
  rest of this library travels, with its retry policy, its redirect policy and
  its single body read. The client holds no key, whatever CENSUS_API_KEY or :key
  says.

  opts are `census.client/client`'s."
  ([] (client {}))
  ([opts]
   (client/client (assoc opts :key false :base-uri (:base-uri opts geocoder-root)))))

(def ^:private default-fetcher
  "The client the shorter arities use, built once for the process on first use."
  (delay (client)))

;; ---------------------------------------------------------------------------
;; The values this namespace owns

(def ^:private Query
  "The benchmark and the vintage one lookup asks under, both named by the caller.
  Closed, because this library owns the shape.

  :vintage is the geocoder's own vintage name, a String such as
  \"Census2020_Current\", and is a different thing from the :census/vintage
  integer a dataset value carries."
  [:map {:closed true}
   [:benchmark schema/NonEmptyString]
   [:vintage schema/NonEmptyString]])

(def ^:private Address
  "An address as the one line the caller has, or as the components the geocoder
  takes separately."
  [:or
   schema/NonEmptyString
   [:map {:closed true}
    [:street schema/NonEmptyString]
    [:city {:optional true} schema/NonEmptyString]
    [:state {:optional true} schema/NonEmptyString]
    [:zip {:optional true} schema/NonEmptyString]]])

(def ^:private Point
  "A point as the geocoder names one: :x longitude and :y latitude, in degrees.
  INTPTLON and INTPTLAT, which `geoinfo` serves as a geography's representative
  point, go in that order."
  [:map {:closed true}
   [:x number?]
   [:y number?]])

(defn- a-query
  [query]
  (schema/validate Query query #:census{:kind :geocoder}))

;; ---------------------------------------------------------------------------
;; One request

(def ^:private json-content-type "application/json")

(defn- errors-of
  "Returns the sentences the geocoder refuses a request with, which it serves as
  `errors` beside a `status`: a benchmark it does not carry answers a real HTTP
  400, application/json, {\"errors\":[\"Invalid benchmark in request\"],\"status\":\"400\"},
  and so does a vintage (both measured 2026-12-22). nil where the body carries no
  such array."
  [text]
  (when text
    (let [doc (try (json/read-str text) (catch Exception _ nil))]
      (when (map? doc)
        (not-empty (filterv string? (get doc "errors")))))))

(defn- refuse!
  "Throws one failed request, carrying the geocoder's own sentences where it sent
  them and `census.client`'s own classification of the status either way."
  [resp]
  (let [{:census/keys [status uri headers] ct :census/content-type} resp
        errs (when (= json-content-type ct) (errors-of @(:census/body resp)))
        kind (client/classify status headers)]
    (force (:census/body resp))
    (throw (ex-info (if errs
                      (str "The geocoder answered " status " and refused the request: "
                           (str/join "; " errs) ". " uri)
                      (str "The geocoder answered " status " for " uri))
                    (cond-> #:census{:kind kind :status status :uri uri}
                      errs (assoc :census/errors errs))))))

(defn- fetch-document
  "Returns #:census{:document :uri} for one geocoder request, the document parsed
  with string keys. format=json rides on every request, and the status is read
  first and the content type second, as everywhere in this library."
  [fetcher path query]
  (let [resp (client/fetch fetcher #:census{:path   path
                                            :query  (assoc query "format" "json")
                                            :keyed? false})
        {:census/keys [status uri] ct :census/content-type} resp]
    (cond
      (not= 200 status)
      (refuse! resp)

      (not= json-content-type ct)
      (do (force (:census/body resp))
          (throw (ex-info (str "The geocoder answered 200 with content type " ct " for " uri)
                          #:census{:kind         :unexpected
                                   :status       status
                                   :content-type ct
                                   :uri          uri})))

      :else
      #:census{:document (json/read-str @(:census/body resp)) :census/uri uri})))

(defn- held
  "Returns one of the geocoder's own lists, held for the life of the client under
  every cache spec but false. Neither list carries a field to key an entry on, so
  it is held by its own request through `census.cache/store-session!` and written
  to no disk, as the TIGERweb manifests and the catalog documents are."
  [fetcher path query]
  (let [c (:census/cache fetcher)
        k [path query]]
    (or (cache/lookup-session c k)
        (cache/store-session! c k (:census/document (fetch-document fetcher path query))))))

;; ---------------------------------------------------------------------------
;; What the geocoder carries

(defn benchmarks
  "Returns the benchmarks the geocoder carries, as its own entries with its own
  string keys: `benchmarkName` is what a lookup names one by, beside `id`,
  `benchmarkDescription` and `isDefault`.

  More than one entry carries `isDefault` true: Public_AR_Current and
  Public_AR_LUCA both do (read 2026-12-22). So the default is not one thing, this
  namespace chooses none, and every lookup names the benchmark it wants."
  ([] (benchmarks @default-fetcher))
  ([fetcher] (vec (get (held fetcher "benchmarks" {}) "benchmarks"))))

(defn vintages
  "Returns one benchmark's vintages, as the geocoder's own entries:
  `vintageName` is what a lookup names one by, beside `id`,
  `vintageDescription` and `isDefault`. A vintage belongs to a benchmark, so the
  pair is the key and this takes the benchmark it is asked under.

  Refuses a benchmark the geocoder does not carry with the server's own sentence,
  which is what it answers 400 with."
  ([benchmark] (vintages @default-fetcher benchmark))
  ([fetcher benchmark]
   (vec (get (held fetcher "vintages" {"benchmark" benchmark}) "vintages"))))

;; ---------------------------------------------------------------------------
;; The two lookups

(def ^:private geographies-root "geographies/")

(defn- address-request
  "Returns [path params] for one address: a one-line address goes to the
  onelineaddress endpoint and components go to the endpoint that takes them
  separately."
  [address]
  (if (string? address)
    [(str geographies-root "onelineaddress") {"address" address}]
    [(str geographies-root "address")
     (reduce-kv (fn [m k v] (assoc m (name k) v)) {} address)]))

(defn- query-params
  [{:keys [benchmark vintage]}]
  {"benchmark" benchmark "vintage" vintage})

(defn- outcome-of
  [matched?]
  (if matched? :match :no-match))

(defn address
  "Returns the geographies the geocoder puts one address in.

  address is the one line the caller has, as a String, or the components the
  geocoder takes separately, as {:street \"4600 Silver Hill Rd\" :city
  \"Washington\" :state \"DC\" :zip \"20233\"}, of which only :street is
  required.

  query names the boundaries that answer: {:benchmark \"Public_AR_Current\"
  :vintage \"Census2020_Current\"}. Both are required, because more than one
  benchmark the geocoder serves carries `isDefault` true; `benchmarks` and
  `vintages` are what they are chosen from.

  Returns #:census{:outcome :matches :input :benchmark :vintage :uri}, where
  :census/outcome is :match or :no-match and :census/matches is the geocoder's
  own `addressMatches` array, each match a map with its own string keys:
  `matchedAddress`, `addressComponents`, `coordinates`, `tigerLine` and
  `geographies`. `geoids` is the convenience over one match's geographies.

  **An address the geocoder matches to nothing is HTTP 200 with an empty
  `addressMatches`**, which is absence as a value and not an error (measured
  2026-12-22), so it arrives as :census/outcome :no-match beside the :no-rows
  `census.data` answers 204 with. Nothing nested has to be inspected to learn
  there was no match, and nothing throws for one.

  A benchmark or a vintage the geocoder does not carry is a real HTTP 400 whose
  body names which of the two it was, so it is sent rather than checked here, and
  the refusal carries the server's own sentence under :census/errors."
  ([address-value query] (address @default-fetcher address-value query))
  ([fetcher address query]
   (let [q             (a-query query)
         a             (schema/validate Address address #:census{:kind :geocoder})
         [path params] (address-request a)
         {:census/keys [document uri]} (fetch-document fetcher path
                                                       (merge params (query-params q)))
         result        (get document "result")
         matches       (vec (get result "addressMatches"))]
     #:census{:outcome   (outcome-of (seq matches))
              :matches   matches
              :input     (get result "input")
              :benchmark (:benchmark q)
              :vintage   (:vintage q)
              :uri       uri})))

(defn point
  "Returns the geographies the geocoder puts one point in.

  point is {:x <longitude> :y <latitude>} in degrees, which is the order the
  geocoder names them in and the order `geoinfo`'s INTPTLON and INTPTLAT go in.
  query is `address`'s.

  Returns #:census{:outcome :geographies :input :benchmark :vintage :uri}, where
  :census/geographies is the geocoder's own map from a layer name to that
  layer's entries, with its own string keys. A point outside every boundary
  answers 200 with an empty `geographies` (measured 2026-12-22 for a point in the
  Pacific), which arrives as :census/outcome :no-match.

  This lookup carries no `addressMatches` and its layer set is not the address
  lookup's: a point answered with the lower state legislative district, which the
  address lookup did not, and the address lookup answered with incorporated
  places and urban areas, which this did not (both measured 2026-12-22). So
  nothing here encodes a layer list, and `geoids` reads the names the server
  sent."
  ([point-value query] (point @default-fetcher point-value query))
  ([fetcher point query]
   (let [q (a-query query)
         p (schema/validate Point point #:census{:kind :geocoder})
         {:census/keys [document uri]}
         (fetch-document fetcher (str geographies-root "coordinates")
                         (merge {"x" (str (:x p)) "y" (str (:y p))} (query-params q)))
         result       (get document "result")
         geographies  (get result "geographies")]
     #:census{:outcome     (outcome-of (some seq (vals geographies)))
              :geographies geographies
              :input       (get result "input")
              :benchmark   (:benchmark q)
              :vintage     (:vintage q)
              :uri         uri})))

;; ---------------------------------------------------------------------------
;; The join this exists for

(def ^:private geoid-field "GEOID")

(defn geoids
  "Returns {\"<layer name>\" [\"<GEOID>\" ...]} for one value carrying
  geographies: a `point` response, or one match of an `address` response. The
  layer names are the geocoder's own, spaces, years and all, as \"Census Tracts\"
  and \"Counties\" are; the congressional district and state legislative district
  layers carry the numbered session in their names, and which session that is
  moves with the vintage. The GEOID is what joins to a `census.data` row and to a
  TIGERweb feature.

  This is the convenience beside the geocoder's own data and not in place of it:
  everything else an entry carries stays on the value it came from. An `address`
  response carries its matches under :census/matches, and each of them comes
  here."
  [value]
  (let [geographies (cond
                      (contains? value :census/geographies) (:census/geographies value)
                      (contains? value "geographies")       (get value "geographies")

                      (contains? value :census/matches)
                      (throw (ex-info (str "An address response carries one set of geographies per"
                                           " match, under :census/matches. Pass a match.")
                                      #:census{:kind :geocoder :value value}))

                      :else
                      (throw (ex-info (str "A value carrying geographies is a `point` response or"
                                           " one match of an `address` response.")
                                      #:census{:kind :geocoder :value value})))]
    (update-vals geographies (fn [entries]
                               (into [] (keep #(get % geoid-field)) entries)))))
