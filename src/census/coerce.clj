(ns census.coerce
  "Sentinel-aware numeric coercion and estimate/margin pairing, as transducers."
  (:require [census.variables :as variables]
            [malli.core :as m]
            [malli.transform :as mt]))

;; ---------------------------------------------------------------------------
;; The sentinel set, as data

(def default-sentinels
  "The in-band non-values the API serves in a value or an annotation column, as
  the Strings it serves them as. doc/sentinels.md carries each one with the date
  it was observed and the Bureau's meaning for it. A caller supplies their own
  through the :sentinels option, or by replacing :census/sentinels in a Numeric
  schema's properties."
  #{"-999999999" "-888888888" "-666666666" "-555555555" "-333333333" "-222222222"
    "-" "N" "(X)" "*" "**" "***" "*****" "c"})

(def ^:private on-sentinel-options #{:keep :nil})

(def Numeric
  "One cell of a value column, read as a number. The sentinel set and what
  becomes of a sentinel ride in the schema's own properties, under
  :census/sentinels and :census/on-sentinel, so both are data a caller replaces."
  (m/schema [:string {:census/sentinels   default-sentinels
                      :census/on-sentinel :keep}]))

;; ---------------------------------------------------------------------------
;; One value

(def ^:private integer-shape #"[-+]?\d+")
(def ^:private number-shape #"[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?")

(defn- read-number
  "Returns the String as a long where it is written as an integer that fits one,
  else as a double where it is written as a number, else nil."
  [s]
  (or (when (re-matches integer-shape s) (parse-long s))
      (when (re-matches number-shape s) (parse-double s))))

(defn- value-decoder
  [sentinels on-sentinel]
  (fn [v]
    (if (string? v)
      (if (contains? sentinels v)
        (case on-sentinel
          :nil nil
          v)
        (or (read-number v) v))
      v)))

(defn transformer
  "Returns the Malli transformer that decodes a Numeric schema's value, reading
  the sentinel set and :census/on-sentinel off the schema's own properties."
  []
  (mt/transformer
   {:name :census/numeric
    :decoders
    {:string {:compile (fn [schema _options]
                         (let [{:census/keys [sentinels on-sentinel]} (m/properties schema)]
                           (value-decoder (set sentinels) (or on-sentinel :keep))))}}}))

(defn- numeric-schema
  "Returns a Numeric schema carrying the options as properties. Refuses an
  :on-sentinel that is neither :keep nor :nil."
  [{:keys [sentinels on-sentinel]}]
  (when (and on-sentinel (not (contains? on-sentinel-options on-sentinel)))
    (throw (ex-info (str ":on-sentinel is :keep or :nil: got " (pr-str on-sentinel))
                    #:census{:kind :coerce :value on-sentinel})))
  (m/schema [:string (cond-> (m/properties Numeric)
                       sentinels   (assoc :census/sentinels (set sentinels))
                       on-sentinel (assoc :census/on-sentinel on-sentinel))]))

(defn decoder
  "Returns a function of one cell: a long or a double where the String reads as
  one, a sentinel left as the String it arrived as or replaced by nil under
  {:on-sentinel :nil}, and nil where the API sent JSON null. A String that reads
  as neither a number nor a sentinel comes back as it arrived.

  opts: :sentinels, a set of Strings standing in for `default-sentinels`;
  :on-sentinel, :keep or :nil."
  ([] (decoder nil))
  ([opts] (m/decoder (numeric-schema opts) (transformer))))

;; ---------------------------------------------------------------------------
;; numeric

(defn- accounted?
  [sentinels v]
  (or (nil? v) (number? v) (contains? sentinels v)))

(defn- numeric-step
  [column-names decode sentinels]
  (fn [row]
    (reduce (fn [r column]
              (if (contains? r column)
                (let [raw (get r column)
                      v   (decode raw)]
                  (if (accounted? sentinels v)
                    (assoc r column v)
                    (throw (ex-info (str "Column " (pr-str column) " carries " (pr-str raw)
                                         ", which reads as neither a number nor a sentinel."
                                         " Pass it under :sentinels to keep it as it arrived.")
                                    #:census{:kind :coerce :column column :value raw}))))
                r))
            row
            column-names)))

(defn numeric
  "Returns a transducer over row maps that reads the named columns as numbers: a
  long or a double by the shape of the String the API served, a sentinel left as
  that String or replaced by nil under {:on-sentinel :nil}, and nil left where
  the API sent JSON null. A column absent from a row is left absent. Refuses a
  value that reads as neither a number nor a sentinel with :census/kind :coerce,
  naming the column and the value.

  Column names are the keys the row builder gave those columns, so they are
  Strings under the default builder. Compose this before `moe-pairs`, which puts
  a column's value inside a pair.

  opts: :sentinels, a set of Strings standing in for `default-sentinels`;
  :on-sentinel, :keep or :nil."
  ([column-names] (numeric column-names nil))
  ([column-names opts]
   (let [sentinels (set (or (:sentinels opts) default-sentinels))]
     (map (numeric-step (vec column-names) (decoder opts) sentinels)))))

;; ---------------------------------------------------------------------------
;; moe-pairs

(defn- not-found?
  [e]
  (= :not-found (:census/kind (ex-data e))))

(def ^:private variable-name
  "A variable name as the API writes one. Every variable of both captured group
  documents matches it and no level name of either captured geography document
  does, so a column it rejects is a geography component, a predicate or the GEOID
  this library derives, and the API serves no variable document for any of them."
  #"[A-Z][A-Z0-9_]*")

(defn- variables-sibling
  "Returns a memoized function from a column name to its margin's column name,
  reading the sibling off the variable's own attributes. A column whose name is
  not a variable's, and one the dataset serves no variable document for, has no
  margin."
  [fetcher dataset]
  (memoize (fn [column]
             (let [column (if (keyword? column) (name column) (str column))]
               (when (and (re-matches variable-name column)
                          (not= "GEOID" column))
                 (try
                   (variables/moe-sibling fetcher dataset column)
                   (catch clojure.lang.ExceptionInfo e
                     (when-not (not-found? e) (throw e)))))))))

(defn- sibling-fn
  [pairing]
  (cond
    (map? pairing)  pairing
    (ifn? pairing)  (memoize pairing)
    :else (throw (ex-info (str "A pairing is a map of estimate column to margin column,"
                               " or a function of one column name: got " (pr-str pairing))
                          #:census{:kind :coerce :value pairing}))))

(defn- margin-key
  "Returns the margin's own key in the shape the row's keys carry, so a row built
  by `census.data/keyword-keys` pairs as one built by `string-keys` does."
  [column margin]
  (if (keyword? column) (keyword margin) margin))

(defn- pair-step
  [sibling]
  (fn [row]
    (reduce-kv (fn [r column v]
                 (let [margin (some-> (sibling column) (->> (margin-key column)))]
                   (if (and margin (contains? row margin))
                     (assoc r column #:census{:estimate v :moe (get row margin)})
                     r)))
               row
               row)))

(defn moe-pairs
  "Returns a transducer over row maps that puts an estimate and its margin into
  one value, #:census{:estimate ... :moe ...}, under the estimate's own column
  name. Both column names stay keys of the row: the margin keeps its own value
  and the estimate's arrives inside the pair. A row carrying an estimate whose
  margin column is absent is passed through.

  The pairing is data: a map from estimate column name to margin column name, or
  a function of one column name returning its margin's name. The fetcher arity
  reads the sibling off each variable's own attributes through
  census.variables/moe-sibling, once per column."
  ([pairing] (map (pair-step (sibling-fn pairing))))
  ([fetcher dataset] (moe-pairs (variables-sibling fetcher dataset))))
