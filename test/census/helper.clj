(ns census.helper
  "Fixtures, stub fetchers and the live-test guard, shared by every test namespace."
  (:require [census.client :as client]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- fixture-resource
  ([name] (fixture-resource "api" name))
  ([dir name]
   (or (io/resource (str "census/" dir "/" name))
       (throw (ex-info (str "No fixture named " name " under census/" dir "/ on the test classpath")
                       {:fixture name :dir dir})))))

(defn fixture-string
  "Returns the text of one recorded document, under census/api/ by default and
   under census/<dir>/ where the two-argument arity names one: census/tiger/ is
   where the TIGERweb manifests and FeatureCollections are recorded."
  ([name] (fixture-string "api" name))
  ([dir name] (slurp (fixture-resource dir name))))

(defn fixture-json
  "Returns one recorded document parsed with string keys."
  ([name] (fixture-json "api" name))
  ([dir name] (json/read-str (fixture-string dir name))))

(defn fixture-stream
  "Returns an InputStream over one recorded API document. The caller closes it."
  [name]
  (io/input-stream (fixture-resource name)))

(defn live?
  "True only when CENSUS_LIVE_TESTS is set and a key is held. The only place a
   test reads an environment variable."
  []
  (boolean (and (System/getenv "CENSUS_LIVE_TESTS")
                (System/getenv "CENSUS_API_KEY"))))

(defn live-client
  "Returns a client against the real API, or nil when live? is false."
  []
  (when (live?) (client/client)))

(defn response
  "Returns a raw response map from {:status :headers :body :uri}. The body is a
   String, nil, or a zero-argument function, and becomes the delay a client's own
   responses carry. Header names are lower-cased and the URI is redacted, as the
   client does both."
  [{:keys [status headers body uri]}]
  (let [headers (reduce-kv (fn [m k v] (assoc m (str/lower-case (name k)) v))
                           {}
                           (or headers {}))]
    #:census{:status       status
             :headers      headers
             :content-type (client/content-type headers)
             :uri          (client/redact (or uri "https://api.census.gov/data/test"))
             :body         (delay (if (fn? body) (body) body))}))

(defn fetcher
  "Returns a Fetcher whose -fetch is (f request). The two-argument form merges
   base into the fetcher map, which is how a test supplies a :census/retry
   policy."
  ([f] (fetcher {} f))
  ([base f]
   (with-meta (into {} base)
     {`client/-fetch (fn [_ request] (f request))})))

(defn stub-fetcher
  "Returns a Fetcher dispatching on the request's :census/path, m mapping a path
   to a raw response map. An unmapped path throws."
  ([m] (stub-fetcher {} m))
  ([base m]
   (fetcher base
            (fn [request]
              (let [p (:census/path request)]
                (or (get m p)
                    (throw (ex-info (str "No stub response for path " p)
                                    {:census/path p :paths (vec (keys m))}))))))))
