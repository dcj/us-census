(ns census.schema
  "The Malli schemas: the request contract, the Bureau's documents as open maps, the per-level :within schema, and a period."
  (:require [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]))

;; ---------------------------------------------------------------------------
;; Leaf schemas

(def LocalDate
  "A `java.time.LocalDate`. Carries a generator over dates within a century of
  the epoch, so a schema holding one is generatable."
  [:fn {:error/message "should be a java.time.LocalDate"
        :gen/schema [:int {:min -18262 :max 18262}]
        :gen/fmap (fn [n] (java.time.LocalDate/ofEpochDay n))}
   (fn [x] (instance? java.time.LocalDate x))])

(def NonEmptyString
  "A string carrying at least one character."
  [:string {:min 1}])

;; ---------------------------------------------------------------------------
;; The values this library owns

(def Dataset
  "A dataset value: a path under the API root, with an integer vintage for every
  family but timeseries, which carries none."
  [:map
   [:census/dataset NonEmptyString]
   [:census/vintage {:optional true} :int]])

(def Period
  "The period an estimate describes, as a closed interval over two
  `java.time.LocalDate` bounds or as an instant on one. Both ends of an interval
  are included, and :census/from falls on or before :census/to."
  [:multi {:dispatch :census/kind}
   [:interval
    [:and
     [:map {:closed true :census/bounds :closed}
      [:census/kind [:= :interval]]
      [:census/from LocalDate]
      [:census/to LocalDate]]
     [:fn {:error/message "an interval includes both bounds, so :census/from falls on or before :census/to"}
      (fn [{:census/keys [from to]}] (not (pos? (compare from to))))]]]
   [:instant
    [:map {:closed true}
     [:census/kind [:= :instant]]
     [:census/at LocalDate]]]])

(def ^:private request-entries
  "The entries both request kinds carry."
  [[:variables [:sequential NonEmptyString]]
   [:level {:optional true} :keyword]
   [:within {:optional true} [:map-of :keyword NonEmptyString]]
   [:chunk-by {:optional true} :keyword]
   [:moe {:optional true} :boolean]
   [:validate {:optional true} :boolean]
   [:descriptive {:optional true} :boolean]
   [:on-absent {:optional true} [:enum :throw :nil]]
   [:builder-fn {:optional true} ifn?]
   [:census/sumlevel {:optional true} NonEmptyString]
   [:census/for {:optional true} NonEmptyString]
   [:census/in {:optional true} NonEmptyString]
   [:census/ucgid {:optional true} NonEmptyString]])

(def Request
  "The `census.data` request map for a dataset carrying a vintage, closed because
  this library owns the shape. A request addresses a geography through :level and
  :within, or verbatim through :census/for or :census/ucgid."
  [:and
   (into [:map {:closed true}] request-entries)
   [:fn {:error/message (str "a request addresses a geography through :level, :census/sumlevel,"
                             " :census/for or :census/ucgid")}
    (fn [m] (boolean (or (:level m) (:census/sumlevel m) (:census/for m) (:census/ucgid m))))]])

(def TimeseriesRequest
  "The `census.data` request map for a dataset carrying no vintage: `Request`'s
  entries, plus :predicates, and addressing a geography is optional because a
  timeseries dataset answers a query that names none.

  :predicates maps the API's own predicate name to its value, as {\"time\"
  \"2022\"}, and an integer value is read as the digits it prints. Which of them
  a request must carry is the dataset's own declaration and not this schema's:
  `census.variables/predicates` reads it, and `census.data` validates against it
  before a request is sent."
  (into [:map {:closed true}]
        (conj request-entries
              [:predicates {:optional true} [:map-of NonEmptyString [:or NonEmptyString :int]]])))

(def Layer
  "A TIGERweb layer, addressed by the triple `census.geometry/resolve-layer`
  resolves: the service, the name of the parent group layer, and the layer's own
  name. :census/group is absent or nil for a layer whose parentLayerId is -1."
  [:map {:closed true}
   [:census/service NonEmptyString]
   [:census/group {:optional true} [:maybe NonEmptyString]]
   [:census/layer NonEmptyString]])

(def GeometryQuery
  "The `census.geometry` query map, closed because this library owns the shape.
  A query addresses features through :within, whose keys are the layer's own
  field names, or verbatim through :census/where, and matches every feature of
  the layer when it names neither."
  [:map {:closed true}
   [:within {:optional true} [:map-of :keyword NonEmptyString]]
   [:out-fields {:optional true} [:sequential NonEmptyString]]
   [:max-allowable-offset {:optional true} number?]
   [:return-geometry {:optional true} :boolean]
   [:page-size {:optional true} pos-int?]
   [:page-offset {:optional true} [:int {:min 0}]]
   [:one-page {:optional true} :boolean]
   [:census/where {:optional true} NonEmptyString]])

;; ---------------------------------------------------------------------------
;; The Bureau's documents, open

(def GeographyLevel
  "One `fips` entry of a dataset's geography.json, as served. Open: no schema is
  published for this document, so an upstream addition is carried through."
  [:map
   ["name" NonEmptyString]
   ["geoLevelDisplay" NonEmptyString]
   ["referenceDate" {:optional true} NonEmptyString]
   ["requires" {:optional true} [:sequential NonEmptyString]]
   ["wildcard" {:optional true} [:sequential NonEmptyString]]
   ["optionalWithWCFor" {:optional true} NonEmptyString]])

(def Level
  "One entry of the `census.geography` registry, keyed on its summary level.
  Open, so a compiled :within schema and anything else rides along."
  [:map
   [:census/sumlevel NonEmptyString]
   [:census/name NonEmptyString]
   [:census/requires {:optional true} [:sequential NonEmptyString]]
   [:census/wildcard {:optional true} [:set NonEmptyString]]
   [:census/optional-with-wc-for {:optional true} NonEmptyString]
   [:census/reference-date {:optional true} LocalDate]])

(def CatalogEntry
  "One element of data.json's `dataset` array, or of one dataset's own
  `<path>.json`. Open. `c_dataset` with `c_vintage` is the key: `c_dataset`
  alone is not, and a timeseries entry carries no vintage."
  [:map
   ["c_dataset" [:sequential NonEmptyString]]
   ["c_vintage" {:optional true} :int]
   ["modified" {:optional true} NonEmptyString]
   ["title" {:optional true} :string]
   ["c_isAggregate" {:optional true} :boolean]
   ["c_isTimeseries" {:optional true} :boolean]
   ["c_isMicrodata" {:optional true} :boolean]
   ["c_isCube" {:optional true} :boolean]
   ["c_isAvailable" {:optional true} :boolean]])

(def Variable
  "One variable's definition, as served by `variables/<NAME>.json` or as a value
  in a group's `variables` map, where the name is the key rather than a field.
  Open."
  [:map
   ["label" :string]
   ["name" {:optional true} NonEmptyString]
   ["concept" {:optional true} :string]
   ["predicateType" {:optional true} :string]
   ["group" {:optional true} :string]
   ["limit" {:optional true} :int]
   ["attributes" {:optional true} :string]
   ["predicateOnly" {:optional true} :boolean]
   ["required" {:optional true} :string]
   ["datetime" {:optional true} [:map-of :string :boolean]]
   ["universe" {:optional true} :string]
   ["values" {:optional true} [:map ["item" {:optional true} [:map-of :string :string]]]]])

(def Group
  "One element of groups.json's `groups` array. Open, which is also how the
  `\"universe \"` key the document serves with a trailing space passes through
  before it is trimmed."
  [:map
   ["name" NonEmptyString]
   ["description" {:optional true} :string]
   ["variables" {:optional true} :string]
   ["universe" {:optional true} :string]])

(def GroupVariables
  "One group's own document, a `variables` map from variable name to definition.
  Open."
  [:map
   ["variables" [:map-of NonEmptyString Variable]]])

;; ---------------------------------------------------------------------------
;; The per-level :within schema, compiled from the level's own data

(defn level-key
  "Returns the request keyword for a geography level name: parentheses are
  dropped, and spaces and slashes become hyphens. \"block group\" gives
  :block-group and \"county (or part)\" gives :county-or-part."
  [level-name]
  (-> level-name
      str/lower-case
      str/trim
      (str/replace #"[()]" "")
      (str/replace #"[\s/]+" "-")
      keyword))

(defn- code-schema
  "Returns the schema for one parent's value under :within. The wildcard is a
  value only where the level's own `wildcard` set carries the parent."
  [level-name wildcard?]
  (if wildcard?
    [:or [:= "*"] NonEmptyString]
    [:and NonEmptyString
     [:fn {:error/message (str "wildcard not allowed for '" level-name
                               "' in geography hierarchy")}
      (fn [s] (not= "*" s))]]))

(defn within-schema
  "Returns a compiled Malli :map schema over a request's :within, built from one
  registry level entry. Every name in :census/requires is a required key under
  the keyword `level-key` gives it, the wildcard is a value only at a name in
  :census/wildcard, and a parent the level does not require is refused. Under
  {:census/for-wildcard? true} the name in :census/optional-with-wc-for may be
  omitted, which is what the API permits when the `for` value is the wildcard.
  A level carrying no :census/requires accepts no parent."
  ([level] (within-schema level nil))
  ([level {:census/keys [for-wildcard?]}]
   (let [{:census/keys [requires wildcard optional-with-wc-for]} level
         wildcard (set wildcard)]
     (m/schema
      (into [:map {:closed true}]
            (map (fn [nm]
                   (let [value (code-schema nm (contains? wildcard nm))]
                     (if (and for-wildcard? (= nm optional-with-wc-for))
                       [(level-key nm) {:optional true} value]
                       [(level-key nm) value]))))
            requires)))))

(defn attach-within-schema
  "Returns the level entry carrying its two compiled :within schemas under
  :census/within-schema, so validating a request compiles none."
  [level]
  (assoc level :census/within-schema
         {:census/strict (within-schema level)
          :census/for-wildcard (within-schema level {:census/for-wildcard? true})}))

(defn level-within-schema
  "Returns a level's compiled :within schema, the one `attach-within-schema`
  left on the entry when it has run. `for-wildcard?` says the `for` value is the
  wildcard, under which the level's optional parent may be omitted."
  ([level] (level-within-schema level false))
  ([level for-wildcard?]
   (let [k (if for-wildcard? :census/for-wildcard :census/strict)]
     (or (get-in level [:census/within-schema k])
         (within-schema level {:census/for-wildcard? for-wildcard?})))))

;; ---------------------------------------------------------------------------
;; Validation

(defn explain
  "Returns nil when value conforms to schema, else the explanation as
  `malli.error/humanize` renders it."
  [schema value]
  (some-> (m/explain schema value) me/humanize))

(defn- segment
  "Returns a path segment as the text a message names it by."
  [k]
  (cond
    (keyword? k) (subs (str k) 1)
    (string? k) k
    :else (str k)))

(defn- problems
  "Returns [path message] pairs from a humanized explanation."
  [x path]
  (cond
    (string? x) [[path x]]
    (map? x) (into [] (mapcat (fn [[k v]] (problems v (conj path k)))) x)
    (sequential? x) (into [] (mapcat (fn [[i v]]
                                       (problems v (if (string? v) path (conj path i)))))
                          (map-indexed vector x))
    :else []))

(defn- problem-message
  [[path msg]]
  (let [seg (some-> (peek path) segment)]
    (if (and seg (not (str/includes? msg seg)))
      (str seg ": " msg)
      msg)))

(defn- refusal-message
  [humanized]
  (let [msgs (into [] (comp (map problem-message) (distinct)) (problems humanized []))]
    (if (seq msgs)
      (str/join "; " msgs)
      (pr-str humanized))))

(defn validate
  "Returns value when it conforms to schema. Refuses anything else with
  `ex-info` whose message names each offending key, carrying the humanized
  explanation under :census/explain and the value under :census/value. `info` is
  merged over the ex-data, so a caller supplies its own :census/kind."
  ([schema value] (validate schema value nil))
  ([schema value info]
   (if-let [humanized (explain schema value)]
     (throw (ex-info (refusal-message humanized)
                     (merge {:census/kind :schema
                             :census/explain humanized
                             :census/value value}
                            info)))
     value)))
