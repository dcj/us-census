(ns census.cache-test
  (:require [census.cache :as cache]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn- temp-dir
  ^File []
  (.toFile (Files/createTempDirectory "us-census-cache" (make-array FileAttribute 0))))

(defn- delete-tree!
  [^File dir]
  (doseq [^File f (reverse (file-seq dir))]
    (.delete f)))

(defn- files-under
  [^File dir]
  (set (map #(.getName ^File %) (.listFiles dir))))

(deftest three-states
  (testing "nil is the per-process in-memory cache"
    (is (= :memory (:census/kind (cache/cache nil)))))
  (testing "false is no cache"
    (is (= :none (:census/kind (cache/cache false)))))
  (testing "a path String or File is persistent"
    (is (= :persistent (:census/kind (cache/cache "/tmp/us-census-spec"))))
    (is (= :persistent (:census/kind (cache/cache (io/file "/tmp/us-census-spec"))))))
  (testing "any other spec is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nil, a path String"
                          (cache/cache :memory)))
    (is (= :cache (-> (try (cache/cache 42) (catch clojure.lang.ExceptionInfo e e))
                      ex-data
                      :census/kind)))))

(deftest memory-round-trip
  (let [c (cache/cache nil)
        v {"dataset" [{"c_vintage" 2020}]}]
    (is (= v (cache/store! c ["2020/dec/pl.json" "2020-05-28 00:00:00.0"] v)))
    (is (= v (cache/lookup c ["2020/dec/pl.json" "2020-05-28 00:00:00.0"])))
    (testing "the modified field is part of the key"
      (is (nil? (cache/lookup c ["2020/dec/pl.json" "2021-01-01 00:00:00.0"]))))
    (testing "a key with no modified field is its own key"
      (is (nil? (cache/lookup c ["2020/dec/pl.json"])))
      (cache/store! c ["2020/dec/pl.json"] :bare)
      (is (= :bare (cache/lookup c ["2020/dec/pl.json"])))
      (is (= v (cache/lookup c ["2020/dec/pl.json" "2020-05-28 00:00:00.0"]))))
    (testing "two caches do not share a store"
      (is (nil? (cache/lookup (cache/cache nil) ["2020/dec/pl.json"]))))))

(deftest none-stores-nothing
  (let [c (cache/cache false)
        v {"a" 1}]
    (is (= v (cache/store! c ["2020/dec/pl.json"] v)))
    (is (nil? (cache/lookup c ["2020/dec/pl.json"])))))

(deftest persistent-round-trip
  (let [dir (temp-dir)]
    (try
      (let [c (cache/cache dir)
            k ["2023/acs/acs5/geography.json" "2024-01-23 00:00:00.0"]
            v {"fips" [{"name" "tract" "geoLevelDisplay" "140"}]}]
        (is (empty? (files-under dir)))
        (is (= v (cache/store! c k v)))
        (is (= 1 (count (files-under dir))) "one file per key")
        (is (= v (cache/lookup c k)))
        (testing "a fresh cache value over the same path reads what was written"
          (is (= v (cache/lookup (cache/cache (.getPath dir)) k))))
        (testing "an unwritten key is a miss"
          (is (nil? (cache/lookup c ["2023/acs/acs5/geography.json"]))))
        (testing "the temporary file is not left behind"
          (is (empty? (filter #(re-find #"\.tmp$" %) (files-under dir))))))
      (finally (delete-tree! dir)))))

(deftest nothing-persistent-without-a-path
  (let [probe (temp-dir)]
    (try
      (doseq [c [(cache/cache nil) (cache/cache false)]]
        (cache/store! c ["2020/dec/pl.json" "2020-05-28 00:00:00.0"] {"a" 1})
        (is (nil? (:census/dir c))
            "a cache with no explicit path holds no directory to write to")
        (is (empty? (files-under probe))))
      (finally (delete-tree! probe)))))
