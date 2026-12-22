(ns census.client
  "The transport seam: the one HttpClient, the key, the retry policy, and the
   classification of every status the API answers with."
  (:require [census.cache :as cache]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [hato.client :as hc]
            [hato.middleware :as hm])
  (:import (java.io InputStream IOException)))

(def ^:private default-base-uri "https://api.census.gov/data")

(def ^:private default-retry
  "Defensive."
  {:max-attempts     5
   :initial-delay-ms 500
   :multiplier       2.0
   :max-delay-ms     30000
   :jitter-ms        250})

(def ^:private retryable-statuses #{429 500 502 503 504})

;; -- headers -----------------------------------------------------------------

(defn- lower-keys
  [headers]
  (reduce-kv (fn [m k v] (assoc m (str/lower-case (name k)) v)) {} (or headers {})))

(defn- header
  "One header's value by lower-case name, taking the first where hato returned a
   vector for a repeated name."
  [headers n]
  (let [v (get headers n)]
    (if (sequential? v) (first v) v)))

(defn content-type
  "Returns the media type from a headers map keyed by lower-case name, lower-cased
   with its parameters stripped, or nil."
  [headers]
  (some-> (header headers "content-type")
          (str/split #";")
          first
          str/trim
          str/lower-case
          not-empty))

;; -- redaction ---------------------------------------------------------------

(def ^:private key-param #"(?i)([?&]key=)[^&]*")

(defn redact
  "Returns uri-string with the value of its key query parameter replaced by
   REDACTED, wherever in the query string it sits."
  [uri-string]
  (when uri-string
    (str/replace uri-string key-param "$1REDACTED")))

;; -- classification ----------------------------------------------------------

(defn classify
  "Returns the outcome for one response as :rows, :no-rows, :missing-key,
   :invalid-key, :bad-query, :not-found, :retryable or :unexpected. Pure, and it
   reads the status first and the content type second. A 3xx carrying
   x-datawebapi-keyerror is a credential error whatever its location, and
   location separates missing from invalid."
  [status headers]
  (let [headers (lower-keys headers)
        ct (content-type headers)]
    (cond
      (and (= 200 status) (= "application/json" ct))
      :rows

      (= 204 status)
      :no-rows

      (and (<= 300 status 399) (header headers "x-datawebapi-keyerror"))
      (if (some-> (header headers "location") (str/includes? "invalid_key"))
        :invalid-key
        :missing-key)

      (= 400 status)              :bad-query
      (contains? #{404 405} status) :not-found
      (contains? retryable-statuses status) :retryable
      :else                       :unexpected)))

;; -- the seam ----------------------------------------------------------------

(defprotocol Fetcher
  "The network seam. :extend-via-metadata true, so a test fixture is a plain map
   carrying `census.client/-fetch in its metadata."
  :extend-via-metadata true
  (-fetch [fetcher request]
    "Sends one request and returns a raw response map. Never throws for an HTTP
     status the API can answer with."))

(defn- drain!
  "Forces the body delay so the connection is released, and returns nil."
  [resp]
  (force (:census/body resp))
  nil)

(defn key-of
  "Returns the API key the client holds, or nil. The key rides in a closure so
   that printing the client reveals nothing."
  [client-map]
  (when-let [f (:census/key client-map)]
    (f)))

(defn- absolute-uri
  [base-uri path query]
  (let [qs (hm/generate-query-string (or query {}))]
    (cond-> (str base-uri "/" path)
      (seq qs) (str "?" qs))))

(defn- send-request
  "Sends one request over the client's HttpClient and returns the raw response.
   Refuses a keyed request locally when the client holds no key."
  [client-map {:census/keys [path query keyed?]}]
  (let [{:census/keys [base-uri http-client]} client-map
        k (when keyed? (key-of client-map))]
    (when (and keyed? (nil? k))
      (throw (ex-info (str "A data query requires an API key: set CENSUS_API_KEY or pass "
                           ":key to census.client/client. "
                           (absolute-uri base-uri path query))
                      #:census{:kind :missing-key
                               :uri  (absolute-uri base-uri path query)})))
    (let [resp    (hc/get (str base-uri "/" path)
                          {:http-client       http-client
                           :query-params      (cond-> (or query {}) k (assoc "key" k))
                           :as                :stream
                           :throw-exceptions? false})
          status  (:status resp)
          headers (lower-keys (:headers resp))
          stream  (:body resp)]
      ;; The status is read before the body. At 204 the stream is closed unread,
      ;; which releases the connection and leaves the body delay at nil.
      (when (and (= 204 status) stream)
        (.close ^InputStream stream))
      #:census{:status       status
               :headers      headers
               :content-type (content-type headers)
               ;; The same stream the body delay reads, for census.variables,
               ;; which reads the one document too large to hold as a String.
               ;; A caller takes one or the other.
               :stream       (when (not= 204 status) stream)
               :uri          (redact (:uri resp))
               :body         (delay
                               (when (and stream (not= 204 status))
                                 (with-open [r (io/reader stream :encoding "UTF-8")]
                                   (slurp r))))})))

(defn client
  "Returns a fetcher for the Census Data API: a plain map carrying
   :census/http-client, :census/key, :census/cache, :census/retry,
   :census/concurrency and :census/base-uri, with `-fetch in its metadata.

   opts: :key (a String, else CENSUS_API_KEY, else none; false holds none
   whatever the environment says), :cache (nil, a path String or java.io.File,
   or false), :retry (merged over the default policy), :concurrency (how many
   geography chunk requests `census.data/reducible` keeps in flight, and so how
   many chunks a fold over a split query holds), :base-uri, :http-client. The key
   is held in a zero-argument closure under :census/key, so printing the client or
   putting it in ex-data reveals nothing; read it with key-of. The HttpClient
   follows no redirect."
  ([] (client {}))
  ([{api-key    :key
     cache-spec :cache
     retry      :retry
     :keys      [concurrency base-uri http-client]
     :or        {concurrency 4 base-uri default-base-uri}}]
   (let [k (when-not (false? api-key)
             (or api-key (System/getenv "CENSUS_API_KEY")))]
     (with-meta
       #:census{:key         (when k (constantly k))
                :cache       (cache/cache cache-spec)
                :retry       (merge default-retry retry)
                :concurrency concurrency
                :base-uri    base-uri
                :http-client (or http-client
                                 (hc/build-http-client {:redirect-policy :never}))}
       {`-fetch send-request}))))

;; -- retry -------------------------------------------------------------------

(defn- retry-after-ms
  "The Retry-After header read as whole seconds and clamped to the policy's
   maximum delay, or nil. The clamp is what keeps one response header from
   parking the calling thread."
  [{:keys [max-delay-ms]} headers]
  (when-let [v (header headers "retry-after")]
    (let [v (str/trim (str v))]
      (when (re-matches #"\d{1,9}" v)
        (min (long max-delay-ms) (* 1000 (parse-long v)))))))

(defn- backoff-ms
  [{:keys [initial-delay-ms multiplier max-delay-ms jitter-ms]} attempt]
  (+ (min (long max-delay-ms)
          (long (* initial-delay-ms (Math/pow multiplier (dec attempt)))))
     (rand-int (inc (long jitter-ms)))))

(defn fetch
  "Sends one request through fetcher and returns the raw response, retrying a
   :retryable status and an IOException with exponential backoff, jitter and a
   five-attempt cap, honoring Retry-After where the response carries it. Returns
   the last response once the cap is reached, and rethrows the last IOException."
  [fetcher request]
  (let [policy (merge default-retry (:census/retry fetcher))
        cap    (long (:max-attempts policy))]
    (loop [attempt 1]
      (let [[state v] (try
                        (let [resp (-fetch fetcher request)]
                          (if (= :retryable (classify (:census/status resp)
                                                      (:census/headers resp)))
                            [:retry resp]
                            [:done resp]))
                        (catch IOException e
                          [:retry e]))]
        (cond
          (= :done state) v

          (< attempt cap)
          (do (when (map? v) (drain! v))
              (Thread/sleep (long (or (when (map? v)
                                        (retry-after-ms policy (:census/headers v)))
                                      (backoff-ms policy attempt))))
              (recur (inc attempt)))

          (map? v) v
          :else    (throw v))))))

;; -- errors ------------------------------------------------------------------

(defn- fail!
  "Throws the ex-info the classification calls for. ex-data always carries
   :census/kind, :census/status and :census/uri."
  [resp kind]
  (let [{:census/keys [status uri headers] ct :census/content-type} resp
        base #:census{:kind kind :status status :uri uri}
        loc  (header headers "location")]
    (throw
     (case kind
       :missing-key
       (do (drain! resp)
           (ex-info (str "A data query requires an API key: set CENSUS_API_KEY or pass "
                         ":key to census.client/client. " uri)
                    (assoc base :census/location loc)))

       :invalid-key
       (do (drain! resp)
           (ex-info (str "The API rejected the key as unregistered. " uri)
                    (assoc base :census/location loc)))

       :bad-query
       (let [body @(:census/body resp)]
         (ex-info (str body) (assoc base :census/body body)))

       :not-found
       (do (drain! resp)
           (ex-info (str "The API answered " status " for " uri) base))

       :retryable
       (do (drain! resp)
           (ex-info (str "The API answered " status " for " uri
                         " on every attempt the retry policy allowed.")
                    base))

       (do (drain! resp)
           (ex-info (str "The API answered " status " with content type " ct " for " uri)
                    (assoc base :census/content-type ct)))))))

;; -- the two request functions -----------------------------------------------

(defn request-json
  "Fetches one metadata document and returns its body parsed with string keys, as
   clojure.data.json/read-str gives it. Throws for every classification but
   :rows."
  [fetcher request]
  (let [resp    (fetch fetcher request)
        outcome (classify (:census/status resp) (:census/headers resp))]
    (if (= :rows outcome)
      (json/read-str @(:census/body resp))
      (fail! resp outcome))))

(defn request-stream
  "Fetches one metadata document and returns an InputStream over its body, which
   the caller closes. Throws for every classification but :rows. A fetcher that
   answers with a body and no stream, which is what a recorded fixture does, gets
   a stream over that body."
  [fetcher request]
  (let [resp    (fetch fetcher request)
        outcome (classify (:census/status resp) (:census/headers resp))]
    (if (= :rows outcome)
      (or (:census/stream resp)
          (some-> ^String @(:census/body resp) (.getBytes "UTF-8") io/input-stream))
      (fail! resp outcome))))

(defn request-body
  "Fetches one data document and returns #:census{:outcome :rows :body <the JSON
   text> :uri <redacted>}, or the same shape with :no-rows and a nil body where
   the API answered 204. Throws for every other classification."
  [fetcher request]
  (let [resp    (fetch fetcher request)
        outcome (classify (:census/status resp) (:census/headers resp))]
    (case outcome
      :rows    #:census{:outcome :rows
                        :body    @(:census/body resp)
                        :uri     (:census/uri resp)}
      :no-rows #:census{:outcome :no-rows
                        :body    nil
                        :uri     (:census/uri resp)}
      (fail! resp outcome))))
