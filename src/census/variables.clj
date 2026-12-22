(ns census.variables
  "The variable metadata: one variable, the whole variables.json, groups.json, one group, and a value domain."
  (:require [census.cache :as cache]
            [census.catalog :as catalog]
            [census.client :as client]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io BufferedInputStream InputStream)
           (java.util.zip GZIPInputStream)))

;; -- paths -------------------------------------------------------------------

(defn- checked-name
  "Returns nm, refusing a blank one."
  [nm what]
  (if (str/blank? nm)
    (throw (ex-info (str "A " what " name is required.")
                    #:census{:kind :variables :name nm}))
    nm))

(defn- variable-path
  [ds nm]
  (str (catalog/dataset-path ds) "/variables/" (checked-name nm "variable") ".json"))

(defn- group-path
  [ds nm]
  (str (catalog/dataset-path ds) "/groups/" (checked-name nm "group") ".json"))

;; -- normalization -----------------------------------------------------------

(defn- trim-keys
  "Returns m with every string key trimmed, which is what the \"universe \" key
   that groups.json serves with a trailing space needs."
  [m]
  (reduce-kv (fn [acc k v] (assoc acc (cond-> k (string? k) str/trim) v))
             {}
             m))

(defn- split-field
  "Returns a comma-joined metadata field as a vector of its trimmed members, or
   an empty vector where the field is absent."
  [s]
  (if (str/blank? s)
    []
    (into [] (comp (map str/trim) (remove str/blank?)) (str/split s #","))))

;; -- the one stream this library reads itself --------------------------------

(defn- inflated
  "Returns in, or a GZIPInputStream over it where its first two bytes are the
   gzip magic number. hato inflates a `content-encoding: gzip` body before it
   coerces one to a stream, so the header says gzip over bytes that are already
   JSON and the bytes themselves are what this reads."
  ^InputStream [^InputStream in]
  (let [buffered (BufferedInputStream. in)]
    (.mark buffered 2)
    (let [gzip? (and (= 0x1f (.read buffered)) (= 0x8b (.read buffered)))]
      (.reset buffered)
      (if gzip?
        (GZIPInputStream. buffered)
        buffered))))

;; -- fetching ----------------------------------------------------------------

(defn- fetch-json
  "Returns one metadata document parsed with string keys, through the fetcher's
   cache where it holds one, keyed on the dataset's own `modified` field so a
   reissued document replaces a cached one."
  [fetcher ds path]
  (let [c (:census/cache fetcher)
        k (if-some [m (catalog/modified fetcher ds)] [path m] [path])]
    (if-some [hit (cache/lookup c k)]
      hit
      (cache/store! c k (client/request-json fetcher #:census{:path path :keyed? false})))))

;; -- one variable, one group -------------------------------------------------

(defn variable
  "Returns one variable's definition from the dataset's variables/<NAME>.json,
   with its keys trimmed and its fields as the API serves them. Refuses a blank
   name, and raises what the client does where the API does not serve the name."
  [fetcher dataset name]
  (trim-keys (fetch-json fetcher dataset (variable-path dataset name))))

(defn- variables-path
  [ds]
  (str (catalog/dataset-path ds) "/variables.json"))

(defn variables
  "Returns the dataset's whole variables.json as a map from variable name to its
   definition, read through a Reader over the response stream and cached
   nowhere: 2023/acs/acs5 serves 10,457,748 bytes of it (measured 2026-12-21)."
  [fetcher dataset]
  (let [path (variables-path dataset)]
    (with-open [in (inflated (client/request-stream fetcher #:census{:path path :keyed? false}))
                r  (io/reader in :encoding "UTF-8")]
      (get (json/read r :key-fn str/trim) "variables"))))

(defn groups
  "Returns the dataset's groups.json as a vector of its group entries, each with
   its keys trimmed."
  [fetcher dataset]
  (let [path (str (catalog/dataset-path dataset) "/groups.json")]
    (mapv trim-keys (get (fetch-json fetcher dataset path) "groups"))))

(defn group
  "Returns one group's variables from the dataset's groups/<NAME>.json, a map
   from variable name to its definition. Refuses a blank name."
  [fetcher dataset name]
  (-> (fetch-json fetcher dataset (group-path dataset name))
      (get "variables" {})
      (update-vals trim-keys)))

;; -- what a dataset declares about its predicates -----------------------------

(def ^:private required-value
  "The value of the `required` field that names a predicate a request must carry.
   The field is a String, and it takes a second value, \"default displayed\",
   which the Foreign Trade program_code and several of the Business Dynamics
   dimensions carry (read 2026-12-22): a test of the field's truth rather than of
   its value treats the two alike and requires what the API does not."
  "true")

(def ^:private datetime-type
  "The predicateType of a predicate whose value is a date, which is what carries
   the datetime sub-map saying which components it accepts."
  "datetime")

(defn- declaration
  "Returns the predicate declaration of one variables.json `variables` map."
  [vars]
  (reduce-kv (fn [acc nm v]
               (cond-> (update acc :census/names conj nm)
                 (= required-value (get v "required"))
                 (update :census/required conj nm)

                 (true? (get v "predicateOnly"))
                 (update :census/predicate-only conj nm)

                 (= datetime-type (get v "predicateType"))
                 (assoc-in [:census/datetime nm] (get v "datetime"))))
             #:census{:names #{} :required #{} :predicate-only #{} :datetime {}}
             vars))

(defn predicates
  "Returns what a dataset's variables.json declares about the predicates a
   request carries: #:census{:names :required :predicate-only :datetime}.
   :census/names is every variable the document declares, :census/required those
   whose `required` field is \"true\", :census/predicate-only those marked
   predicateOnly, which the API answers `error: unknown variable` for in a get
   list (measured 2026-12-22), and :census/datetime a map from the name of each
   predicate whose predicateType is datetime to the components its own datetime
   sub-map accepts, which is nil where it serves none.

   This is what makes a timeseries request validatable before it is sent: the
   dataset says which predicates it requires and which components its date
   accepts, and both differ per dataset. Derived from the whole variables.json,
   which `variables` streams and holds nowhere; the derivation is held under the
   fetcher's own cache, keyed on the dataset's `modified` field, so it costs one
   read per dataset per client."
  [fetcher dataset]
  (let [path (variables-path dataset)
        c    (:census/cache fetcher)
        k    (if-some [m (catalog/modified fetcher dataset)]
               ["predicates" path m]
               ["predicates" path])]
    (or (cache/lookup c k)
        (cache/store! c k (declaration (variables fetcher dataset))))))

;; -- the fields a definition carries ------------------------------------------

(defn attributes
  "Returns a variable definition's attributes field split on comma, as a vector
   of variable names, or an empty vector where it carries none."
  [v]
  (split-field (get v "attributes")))

(defn variable-groups
  "Returns a variable definition's group field split on comma, as a vector of
   group names, or an empty vector where it carries none. A variable belongs to
   more than one group where the field carries more than one: GEO_ID in
   2020/dec/pl serves \"P1,P2,P3,P4,P5,H1\" (measured 2026-12-21)."
  [v]
  (split-field (get v "group")))

(defn values
  "Returns a variable definition's value domain, the map under values.item, or
   nil where it carries none. There is no values.json endpoint at any level, so a
   domain comes from the variable's own definition."
  [v]
  (get-in v ["values" "item"]))

(defn moe-sibling
  "Returns the name of the margin of error that the named variable's own
   attributes carry, the one whose name ends in the Bureau's M suffix, or nil
   where the attributes carry none."
  [fetcher dataset name]
  (->> (attributes (variable fetcher dataset name))
       (filter #(str/ends-with? % "M"))
       first))
