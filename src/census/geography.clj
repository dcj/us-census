(ns census.geography
  "The level registry keyed on geoLevelDisplay, the request planner, and the GEOID parsers."
  (:require [census.cache :as cache]
            [census.catalog :as catalog]
            [census.client :as client]
            [census.schema :as schema]
            [clojure.string :as str])
  (:import (clojure.lang ExceptionInfo)
           (java.time LocalDate)))

;; ---------------------------------------------------------------------------
;; The registry

(defn- level-entry
  "Returns one registry entry from one `fips` entry of a geography.json document.
  optionalWithWCFor is served as a single String; wildcard is served as an array
  and becomes a set; referenceDate becomes a java.time.LocalDate."
  [fips-entry]
  (let [{:strs [name geoLevelDisplay requires wildcard optionalWithWCFor referenceDate]}
        (schema/validate schema/GeographyLevel fips-entry #:census{:kind :geography})]
    (cond-> #:census{:sumlevel geoLevelDisplay
                     :name name}
      (seq requires)          (assoc :census/requires (vec requires))
      (seq wildcard)          (assoc :census/wildcard (set wildcard))
      optionalWithWCFor       (assoc :census/optional-with-wc-for optionalWithWCFor)
      referenceDate           (assoc :census/reference-date (LocalDate/parse referenceDate)))))

(defn registry
  "Returns a dataset's geography.json parsed into a registry: a map from summary
  level, the document's own geoLevelDisplay, to a level entry carrying its name,
  requires chain, wildcard set, optional parent, reference date and the compiled
  :within schemas. Refuses a document whose `fips` is not an array, and refuses a
  `fips` entry missing a key the planner reads."
  [geography-doc]
  (let [fips (get geography-doc "fips")]
    (when-not (sequential? fips)
      (throw (ex-info "A geography.json document carries its levels under `fips` as an array."
                      #:census{:kind :geography :value geography-doc})))
    (into {}
          (map (fn [entry]
                 (let [level (schema/attach-within-schema (level-entry entry))]
                   [(:census/sumlevel level) level])))
          fips)))

(defn- geography-path
  "Returns the API path of a dataset's geography.json."
  [dataset]
  (str (catalog/dataset-path dataset) "/geography.json"))

(defn levels
  "Returns the registry for a dataset, fetching geography.json through fetcher and
  caching the document under the fetcher's own cache, keyed on the dataset's own
  `modified` field so a reissued document replaces a cached one. Needs no API
  key."
  [fetcher dataset]
  (let [path (geography-path dataset)
        c    (:census/cache fetcher)
        k    (if-some [m (catalog/modified fetcher dataset)] [path m] [path])]
    (registry (or (cache/lookup c k)
                  (cache/store! c k (client/request-json
                                     fetcher
                                     #:census{:path path :keyed? false}))))))

;; ---------------------------------------------------------------------------
;; Resolving a level

(defn- request-key
  "Returns the registry's own keyword for a level keyword as a caller writes it:
  :block_group and :block-group both give :block-group."
  [level-keyword]
  (schema/level-key (str/replace (name level-keyword) "_" "-")))

(defn- hierarchy-text
  "Returns one candidate rendered as its summary level and its requires chain."
  [{:census/keys [sumlevel requires]}]
  (str sumlevel (if (seq requires)
                  (str " requires " (str/join ", " requires))
                  " requires no parent")))

(defn- candidates
  "Returns the registry entries whose name munges to level-keyword, by summary
  level."
  [reg level-keyword]
  (->> (vals reg)
       (filter #(= level-keyword (schema/level-key (:census/name %))))
       (sort-by :census/sumlevel)
       vec))

(defn- hierarchies
  "Returns the summary level and requires chain of every registry entry sharing a
  level's name, which is what a refusal hands back as the dataset's own
  candidates."
  [reg level-name]
  (mapv #(select-keys % [:census/sumlevel :census/requires])
        (candidates reg (schema/level-key level-name))))

(defn resolve-level
  "Returns the one registry entry a level keyword names, munging the keyword to a
  name: :block-group and :block_group both reach \"block group\" and
  :county-or-part reaches \"county (or part)\". Refuses a keyword no level
  carries. Refuses a keyword carried by more than one summary level, naming every
  candidate with its requires chain, because nothing in the API says the shortest
  chain is canonical: the caller answers with {:census/sumlevel \"155\"}."
  [reg level-keyword]
  (let [k     (request-key level-keyword)
        cands (candidates reg k)]
    (case (count cands)
      0 (throw (ex-info (str "No geography level named " k " in this dataset.")
                        #:census{:kind   :geography
                                 :level  level-keyword
                                 :levels (vec (sort (distinct (map #(schema/level-key (:census/name %))
                                                                   (vals reg)))))}))
      1 (first cands)
      (throw (ex-info (str "The level " k " names more than one summary level in this dataset: "
                           (str/join "; " (map hierarchy-text cands))
                           ". Pass :census/sumlevel to choose one.")
                      #:census{:kind       :geography
                               :level      level-keyword
                               :candidates (mapv #(select-keys % [:census/sumlevel :census/requires])
                                                 cands)})))))

(defn- level-of
  "Returns the registry entry a request addresses, by :census/sumlevel where it
  carries one and by :level otherwise. Where a level keyword names more than one
  summary level, the parents the request itself supplies decide between them: a
  candidate fits when its own requires and wildcard accept that :within, which is
  how :level :county reaches 050 in a dataset that also serves county under a
  CBSA. Falls back to `resolve-level`'s refusal, naming every candidate, when the
  parents fit none of them or more than one."
  [reg request]
  (if-let [sumlevel (:census/sumlevel request)]
    (or (get reg sumlevel)
        (throw (ex-info (str "No geography level at summary level " sumlevel " in this dataset.")
                        #:census{:kind :geography :sumlevel sumlevel})))
    (let [cands (candidates reg (request-key (:level request)))]
      (if (< (count cands) 2)
        (resolve-level reg (:level request))
        (let [within (or (:within request) {})
              fit    (filterv #(nil? (schema/explain (schema/level-within-schema % true) within))
                              cands)]
          (if (= 1 (count fit))
            (first fit)
            (resolve-level reg (:level request))))))))

;; ---------------------------------------------------------------------------
;; The planner

(defn- nesting?
  "True when a level nests inside a parent, which is what a requires chain or a
  wildcard set says."
  [level]
  (boolean (or (seq (:census/requires level)) (seq (:census/wildcard level)))))

(defn- refuse-non-nesting!
  [level]
  (throw (ex-info (str "'" (:census/name level) "' at summary level " (:census/sumlevel level)
                       " does not nest inside a parent in this dataset: request it nationally with"
                       " no :within, and tie it to a parent through a relationship file.")
                  #:census{:kind     :geography
                           :sumlevel (:census/sumlevel level)
                           :level    (select-keys level [:census/sumlevel :census/name])})))

(defn- validate-within!
  "Returns within when it conforms to the level's compiled :within schema, and
  refuses it otherwise with a message naming the level and the offending parent,
  carrying the dataset's own candidate hierarchies under :census/candidates."
  [reg level within]
  (try
    ;; The `for` value is always the wildcard under :level addressing, so the
    ;; level's optional parent may be omitted; a specific code goes through
    ;; :census/for.
    (schema/validate (schema/level-within-schema level true) within
                     #:census{:kind       :geography
                              :sumlevel   (:census/sumlevel level)
                              :candidates (hierarchies reg (:census/name level))})
    (catch ExceptionInfo e
      (throw (ex-info (str "Geography refused for '" (:census/name level) "' at summary level "
                           (:census/sumlevel level) ": " (ex-message e))
                      (ex-data e)
                      e)))))

(defn- in-string
  "Returns the `in` predicate for a level and a :within map, in requires order, or
  nil where the request names no parent."
  [level within]
  (not-empty
   (str/join " " (keep (fn [nm]
                         (when-let [v (get within (schema/level-key nm))]
                           (str nm ":" v)))
                       (:census/requires level)))))

(def ^:private wildcard
  "The value a request gives a parent to mean every one of them."
  "*")

(defn- refuse-level-in-within!
  "Refuses a :within that names the level itself. The level's own `for` value is
  always the wildcard, so :within carries the parents and a specific code goes
  through :census/for. Both a code and the wildcard reach this, because neither
  belongs there, and without it the request reaches the candidate narrowing and
  is refused as ambiguous, which names the wrong problem."
  [request level-name]
  (let [within (:within request)
        k      (some-> level-name schema/level-key)]
    (when (and k (contains? within k))
      (throw (ex-info (str ":within names '" level-name "' itself, as " k " "
                           (pr-str (get within k))
                           ". It carries the parents a level sits inside, and the level's own `for`"
                           " value is already the wildcard, so "
                           (if (= wildcard (get within k))
                             (str "drop " k ".")
                             (str "a specific code goes in :census/for, as {:census/for \""
                                  level-name ":" (get within k) "\"}.")))
                      #:census{:kind   :geography
                               :level  level-name
                               :within within})))))

(defn- plan-level
  [reg request]
  (when-let [k (:level request)]
    (refuse-level-in-within! request (name (request-key k))))
  (let [level  (level-of reg request)
        within (or (:within request) {})]
    (refuse-level-in-within! request (:census/name level))
    (when-not (false? (:validate request))
      (when (and (seq within) (not (nesting? level)))
        (refuse-non-nesting! level))
      (validate-within! reg level within))
    #:census{:for        (str (:census/name level) ":*")
             :in         (in-string level within)
             :components (conj (vec (:census/requires level)) (:census/name level))
             ;; The compiled schemas stay in the registry: a plan travels into a
             ;; response map and into ex-data, where it is read.
             :level      (dissoc level :census/within-schema)}))

(defn plan
  "Returns the geography half of a request: #:census{:for :in :components :level},
  where :census/components is the requires order with the level itself last,
  which is the order a GEOID is assembled in. The level's own `for` value is the
  wildcard, and a specific code goes through :census/for.

  :census/ucgid, :census/for and :census/in pass through untouched and nothing is
  validated in that case, with :census/components nil because that addressing
  returns no component columns. :census/in is read beside :census/for.

  Refuses a level requested inside a parent when the level carries neither a
  requires chain nor a wildcard set, and refuses a :within that the level's own
  requires and wildcard do not permit, naming the offending parent as the API's
  own message does. {:validate false} in the request turns both refusals off."
  [reg request]
  (let [{verbatim-for :census/for
         verbatim-in  :census/in
         ucgid        :census/ucgid} request]
    (cond
      ucgid        #:census{:ucgid ucgid :components nil}
      verbatim-for #:census{:for verbatim-for :in verbatim-in :components nil}
      :else        (plan-level reg request))))

;; ---------------------------------------------------------------------------
;; Identifiers

(def ^:private block-sumlevel "100")

(def ^:private geoid-widths
  "The published digit widths of a bare GEOID, by summary level. It covers the
  nation, region, division, state, county, county subdivision, subminor civil
  division, tract, block group, block, place, consolidated city, Alaska Native
  regional corporation, American Indian area/Alaska Native area/Hawaiian home
  land, metropolitan statistical area/micropolitan statistical area, combined
  statistical area, urban area, congressional district, both state legislative
  district chambers, public use microdata area, ZIP Code tabulation area, and the
  elementary, secondary and unified school districts. Each field carries the
  API's own component name,
  so a parsed GEOID keys as a data response's component columns do."
  {"010" [["us" 1]]
   "020" [["region" 1]]
   "030" [["division" 1]]
   "040" [["state" 2]]
   "050" [["state" 2] ["county" 3]]
   "060" [["state" 2] ["county" 3] ["county subdivision" 5]]
   "067" [["state" 2] ["county" 3] ["county subdivision" 5] ["subminor civil division" 5]]
   "100" [["state" 2] ["county" 3] ["tract" 6] ["block" 4]]
   "140" [["state" 2] ["county" 3] ["tract" 6]]
   "150" [["state" 2] ["county" 3] ["tract" 6] ["block group" 1]]
   "160" [["state" 2] ["place" 5]]
   "170" [["state" 2] ["consolidated city" 5]]
   "230" [["state" 2] ["alaska native regional corporation" 5]]
   "250" [["american indian area/alaska native area/hawaiian home land" 4]]
   "310" [["metropolitan statistical area/micropolitan statistical area" 5]]
   "330" [["combined statistical area" 3]]
   "400" [["urban area" 5]]
   "500" [["state" 2] ["congressional district" 2]]
   "610" [["state" 2] ["state legislative district (upper chamber)" 3]]
   "620" [["state" 2] ["state legislative district (lower chamber)" 3]]
   "795" [["state" 2] ["public use microdata area" 5]]
   "860" [["zip code tabulation area" 5]]
   "950" [["state" 2] ["school district (elementary)" 5]]
   "960" [["state" 2] ["school district (secondary)" 5]]
   "970" [["state" 2] ["school district (unified)" 5]]})

(defn- total-width
  [widths]
  (transduce (map second) + 0 widths))

(defn- block-suffixed?
  "True when a block GEOID carries a one-character alphabetic suffix, as in block
  1001A."
  [sumlevel ^String geoid widths]
  (and (= block-sumlevel sumlevel)
       (= (count geoid) (inc (total-width widths)))
       (Character/isLetter (.charAt geoid (dec (count geoid))))))

(defn- split-by-widths
  [^String geoid widths]
  (first
   (reduce (fn [[m i] [nm w]]
             [(assoc m nm (subs geoid i (+ i w))) (+ i w)])
           [{} 0]
           widths)))

(defn parse-geoid
  "Returns the components of a bare GEOID at a summary level, as a map from the
  API's own component name to its digits, as `parse-geoid` \"150\"
  \"060871001001\" gives {\"state\" \"06\" \"county\" \"087\" \"tract\" \"100100\"
  \"block group\" \"1\"}. A one-character alphabetic block suffix is carried on the
  block field. Returns nil for a summary level the width table does not carry,
  and for a GEOID whose length is not that level's own, rather than guessing at
  either."
  [sumlevel geoid]
  (when-let [widths (get geoid-widths sumlevel)]
    (when (string? geoid)
      (let [widths (cond-> widths
                     (block-suffixed? sumlevel geoid widths)
                     (update-in [(dec (count widths)) 1] inc))]
        (when (= (count geoid) (total-width widths))
          (split-by-widths geoid widths))))))

(def ^:private geoidfq-prefix-length
  "The summary level, the geographic variant and the geographic component, each
  before the US separator."
  7)

(defn parse-geoidfq
  "Returns a fully qualified GEOID split at its US separator:
  #:census{:sumlevel :variant :component :geoid :components}, as
  `parse-geoidfq` \"1500000US060871001001\" gives summary level \"150\", variant
  \"00\", component \"00\" and the bare GEOID. The variant is kept because it is
  the only field saying which boundary set a congressional district, state
  legislative district, CBSA, CSA, urban area, PUMA or ZCTA row belongs to, and
  it is not a function of summary level plus GEOID. :census/components is what
  `parse-geoid` makes of the bare GEOID, so it is nil at a summary level the
  width table does not carry. Returns nil where the separator does not follow the
  published prefix."
  [geoidfq]
  (when (string? geoidfq)
    (when (= geoidfq-prefix-length (str/index-of geoidfq "US"))
      (let [sumlevel (subs geoidfq 0 3)
            geoid    (subs geoidfq (+ 2 geoidfq-prefix-length))]
        #:census{:sumlevel   sumlevel
                 :variant    (subs geoidfq 3 5)
                 :component  (subs geoidfq 5 7)
                 :geoid      geoid
                 :components (parse-geoid sumlevel geoid)}))))
