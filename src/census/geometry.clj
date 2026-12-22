(ns census.geometry
  "TIGERweb service and layer resolution, GeoJSON as text or as data, and a GEOID attach that reads no coordinate."
  (:require [census.cache :as cache]
            [census.client :as client]
            [census.schema :as schema]
            [clojure.data.json :as json]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; The client

(def services-root
  "The TIGERweb MapServer root, which serves the Census Bureau's own polygons. A
  separate host from the Data API, and it takes no key, so every request this
  namespace sends is unkeyed."
  "https://tigerweb.geo.census.gov/arcgis/rest/services/TIGERweb")

(defn client
  "Returns a fetcher for TIGERweb: `census.client/client` with :base-uri at
  `services-root` and no key, so these requests travel the one Fetcher seam the
  rest of this library travels, with its retry policy, its redirect policy and
  its single body read. The client holds no key, whatever CENSUS_API_KEY or :key
  says.

  opts are `census.client/client`'s."
  ([] (client {}))
  ([opts]
   (client/client (assoc opts :key false :base-uri (:base-uri opts services-root)))))

(def ^:private default-fetcher
  "The client the shorter arities use, built once for the process on first use."
  (delay (client)))

;; ---------------------------------------------------------------------------
;; One request, and the failure a 200 can carry

(def ^:private document-content-types
  "What the two formats answer with: f=json gives application/json and f=geojson
  gives application/geo+json (measured 2026-12-22). `census.client/classify`
  calls a 200 of the second kind :unexpected, which is why this namespace reads
  the status and the content type itself."
  #{"application/json" "application/geo+json"})

(def ^:private error-at-head
  "ArcGIS answers a failed query with HTTP 200 and an error object in place of the
  document: where=NOSUCHFIELD='x' answers 200 with
  {\"error\":{\"code\":400,\"message\":\"Failed to execute query.\",\"details\":[]}},
  and a service this root does not carry answers 200 under f=json with the same
  shape at code 404 (both measured 2026-12-22). The object stands at the head of
  the body, so the text is screened for it before it is handed back, and the
  parsed document is checked for the key wherever this namespace parses one."
  #"\A\s*\{\s*\"error\"\s*:")

(defn- refuse-error!
  "Throws ArcGIS's own error, which it answers 200 with, carrying its code and its
  message."
  [uri err]
  (throw (ex-info (str "TIGERweb answered 200 and refused the request, code "
                       (get err "code") ": " (get err "message") ". " uri)
                  #:census{:kind    :geometry
                           :status  200
                           :code    (get err "code")
                           :message (get err "message")
                           :uri     uri})))

(defn- response
  "Returns #:census{:text :uri} for one TIGERweb request. The status is read
  first and the content type second, as everywhere in this library. A status
  `census.client` classifies as a failure keeps that classification as
  :census/kind, so a missing service or layer under f=geojson, which answers a
  real 404, arrives as :not-found."
  [fetcher path query]
  (let [resp (client/fetch fetcher #:census{:path path :query query :keyed? false})
        {:census/keys [status uri] ct :census/content-type} resp]
    (cond
      (not= 200 status)
      (let [kind (client/classify status (:census/headers resp))]
        (force (:census/body resp))
        (throw (ex-info (str "TIGERweb answered " status " for " uri
                             (when (= :not-found kind)
                               ", which is a service or a layer this root does not carry"))
                        #:census{:kind kind :status status :uri uri})))

      (not (contains? document-content-types ct))
      (do (force (:census/body resp))
          (throw (ex-info (str "TIGERweb answered 200 with content type " ct " for " uri)
                          #:census{:kind         :unexpected
                                   :status       status
                                   :content-type ct
                                   :uri          uri})))

      :else
      (let [text @(:census/body resp)]
        (when (and text (re-find error-at-head text))
          (refuse-error! uri (get (json/read-str text) "error")))
        #:census{:text text :uri uri}))))

(defn- parsed
  "Returns one response's body parsed with string keys, refusing a 200 that
  carries the error object in place of the document."
  [{:census/keys [text uri]}]
  (let [doc (json/read-str text)]
    (if-let [err (and (map? doc) (get doc "error"))]
      (refuse-error! uri err)
      doc)))

(defn- document
  "Returns one f=json document parsed with string keys. f=json is what the
  manifests and returnCountOnly answer in; a feature query asks for f=geojson,
  because f=json answers in Esri's own geometry encoding."
  [fetcher path query]
  (parsed (response fetcher path (assoc query "f" "json"))))

;; ---------------------------------------------------------------------------
;; The manifests

(defn- service-path [service] (str service "/MapServer"))

(defn- query-path [service layer-id] (str service "/MapServer/" layer-id "/query"))

(defn- manifest
  "Returns one manifest, held for the life of the client under every cache spec
  but false. No manifest carries a `modified` field to key an entry on, so it is
  held by path through `census.cache/store-session!` and written to no disk."
  [fetcher path]
  (let [c (:census/cache fetcher)]
    (or (cache/lookup-session c [path])
        (cache/store-session! c [path] (document fetcher path {})))))

(defn services
  "Returns the service names the TIGERweb root manifest carries, in its own order,
  with the folder prefix it writes each under stripped: the entry
  \"TIGERweb/Tracts_Blocks\" is the service \"Tracts_Blocks\".

  Read, never enumerated. tigerWMS_ACS2012 through tigerWMS_ACS2026 look
  contiguous and tigerWMS_ACS2020 is not among them, the same gap acs/acs1 has in
  the data catalog (read 2026-12-22)."
  ([] (services @default-fetcher))
  ([fetcher]
   (mapv (fn [entry]
           (let [n (get entry "name")]
             (or (second (str/split n #"/" 2)) n)))
         (get (manifest fetcher "") "services"))))

(defn- group-layer?
  [l]
  (= "Group Layer" (get l "type")))

(defn layers
  "Returns one service's feature layers as data, in the manifest's own order: a
  vector of #:census{:id :layer :group :min-scale :max-scale}, where
  :census/group is the name of the layer's parent group layer and nil for a layer
  whose parentLayerId is -1, which Tracts_Blocks carries beside its grouped ones
  (read 2026-12-22). The scale pair is the band the layer draws at, and layers
  sharing a service, a group and a name differ only in it.

  A group layer carries no features of its own and is not among these: each
  appears as the :census/group of its own children."
  ([service] (layers @default-fetcher service))
  ([fetcher service]
   (let [ls    (get (manifest fetcher (service-path service)) "layers")
         by-id (into {} (map (juxt #(get % "id") identity)) ls)]
     (into []
           (comp (remove group-layer?)
                 (map (fn [l]
                        #:census{:id        (get l "id")
                                 :layer     (get l "name")
                                 :group     (some-> (get by-id (get l "parentLayerId"))
                                                    (get "name"))
                                 :min-scale (get l "minScale")
                                 :max-scale (get l "maxScale")})))
           ls))))

;; ---------------------------------------------------------------------------
;; Resolving a layer

(defn- group-text
  [group]
  (if group (str " under \"" group "\"") " with no group"))

(defn- name-text
  "Returns one layer rendered as its name and its group, which is how a refusal
  names what a service does carry: the bands of one layer render alike and
  collapse under `distinct`."
  [{:census/keys [layer group]}]
  (str "\"" layer "\"" (group-text group)))

(defn- layer-text
  "Returns one candidate rendered as its name, its id and its group."
  [{:census/keys [id layer group]}]
  (str "\"" layer "\" at id " id (group-text group)))

(defn- bands?
  "True when candidates are scale bands of one another, which is what a distinct
  scale pair each says: a band is the same features drawn over its own range of
  scales."
  [cands]
  (= (count cands)
     (count (set (map (juxt :census/min-scale :census/max-scale) cands)))))

(defn- most-detailed
  "Returns the band drawn furthest in, which is the one with the smallest
  maxScale: a layer's maxScale is how far in ArcGIS draws it, and 0 is no limit
  at all."
  [cands]
  (first (sort-by (juxt :census/max-scale :census/min-scale :census/id) cands)))

(defn resolve-layer
  "Returns the id of the one layer the triple #:census{:service :group :layer}
  names, :census/group being the name of the parent group layer and nil or absent
  for an ungrouped layer. Addressed by name, never by a pinned id: in
  Tracts_Blocks the name \"Census Tracts\" is carried by a layer under each
  vintage group and by one with no group at all (read 2026-12-22).

  Layers sharing the triple are scale bands of the same features. They differ
  only in minScale and maxScale and a /query against any of them answers with the
  same geometry, so the most detailed band is resolved rather than refused: in
  State_County the group \"ACS 2026\" carries a band named \"States\" for each
  range of scales, and GEOID='06' answered from the narrowest and from the widest
  with a MultiPolygon of 12,103 vertices each (measured 2026-12-22). Detail for a query is chosen with
  :max-allowable-offset and not by the band.

  Refuses a triple no layer carries, naming the service's own groups and layer
  names, and refuses candidates that are not bands of one another, naming each
  with its id and its group."
  ([layer] (resolve-layer @default-fetcher layer))
  ([fetcher layer]
   (let [{:census/keys [service group] nm :census/layer}
         (schema/validate schema/Layer layer #:census{:kind :geometry})
         ls    (layers fetcher service)
         cands (filterv #(and (= nm (:census/layer %)) (= group (:census/group %))) ls)]
     (cond
       (empty? cands)
       (throw (ex-info (str "No layer named \"" nm "\"" (group-text group)
                            " in the service " service ", which carries "
                            (str/join ", " (distinct (map name-text ls))) ".")
                       #:census{:kind   :geometry
                                :layer  layer
                                :layers (mapv #(select-keys % [:census/id :census/layer
                                                               :census/group])
                                              ls)}))

       (not (bands? cands))
       (throw (ex-info (str "The name \"" nm "\"" (group-text group) " reaches layers in "
                            service " that are not scale bands of one another: "
                            (str/join "; " (map layer-text cands))
                            ". Two layers drawn over one range of scales are two layers.")
                       #:census{:kind       :geometry
                                :layer      layer
                                :candidates (mapv #(select-keys % [:census/id :census/layer
                                                                   :census/group
                                                                   :census/min-scale
                                                                   :census/max-scale])
                                                  cands)}))

       :else (:census/id (most-detailed cands))))))

;; ---------------------------------------------------------------------------
;; The query, as data

(def ^:private default-out-fields
  "GEOID, which is the join to a data row, and NAME."
  ["GEOID" "NAME"])

(def ^:private match-every
  "The predicate a query that names no geography sends, which matches every
  feature the layer carries. `count-features` is how to size that before asking
  for it."
  "1=1")

(defn- field-clause
  "Returns one `where` clause, the key upper-cased to the layer's own field name:
  :state gives STATE, :county COUNTY and :tract TRACT. Refuses a value carrying
  the quote the clause quotes with."
  [[k v]]
  (let [field (str/upper-case (name k))]
    (when (str/includes? v "'")
      (throw (ex-info (str "A :within value carries a single quote, and a `where` clause quotes"
                           " its value: " field " " (pr-str v)
                           ". A predicate of your own goes in :census/where.")
                      #:census{:kind :geometry :field field :value v})))
    (str field "='" v "'")))

(defn- where-clause
  "Returns the `where` a query asks for: :census/where verbatim, else one built
  from :within in field-name order, so one :within gives one predicate however
  the map was written. Refuses a query carrying both, because one of them would
  decide the features and the other would be dropped without a word."
  [{:keys [within] verbatim :census/where}]
  (or verbatim
      (not-empty (str/join " AND " (map field-clause (sort-by (comp name key) within))))
      match-every))

(defn- feature-params
  [{:keys [out-fields max-allowable-offset page-size page-offset return-geometry]
    :or   {out-fields default-out-fields return-geometry true}
    :as   q}]
  (cond-> {"where"          (where-clause q)
           "outFields"      (str/join "," out-fields)
           "returnGeometry" (str (boolean return-geometry))}
    max-allowable-offset (assoc "maxAllowableOffset" (str max-allowable-offset))
    page-size            (assoc "resultRecordCount" (str page-size))
    page-offset          (assoc "resultOffset" (str page-offset))))

(defn- a-query
  "Returns a validated query. Refuses one naming its features through both
  :within and :census/where, because one of them would decide the features and
  the other would be dropped without a word; it is refused here, before a
  manifest or a page is asked for."
  [query]
  (let [q (schema/validate schema/GeometryQuery (or query {}) #:census{:kind :geometry})]
    (when (and (:census/where q) (seq (:within q)))
      (throw (ex-info (str "A query names its features through :within or through :census/where,"
                           " and this one carries both: :within " (pr-str (:within q))
                           " and :census/where " (pr-str (:census/where q))
                           ". Drop whichever is not the one you meant.")
                      #:census{:kind :geometry :query q})))
    q))

(defn- feature-response
  "Sends one page of a feature query, as f=geojson so the geometry arrives in the
  encoding a GeoJSON reader takes."
  [fetcher path q]
  (response fetcher path (assoc (feature-params q) "f" "geojson")))

;; ---------------------------------------------------------------------------
;; The two reads

(def ^:private truncated-text
  "What a page says when more features matched than it carried. A page that
  carried them all omits the key rather than answering false (measured
  2026-12-22), so the text is read for the value and not for the key."
  #"\"exceededTransferLimit\"\s*:\s*true")

(def ^:private truncated-key "exceededTransferLimit")

(defn- paging-advice
  [uri]
  (str "TIGERweb marked this page " truncated-key
       ", so it is short of the features the query matched: " uri
       ". Raise :page-size, narrow the query, or take every page with"
       " `census.geometry/features`. :one-page returns this page as served."))

(defn geojson
  "Returns one query's FeatureCollection as the GeoJSON text the server sent, for
  a consumer who hands it to a GeoJSON reader, so only one party pays a parse:
  nothing here parses what it returns.

  query, all optional: :census/where, a predicate verbatim; :within, whose keys
  are the layer's own field names, as {:state \"06\" :county \"087\"};
  :out-fields, GEOID and NAME by default; :max-allowable-offset, the
  generalization the server applies, in degrees, which is what makes this a
  one-call path: a county's tracts come back two orders of magnitude smaller at
  0.001 than ungeneralized, and doc/design.md carries the measurement with its
  date; :return-geometry, true by default; :page-size and :page-offset, the record window; :one-page, which
  returns the page the server served and asserts nothing about the rest. A query
  naming no geography matches every feature the layer carries.

  Nothing generalized is a legal boundary. An authoritative one comes from
  TIGER/Line.

  Refuses a page the server marked exceededTransferLimit unless :one-page asked
  for that page, because a FeatureCollection short of what the query matched is
  the failure a caller cannot see in the value."
  ([layer query] (geojson @default-fetcher layer query))
  ([fetcher layer query]
   (let [q    (a-query query)
         id   (resolve-layer fetcher layer)
         path (query-path (:census/service layer) id)
         {:census/keys [text uri]} (feature-response fetcher path q)]
     (when (and (not (:one-page q)) (re-find truncated-text text))
       (throw (ex-info (paging-advice uri)
                       #:census{:kind :geometry :layer layer :query q :uri uri})))
     text)))

(defn features
  "Returns one query's FeatureCollection parsed as Clojure data with string keys,
  following the pages the server marks exceededTransferLimit and concatenating
  their \"features\" into one collection, so the value carries every feature the
  query matched. A page's own window moves by the number of features it carried.
  :one-page sends one request and returns that page as served. Takes everything
  `geojson` takes."
  ([layer query] (features @default-fetcher layer query))
  ([fetcher layer query]
   (let [q    (a-query query)
         id   (resolve-layer fetcher layer)
         path (query-path (:census/service layer) id)]
     (loop [offset   (:page-offset q 0)
            acc      []
            previous nil]
       (let [page (parsed (feature-response fetcher path (assoc q :page-offset offset)))
             fs   (vec (get page "features"))]
         ;; The window moves by what the page carried, so a server that stops
         ;; honoring resultOffset serves the same page forever. A page equal to
         ;; the one before it is that, and it is refused rather than returned,
         ;; because the collection would be short of what the query matched.
         (when (and (seq fs) (= fs previous))
           (throw (ex-info (str "The page at offset " offset " repeats the page before it, so this"
                               " server is not honoring resultOffset and the collection would be"
                               " short of the features the query matched. Ask for one page with"
                               " :one-page and page it yourself.")
                          #:census{:kind :geometry :offset offset :page-size (:page-size q)})))
         (let [all (into acc fs)]
           (if (and (not (:one-page q))
                    (true? (get page truncated-key))
                    (seq fs))
             (recur (+ offset (count fs)) all fs)
             (assoc page "features" all))))))))

(defn count-features
  "Returns how many features a query matches, which `returnCountOnly` answers
  without a geometry, so a caller can size a query before asking for it. Reads
  the :census/where and the :within a query carries and sends none of the rest."
  ([layer query] (count-features @default-fetcher layer query))
  ([fetcher layer query]
   (let [q    (a-query query)
         id   (resolve-layer fetcher layer)
         path (query-path (:census/service layer) id)]
     (get (document fetcher path {"where"           (where-clause q)
                                  "returnCountOnly" "true"})
          "count"))))

;; ---------------------------------------------------------------------------
;; The join

(def ^:private default-geoid-property "GEOID")

(defn attach
  "Returns collection with one value per feature put into that feature's
  \"properties\" under property, taken from by-geoid, a map from GEOID to the
  value. A feature whose GEOID by-geoid does not carry comes back unchanged.

  A map lookup: it reads each feature's \"properties\" and no coordinate. No
  namespace in this library dereferences a feature's geometry, measures a
  coordinate or constructs one, and the geometry a feature arrived with is the
  identical object it leaves with.

  opts: :geoid-property, \"GEOID\" by default, for a layer carrying the join key
  under another name."
  ([collection property by-geoid] (attach collection property by-geoid nil))
  ([collection property by-geoid {:keys [geoid-property]
                                  :or   {geoid-property default-geoid-property}}]
   (let [fs (get collection "features")]
     (when-not (sequential? fs)
       (throw (ex-info "A FeatureCollection carries its features under \"features\" as an array."
                       #:census{:kind :geometry :value collection})))
     (assoc collection "features"
            (mapv (fn [feature]
                    (let [geoid (get (get feature "properties") geoid-property)]
                      (if (contains? by-geoid geoid)
                        (assoc feature "properties"
                               (assoc (get feature "properties") property
                                      (get by-geoid geoid)))
                        feature)))
                  fs)))))
