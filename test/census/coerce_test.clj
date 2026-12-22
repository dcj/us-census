(ns census.coerce-test
  "Tests for the numeric and estimate/margin transducers."
  (:require [census.coerce :as coerce]
            [census.helper :as helper]
            [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m])
  (:import (clojure.lang IReduceInit)))

;; ---------------------------------------------------------------------------
;; Fixtures as row maps

(defn- row-maps
  "Returns one recorded data response as row maps keyed by its own column names,
  which is the shape census.data's default builder gives a caller."
  [fixture]
  (let [[columns & rows] (helper/fixture-json fixture)]
    (mapv #(zipmap columns %) rows)))

(def ^:private sentinel-rows (row-maps "resp-acs5-2023-tract-06075-sentinels.json"))
(def ^:private moe-rows (row-maps "resp-acs5-2023-county-06-moe.json"))
(def ^:private group-rows (row-maps "resp-acs5-2023-group-B01003.json"))

(defn- values [rows column] (mapv #(get % column) rows))

(defn- cells
  "Every named column's value across rows, in one sequence."
  [columns rows]
  (mapcat (fn [row] (map #(get row %) columns)) rows))

(defn- reducible
  "An IReduceInit over xs that is not seqable, so a transducer that realizes a
  sequence over its source cannot pass."
  [xs]
  (reify IReduceInit
    (reduce [_ f init] (reduce f init xs))))

;; ---------------------------------------------------------------------------
;; One value

(deftest decoder-reads-a-number-and-keeps-a-sentinel
  (let [decode (coerce/decoder)]
    (testing "a String written as an integer reads as a long"
      (is (= 270861 (decode "270861")))
      (is (= -5 (decode "-5"))))
    (testing "a String written with a fraction or an exponent reads as a double"
      (is (= 12.5 (decode "12.5")))
      (is (= 1000.0 (decode "1e3"))))
    (testing "a sentinel is left as the String it arrived as"
      (doseq [s coerce/default-sentinels]
        (is (= s (decode s)) s)))
    (testing "nil is what the API sent where it sent JSON null, and it survives"
      (is (nil? (decode nil))))
    (testing "a String that reads as neither comes back as it arrived"
      (is (= "Santa Cruz County, California" (decode "Santa Cruz County, California"))))))

(deftest decoder-takes-the-sentinel-set-and-on-sentinel-from-the-schema
  (testing ":on-sentinel :nil replaces a sentinel"
    (let [decode (coerce/decoder {:on-sentinel :nil})]
      (is (nil? (decode "-666666666")))
      (is (= 270861 (decode "270861")))))
  (testing "a caller's own sentinel set stands in for the shipped one"
    (let [decode (coerce/decoder {:sentinels #{"X"}})]
      (is (= "X" (decode "X")))
      (is (= -666666666 (decode "-666666666")))))
  (testing "the set is data in the schema, so a schema carries it without the option"
    (let [schema [:string (assoc (m/properties coerce/Numeric)
                                 :census/sentinels #{"X"}
                                 :census/on-sentinel :nil)]]
      (is (nil? (m/decode schema "X" (coerce/transformer))))
      (is (= -666666666 (m/decode schema "-666666666" (coerce/transformer))))))
  (testing ":on-sentinel is refused outside :keep and :nil"
    (is (thrown? clojure.lang.ExceptionInfo (coerce/decoder {:on-sentinel :drop})))))

;; ---------------------------------------------------------------------------
;; numeric as a transducer

(deftest numeric-is-a-transducer-in-every-position
  (let [xform (coerce/numeric ["B19013_001E"])
        column #(get % "B19013_001E")
        rows   (take 4 moe-rows)
        expect (mapv #(parse-long (column %)) rows)]
    (testing "transduce"
      (is (= (reduce + expect)
             (transduce (comp xform (map column)) + 0 rows))))
    (testing "into with an xform"
      (is (= expect (into [] (comp xform (map column)) rows))))
    (testing "sequence"
      (is (= expect (sequence (comp xform (map column)) rows))))
    (testing "a reducible that is not seqable"
      (is (not (seqable? (reducible rows))))
      (is (= expect (into [] (comp xform (map column)) (reducible rows))))
      (is (= (reduce + expect)
             (transduce (comp xform (map column)) + 0 (reducible rows)))))
    (testing "inside a caller's own comp, with a step the library never saw"
      (is (= (mapv inc expect)
             (into [] (comp xform (map column) (map inc)) rows))))))

(deftest numeric-is-opt-in-per-column
  (let [row (first sentinel-rows)
        out (first (into [] (coerce/numeric ["B19013_001E"]) [row]))]
    (is (number? (get out "B19013_001E")))
    (testing "every column the caller did not name arrives as the API served it"
      (is (= (dissoc row "B19013_001E") (dissoc out "B19013_001E"))))
    (testing "a leading-zero geography code is not a number"
      (is (= "06" (get out "state"))))))

(deftest numeric-leaves-a-column-absent-from-a-row-absent
  (is (= [{"state" "06"}] (into [] (coerce/numeric ["B19013_001E"]) [{"state" "06"}]))))

;; ---------------------------------------------------------------------------
;; The sentinels the fixtures actually carry

(deftest sentinels-stay-strings-among-longs
  (let [columns ["B19013_001E" "B19013_001M"]
        decoded (into [] (coerce/numeric columns) sentinel-rows)
        left    (into #{} (filter string?) (cells columns decoded))]
    (testing "what survives as a String is a sentinel and nothing else"
      (is (seq left))
      (is (set/subset? left coerce/default-sentinels)))
    (testing "the margin's sentinels are not the estimate's"
      (is (contains? (set (values decoded "B19013_001E")) "-666666666"))
      (is (not (contains? (set (values decoded "B19013_001M")) "-666666666"))))
    (testing "every other value read as a long"
      (is (every? (fn [v] (or (string? v) (int? v))) (cells columns decoded))))))

(deftest on-sentinel-nil-replaces-exactly-those
  (let [columns ["B19013_001E" "B19013_001M"]
        kept    (into [] (coerce/numeric columns) sentinel-rows)
        nilled  (into [] (coerce/numeric columns {:on-sentinel :nil}) sentinel-rows)
        strings (fn [rows] (filterv string? (cells columns rows)))
        nils    (fn [rows] (filterv nil? (cells columns rows)))]
    (is (= (count (strings kept)) (count (nils nilled))))
    (is (empty? (strings nilled)))))

(deftest a-json-null-is-not-a-sentinel
  (let [columns ["B01003_001E" "B01003_001EA" "B01003_001M" "B01003_001MA"]
        decoded (into [] (coerce/numeric columns) group-rows)
        row     (first decoded)]
    (testing "the annotation column the API sent null in is still null"
      (is (contains? row "B01003_001EA"))
      (is (nil? (get row "B01003_001EA"))))
    (testing "an uncomputable margin and its annotation are the Strings they arrived as"
      (is (= "-555555555" (get row "B01003_001M")))
      (is (= "*****" (get row "B01003_001MA"))))
    (is (int? (get row "B01003_001E")))
    (testing "under :on-sentinel :nil a null and a sentinel are both nil"
      (let [row (first (into [] (coerce/numeric columns {:on-sentinel :nil}) group-rows))]
        (is (nil? (get row "B01003_001M")))
        (is (nil? (get row "B01003_001MA")))
        (is (nil? (get row "B01003_001EA")))))))

(deftest numeric-refuses-what-reads-as-neither
  (let [e (try (into [] (coerce/numeric ["NAME"]) (take 1 moe-rows))
               (catch clojure.lang.ExceptionInfo e e))]
    (is (some? e))
    (is (= :coerce (:census/kind (ex-data e))))
    (is (= "NAME" (:census/column (ex-data e))))
    (is (string? (:census/value (ex-data e)))))
  (testing "a caller's own sentinel set accounts for it"
    (let [name-of (fn [row] (get row "NAME"))
          name    (name-of (first moe-rows))]
      (is (= [name]
             (into [] (comp (coerce/numeric ["NAME"] {:sentinels #{name}}) (map name-of))
                   (take 1 moe-rows)))))))

;; ---------------------------------------------------------------------------
;; moe-pairs

(def ^:private b19013 {"B19013_001E" "B19013_001M"})

(deftest moe-pairs-is-a-transducer-in-every-position
  (let [xform (coerce/moe-pairs b19013)
        pair  #(get % "B19013_001E")
        rows  (take 3 moe-rows)
        expect (mapv (fn [row] #:census{:estimate (get row "B19013_001E")
                                        :moe      (get row "B19013_001M")})
                     rows)]
    (is (= expect (into [] (comp xform (map pair)) rows)))
    (is (= expect (sequence (comp xform (map pair)) rows)))
    (is (= expect (transduce (comp xform (map pair)) conj [] rows)))
    (is (= expect (into [] (comp xform (map pair)) (reducible rows))))))

(deftest moe-pairs-leaves-both-column-names-on-the-row
  (let [row (first moe-rows)
        out (first (into [] (coerce/moe-pairs b19013) [row]))]
    (is (= (set (keys row)) (set (keys out))))
    (is (= (get row "B19013_001M") (get out "B19013_001M")))
    (is (= #:census{:estimate (get row "B19013_001E") :moe (get row "B19013_001M")}
           (get out "B19013_001E")))
    (testing "no suffix convention: nothing is added under a name the API did not serve"
      (is (not (contains? out "B19013_001E_moe"))))))

(deftest moe-pairs-takes-the-pairing-as-data-or-as-a-function
  (let [row (first moe-rows)
        by-map (first (into [] (coerce/moe-pairs b19013) [row]))
        by-fn  (first (into [] (coerce/moe-pairs #(get b19013 %)) [row]))]
    (is (= by-map by-fn)))
  (testing "a pairing that is neither is refused"
    (is (thrown? clojure.lang.ExceptionInfo (coerce/moe-pairs "B19013_001M")))))

(deftest moe-pairs-passes-a-row-whose-margin-is-absent
  (let [row (dissoc (first moe-rows) "B19013_001M")]
    (is (= [row] (into [] (coerce/moe-pairs b19013) [row])))))

(deftest moe-pairs-composes-after-numeric
  (let [xform (comp (coerce/numeric ["B19013_001E" "B19013_001M"] {:on-sentinel :nil})
                    (coerce/moe-pairs b19013))
        rows  (into [] xform sentinel-rows)
        pairs (values rows "B19013_001E")]
    (is (every? #(= #{:census/estimate :census/moe} (set (keys %))) pairs))
    (is (every? #(or (nil? (:census/estimate %)) (int? (:census/estimate %))) pairs))
    (testing "a tract with no median income carries a pair of nils"
      (is (some #(= #:census{:estimate nil :moe nil} %) pairs)))))
