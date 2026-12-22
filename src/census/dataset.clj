(ns census.dataset
  "A result as a tablecloth dataset, resolved from the consumer's own classpath."
  (:require [census.data :as data]))

(def coordinate
  "The dependency this adapter reads. The caller supplies it; this library names
  it in none of its own deps."
  "scicloj/tablecloth {:mvn/version \"8.024\"}")

(def ^:private entry-point
  "The var this adapter resolves from the consumer's own classpath."
  'tablecloth.api/dataset)

(defn- resolve-var
  []
  (try
    (requiring-resolve entry-point)
    (catch Exception _ nil)))

(defn available?
  "True when tablecloth is on the classpath."
  []
  (some? (resolve-var)))

(defn- entry!
  []
  (or (resolve-var)
      (throw (ex-info (str "census.dataset reads " (namespace entry-point) " from your own"
                           " classpath, and it is not there. Add " coordinate
                           " to your deps: this library names it in none of its own.")
                      #:census{:kind :dataset :coordinate coordinate}))))

(defn- response?
  [source]
  (and (map? source) (contains? source :census/outcome)))

(defn- row-maps
  "Returns the row maps of a source: a response's own vectors keyed by its
  :census/columns through `census.data/string-keys`, which is the builder
  `census.data/rows` keys a row with, or whatever a reducible or a vector of maps
  reduces to."
  [source]
  (if (response? source)
    (mapv (data/string-keys (:census/columns source)) (:census/rows source))
    (into [] source)))

(defn- column-names
  "Returns the dataset's columns in order: the names `named` carries that a row
  also carries, then every other name the rows carry, each in first-appearance
  order. A name twice in `named` is one column, because a row map carries it
  once."
  [rows named]
  (let [present (into [] (comp (mapcat keys) (distinct)) rows)
        carried (set present)
        ordered (into [] (comp (distinct) (filter carried)) named)
        taken   (set ordered)]
    (into ordered (remove taken) present)))

(defn- column-map
  "Returns an ordered map from column name to that column's values, which is what
  fixes the dataset's column order: tablecloth reads a map's own order, verified
  2026-12-22."
  [rows columns]
  (apply array-map (mapcat (fn [c] [c (mapv #(get % c) rows)]) columns)))

(defn as-dataset
  "Returns one result as a tablecloth dataset, columns named as the rows are keyed
  and carrying the API's own strings: nothing is coerced here, and
  `census.coerce/numeric` is how a caller changes that, before this call as a
  transducer over `census.data/reducible` or after it on the dataset's own
  columns.

  source is a `census.data/fetch` response, whose rows are keyed by the API's own
  column names here as `census.data/rows` keys them; a vector of row maps from
  `census.data/rows`; or the `IReduceInit` from `census.data/reducible`, which is
  reduced here and so is sent here.

  **Column order.** A row map carries none and a response carries one, so a
  response's columns arrive in the order the request asked for them with no
  option at all, and over rows or a reducible the order is `{:columns [...]}`,
  taking the `:census/columns` of `fetch` over the same request or the
  `:variables` the request named. Without it, rows and a reducible give the order
  the row maps themselves iterate. A column no row carries is not a column of the
  dataset. A column the rows carry that :columns does not name follows the ones
  it does, in the response's own order where the source is a response and in the
  row maps' own order otherwise.

  A column the API served twice reaches the dataset once, because a row map is
  keyed by column name and a dataset is too.

  opts: :columns, the order; :dataset-name, which tablecloth prints as the
  dataset's own name.

  A :no-rows response has no columns and no rows, and gives the empty dataset.

  Throws naming the coordinate to add where tablecloth is not on the classpath."
  ([source] (as-dataset source nil))
  ([source {:keys [columns dataset-name]}]
   (let [tc-dataset (entry!)
         ;; :columns leads and a response's own order follows it, so a column
         ;; :columns does not name keeps the order the request asked for rather
         ;; than falling back to a row map's iteration, which is hash order past
         ;; eight keys.
         named      (concat columns (when (response? source) (:census/columns source)))
         rows       (row-maps source)
         ordered    (column-map rows (column-names rows named))]
     (if dataset-name
       (tc-dataset ordered {:dataset-name dataset-name})
       (tc-dataset ordered)))))
