(ns census.catalog
  "The catalog: data.json, one dataset's entry, the vintages an exact path carries, and the period a product describes."
  (:require [census.cache :as cache]
            [census.client :as client]
            [census.schema :as schema]
            [clojure.string :as str]
            [malli.core :as m])
  (:import (clojure.lang ExceptionInfo)
           (java.time LocalDate)))

(def ^:private catalog-path
  "data.json")

(def ^:private dataset-schema (m/schema schema/Dataset))
(def ^:private period-schema (m/schema schema/Period))

(defn- path-segments
  "Returns a dataset path's segments, as `c_dataset` carries them."
  [path]
  (into [] (remove str/blank?) (str/split path #"/")))

(defn dataset-path
  "Returns the path a dataset value addresses under the API root: the vintage and
  the dataset path joined, or the dataset path alone where the value carries no
  vintage, as a timeseries dataset does. Refuses a value that is not a dataset."
  [ds]
  (let [{:census/keys [dataset vintage]}
        (schema/validate dataset-schema ds #:census{:kind :catalog})]
    (if vintage
      (str vintage "/" dataset)
      dataset)))

(defn- document
  "Returns one metadata document parsed with string keys. A catalog document is
  the one that carries the `modified` field keying every other document, so it is
  held for the life of the client and never written to disk."
  [fetcher path]
  (let [c (:census/cache fetcher)
        k [path]]
    (or (cache/lookup-session c k)
        (cache/store-session! c k (client/request-json fetcher #:census{:path path :keyed? false})))))

(defn catalog
  "Returns data.json parsed with string keys: the whole catalog, under the
  `dataset` key of a Project Open Data envelope."
  [fetcher]
  (document fetcher catalog-path))

(defn- catalog-entries
  [doc]
  (get doc "dataset"))

(defn- by-vintage
  "Returns the entries whose `c_dataset` is exactly segments, grouped by
  `c_vintage`. Grouping is what makes the pair the key."
  [doc segments]
  (group-by #(get % "c_vintage")
            (filter #(= segments (get % "c_dataset")) (catalog-entries doc))))

(defn entry
  "Returns one dataset's catalog entry, read from <path>.json, which is a few
  kilobytes against the whole catalog's megabytes. Selects on the pair
  (c_dataset, c_vintage). Refuses a dataset the document carries no entry for,
  naming the path."
  [fetcher ds]
  (let [path     (dataset-path ds)
        doc-path (str path ".json")
        segments (path-segments (:census/dataset ds))
        vintage  (:census/vintage ds)]
    (or (first (get (by-vintage (document fetcher doc-path) segments) vintage))
        (throw (ex-info (str "The catalog document at " doc-path " carries no entry for " path)
                        #:census{:kind :catalog :dataset ds :path path})))))

(defn modified
  "Returns the `modified` field of a dataset's own catalog entry, which is what
  the cache keys that dataset's geography, variable and group documents on. Answers
  nil without a request under `:cache false`, where there is nothing for it to
  key, and nil where the entry is unreadable, which weakens the key to the path
  alone and leaves the caller's own request to report the reason."
  [fetcher ds]
  (when (:census/store (:census/cache fetcher))
    (try
      (get (entry fetcher ds) "modified")
      (catch ExceptionInfo _ nil))))

(defn vintages
  "Returns the vintages data.json carries for an exact dataset path, as a sorted
  vector of integers. A timeseries path carries none and gives an empty vector.
  Refuses a path the catalog does not carry, naming it."
  [fetcher path]
  (let [segments (path-segments path)
        grouped  (by-vintage (catalog fetcher) segments)]
    (when (empty? grouped)
      (throw (ex-info (str "The catalog carries no dataset at the path " path)
                      #:census{:kind :catalog :path path})))
    (into [] (sort (remove nil? (keys grouped))))))

(defn latest
  "Returns the greatest vintage data.json carries for an exact dataset path, or
  nil for a timeseries path. Pin the vintage once the answer is one you intend to
  keep. Refuses a path the catalog does not carry."
  [fetcher path]
  (last (vintages fetcher path)))

(def ^:private estimate-years
  "The span of years an ACS estimate covers, by the path segment naming the
  product."
  {"acs1" 1
   "acs5" 5})

(defn period
  "Returns the period a dataset describes, as the Period `census.schema` defines,
  or nil.

  Derived from the product and the vintage. A five-year estimate labeled v is the
  closed interval from January 1 of v-4 through December 31 of v; a one-year
  estimate labeled v runs January 1 through December 31 of v; a dec/* dataset is
  the instant April 1 of v. A product the rule does not cover, and a dataset
  carrying no vintage, give nil."
  [ds]
  (let [{:census/keys [vintage] :as ds}
        (schema/validate dataset-schema ds #:census{:kind :catalog})
        segments (path-segments (:census/dataset ds))
        years    (some estimate-years segments)]
    (when-let [p (when vintage
                   (cond
                     (= "dec" (first segments))
                     #:census{:kind :instant
                              :at   (LocalDate/of (int vintage) 4 1)}

                     years
                     #:census{:kind :interval
                              :from (LocalDate/of (int (- vintage (dec (long years)))) 1 1)
                              :to   (LocalDate/of (int vintage) 12 31)}))]
      (schema/validate period-schema p #:census{:kind :catalog :dataset ds}))))

(def ^:private family-flags
  {"c_isAggregate"  :aggregate
   "c_isTimeseries" :timeseries
   "c_isMicrodata"  :microdata
   "c_isCube"       :cube
   "c_isAvailable"  :available})

(defn family
  "Returns the set of families a catalog entry declares through its c_is* flags,
  drawn from :aggregate, :timeseries, :microdata, :cube and :available. The flags
  are the source: segment zero of `c_dataset` is the product for the catalog's
  single-segment paths."
  [catalog-entry]
  (into #{}
        (keep (fn [[field fam]] (when (true? (get catalog-entry field)) fam)))
        family-flags))
