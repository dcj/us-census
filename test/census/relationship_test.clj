(ns census.relationship-test
  "Tests for the relationship-file URLs and the reader, against slices of five files recorded 2026-12-22."
  (:require [census.client :as client]
            [census.helper :as helper]
            [census.relationship :as rel]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)))

;; ---------------------------------------------------------------------------
;; Fixtures and a recording fetcher

(def ^:private tract-file
  "The pipe-delimited vintage-to-vintage file, as a slice of its first lines."
  #:census{:vintage "rel2020" :entity "tract" :file "tab20_tract20_tract10_st06-head.txt"})

(def ^:private puma-file
  "The comma-delimited file that names components rather than GEOIDs."
  #:census{:vintage "rel2020" :file "2020_Census_Tract_to_2020_PUMA-head.txt"})

(def ^:private ua-file
  "The comma-delimited 2010-vintage file, which carries no byte order mark and
  quotes the field whose text holds a comma."
  #:census{:vintage "rel" :file "ua_county_rel_10-head.txt"})

(def ^:private trf-header-file
  "The header the files under rel/trf_txt are read with."
  #:census{:vintage "rel" :file "trfheader.txt"})

(def ^:private trf-file
  "A slice of one headerless file under rel/trf_txt."
  #:census{:vintage "rel" :entity "trf_txt" :file "ak02trf-head.txt"})

(def ^:private text-headers {"content-type" "text/plain"})

(defn- ok
  [headers body]
  (helper/response {:status  200
                    :headers headers
                    :body    body
                    :uri     (str rel/files-root "/recorded")}))

(defn- recording
  "Returns [fetcher sent]: a Fetcher answering every recorded path with the file
  of that name under census/relationship/ and every other path from q, and an
  atom holding every request it was given."
  ([] (recording (fn [request]
                   (throw (ex-info (str "No recorded response for " (:census/path request))
                                   {:request request})))))
  ([q]
   (let [sent (atom [])]
     [(helper/fetcher
       (fn [request]
         (swap! sent conj request)
         (let [nm (last (str/split (:census/path request) #"/"))]
           (if (str/ends-with? nm ".txt")
             (ok text-headers (helper/fixture-string "relationship" nm))
             (q request)))))
      sent])))

(defn- fetcher [] (first (recording)))

(defn- refusal
  "Returns the ex-info a thunk throws with :census/kind among kinds, or nil."
  [kinds f]
  (try (f) nil
       (catch ExceptionInfo e
         (when (contains? kinds (:census/kind (ex-data e))) e))))

(defn- byte-fetcher
  "Returns a fetcher answering with a real stream over a fixture's own bytes, so
  the encoding a reader chooses is what decides the text."
  [fixture]
  (helper/fetcher
   (fn [_]
     (assoc (helper/response {:status 200 :headers text-headers :body ""})
            :census/stream (io/input-stream (io/resource (str "census/relationship/" fixture)))))))

(def ^:private latin-1-fixtures
  "A fixture per ISO-8859-1 file the reader is known to meet, each cut from the
  live file. The host sends no charset, so nothing in a response says which a
  file is, and Java's decoder replaces a byte it cannot read rather than
  refusing it. Add a file here when one is found rather than counting them."
  ["ua_county_rel_10-latin1.txt"
   "ua_cbsa_rel_10-latin1.txt"])

(deftest the-encoding-is-the-caller-s-to-name
  (doseq [fixture latin-1-fixtures]
    (testing fixture
      (let [file    #:census{:vintage "rel" :file fixture}
            row     (fn [opts] (first (rel/rows (byte-fetcher fixture) file opts)))
            name-of (fn [opts] (get (row opts) "UANAME"))]
        (testing "read as UTF-8 a high byte arrives as the replacement character"
          (is (str/includes? (name-of nil) "\uFFFD")))
        (testing "and named as the file's own encoding it arrives as the Bureau wrote it"
          (let [latin (name-of {:encoding "ISO-8859-1"})]
            (is (str/includes? latin "Sebastián"))
            (is (not (str/includes? latin "\uFFFD")))))
        (testing "the fields are otherwise the same, so only the decoding differed"
          (is (= (dissoc (row nil) "UANAME")
                 (dissoc (row {:encoding "ISO-8859-1"}) "UANAME"))))))))

;; ---------------------------------------------------------------------------
;; Addressing

(deftest a-file-is-addressed-by-its-path-parts
  (is (= "rel2020/tract/tab20_tract20_tract10_st06.txt"
         (rel/path #:census{:vintage "rel2020" :entity "tract"
                            :file "tab20_tract20_tract10_st06.txt"})))
  (testing "and the entity directory is absent for a file the vintage carries itself"
    (is (= "rel2020/2020_Census_Tract_to_2020_PUMA.txt"
           (rel/path #:census{:vintage "rel2020" :file "2020_Census_Tract_to_2020_PUMA.txt"})))
    (is (= "rel2020/2020_Census_Tract_to_2020_PUMA.txt"
           (rel/path #:census{:vintage "rel2020" :entity nil
                              :file "2020_Census_Tract_to_2020_PUMA.txt"}))))
  (testing "and the URL is that path under the root"
    (is (= (str rel/files-root "/rel2024/acs24_cd11924_county24_st09.txt")
           (rel/uri #:census{:vintage "rel2024" :file "acs24_cd11924_county24_st09.txt"})))))

(deftest a-path-part-is-one-segment
  (is (some? (refusal #{:relationship} #(rel/path #:census{:vintage "rel2020"
                                                           :file "tract/tab20.txt"}))))
  (is (some? (refusal #{:relationship} #(rel/path #:census{:vintage "../../etc"
                                                           :file "passwd"}))))
  (is (some? (refusal #{:relationship} #(rel/path #:census{:vintage "rel2020"}))))
  (is (some? (refusal #{:relationship} #(rel/path #:census{:vintage "rel2020" :file "a.txt"
                                                           :state "06"})))))

(deftest the-per-state-family-names-a-state-or-the-nation
  (is (= "tab20_tract20_tract10_st06.txt" (rel/file-name "tab20_tract20_tract10" "06")))
  (is (= "tab20_tract20_tract10_natl.txt" (rel/file-name "tab20_tract20_tract10")))
  (is (= "tab20_tract20_tract10_natl.txt" (rel/file-name "tab20_tract20_tract10" nil))))

;; ---------------------------------------------------------------------------
;; The byte order mark, which is the trap

(deftest the-byte-order-mark-reaches-no-column-name
  (let [text (helper/fixture-string "relationship" (:census/file tract-file))]
    (testing "the recorded file begins with it, so this test asserts against the bytes"
      (is (str/starts-with? text "\uFEFF")))
    (let [cols (rel/columns (fetcher) tract-file)]
      (is (= "OID_TRACT_20" (first cols)))
      (is (not-any? #(str/includes? % "\uFEFF") cols))
      (testing "and a row keys on the header's own first name"
        (let [row (first (rel/rows (fetcher) tract-file nil))]
          (is (= (set cols) (set (keys row))))
          (is (= "20790141323868" (get row "OID_TRACT_20")))
          (is (= "06001400100" (get row "GEOID_TRACT_20"))))))))

(deftest a-file-without-a-byte-order-mark-reads-the-same-way
  (let [text (helper/fixture-string "relationship" (:census/file ua-file))]
    (is (not (str/starts-with? text "\uFEFF")))
    (is (= "UA" (first (rel/columns (fetcher) ua-file))))))

;; ---------------------------------------------------------------------------
;; The delimiter, read from the file

(deftest the-delimiter-is-read-and-not-assumed
  (let [f (fetcher)]
    (testing "the tab20 family is pipe-delimited and gives GEOIDs on both sides"
      (let [cols (rel/columns f tract-file)]
        (is (= ["GEOID_TRACT_20" "GEOID_TRACT_10"] (rel/geoid-columns cols)))))
    (testing "and the tract-to-PUMA file beside it is comma-delimited and names components"
      (is (= ["STATEFP" "COUNTYFP" "TRACTCE" "PUMA5CE"] (rel/columns f puma-file)))
      (is (= {"STATEFP" "01" "COUNTYFP" "001" "TRACTCE" "020100" "PUMA5CE" "01700"}
             (first (rel/rows f puma-file nil)))))))

(deftest a-quoted-field-carries-the-delimiter-as-text
  (let [row (first (rel/rows (fetcher) ua-file nil))]
    (is (= "Abbeville, LA Urban Cluster" (get row "UANAME")))
    (is (= "Iberia Parish" (get row "CNAME")))
    (testing "and every row carries one field per column name"
      (let [cols (rel/columns (fetcher) ua-file)]
        (is (every? #(= (count cols) (count %)) (map keys (rel/rows (fetcher) ua-file nil))))))))

(deftest a-line-the-delimiter-cannot-be-read-from-is-refused
  (let [f (helper/fetcher (fn [_] (ok text-headers "ONECOLUMN\nvalue\n")))]
    (is (some? (refusal #{:relationship} #(rel/rows f tract-file nil))))))

;; ---------------------------------------------------------------------------
;; A file whose data carries no header line

(deftest a-headerless-file-takes-the-names-the-bureau-serves-beside-it
  (let [f    (fetcher)
        cols (rel/columns f trf-header-file)
        rows (rel/rows f trf-file {:columns cols})]
    (is (= "STATE00" (first cols)))
    (is (seq rows))
    (testing "and its first line is a row rather than a header"
      (is (= "02013000100" (get (first rows) "GEOID00")))
      (is (= "02013000100" (get (first rows) "GEOID10")))
      (is (= (count cols) (count (first rows)))))))

(deftest a-line-disagreeing-with-the-header-is-refused
  (let [f (helper/fetcher (fn [_] (ok text-headers "A|B|C\n1|2|3\n4|5\n")))
        e (refusal #{:relationship} #(rel/rows f tract-file nil))]
    (is (some? e))
    (is (= 3 (:census/line (ex-data e))) "the line the header disagrees with, counted from one")))

;; ---------------------------------------------------------------------------
;; The GEOID join

(deftest the-geoid-pairs-come-from-the-two-geoid-columns
  (let [f     (fetcher)
        pairs (rel/geoid-pairs f tract-file nil)
        rows  (rel/rows f tract-file nil)]
    (is (= (count rows) (count pairs)))
    (is (= (mapv (juxt #(get % "GEOID_TRACT_20") #(get % "GEOID_TRACT_10")) rows)
           pairs))
    (testing "and the relation holds both ways, so one side indexes the other"
      (let [by-2020 (update-vals (group-by first pairs) #(mapv second %))]
        (is (seq (get by-2020 "06001400100")))
        (is (contains? (set (get by-2020 "06001400100")) "06001400100"))))))

(deftest a-file-that-is-not-geoid-to-geoid-is-refused-by-name
  (let [f (fetcher)]
    (testing "the tract-to-PUMA file names components"
      (let [e (refusal #{:relationship} #(rel/geoid-pairs f puma-file nil))]
        (is (some? e))
        (is (str/includes? (ex-message e) "STATEFP"))
        (is (= [] (:census/geoids (ex-data e))))))
    (testing "and a file carrying one GEOID column is not a pair either"
      (let [e (refusal #{:relationship} #(rel/geoid-pairs f ua-file nil))]
        (is (some? e))
        (is (= ["GEOID"] (:census/geoids (ex-data e))))))
    (testing "and the rows of either are read"
      (is (seq (rel/rows f puma-file nil))))))

;; ---------------------------------------------------------------------------
;; What a 200 can carry, and what the request is

(deftest a-body-that-is-not-text-is-not-a-file
  (testing "this host answers 200 with HTML for a refusal of its own"
    (let [f (helper/fetcher
             (fn [_] (ok {"content-type" "text/html; charset=utf-8"}
                         (str "<html><head><title>Request Rejected</title></head><body>"
                              "The requested URL was rejected.</body></html>"))))
          e (refusal #{:unexpected} #(rel/rows f tract-file nil))]
      (is (some? e))
      (is (= 200 (:census/status (ex-data e))))
      (is (= "text/html" (:census/content-type (ex-data e))))))
  (testing "and a path it does not carry answers 404 with its own HTML page"
    (let [f (helper/fetcher
             (fn [_] (helper/response {:status  404
                                       :headers {"content-type" "text/html"}
                                       :body    "<html>not found</html>"
                                       :uri     (str rel/files-root "/rel2020/nope.txt")})))
          e (refusal #{:not-found} #(rel/rows f tract-file nil))]
      (is (some? e))
      (is (str/includes? (ex-message e) "a path it does not carry")))))

(deftest the-request-is-the-composed-path-and-carries-no-key
  (let [[f sent] (recording)]
    (rel/columns f tract-file)
    (let [request (first @sent)]
      (is (= (rel/path tract-file) (:census/path request)))
      (is (false? (:census/keyed? request)))))
  (testing "and the client holds none whatever it was given"
    (is (nil? (client/key-of (rel/client {:key "0123456789"}))))
    (is (= rel/files-root (:census/base-uri (rel/client))))))

;; ---------------------------------------------------------------------------
;; The body is a stream, and a fold that stops closes it

(defn- stream-fetcher
  "Returns [fetcher closed?]: a Fetcher answering with a stream over text, and an
  atom the stream sets on close."
  [text]
  (let [closed? (atom false)
        stream  (proxy [ByteArrayInputStream] [(.getBytes ^String text "UTF-8")]
                  (close []
                    (reset! closed? true)
                    (proxy-super close)))]
    [(helper/fetcher
      (fn [_]
        #:census{:status       200
                 :headers      text-headers
                 :content-type "text/plain"
                 :uri          (str rel/files-root "/recorded")
                 :stream       stream
                 :body         (delay text)}))
     closed?]))

(deftest a-fold-that-stops-early-closes-the-body
  (let [[f closed?] (stream-fetcher (helper/fixture-string "relationship"
                                                           (:census/file tract-file)))
        first-row   (reduce (fn [_ row] (reduced row)) nil (rel/reducible f tract-file nil))]
    (is (= "06001400100" (get first-row "GEOID_TRACT_20")))
    (is (true? @closed?))))

(deftest the-stream-the-client-holds-is-the-one-read
  (let [[f _] (stream-fetcher "A|B\n1|2\n")]
    (is (= [{"A" "1" "B" "2"}] (rel/rows f tract-file nil)))))

;; ---------------------------------------------------------------------------
;; Live

(deftest ^:live a-recorded-slice-is-the-head-of-the-live-file
  (if-not (helper/live?)
    (is true "live tests are behind CENSUS_LIVE_TESTS")
    (let [f    (rel/client)
          ;; The smallest relationship file read on 2026-12-22, so no national
          ;; file is downloaded by a test.
          file #:census{:vintage "rel2022" :file "acs22_cousub22_tract22_st09.txt"}
          cols (rel/columns f file)]
      (is (= "OID_COUSUB_22" (first cols)))
      (is (= ["GEOID_COUSUB_22" "GEOID_TRACT_22"] (rel/geoid-columns cols)))
      (let [pairs (rel/geoid-pairs f file nil)]
        (is (seq pairs))
        (is (every? (fn [[l r]] (and (str/starts-with? l "09") (str/starts-with? r "09")))
                    pairs))
        (testing "and a cousub of Connecticut's planning regions reaches several tracts"
          (is (some (fn [[_ rs]] (< 1 (count rs)))
                    (group-by first pairs))))))))

(deftest ^:live a-path-the-host-does-not-carry-is-a-404
  (if-not (helper/live?)
    (is true "live tests are behind CENSUS_LIVE_TESTS")
    (is (some? (refusal #{:not-found}
                        #(rel/columns (rel/client)
                                      #:census{:vintage "rel2020" :entity "tract"
                                               :file "tab20_nosuchfile.txt"}))))))

(deftest every-read-closes-what-it-opened
  (doseq [[file opts] [[tract-file nil]
                       [puma-file nil]
                       [ua-file nil]
                       [trf-file {:columns (rel/columns (fetcher) trf-header-file)}]]]
    (let [[f closed?] (stream-fetcher (helper/fixture-string "relationship"
                                                             (:census/file file)))]
      (is (seq (rel/rows f file opts)))
      (is (true? @closed?) (str (:census/file file) " left its body open")))))
