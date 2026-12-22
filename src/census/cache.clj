(ns census.cache
  "The three-state metadata cache: in memory for the life of the client, on disk
   under an explicit path, or none."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import (java.io File)
           (java.nio.file Files StandardCopyOption)
           (java.security MessageDigest)))

(defn- persistent-spec?
  [spec]
  (or (string? spec) (instance? File spec)))

(defn cache
  "Returns the cache value for spec: nil for a per-process in-memory cache, a
   path String or java.io.File for a persistent cache rooted at that path, false
   for none. Refuses any other spec."
  [spec]
  (cond
    (nil? spec)              #:census{:kind :memory :store (atom {})}
    (false? spec)            #:census{:kind :none}
    (persistent-spec? spec)  #:census{:kind :persistent :dir (io/file spec) :store (atom {})}
    :else
    (throw (ex-info (str "A cache spec is nil, a path String or java.io.File, or false: got "
                         (pr-str spec))
                    #:census{:kind :cache :spec spec}))))

(defn- digest
  "The SHA-256 of the printed key, as lower-case hex."
  ^String [k]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes ^String (pr-str k) "UTF-8"))]
    (apply str (map #(format "%02x" %) bs))))

(defn- entry-file
  ^File [c k]
  (io/file (:census/dir c) (str (digest k) ".edn")))

(defn lookup
  "Returns the value cached under key, or nil. A key is a vector: [path modified],
   or [path] where no modified field is known."
  [c k]
  (case (:census/kind c)
    :memory     (get @(:census/store c) k)
    :persistent (let [f (entry-file c k)]
                  (when (.isFile f)
                    (edn/read-string (slurp f))))
    nil))

(defn lookup-session
  "Returns the value held under key for the life of the client, or nil. A document
   whose own `modified` field keys the rest is held this way under every spec but
   false, because a persistent copy of it would be the stale thing deciding
   whether the others are stale."
  [c k]
  (some-> (:census/store c) deref (get k)))

(defn store-session!
  "Holds value under key for the life of the client and returns value. Under
   `false` it holds nothing."
  [c k value]
  (when-let [store (:census/store c)]
    (swap! store assoc k value))
  value)

(defn store!
  "Caches value under key and returns value. Under a persistent cache the entry
   is written to a temporary file in the cache directory and moved into place.
   Writes to disk only under an explicit path."
  [c k value]
  (case (:census/kind c)
    :memory     (do (swap! (:census/store c) assoc k value) value)
    :persistent (let [^File dir (:census/dir c)
                      ^File f (entry-file c k)
                      ^File tmp (io/file dir (str (.getName f) ".tmp"))]
                  (.mkdirs dir)
                  (spit tmp (pr-str value))
                  (Files/move (.toPath tmp) (.toPath f)
                              (into-array StandardCopyOption
                                          [StandardCopyOption/REPLACE_EXISTING]))
                  value)
    value))
