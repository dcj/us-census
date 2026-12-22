(ns census.data
  "The data call: the request grammar over the geography planner, the chunked fetch and its stitch, the row builders, and the datafy and nav each row carries."
  (:require [census.catalog :as catalog]
            [census.client :as client]
            [census.geography :as geography]
            [census.schema :as schema]
            [census.variables :as variables]
            [clojure.core.protocols :as protocols]
            [clojure.data.json :as json]
            [clojure.string :as str])
  (:import (clojure.lang ExceptionInfo IReduceInit)))

(def ^:private max-variables
  "The API's own cap on one get list. The for and in predicates do not count
  against it, so the chunk size is flat."
  50)

(def ^:private geoid-column "GEOID")

(def ^:private ucgid-column "ucgid")

(def ^:private default-fetcher
  "The client the two-argument arities use, built once for the process on first
  use."
  (delay (client/client)))

;; ---------------------------------------------------------------------------
;; Row builders

(defn- munge-column
  "Returns a column name with its spaces, slashes and parentheses as hyphens, by
  the rule `census.schema/level-key` applies to a level name, so no munged column
  carries a keyword namespace."
  [column]
  (-> (str column)
      (str/replace #"[()\s/]+" "-")
      (str/replace #"-{2,}" "-")
      (str/replace #"^-|-$" "")))

(defn string-keys
  "Returns the row builder for an ordered column vector that keys a row by the
  API's own column names, as Strings. The default."
  [columns]
  (let [columns (vec columns)]
    (fn [row] (zipmap columns row))))

(defn keyword-keys
  "Returns the row builder for an ordered column vector that keys a row by
  keywords, with spaces, slashes and parentheses munged to hyphens: \"block
  group\" gives :block-group and \"county (or part)\" gives :county-or-part.
  Refuses a column
  vector in which two different names munge to one keyword, naming both, rather
  than dropping a column. A column the API served twice under one name is one
  key, as it is under `string-keys`."
  [columns]
  (let [columns (vec columns)
        ks      (mapv (comp keyword munge-column) columns)
        clashes (into (sorted-map)
                      (keep (fn [[k names]] (when (< 1 (count names)) [k (vec (sort names))])))
                      (reduce (fn [m [k column]] (update m k (fnil conj #{}) column))
                              {}
                              (map vector ks columns)))]
    (when (seq clashes)
      (throw (ex-info (str "These column names munge to one key: "
                           (str/join "; " (map (fn [[k names]]
                                                 (str (str/join " and " (map pr-str names))
                                                      " both give " k))
                                               clashes)))
                      #:census{:kind :data :collisions clashes})))
    (fn [row] (zipmap ks row))))

(defn- row-builder
  [request columns]
  ((:builder-fn request string-keys) columns))

;; ---------------------------------------------------------------------------
;; The get list

(defn- not-found?
  [e]
  (= :not-found (:census/kind (ex-data e))))

(defn- sibling-of
  "Returns a variable's margin of error, or nil where the dataset serves the
  variable no definition at all."
  [fetcher dataset variable]
  (try
    (variables/moe-sibling fetcher dataset variable)
    (catch ExceptionInfo e
      (when-not (not-found? e) (throw e)))))

(defn- with-margins
  "Returns the get list with each estimate's margin of error behind it, read off
  the estimate's own attributes. A variable with no margin passes through
  unexpanded, and a margin the caller already asked for is not asked for twice."
  [fetcher dataset vars]
  (let [asked (set vars)]
    (first
     (reduce (fn [[acc added] v]
               (let [m (sibling-of fetcher dataset v)]
                 (if (and m (not (contains? asked m)) (not (contains? added m)))
                   [(conj acc v m) (conj added m)]
                   [(conj acc v) added])))
             [[] #{}]
             vars))))

(defn- get-list
  [fetcher dataset request]
  (let [vars (vec (:variables request))]
    (when (empty? vars)
      (throw (ex-info "A request names at least one variable under :variables."
                      #:census{:kind :data :request request})))
    (if (:moe request)
      (with-margins fetcher dataset vars)
      vars)))

;; ---------------------------------------------------------------------------
;; One request

(defn- data-query
  [plan gets descriptive?]
  (let [{for-pred :census/for in-pred :census/in ucgid :census/ucgid} plan]
    (cond-> {"get" (str/join "," gets)}
      for-pred     (assoc "for" for-pred)
      in-pred      (assoc "in" in-pred)
      ucgid        (assoc "ucgid" ucgid)
      descriptive? (assoc "descriptive" "true"))))

(defn- fetch-chunk
  "Sends one chunk of the get list and returns its header, its label row where
  the request asked for one, and its rows as the API's own vectors."
  [fetcher path plan gets descriptive?]
  (let [{:census/keys [outcome body uri]}
        (client/request-body fetcher #:census{:path   path
                                              :query  (data-query plan gets descriptive?)
                                              :keyed? true})]
    (if (= :no-rows outcome)
      {:outcome :no-rows :uri uri}
      (let [[header & more] (json/read-str body)]
        {:outcome :rows
         :uri     uri
         :gets    gets
         :columns (vec header)
         :labels  (when descriptive? (vec (first more)))
         :rows    (vec (if descriptive? (rest more) more))}))))

;; ---------------------------------------------------------------------------
;; The stitch

(defn- pick
  [row idxs]
  (mapv #(nth row % nil) idxs))

(defn- split-columns
  "Returns [asked-for added] as index vectors over one chunk's header: a column
  present in the header and absent from that chunk's get list is one the server
  added, which is the only way to identify the columns a chunk is joined on."
  [columns gets]
  (let [asked (set gets)]
    (reduce (fn [[vs as] i]
              (if (contains? asked (nth columns i))
                [(conj vs i) as]
                [vs (conj as i)]))
            [[] []]
            (range (count columns)))))

(defn- chunk-parts
  [{:keys [columns gets] :as chunk}]
  (let [[value-idx added-idx] (split-columns columns gets)]
    (assoc chunk
           :value-idx     value-idx
           :added-idx     added-idx
           :added-columns (pick columns added-idx))))

(defn- index-rows
  "Returns a map from one chunk row's added-column values to its asked-for
  values. Refuses a chunk whose added columns do not identify its rows, because
  a positional recombination is how a wrong number gets into a result."
  [{:keys [rows value-idx added-idx]}]
  (reduce (fn [m row]
            (let [k (pick row added-idx)]
              (when (contains? m k)
                (throw (ex-info (str "The geography " (pr-str k) " came back more than once in one"
                                     " chunk of this request, so the chunks cannot be joined on it.")
                                #:census{:kind :data :geography k})))
              (assoc m k (pick row value-idx))))
          {}
          rows))

(defn- stitch
  "Returns {:columns :labels :rows} from the chunks of one request, joined on the
  columns present in each chunk's header and absent from that chunk's get list.
  A single chunk is the API's own header and rows, verbatim. Refuses chunks whose
  added columns disagree, and refuses a geography one chunk served and another
  did not."
  [chunks]
  (if (= 1 (count chunks))
    (select-keys (first chunks) [:columns :labels :rows])
    (let [parts        (mapv chunk-parts chunks)
          [head & tail] parts
          added        (:added-columns head)]
      (doseq [c tail]
        (when (not= added (:added-columns c))
          (throw (ex-info (str "The chunks of this request came back with different geography"
                               " columns: " (pr-str added) " and " (pr-str (:added-columns c)))
                          #:census{:kind :data :columns [added (:added-columns c)]}))))
      (let [indexed (mapv index-rows tail)]
        {:columns (into (vec (mapcat #(pick (:columns %) (:value-idx %)) parts)) added)
         :labels  (when (some :labels parts)
                    (into (vec (mapcat #(pick (:labels %) (:value-idx %)) parts))
                          (pick (:labels head) (:added-idx head))))
         :rows    (mapv (fn [row]
                          (let [k (pick row (:added-idx head))]
                            (-> (pick row (:value-idx head))
                                (into (mapcat (fn [m c]
                                                (or (get m k)
                                                    (throw (ex-info
                                                            (str "The geography " (pr-str k)
                                                                 " is absent from the chunk asking"
                                                                 " for " (pr-str (:gets c)) ".")
                                                            #:census{:kind :data :geography k}))))
                                              indexed tail))
                                (into k))))
                        (:rows head))}))))

;; ---------------------------------------------------------------------------
;; The derived GEOID column

(defn- geoid-fn
  "Returns a function of one row giving its GEOID, or nil where the request
  derives none: the component columns in requires order, or the ucgid column's
  GEOIDFQ under that addressing. Nothing is derived under a verbatim for
  predicate, and nothing where the header already carries the column."
  [plan index]
  (let [components (:census/components plan)
        ucgid-idx  (get index ucgid-column)]
    (cond
      (contains? index geoid-column) nil

      (and (seq components) (every? index components))
      (let [idxs (mapv index components)]
        (fn [row] (str/join (map #(nth row % nil) idxs))))

      (and (:census/ucgid plan) ucgid-idx)
      (fn [row] (:census/geoid (geography/parse-geoidfq (nth row ucgid-idx nil)))))))

(defn- with-geoid
  "Returns the stitched result carrying its derived GEOID column, where the
  request derives one."
  [{:keys [columns labels rows] :as result} plan]
  (if-let [geoid (geoid-fn plan (into {} (map-indexed (fn [i c] [c i])) columns))]
    (assoc result
           :columns (conj (vec columns) geoid-column)
           :labels  (when labels (conj (vec labels) geoid-column))
           :rows    (mapv #(conj (vec %) (geoid %)) rows))
    result))

;; ---------------------------------------------------------------------------
;; datafy and nav

(defn- definition
  "Returns one column's variable definition, or nil where the dataset serves the
  name none."
  [fetcher dataset column]
  (try
    (variables/variable fetcher dataset column)
    (catch ExceptionInfo e
      (when-not (not-found? e) (throw e)))))

(defn- component-level
  "Returns the registry entry for a component column, chosen among the entries
  sharing its name by the one whose requires chain this query's own chain
  carries. Returns every candidate where that does not decide it."
  [reg components column]
  (let [named (filterv #(= column (:census/name %)) (vals reg))
        chain (set (take-while #(not= column %) components))
        on-chain (filterv #(every? chain (:census/requires %)) named)]
    (cond
      (= 1 (count on-chain)) (first on-chain)
      (= 1 (count named))    (first named)
      :else                  named)))

(defn- navigator
  "Returns the nav each row of one response carries: a geography component column
  to its level entry, the ucgid column to its parsed GEOIDFQ, the derived GEOID
  column to its components, and anything else to its variable definition. Nothing
  is fetched until it is called."
  [{:keys [fetcher dataset reg components level]}]
  (let [component-of (into {} (mapcat (fn [c] [[c c] [(munge-column c) c]])) components)]
    (fn [_row k v]
      (let [column (if (keyword? k) (name k) (str k))]
        (or (cond
              (= geoid-column column) (geography/parse-geoid (:census/sumlevel level) v)
              (= ucgid-column column) (geography/parse-geoidfq v)
              (component-of column)   (component-level reg components (component-of column))
              :else                   (definition fetcher dataset column))
            v)))))

(defn- response-navigator
  "Returns the nav the response map carries: its vintage to the dataset's catalog
  entry and its level to the registry entry the plan came from."
  [{:keys [fetcher dataset reg level]}]
  (fn [_response k v]
    (or (case k
          :census/vintage (catalog/entry fetcher dataset)
          :census/level   (get reg (:census/sumlevel level))
          nil)
        v)))

(defn- navigable
  "Returns m carrying datafy and nav in its metadata. Both protocols are
  :extend-via-metadata, so m stays a plain map, and metadata on a map survives
  assoc, select-keys and being carried as an element through mapv and into."
  [m nav]
  (with-meta m {`protocols/datafy identity
                `protocols/nav    nav}))

;; ---------------------------------------------------------------------------
;; The one execution path

(defn- absent!
  [result request]
  (throw (ex-info (str "The API answered 204 with no rows for " (:census/uri result)
                       ". A geography absent from this vintage answers the same way."
                       " Pass {:on-absent :nil} to take nil instead.")
                  #:census{:kind    :no-rows
                           :uri     (:census/uri result)
                           :plan    (:census/plan result)
                           :request request})))

(defn- execute
  "Returns one request's outcome: the chunks sent, stitched, with the derived
  GEOID column and the context a row's nav closes over. The chunking lives here
  and nowhere else."
  [fetcher dataset request]
  (let [request   (schema/validate schema/Request request #:census{:kind :data})
        verbatim? (boolean (or (:census/for request) (:census/ucgid request)))
        reg       (when-not verbatim? (geography/levels fetcher dataset))
        plan      (geography/plan reg request)
        path      (catalog/dataset-path dataset)
        gets      (get-list fetcher dataset request)
        descr?    (boolean (:descriptive request))
        fetched   (reduce (fn [acc chunk-gets]
                            (let [r (fetch-chunk fetcher path plan chunk-gets descr?)]
                              (cond-> (conj acc r)
                                (= :no-rows (:outcome r)) reduced)))
                          []
                          (partition-all max-variables gets))
        level     (:census/level plan)
        base      #:census{:requests (count fetched)
                           :uri      (:uri (first fetched))
                           :plan     plan
                           :level    level
                           :vintage  (:census/vintage dataset)
                           :period   (catalog/period dataset)}
        context   {:fetcher    fetcher
                   :dataset    dataset
                   :reg        reg
                   :components (:census/components plan)
                   :level      level}]
    (if (some #(= :no-rows (:outcome %)) fetched)
      (assoc base :census/outcome :no-rows :census/columns nil :census/rows nil :census/labels nil)
      (let [{:keys [columns labels rows]} (-> (stitch fetched) (with-geoid plan))]
        (assoc base
               :census/outcome :rows
               :census/columns columns
               :census/labels  labels
               :census/rows    rows
               :census/context context)))))

(defn- response
  "Returns the public response map: the execution's own keys, less the nav
  context, with datafy and nav on the map itself."
  [result]
  (navigable (dissoc result :census/context)
             (response-navigator (:census/context result))))

;; ---------------------------------------------------------------------------
;; The three public calls

(defn- reducible*
  [fetcher dataset request outcome!]
  (reify IReduceInit
    (reduce [_ f init]
      (let [result (execute fetcher dataset request)]
        (when outcome! (outcome! (:census/outcome result)))
        (if (= :no-rows (:census/outcome result))
          (if (= :nil (:on-absent request :throw))
            init
            (absent! result request))
          (let [build (row-builder request (:census/columns result))
                nav   (navigator (:census/context result))]
            (reduce f init (map #(navigable (build %) nav) (:census/rows result)))))))))

(defn reducible
  "Returns an `IReduceInit` over one request's rows as maps, which is the
  primitive the other two calls are built on: the chunking and the stitch happen
  once, here. Nothing is sent until it is reduced.

  A row is keyed by the API's own column names as Strings, or as :builder-fn
  says, and carries datafy and nav in its metadata, where nav fetches on the
  call and not before. Throws where the API answered 204, which is what a geography
  absent from the requested vintage and a genuinely empty result both answer;
  {:on-absent :nil} reduces over no rows instead. The two-argument arity uses one
  process-wide client."
  ([dataset request] (reducible @default-fetcher dataset request))
  ([fetcher dataset request] (reducible* fetcher dataset request nil)))

(defn fetch
  "Returns one request's response as a map: #:census{:outcome :columns :rows
  :labels :requests :uri :plan :level :vintage :period}, where :census/columns is
  an ordered vector in which a column the API served twice is a column twice,
  :census/rows are the API's own vectors of Strings and nils, and :census/labels
  is the label row descriptive=true adds. The map carries datafy and nav in its
  metadata.

  Answers 204 as #:census{:outcome :no-rows} with no columns and no rows, which
  is what a geography absent from the requested vintage and a genuinely empty
  result both answer, and never throws for it. The two-argument arity uses one
  process-wide client."
  ([dataset request] (fetch @default-fetcher dataset request))
  ([fetcher dataset request] (response (execute fetcher dataset request))))

(defn rows
  "Returns one request's rows as a realized vector of maps, each keyed by the
  API's own column names as Strings, or as :builder-fn says, and each carrying
  datafy and nav in its metadata.

  Throws where the API answered 204, carrying the geography plan under
  :census/plan in `ex-data`, because a caller who reached for this has already
  decided absence is a bug; {:on-absent :nil} returns nil instead. The
  two-argument arity uses one process-wide client."
  ([dataset request] (rows @default-fetcher dataset request))
  ([fetcher dataset request]
   (let [outcome (volatile! nil)
         result  (into [] (reducible* fetcher dataset request #(vreset! outcome %)))]
     (when-not (= :no-rows @outcome)
       result))))
