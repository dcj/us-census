(ns census.interval
  "A period as an interval of whichever library the caller holds: com.dcj/util-time or tick."
  (:require [census.schema :as schema])
  (:import (java.time LocalDate)))

(def coordinates
  "The dependency each adapter reads, by library. The caller supplies one; this
  library names neither in its own deps."
  {:util-time "com.dcj/util-time {:mvn/version \"2.4.0\"}"
   :tick      "tick/tick {:mvn/version \"1.0\"}"})

(def ^:private entry-points
  "The var each adapter resolves from the consumer's own classpath."
  {:util-time 'util.time.interval/closed-date
   :tick      'tick.alpha.interval/new-interval})

(defn- resolve-var
  [library]
  (try
    (requiring-resolve (entry-points library))
    (catch Exception _ nil)))

(defn available?
  "True when the named library is on the classpath, :util-time or :tick."
  [library]
  (some? (resolve-var library)))

(defn- entry!
  [library sym]
  (or (try (requiring-resolve sym) (catch Exception _ nil))
      (throw (ex-info (str "census.interval reads " (namespace sym) " from your own classpath,"
                           " and it is not there. Add " (coordinates library)
                           " to your deps: this library names it in none of its own.")
                      #:census{:kind :interval :library library
                               :coordinate (coordinates library)}))))

(defn- a-date!
  "Returns date when it is a java.time.LocalDate. `tick.core/date` and
  `tick.core/today` each give one, so a tick caller converts nothing."
  ^LocalDate [date]
  (if (instance? LocalDate date)
    date
    (throw (ex-info (str "A reference date is a java.time.LocalDate: got " (pr-str date))
                    #:census{:kind :interval :value date}))))

(defn- endpoints
  "Returns [from to] for a period, an instant period giving the single day it
  names at both ends. Refuses a value that is not a period."
  [period]
  (let [{:census/keys [kind from to at]}
        (schema/validate schema/Period period #:census{:kind :interval})]
    (case kind
      :interval [from to]
      :instant  [at at])))

;; ---------------------------------------------------------------------------
;; com.dcj/util-time

(defn as-util-interval
  "Returns a period as a util.time.interval.Interval closed at both ends, which is
  the bound a census period carries. An instant period becomes the single day it
  names."
  [period]
  (let [[from to] (endpoints period)]
    ((entry! :util-time 'util.time.interval/closed-date) from to)))

(defn as-util-day
  "Returns one date as a util.time.interval.Interval over that single day, closed
  at both ends, which is what makes a level's reference date comparable with a
  period under `util.time.interval/relation`. `tick.core/date` gives a date this
  takes."
  [date]
  (let [d (a-date! date)]
    ((entry! :util-time 'util.time.interval/closed-date) d d)))

;; ---------------------------------------------------------------------------
;; tick

(defn as-tick-interval
  "Returns a period as a tick interval over the same extent. tick renders a date
  interval with its end at the following midnight, so the closed period
  2019-01-01 through 2023-12-31 arrives as 2019-01-01T00:00 to 2024-01-01T00:00
  and covers the same days."
  [period]
  (let [[from to] (endpoints period)]
    ((entry! :tick 'tick.alpha.interval/new-interval) from to)))

(defn as-tick-bounds
  "Returns one date as the tick interval of that day, which is what
  `tick.alpha.interval/relation` and its thirteen relations take beside
  `as-tick-interval`."
  [date]
  ((entry! :tick 'tick.alpha.interval/bounds) (a-date! date)))
