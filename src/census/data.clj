(ns census.data
  "The data call: the request grammar over the geography planner and over the predicates a timeseries dataset declares, the chunked fetch and its stitch, the row builders, and the datafy and nav each row carries."
  (:require [census.catalog :as catalog]
            [census.client :as client]
            [census.geography :as geography]
            [census.schema :as schema]
            [census.variables :as variables]
            [clojure.core.protocols :as protocols]
            [clojure.data.json :as json]
            [clojure.string :as str])
  (:import (clojure.lang ExceptionInfo IReduceInit PersistentQueue)
           (java.util.concurrent Callable ExecutorService Executors Future ThreadFactory)))

(def ^:private max-variables
  "The API's own cap on one get list. The for and in predicates do not count
  against it, so the chunk size is flat."
  50)

(def ^:private wildcard
  "The value a request gives a parent to mean every one of them."
  "*")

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
;; The group a get list addresses

(def ^:private group-item
  "The get item that addresses a whole group, whose name it carries in
  parentheses."
  #"(?i)^group\((.+)\)$")

(defn- group-name
  "Returns the group name one get item addresses, or nil for a plain variable."
  [item]
  (some-> (re-matches group-item (str item)) (nth 1) str/trim not-empty))

(defn- group-asked
  "Returns the group a request's variables address, or nil where they address
  none. Refuses a get list naming a group more than once, naming each: the API
  answers `error: Invalid syntax only one group is allowed in the 'get'
  parameter` for one (measured 2026-12-22, for two different groups and for one
  named twice), and this reads the request itself, so nothing has been sent."
  [vars]
  (let [names (into [] (keep group-name) vars)]
    (when (< 1 (count names))
      (throw (ex-info (str "A get list names one group, and this request names "
                           (count names) ": "
                           (str/join " and " (map pr-str names))
                           (when (apply = names)
                             ", which are the same group")
                           ".")
                      #:census{:kind :data :groups names})))
    (first names)))

(defn- group-expansion
  "Returns the variable names one group's own groups/<GROUP>.json carries, as a
  set. The document is read before the request because the group is one item in
  the get list and the server answers it as every variable the group holds: those
  names are what tells an expanded column from a column the server added, which
  is what the chunks of a wide request are joined on. A group the dataset serves
  no document for is refused here, naming it."
  [fetcher dataset nm]
  (try
    (set (keys (variables/group fetcher dataset nm)))
    (catch ExceptionInfo e
      (if (not-found? e)
        (throw (ex-info (str "The dataset " (catalog/dataset-path dataset)
                             " serves no group named " (pr-str nm) ".")
                        #:census{:kind :data :group nm}
                        e))
        (throw e)))))

;; ---------------------------------------------------------------------------
;; The predicates a timeseries dataset declares

(def ^:private geography-predicate-names
  "The two predicates a dataset declares for its own geography, which the planner
  writes from :level and :within and a verbatim :census/for carries whole."
  #{"for" "in"})

(def ^:private datetime-point
  "One end of a datetime predicate's value, written as the API reads it: a year,
  a year and a month, a year and a quarter as Qn, or a year, a month and a day.
  Measured 2026-12-22 against timeseries/eits/qtax: `2024-Q1` is read and
  `2024-q1` answers `unsupported date/time format`, so the Q is a capital."
  #"\d{4}(?:-(?:Q\d|\d{2}(?:-\d{2})?))?")

(def ^:private component-order
  "The order the components a point writes are named in, for a message. A name a
  dataset declares that is not here follows them, so a component the Bureau adds
  is still named rather than dropped."
  ["year" "quarter" "month" "day"])

(defn- point-components
  "Returns the component names one point writes, read off the point itself rather
  than from a fixed vocabulary: the second part is a quarter where it is written
  Qn and a month otherwise. No timeseries dataset declares a day (surveyed
  2026-12-22), and the API refuses a part after a quarter."
  [point]
  (let [[_ second-part third-part] (str/split point #"-")]
    (cond-> ["year"]
      second-part (conj (if (str/starts-with? second-part "Q") "quarter" "month"))
      third-part  (conj "day"))))

(defn- datetime-points
  "Returns the points one datetime value names, or nil where it is none of the
  forms the API reads: a point, `from` a point, `to` a point, or `from` a point
  `to` another. All four verified against timeseries/poverty/saipe on
  2026-12-22, where `*` is not among them."
  [value]
  (let [parts (str/split (str/trim value) #"\s+")]
    (case (mapv #(if (re-matches datetime-point %) :point %) parts)
      [:point]                    [(nth parts 0)]
      ["from" :point]             [(nth parts 1)]
      ["to" :point]               [(nth parts 1)]
      ["from" :point "to" :point] [(nth parts 1) (nth parts 3)]
      nil)))

(defn- accepted-components
  "Returns the components a declaration carries as true, named as it names them,
  so a component this library has no word for is still reported."
  [accepts]
  (let [declared (into #{} (keep (fn [[k v]] (when (true? v) k))) accepts)
        known    (filterv declared component-order)]
    (into known (sort (remove (set known) declared)))))

(defn- point-problem
  "Returns what the dataset refuses about one point, or nil: a component its own
  datetime sub-map does not carry as true. A dataset accepting a year refuses a
  month, which the API answers as `error: unexpected month in date/time
  predicate` (measured 2026-12-22 against timeseries/poverty/saipe)."
  [nm point accepts]
  (let [written (point-components point)
        refused (remove #(true? (get accepts %)) written)]
    (when (seq refused)
      (str "it accepts " nm " as "
           (if-let [ok (seq (accepted-components accepts))]
             (str/join " and " ok)
             "no component at all")
           ", and " point " names a " (str/join " and a " refused)))))

(defn- datetime-problem
  "Returns what is wrong with one datetime predicate's value, or nil. A dataset
  serving the predicate no datetime sub-map constrains no component, so only the
  form is read."
  [nm value accepts]
  (if-let [points (datetime-points value)]
    (when accepts
      (first (keep #(point-problem nm % accepts) points)))
    (str nm " " (pr-str value) " is not a date the API reads, which is a year,"
         " a year and a month as 2024-01, or either of those after `from`, after"
         " `to`, or as `from 2020 to 2022`")))

(defn- predicate-problems
  "Returns every problem the dataset's own declaration settles about one
  request's predicates, as the clauses of one refusal."
  [gets predicates {:census/keys [names required predicate-only datetime]}]
  (let [supplied (into (set gets) (keys predicates))
        named    (fn [ks] (str/join ", " (map pr-str (sort ks))))
        missing  (remove supplied required)
        unknown  (remove names (keys predicates))
        geo      (filter geography-predicate-names (keys predicates))
        in-get   (filter predicate-only gets)
        clauses  (cond-> []
                   (seq missing)
                   (conj (str "it requires " (named missing)
                              ", which this request carries in neither :variables"
                              " nor :predicates"))

                   (seq unknown)
                   (conj (str "it declares no predicate named " (named unknown)))

                   (seq geo)
                   (conj (str (named geo) " names the geography, which this library writes from"
                              " :level and :within, and a verbatim one goes in :census/for"))

                   (seq in-get)
                   (conj (str "it serves " (named in-get) " as a predicate only, so :predicates"
                              " carries it and :variables does not")))]
    (into clauses
          (keep (fn [[nm v]] (when (contains? datetime nm)
                               (datetime-problem nm v (get datetime nm)))))
          predicates)))

(defn- sent-predicates
  "Returns one request's predicates as the API's own query parameters, an integer
  value as the digits it prints."
  [request]
  (into {} (map (fn [[k v]] [k (str v)])) (:predicates request)))

(defn- checked-predicates
  "Returns predicates, refusing in one message every problem the dataset's own
  variables.json settles: a required predicate the request supplies nowhere, a
  predicate the document declares no variable for, a date outside the components
  that predicate accepts, a geography written as a predicate, and a
  predicate-only variable in the get list. The API names one missing predicate
  per refusal, so a request short of several is one round trip each until the
  declaration is read instead."
  [predicates dataset gets declared]
  (let [problems (predicate-problems gets predicates declared)]
    (when (seq problems)
      (throw (ex-info (str "The dataset " (catalog/dataset-path dataset)
                           " refuses this request: " (str/join "; " problems) ".")
                      #:census{:kind       :timeseries
                               :dataset    dataset
                               :predicates predicates
                               :problems   (vec problems)})))
    predicates))

;; ---------------------------------------------------------------------------
;; One request

(defn- data-query
  [plan gets {:keys [descriptive? predicates]}]
  (let [{for-pred :census/for in-pred :census/in ucgid :census/ucgid} plan]
    (cond-> (into {"get" (str/join "," gets)} predicates)
      for-pred     (assoc "for" for-pred)
      in-pred      (assoc "in" in-pred)
      ucgid        (assoc "ucgid" ucgid)
      descriptive? (assoc "descriptive" "true"))))

(defn- fetch-chunk
  "Sends one chunk of the get list and returns its header, its label row where
  the request asked for one, and its rows as the API's own vectors. opts carries
  :descriptive? and the :predicates every request of one execution sends."
  [fetcher path plan gets {:keys [descriptive?] :as opts}]
  (let [{:census/keys [outcome body uri]}
        (client/request-body fetcher #:census{:path   path
                                              :query  (data-query plan gets opts)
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

(defn- asked-columns
  "Returns the column names one chunk asked for: the items of its own get list,
  and every variable name the group document carries where that list addresses a
  group."
  [gets expansion]
  (cond-> (set gets)
    (and (seq expansion) (some group-name gets)) (into expansion)))

(defn- split-columns
  "Returns [asked-for added] as index vectors over one chunk's header: a column
  present in the header and absent from what that chunk asked for is one the
  server added, which is the only way to identify the columns a chunk is joined
  on."
  [columns asked]
  (reduce (fn [[vs as] i]
            (if (contains? asked (nth columns i))
              [(conj vs i) as]
              [vs (conj as i)]))
          [[] []]
          (range (count columns))))

(defn- chunk-parts
  [expansion {:keys [columns gets] :as chunk}]
  (let [[value-idx added-idx] (split-columns columns (asked-columns gets expansion))]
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
  columns present in each chunk's header and absent from what that chunk asked
  for, which is its get list and, for the chunk addressing a group, the names in
  expansion. A single chunk is the API's own header and rows, verbatim. Refuses
  chunks whose added columns disagree, and refuses a geography one chunk served
  and another did not."
  [chunks expansion]
  (if (= 1 (count chunks))
    (select-keys (first chunks) [:columns :labels :rows])
    (let [parts        (mapv #(chunk-parts expansion %) chunks)
          [head & tail] parts
          added        (:added-columns head)]
      (doseq [c tail]
        (when (not= added (:added-columns c))
          (throw (ex-info (str "The chunks of this request came back with different geography"
                               " columns: " (pr-str added) " and " (pr-str (:added-columns c))
                               ;; A chunk asking for a group reads its asked-for
                               ;; columns off the group document, so a document
                               ;; short of a name the header carried leaves that
                               ;; name looking like a column the server added.
                               (when (seq expansion)
                                 (str ". This request asks for a group, and a group document short"
                                      " of a name its header carries reads that way.")))
                          #:census{:kind      :data
                                   :columns   [added (:added-columns c)]
                                   :expansion expansion}))))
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
;; The geography chunks

(def ^:private enumeration-variable
  "The get list of the request that enumerates a parent level's values. Those
  values are read off the component column the server adds and not off this one,
  so one item is enough."
  "NAME")

(defn- refuse!
  [message info]
  (throw (ex-info message (merge #:census{:kind :data} info))))

(defn- level-keyword
  "Returns the registry's own keyword for a level keyword as a caller writes it,
  by the rule :level is read under: :block_group and :block-group both give
  :block-group."
  [k]
  (schema/level-key (str/replace (name k) "_" "-")))

(defn- refuse-unsplittable!
  "Refuses the two :chunk-by requests that need no document to decide, and so
  before anything is sent: one addressed verbatim, where the library holds the
  API's own words and knows no hierarchy behind them, and one whose :within pins
  that parent to a single code."
  [request]
  (when-let [chunk-by (:chunk-by request)]
    (when (or (:census/for request) (:census/ucgid request))
      (refuse! (str ":chunk-by " chunk-by " splits a level into its parents, and a :census/for or"
                    " :census/ucgid request names its geography in the API's own words, whose"
                    " hierarchy this library does not know.")
               #:census{:chunk-by chunk-by :request request}))
    (let [k (level-keyword chunk-by)
          v (get (:within request) k)]
      (when (and (some? v) (not= wildcard v))
        (refuse! (str ":chunk-by " chunk-by " is already pinned to " (pr-str v)
                      " under :within, which is one chunk. A parent named as " (pr-str wildcard)
                      " is every one of them, and splits.")
                 #:census{:chunk-by chunk-by :request request})))))

(defn- chunk-by-name
  "Returns the API's own name of the parent level :chunk-by addresses, or nil
  where the request names none. Refuses a parent outside the target level's
  requires chain, which is the chain the enumeration reads a value from."
  [request plan]
  (when-let [chunk-by (:chunk-by request)]
    (let [requires (vec (butlast (:census/components plan)))
          k        (level-keyword chunk-by)]
      (if-let [nm (first (filter #(= k (schema/level-key %)) requires))]
        nm
        (refuse! (str ":chunk-by " chunk-by " is not a parent of '"
                      (:census/name (:census/level plan)) "', which requires "
                      (if (seq requires) (str/join ", " (map pr-str requires)) "no parent") ".")
                 #:census{:chunk-by chunk-by :requires requires})))))

(defn- enumerate
  "Returns {:values :uri} for one parent level, by querying that level under the
  parents above it in the target's own chain and reading the component column it
  carries for itself. One request, and it is counted."
  [{:keys [fetcher reg path request plan predicates enumeration-gets]} nm sent]
  (let [above  (into #{} (comp (take-while #(not= nm %)) (map schema/level-key))
                     (:census/components plan))
        within (not-empty (select-keys (:within request) above))
        plan   (geography/plan reg (cond-> {:level (schema/level-key nm)}
                                     within                      (assoc :within within)
                                     (some? (:validate request)) (assoc :validate (:validate request))))
        column (peek (:census/components plan))
        _      (swap! sent inc)
        chunk  (fetch-chunk fetcher path plan enumeration-gets {:predicates predicates})]
    (if (= :no-rows (:outcome chunk))
      {:values [] :uri (:uri chunk)}
      (let [i (get (into {} (map-indexed (fn [i c] [c i])) (:columns chunk)) column)]
        (when-not i
          (refuse! (str "The request enumerating '" column "' came back without that column: "
                        (pr-str (:columns chunk)) ".")
                   #:census{:chunk-by (:chunk-by request) :columns (:columns chunk)}))
        {:values (into [] (comp (map #(nth % i nil)) (remove nil?) (distinct)) (:rows chunk))
         :uri    (:uri chunk)}))))

(defn- geography-plans
  "Returns {:plans :uri}: one plan per geography chunk, and the URI of the
  enumeration where there was one. A request naming no :chunk-by is its own
  single plan and sends nothing here."
  [{:keys [reg request plan] :as prepared} sent]
  (if-let [nm (chunk-by-name request plan)]
    (let [k (schema/level-key nm)
          {:keys [values uri]} (enumerate prepared nm sent)]
      {:plans (mapv (fn [v] (geography/plan reg (assoc-in request [:within k] v))) values)
       :uri   uri})
    {:plans [plan]}))

;; ---------------------------------------------------------------------------
;; The one execution path

(def ^:private no-geography-plan
  "The geography half of a request that names none, which a timeseries dataset
  permits: timeseries/eits/ftd answers a query carrying its required predicates
  and no `for` at all (measured 2026-12-22)."
  #:census{:components nil})

(defn- timeseries?
  "True for a dataset value carrying no vintage, which is what makes a request a
  timeseries request. The dataset value says it, so nothing is fetched to decide
  it: `census.catalog/dataset-path` already addresses such a value by its path
  alone, and in the catalog the entries carrying no c_vintage are exactly those
  carrying c_isTimeseries (measured 2026-12-21)."
  [dataset]
  (nil? (:census/vintage dataset)))

(defn- prepare
  "Returns what one execution needs before its first data request: the validated
  request, the registry, the base plan, the dataset's path, the get list, the
  predicates a timeseries request carries and whether a label row was asked for.
  Everything it reads is metadata, which needs no key."
  [fetcher dataset request]
  (let [ts?        (timeseries? dataset)
        request    (schema/validate (if ts? schema/TimeseriesRequest schema/Request)
                                    request #:census{:kind :data})
        _          (refuse-unsplittable! request)
        verbatim?  (boolean (or (:census/for request) (:census/ucgid request)))
        addressed? (boolean (or verbatim? (:level request) (:census/sumlevel request)))
        ;; :within carries the parents a level sits inside, so without a level
        ;; there is nothing for them to be parents of. Unrefused they reach no
        ;; `in` predicate and the query answers for the whole nation, which is a
        ;; wrong answer rather than a refused one.
        _          (when (and (seq (:within request)) (not addressed?))
                     (throw (ex-info (str ":within names the parents a level sits inside, and this"
                                          " request names no level: " (pr-str (:within request))
                                          ". Add :level, or :census/sumlevel, or address the"
                                          " geography with :census/for.")
                                     #:census{:kind :data :within (:within request)
                                              :request request})))
        ;; Read before the registry and the get list, so a request naming two
        ;; groups is refused before anything at all is sent.
        group      (group-asked (:variables request))
        expansion  (when group (group-expansion fetcher dataset group))
        reg        (when (and addressed? (not verbatim?)) (geography/levels fetcher dataset))
        gets       (get-list fetcher dataset request)
        declared   (when (and ts? (not (false? (:validate request))))
                     (variables/predicates fetcher dataset))
        predicates (when ts?
                     (cond-> (sent-predicates request)
                       declared (checked-predicates dataset gets declared)))]
    {:fetcher           fetcher
     :dataset           dataset
     :request           request
     :reg               reg
     :plan              (if addressed? (geography/plan reg request) no-geography-plan)
     :path              (catalog/dataset-path dataset)
     :gets              gets
     :expansion         expansion
     :predicates        predicates
     ;; A required predicate the caller satisfied through the get list is
     ;; required of the enumeration request too, which carries its own.
     :enumeration-gets  (into [enumeration-variable]
                              (filter (set gets))
                              (sort (:census/required declared)))
     :descriptive?      (boolean (:descriptive request))}))

(defn- context
  "Returns what a row's nav and a response's nav close over. Every geography
  chunk of one execution addresses the same level, so one context serves them
  all."
  [{:keys [fetcher dataset reg plan]}]
  {:fetcher    fetcher
   :dataset    dataset
   :reg        reg
   :components (:census/components plan)
   :level      (:census/level plan)})

(defn- fetch-geography
  "Returns one geography chunk as {:outcome :columns :labels :rows :uri}: its
  variable chunks sent, stitched, carrying the derived GEOID column. Every
  variable chunk of one geography is sent before a row of it exists, because a
  straddling get list carries the first variables in one chunk and the rest in
  another and the stitch joins them on the columns the server added."
  [{:keys [fetcher path gets descriptive? predicates expansion]} plan sent]
  (let [opts    {:descriptive? descriptive? :predicates predicates}
        fetched (reduce (fn [acc chunk-gets]
                          (swap! sent inc)
                          (let [r (fetch-chunk fetcher path plan chunk-gets opts)]
                            (cond-> (conj acc r)
                              (= :no-rows (:outcome r)) reduced)))
                        []
                        (partition-all max-variables gets))
        uri     (:uri (first fetched))]
    (if (some #(= :no-rows (:outcome %)) fetched)
      {:outcome :no-rows :uri uri}
      (assoc (-> (stitch fetched expansion) (with-geoid plan)) :outcome :rows :uri uri))))

;; ---------------------------------------------------------------------------
;; The geography chunks in flight

(def ^:private default-concurrency
  "How many geography chunk requests are in flight for a fetcher naming no bound,
  which is the bound `census.client/client` sets."
  4)

(defn- concurrency
  "Returns the bound one execution reads off its fetcher, at one request in flight
  or more."
  [fetcher]
  (max 1 (long (or (:census/concurrency fetcher) default-concurrency))))

(defn- chunk-pool
  "Returns an executor of at most n daemon threads. The threads are daemons so a
  consumer's own program ends when its work does: `clojure.core/future` would run
  these on the agent send-off pool, whose threads are not daemons and whose
  keepalive holds a JVM open for a minute after the fold has returned."
  ^ExecutorService [n]
  (Executors/newFixedThreadPool
   n
   (reify ThreadFactory
     (newThread [_ r]
       (doto (Thread. ^Runnable r "census-chunk")
         (.setDaemon true))))))

(defn- in-flight
  "Starts one geography chunk's requests on a pool thread and returns a Future of
  that chunk, or of what it threw. The Throwable is carried rather than thrown, so
  that the thread reducing throws the chunk's own exception and not one wrapping
  it."
  ^Future [^ExecutorService pool prepared plan sent]
  (.submit pool ^Callable (fn [] (try {:chunk (fetch-geography prepared plan sent)}
                                      (catch Throwable t {:threw t})))))

(defn- chunk-of
  [^Future fut]
  (let [{:keys [chunk threw]} (.get fut)]
    (if threw (throw threw) chunk)))

(defn- reduce-chunks
  "Reduces step over one execution's geography chunks and returns the
  accumulator, keeping at most n of their requests in flight. step takes the
  accumulator and one chunk, and answers `reduced` to stop.

  A chunk reaches step in the order its plan was enumerated in however the
  requests complete, so the rows of a fold do not turn on which request answered
  first. The bound bounds the footprint with the parallelism, because n requests
  in flight are n chunks held.

  A step answering `reduced`, and a chunk or a step that throws, cancels every
  request still in flight and sends none of the plans behind them: a fold that
  stops at the first row has sent at most as many requests as the bound. A fold
  that stops later has had a refill submitted for each chunk it consumed, so a
  few of those can reach the wire as the cancellation runs."
  [n prepared sent plans step init]
  (if (or (= 1 n) (nil? (next plans)))
    (loop [plans (seq plans) acc init]
      (if plans
        (let [acc (step acc (fetch-geography prepared (first plans) sent))]
          (if (reduced? acc) @acc (recur (next plans) acc)))
        acc))
    (let [pool    (chunk-pool n)
          pending (volatile! PersistentQueue/EMPTY)
          hold!   (fn [q] (vreset! pending q) q)
          start   (fn [q plan] (hold! (conj q (in-flight pool prepared plan sent))))]
      (try
        (loop [queue   (reduce start PersistentQueue/EMPTY (take n plans))
               waiting (seq (drop n plans))
               acc     init]
          (if-let [fut (peek queue)]
            ;; The head is awaited before its slot is filled, so the bound holds,
            ;; and the slot is filled after step rather than before it, so a step
            ;; that stops has sent nothing beyond what was already in flight.
            (let [chunk (chunk-of fut)
                  queue (hold! (pop queue))
                  acc   (step acc chunk)]
              (if (reduced? acc)
                @acc
                (recur (cond-> queue waiting (start (first waiting)))
                       (next waiting)
                       acc)))
            acc))
        (finally
          (run! (fn [^Future f] (.cancel f true)) @pending)
          (.shutdownNow pool))))))

(defn- absent!
  [uri plan request sent]
  (throw (ex-info (str "The API answered 204 with no rows for " uri
                       ". A geography absent from this vintage answers the same way."
                       " Pass {:on-absent :nil} to take nil instead.")
                  #:census{:kind     :no-rows
                           :uri      uri
                           :plan     plan
                           :requests sent
                           :request  request})))

(defn- execute
  "Returns the response map `fetch` returns: one geography's variable chunks
  sent, stitched, with the derived GEOID column and the context a nav closes
  over."
  [fetcher dataset request]
  (when (:chunk-by request)
    (refuse! (str "fetch sends one geography and holds its whole result, so it takes no :chunk-by."
                  " census.data/reducible and census.data/rows split a deep geography into one"
                  " request per parent.")
             #:census{:chunk-by (:chunk-by request) :request request}))
  (let [{:keys [plan] :as prepared} (prepare fetcher dataset request)
        sent  (atom 0)
        chunk (fetch-geography prepared plan sent)
        base  #:census{:requests @sent
                       :uri      (:uri chunk)
                       :plan     plan
                       :level    (:census/level plan)
                       :vintage  (:census/vintage dataset)
                       :period   (catalog/period dataset)}]
    (if (= :no-rows (:outcome chunk))
      (assoc base :census/outcome :no-rows :census/columns nil :census/rows nil :census/labels nil)
      (assoc base
             :census/outcome :rows
             :census/columns (:columns chunk)
             :census/labels  (:labels chunk)
             :census/rows    (:rows chunk)
             :census/context (context prepared)))))

(defn- response
  "Returns the public response map: the execution's own keys, less the nav
  context, with datafy and nav on the map itself."
  [result]
  (navigable (dissoc result :census/context)
             (response-navigator (:census/context result))))

;; ---------------------------------------------------------------------------
;; The three public calls

(defn- reduce-rows
  "Reduces f over one geography chunk's rows, returning the accumulator or the
  `reduced` carrying it, so a step function that asks to stop stops the chunks
  that have not been sent."
  [f init rows]
  (reduce (fn [acc row]
            (let [acc (f acc row)]
              (if (reduced? acc) (reduced acc) acc)))
          init
          rows))

(defn- reducible*
  [fetcher dataset request outcome!]
  (reify IReduceInit
    (reduce [_ f init]
      (let [{:keys [request plan] :as prepared} (prepare fetcher dataset request)
            sent                (atom 0)
            {:keys [plans uri]} (geography-plans prepared sent)
            nav                 (navigator (context prepared))
            seen                (volatile! uri)
            rows?               (volatile! false)
            ;; A chunk's rows are built and reduced here, on the thread that is
            ;; reducing, so no row of a chunk the fold never reaches is built.
            step                (fn [acc chunk]
                                  (vswap! seen #(or % (:uri chunk)))
                                  (if (= :no-rows (:outcome chunk))
                                    acc
                                    (let [build (row-builder request (:columns chunk))]
                                      (vreset! rows? true)
                                      (reduce-rows f acc (map #(navigable (build %) nav)
                                                              (:rows chunk))))))
            acc                 (reduce-chunks (concurrency fetcher) prepared sent plans step init)]
        (if @rows?
          (do (when outcome! (outcome! :rows))
              acc)
          (do (when outcome! (outcome! :no-rows))
              (if (= :nil (:on-absent request :throw))
                acc
                (absent! @seen plan request @sent))))))))

(defn reducible
  "Returns an `IReduceInit` over one request's rows as maps, which is the
  primitive the other two calls are built on. Nothing is sent until it is
  reduced, and a geography chunk's rows reach the step function as that chunk
  arrives, so a fold over a deep geography never holds the result.

  A row is keyed by the API's own column names as Strings, or as :builder-fn
  says, and carries datafy and nav in its metadata, where nav fetches on the
  call and not before.

  A dataset carrying no :census/vintage is a timeseries dataset, and its request
  is a different kind. It carries :predicates, a map from the API's own predicate
  name to its value, as {\"time\" \"2022\"}, and it addresses a geography or
  names none. Which predicates it must carry is the dataset's own declaration in
  variables.json, which `census.variables/predicates` reads and this call
  validates the request against before it sends one: a request short of several
  predicates is refused once naming all of them, where the API names one of them
  per round trip, and a predicate the dataset declares no variable for is refused
  too. A datetime predicate takes a year, a year and a month as \"2024-01\" where
  the declaration accepts a month, and either of those after `from`, after `to`,
  or as \"from 2020 to 2022\"; it comes back as a column of the response.
  {:validate false} sends the predicates as written and reads no declaration.

  A variable written \"group(P1)\" addresses a whole group: it is one item of the
  get list and the API answers it as every variable the group holds. The group's
  own groups/<GROUP>.json is read before the request, because those names are
  what tells an expanded column from a column the server added when a get list
  wide enough to be chunked is stitched. One group per request, which is what the
  API accepts; a request naming two is refused before anything is sent, and so is
  a group the dataset serves no document for.

  :chunk-by names a parent level in the target level's requires chain, which
  splits the query into one request per value of that parent: {:level :tract
  :within {:state \"06\"} :chunk-by :county} enumerates the counties of state 06
  and sends one tract request for each. The parent's values are enumerated by
  querying that level under the same :within. A parent outside the requires
  chain, a parent :within already pins, and :chunk-by on a verbatim :census/for
  or :census/ucgid request are each refused before a data request is sent.
  Nothing splits a query that does not ask to be split.

  The client's :census/concurrency bounds how many of those chunk requests are in
  flight, at four by default, and it bounds the footprint with them: a fold holds
  as many chunks as the bound keeps in flight, so one chunk at a time is a bound
  of one. The rows keep the order the chunks were enumerated in however the
  requests complete. A fold that stops early stops the chunks behind the ones
  already in flight, so (take 1) over a split query sends at most as many
  requests as the bound. A chunk that throws throws its own exception on the thread reducing, and
  whatever is still in flight behind it is canceled.

  A chunk the API answered 204 for contributes no rows and stops nothing.
  Throws where every chunk answered 204, which is what a geography absent from
  the requested vintage and a genuinely empty result both answer; {:on-absent
  :nil} reduces over no rows instead. The two-argument arity uses one
  process-wide client."
  ([dataset request] (reducible @default-fetcher dataset request))
  ([fetcher dataset request] (reducible* fetcher dataset request nil)))

(defn fetch
  "Returns one request's response as a map: #:census{:outcome :columns :rows
  :labels :requests :uri :plan :level :vintage :period}, where :census/columns is
  an ordered vector in which a column the API served twice is a column twice,
  :census/rows are the API's own vectors of Strings and nils, :census/labels
  is the label row descriptive=true adds, and :census/requests is the number of
  data requests sent. The map carries datafy and nav in its metadata.

  A dataset carrying no :census/vintage is a timeseries dataset, whose required
  predicates travel in :predicates and are validated against the dataset's own
  declaration; `reducible` documents the kind, and :census/vintage and
  :census/period are nil for one.

  One geography, so one `for` predicate: a request carrying :chunk-by is refused
  and named to `reducible` and `rows`, which issue a request per parent and hold
  one chunk at a time. A wide get list is still several requests here, stitched
  on the columns the server added. A variable written \"group(P1)\" addresses a
  whole group, which `reducible` documents.

  Answers 204 as #:census{:outcome :no-rows} with no columns and no rows, which
  is what a geography absent from the requested vintage and a genuinely empty
  result both answer, and never throws for it. The two-argument arity uses one
  process-wide client."
  ([dataset request] (fetch @default-fetcher dataset request))
  ([fetcher dataset request] (response (execute fetcher dataset request))))

(defn rows
  "Returns one request's rows as a realized vector of maps, each keyed by the
  API's own column names as Strings, or as :builder-fn says, and each carrying
  datafy and nav in its metadata. It is `into []` over `reducible` and takes
  everything that call takes, :chunk-by included.

  Throws where the API answered 204 for every chunk, carrying the geography plan
  under :census/plan in `ex-data`, because a caller who reached for this has
  already decided absence is a bug; {:on-absent :nil} returns nil instead. The
  two-argument arity uses one process-wide client."
  ([dataset request] (rows @default-fetcher dataset request))
  ([fetcher dataset request]
   (let [outcome (volatile! nil)
         result  (into [] (reducible* fetcher dataset request #(vreset! outcome %)))]
     (when-not (= :no-rows @outcome)
       result))))
