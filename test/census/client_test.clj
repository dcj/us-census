(ns census.client-test
  (:require [census.client :as client]
            [census.helper :as helper]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.io ByteArrayOutputStream)
           (java.net InetSocketAddress)
           (java.net.http HttpClient HttpClient$Redirect)
           (java.util.zip GZIPOutputStream)))

;; -- the recorded headers, as the contract tabulates them ---------------------

(def ^:private json-headers {"content-type" "application/json;charset=utf-8"})
(def ^:private plain-headers {"content-type" "text/plain;charset=utf-8"})
(def ^:private html-headers {"content-type" "text/html;charset=ISO-8859-1"})

(def ^:private missing-key-headers
  {"x-datawebapi-keyerror" "1"
   "location" "https://api.census.gov/data/missing_key.html"})

(def ^:private invalid-key-headers
  {"x-datawebapi-keyerror" "1"
   "location" "https://api.census.gov/data/invalid_key.html"})

;; -- classify, a pure function over the recorded statuses and headers ---------

(deftest classify-reads-status-first
  (is (= :rows (client/classify 200 json-headers)))
  (is (= :no-rows (client/classify 204 json-headers)))
  (is (= :missing-key (client/classify 302 missing-key-headers)))
  (is (= :invalid-key (client/classify 302 invalid-key-headers)))
  (is (= :bad-query (client/classify 400 plain-headers)))
  (is (= :not-found (client/classify 404 html-headers)))
  (is (= :not-found (client/classify 405 html-headers)))
  (doseq [s [429 500 502 503 504]]
    (is (= :retryable (client/classify s {})) (str "status " s)))
  (testing "a 3xx carrying the keyerror header is a credential error whatever its location"
    (is (= :missing-key (client/classify 302 {"x-datawebapi-keyerror" "1"})))
    (is (= :missing-key (client/classify 307 {"x-datawebapi-keyerror" "1"
                                              "location" "https://api.census.gov/data/other.html"}))))
  (testing "a 3xx without the header is not a credential error"
    (is (= :unexpected (client/classify 302 {"location" "https://example.test/"}))))
  (testing "a 200 that is not JSON never reaches the parser"
    (is (= :unexpected (client/classify 200 html-headers))))
  (testing "header names are matched case-insensitively"
    (is (= :missing-key (client/classify 302 {"X-DataWebAPI-KeyError" "1"
                                              "Location" "https://api.census.gov/data/missing_key.html"})))))

(deftest content-type-strips-parameters
  (is (= "application/json" (client/content-type json-headers)))
  (is (= "text/html" (client/content-type html-headers)))
  (is (nil? (client/content-type {}))))

;; -- redaction ----------------------------------------------------------------

(deftest redact-wherever-the-key-sits
  (testing "first in the query string"
    (is (= "https://api.census.gov/data/2020/dec/pl?key=REDACTED&get=NAME"
           (client/redact "https://api.census.gov/data/2020/dec/pl?key=abc123&get=NAME"))))
  (testing "in the middle"
    (is (= "https://api.census.gov/data/2020/dec/pl?get=NAME&key=REDACTED&for=us%3A1"
           (client/redact "https://api.census.gov/data/2020/dec/pl?get=NAME&key=abc123&for=us%3A1"))))
  (testing "last"
    (is (= "https://api.census.gov/data/2020/dec/pl?get=NAME&key=REDACTED"
           (client/redact "https://api.census.gov/data/2020/dec/pl?get=NAME&key=abc123"))))
  (testing "a URI with no key is unchanged"
    (is (= "https://api.census.gov/data/2020/dec/pl/geography.json"
           (client/redact "https://api.census.gov/data/2020/dec/pl/geography.json"))))
  (testing "a parameter whose name merely ends in key is untouched"
    (is (= "https://api.census.gov/data/2020/dec/pl?mykey=abc123"
           (client/redact "https://api.census.gov/data/2020/dec/pl?mykey=abc123")))))

;; -- the built HttpClient ------------------------------------------------------

(deftest redirect-policy-is-never
  (let [^HttpClient http (:census/http-client (client/client))]
    (is (= HttpClient$Redirect/NEVER (.followRedirects http))
        "under :normal the same unkeyed request returns 200 with an HTML page and no keyerror header")))

(deftest the-key-is-not-printable
  (let [c (client/client {:key "SECRET"})]
    (is (= "SECRET" (client/key-of c)))
    (is (not (str/includes? (pr-str c) "SECRET")))
    (testing ":key false holds no key whatever CENSUS_API_KEY says"
      (is (nil? (client/key-of (client/client {:key false})))))))

;; -- a local server, so the send path is exercised with no credential ----------

(defn- gzip-bytes
  ^bytes [^String s]
  (let [bos (ByteArrayOutputStream.)]
    (with-open [gz (GZIPOutputStream. bos)]
      (.write gz (.getBytes s "UTF-8")))
    (.toByteArray bos)))

(defn- handler
  [routes seen]
  (reify HttpHandler
    (handle [_ ex]
      (let [^HttpExchange ex ex
            uri (.getRequestURI ex)
            {:keys [status headers body]} (get routes (.getPath uri)
                                               {:status 404 :headers html-headers})]
        (swap! seen conj {:path (.getPath uri)
                          :query (.getQuery uri)
                          :accept-encoding (.getFirst (.getRequestHeaders ex) "Accept-Encoding")})
        (doseq [[k v] headers]
          (.add (.getResponseHeaders ex) (str k) (str v)))
        (let [^bytes bs (cond
                          (nil? body) (byte-array 0)
                          (bytes? body) body
                          :else (.getBytes ^String body "UTF-8"))]
          (if (zero? (alength bs))
            (.sendResponseHeaders ex (int status) -1)
            (do (.sendResponseHeaders ex (int status) (alength bs))
                (with-open [os (.getResponseBody ex)]
                  (.write os bs)))))
        (.close ex)))))

(defn- start-server!
  "Starts an HttpServer on a loopback port serving routes, a map of request path
   to {:status :headers :body}. Returns the server, the base URI and an atom of
   the requests it saw."
  [routes]
  (let [seen (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/" (handler routes seen))
    (.setExecutor server nil)
    (.start server)
    {:server server
     :seen seen
     :base-uri (str "http://127.0.0.1:" (.getPort (.getAddress server)))}))

(def ^:private tract-rows (delay (helper/fixture-string "resp-dec-pl-2020-tract-06087.json")))
(def ^:private unknown-variable (delay (helper/fixture-string "resp-400-unknown-variable.txt")))
(def ^:private wildcard-refusal (delay (helper/fixture-string "resp-400-wildcard.txt")))
(def ^:private tomcat-404 (delay (helper/fixture-string "resp-404.html")))

(defn- server-routes []
  {"/2020/dec/pl"            {:status 200 :headers json-headers :body @tract-rows}
   "/2020/dec/pl/gzipped"    {:status 200
                              :headers (assoc json-headers "content-encoding" "gzip")
                              :body (gzip-bytes @tract-rows)}
   "/2020/dec/pl/empty"      {:status 204 :headers json-headers}
   "/2020/dec/pl/nokey"      {:status 302 :headers missing-key-headers}
   "/2020/dec/pl/badkey"     {:status 302 :headers invalid-key-headers}
   "/2020/dec/pl/badvar"     {:status 400 :headers plain-headers :body @unknown-variable}
   "/2020/dec/pl/badgeo"     {:status 400 :headers plain-headers :body @wildcard-refusal}
   "/2020/dec/pl/missing"    {:status 404 :headers html-headers :body @tomcat-404}
   "/2020/dec/pl/teapot"     {:status 418 :headers html-headers :body "<html/>"}})

(defn- with-server
  "Starts the server, calls f with it, and stops it."
  [f]
  (let [srv (start-server! (server-routes))]
    (try (f srv)
         (finally (.stop ^HttpServer (:server srv) 0)))))

(defn- test-client
  [srv]
  (client/client {:key "TESTKEY" :base-uri (:base-uri srv) :cache false}))

(defn- req
  ([path] (req path true))
  ([path keyed?]
   #:census{:path path
            :query {"get" "NAME,P1_001N" "for" "tract:*" "in" "state:06 county:087"}
            :keyed? keyed?}))

(deftest send-path-over-a-local-server
  (with-server
   (fn [srv]
    (let [c (test-client srv)]
      (testing "200 carries the status, the lower-cased headers and the stripped content type"
        (let [resp (client/-fetch c (req "2020/dec/pl"))]
          (is (= 200 (:census/status resp)))
          (is (= "application/json" (:census/content-type resp)))
          (is (= "application/json;charset=utf-8" (get (:census/headers resp) "content-type")))
          (is (= :rows (client/classify (:census/status resp) (:census/headers resp))))
          (testing "the body is read exactly once and forcing it again gives the same String"
            (is (= @tract-rows @(:census/body resp)))
            (is (= @tract-rows @(:census/body resp))))))

      (testing "the URI that escapes carries key=REDACTED"
        (let [resp (client/-fetch c (req "2020/dec/pl"))]
          (is (str/includes? (:census/uri resp) "key=REDACTED"))
          (is (not (str/includes? (:census/uri resp) "TESTKEY")))))

      (testing "the key, the colon and the space reach the server"
        (let [_ (client/-fetch c (req "2020/dec/pl"))
              q (:query (last @(:seen srv)))]
          (is (str/includes? q "key=TESTKEY"))
          (is (re-find #"for=tract(:|%3A)\*" q))
          (is (re-find #"in=state(:|%3A)06(\+|%20)county(:|%3A)087" q))))

      (testing "a metadata request sends no key"
        (let [_ (client/-fetch c (req "2020/dec/pl" false))
              q (:query (last @(:seen srv)))]
          (is (not (str/includes? q "key=")))))

      (testing "gzip is inflated before the body delay sees it"
        (let [resp (client/-fetch c (req "2020/dec/pl/gzipped"))]
          (is (= @tract-rows @(:census/body resp)))
          (is (str/includes? (str (:accept-encoding (last @(:seen srv)))) "gzip"))))

      (testing "204 is no-rows and its body forces to nil"
        (let [resp (client/-fetch c (req "2020/dec/pl/empty"))]
          (is (= 204 (:census/status resp)))
          (is (= :no-rows (client/classify (:census/status resp) (:census/headers resp))))
          (is (nil? @(:census/body resp)))))

      (testing "a 302 is returned rather than followed"
        (let [resp (client/-fetch c (req "2020/dec/pl/nokey"))]
          (is (= 302 (:census/status resp)))
          (is (= "1" (get (:census/headers resp) "x-datawebapi-keyerror")))))))))

(deftest request-body-over-a-local-server
  (with-server
   (fn [srv]
    (let [c (test-client srv)]
      (testing ":rows carries the body text and the redacted URI"
        (let [r (client/request-body c (req "2020/dec/pl"))]
          (is (= :rows (:census/outcome r)))
          (is (= @tract-rows (:census/body r)))
          (is (str/includes? (:census/uri r) "key=REDACTED"))))

      (testing ":no-rows is a value, not an exception"
        (let [r (client/request-body c (req "2020/dec/pl/empty"))]
          (is (= :no-rows (:census/outcome r)))
          (is (nil? (:census/body r)))))

      (testing "a 400 message is the body verbatim"
        (let [e (try (client/request-body c (req "2020/dec/pl/badvar"))
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= @unknown-variable (ex-message e)))
          (is (= :bad-query (:census/kind (ex-data e))))
          (is (= 400 (:census/status (ex-data e))))
          (is (= @unknown-variable (:census/body (ex-data e))))
          (is (str/includes? (:census/uri (ex-data e)) "key=REDACTED"))))

      (testing "the geography refusal is the body verbatim too"
        (let [e (try (client/request-body c (req "2020/dec/pl/badgeo"))
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= @wildcard-refusal (ex-message e)))))

      (testing "a credential error names CENSUS_API_KEY and carries the location"
        (let [e (try (client/request-body c (req "2020/dec/pl/nokey"))
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :missing-key (:census/kind (ex-data e))))
          (is (str/includes? (ex-message e) "CENSUS_API_KEY"))
          (is (= "https://api.census.gov/data/missing_key.html"
                 (:census/location (ex-data e))))))

      (testing "an unregistered key is told apart from a missing one"
        (let [e (try (client/request-body c (req "2020/dec/pl/badkey"))
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :invalid-key (:census/kind (ex-data e))))
          (is (str/includes? (ex-message e) "unregistered"))))

      (testing "404 names the URI and the status, and the Tomcat HTML stays out of ex-data"
        (let [e (try (client/request-body c (req "2020/dec/pl/missing"))
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :not-found (:census/kind (ex-data e))))
          (is (str/includes? (ex-message e) "404"))
          (is (str/includes? (ex-message e) (:base-uri srv)))
          (is (nil? (:census/body (ex-data e))))))

      (testing "an unexpected status names the status, the URI and the content type"
        (let [e (try (client/request-body c (req "2020/dec/pl/teapot"))
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :unexpected (:census/kind (ex-data e))))
          (is (= "text/html" (:census/content-type (ex-data e))))
          (is (str/includes? (ex-message e) "418"))))))))

(deftest request-json-parses-metadata-with-string-keys
  (with-server
   (fn [srv]
    (let [c (client/client {:base-uri (:base-uri srv) :cache false})
          parsed (client/request-json c #:census{:path "2020/dec/pl" :keyed? false})]
      (is (vector? parsed))
      (is (= (json/read-str @tract-rows) parsed))))))

;; -- the local refusal, before any request ------------------------------------

(deftest a-keyed-call-with-no-key-is-refused-locally
  (let [c (client/client {:key false :base-uri "http://127.0.0.1:1" :cache false})
        e (try (client/request-body c (req "2020/dec/pl"))
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= :missing-key (:census/kind (ex-data e))))
    (is (nil? (:census/status (ex-data e))) "no request was sent, so there is no status")
    (is (str/includes? (ex-message e) "CENSUS_API_KEY"))
    (is (str/includes? (:census/uri (ex-data e)) "2020/dec/pl"))))

;; -- retry ---------------------------------------------------------------------

(def ^:private fast-retry
  #:census{:retry {:max-attempts 5 :initial-delay-ms 0 :multiplier 1.0
                   :max-delay-ms 0 :jitter-ms 0}})

(deftest retryable-statuses-are-retried
  (let [calls (atom 0)
        f (helper/fetcher fast-retry
                          (fn [_]
                            (if (< (swap! calls inc) 3)
                              (helper/response {:status 503 :headers json-headers :body ""})
                              (helper/response {:status 200 :headers json-headers :body @tract-rows}))))
        resp (client/fetch f (req "2020/dec/pl"))]
    (is (= 200 (:census/status resp)))
    (is (= 3 @calls))))

(deftest an-ioexception-is-retried
  (let [calls (atom 0)
        f (helper/fetcher fast-retry
                          (fn [_]
                            (if (< (swap! calls inc) 2)
                              (throw (java.io.IOException. "connection reset"))
                              (helper/response {:status 200 :headers json-headers :body @tract-rows}))))]
    (is (= 200 (:census/status (client/fetch f (req "2020/dec/pl")))))
    (is (= 2 @calls))))

(deftest the-cap-is-five-attempts
  (let [calls (atom 0)
        f (helper/fetcher fast-retry
                          (fn [_] (swap! calls inc)
                            (helper/response {:status 503 :headers json-headers :body ""})))
        e (try (client/request-body f (req "2020/dec/pl"))
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= 5 @calls))
    (is (= :retryable (:census/kind (ex-data e))))
    (is (= 503 (:census/status (ex-data e))))))

(deftest retry-after-is-honored
  (let [calls (atom 0)
        started (System/nanoTime)
        f (helper/fetcher #:census{:retry {:max-attempts 2 :initial-delay-ms 60000
                                           :multiplier 1.0 :max-delay-ms 60000 :jitter-ms 0}}
                          (fn [_]
                            (if (zero? @calls)
                              (do (swap! calls inc)
                                  (helper/response {:status 429
                                                    :headers (assoc json-headers "retry-after" "0")
                                                    :body ""}))
                              (helper/response {:status 200 :headers json-headers :body @tract-rows}))))
        resp (client/fetch f (req "2020/dec/pl"))]
    (is (= 200 (:census/status resp)))
    (is (< (- (System/nanoTime) started) (* 10 1000 1000 1000))
        "Retry-After: 0 is used in place of the policy's own delay")))

;; -- a stub fetcher is a plain map ---------------------------------------------

(deftest a-stub-fetcher-dispatches-on-path
  (let [f (helper/stub-fetcher
           {"2020/dec/pl/variables/P1_001N.json"
            (helper/response {:status 200
                              :headers json-headers
                              :body (helper/fixture-string "dec-pl-2020-variable-P1_001N.json")})})
        parsed (client/request-json f #:census{:path "2020/dec/pl/variables/P1_001N.json"
                                               :keyed? false})]
    (is (= "P1_001N" (get parsed "name")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No stub response"
                          (client/request-json f #:census{:path "nope" :keyed? false})))))

;; -- live ------------------------------------------------------------------------

(deftest ^:live the-real-api-answers
  (if-let [c (helper/live-client)]
    (let [r (client/request-body c #:census{:path "2020/dec/pl"
                                            :query {"get" "NAME,P1_001N"
                                                    "for" "tract:*"
                                                    "in" "state:06 county:087"}
                                            :keyed? true})
          parsed (json/read-str (:census/body r))]
      (is (= :rows (:census/outcome r)))
      (is (str/includes? (:census/uri r) "key=REDACTED"))
      (is (= ["NAME" "P1_001N" "state" "county" "tract"] (first parsed)))
      (is (< 1 (count parsed))))
    (is true "CENSUS_LIVE_TESTS is unset or no key is held")))
