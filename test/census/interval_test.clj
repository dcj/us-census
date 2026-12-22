(ns census.interval-test
  "Tests for the util-time and tick adapters, against both libraries on the test
  classpath and against neither."
  (:require [census.interval :as interval]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.time LocalDate)))

(def ^:private acs5-period
  "What census.catalog/period gives for 2023/acs/acs5."
  #:census{:kind :interval
           :from (LocalDate/parse "2019-01-01")
           :to   (LocalDate/parse "2023-12-31")})

(def ^:private pl-period
  "What it gives for 2020/dec/pl."
  #:census{:kind :instant :at (LocalDate/parse "2020-04-01")})

(def ^:private reference-date
  "What 2023/acs/acs5's geography.json claims for its own boundaries."
  (LocalDate/parse "2023-01-01"))

(deftest both-libraries-are-on-the-test-classpath
  (is (interval/available? :util-time))
  (is (interval/available? :tick)))

;; ---------------------------------------------------------------------------
;; util-time

(deftest a-period-becomes-a-closed-util-time-interval
  (let [i (interval/as-util-interval acs5-period)]
    (is (= "util.time.interval.Interval" (.getName (class i))))
    (is (= (:census/from acs5-period) (:beginning i)))
    (is (= (:census/to acs5-period) (:end i)))
    (testing "closed at both ends, which is the bound a census period carries"
      (is (true? (:beginning-inclusive? i)))
      (is (true? (:end-inclusive? i))))
    (is (false? (:empty? i)))))

(deftest an-instant-period-becomes-the-single-day-it-names
  (let [i (interval/as-util-interval pl-period)]
    (is (= (:census/at pl-period) (:beginning i) (:end i)))
    (is (true? (:beginning-inclusive? i)))
    (is (true? (:end-inclusive? i)))))

(deftest the-reference-date-answers-the-vintage-question
  (testing "a reference date inside the period the data describes is :during it"
    (is (= :during (@(requiring-resolve 'util.time.interval/relation)
                    (interval/as-util-day reference-date)
                    (interval/as-util-interval acs5-period)))))
  (testing "and a boundary from an earlier decade precedes it"
    (is (= :precedes (@(requiring-resolve 'util.time.interval/relation)
                      (interval/as-util-day (LocalDate/parse "2010-01-01"))
                      (interval/as-util-interval acs5-period))))))

;; ---------------------------------------------------------------------------
;; tick

(deftest a-period-becomes-a-tick-interval-over-the-same-extent
  (let [i (interval/as-tick-interval acs5-period)]
    (is (= (:census/from acs5-period) (.toLocalDate ^java.time.LocalDateTime (:tick/beginning i))))
    (testing "tick puts the end at the following midnight, covering the same days"
      (is (= (.plusDays ^LocalDate (:census/to acs5-period) 1)
             (.toLocalDate ^java.time.LocalDateTime (:tick/end i)))))))

(deftest the-design-s-own-tick-comparison-holds
  (let [contains? (requiring-resolve 'tick.alpha.interval/contains?)]
    (is (true? (contains? (interval/as-tick-interval acs5-period)
                          (interval/as-tick-bounds reference-date))))
    (is (false? (contains? (interval/as-tick-interval acs5-period)
                           (interval/as-tick-bounds (LocalDate/parse "2010-01-01")))))))

(deftest a-tick-date-needs-no-conversion
  (let [parsed (LocalDate/parse "2023-01-01")
        ticked (@(requiring-resolve 'tick.core/date) "2023-01-01")]
    (testing "tick.core/date gives the java.time.LocalDate the adapters take"
      (is (instance? LocalDate ticked))
      (is (= parsed ticked)))
    (testing "so it reaches both of them unchanged"
      (is (= (interval/as-util-day parsed) (interval/as-util-day ticked)))
      (is (= (interval/as-tick-bounds parsed) (interval/as-tick-bounds ticked))))
    (testing "and so does tick.core/today"
      (is (instance? LocalDate (@(requiring-resolve 'tick.core/today)))))))

;; ---------------------------------------------------------------------------
;; What a caller holding neither library sees

(deftest an-absent-library-is-refused-by-name-and-coordinate
  (doseq [[library call] [[:util-time #(interval/as-util-interval acs5-period)]
                          [:util-time #(interval/as-util-day reference-date)]
                          [:tick      #(interval/as-tick-interval acs5-period)]
                          [:tick      #(interval/as-tick-bounds reference-date)]]]
    (testing (str "with " library " off the classpath")
      ;; requiring-resolve is the only way in, so making it answer nil is what a
      ;; consumer who holds neither library actually has.
      (with-redefs [requiring-resolve (constantly nil)]
        (let [e (is (thrown? ExceptionInfo (call)))]
          (is (= :interval (:census/kind (ex-data e))))
          (is (= library (:census/library (ex-data e))))
          (is (= (get interval/coordinates library) (:census/coordinate (ex-data e))))
          (is (str/includes? (ex-message e) (get interval/coordinates library))))))))

;; ---------------------------------------------------------------------------
;; Refusals that need no library at all

(deftest a-value-that-is-not-a-period-is-refused
  (doseq [bad [nil {} #:census{:kind :interval} #:census{:kind :whenever}
               #:census{:kind :instant :at "2020-04-01"}]]
    (is (thrown? ExceptionInfo (interval/as-util-interval bad)) (pr-str bad))
    (is (thrown? ExceptionInfo (interval/as-tick-interval bad)) (pr-str bad))))

(deftest a-day-that-is-not-a-local-date-is-refused
  (doseq [bad [nil "2023-01-01" 20230101]]
    (let [e (is (thrown? ExceptionInfo (interval/as-util-day bad)) (pr-str bad))]
      (is (= :interval (:census/kind (ex-data e)))))
    (is (thrown? ExceptionInfo (interval/as-tick-bounds bad)) (pr-str bad))))
