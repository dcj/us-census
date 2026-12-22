(ns census.relationship
  "The Census Bureau's relationship files: the URL of one, and its rows keyed by its own header.

  A relationship file ties a geography of one vintage to the same ground in
  another, and ties a level that nests inside nothing to a parent: a ZCTA is the
  case `census.geography` refuses locally and names these files for.

  These are static files on a file host rather than documents of the Data API, so
  they take no key and nothing here is cached. A file is addressed by the
  directory parts the host serves it under and read into rows keyed by its own
  header, with its own strings: nothing is coerced, as everywhere in this
  library."
  (:require [census.client :as client]
            [census.schema :as schema]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (clojure.lang IReduceInit)
           (java.io BufferedReader)))

;; ---------------------------------------------------------------------------
;; The client

(def files-root
  "The root the relationship files are served under. A separate host from the
  Data API, and it takes no key, so every request this namespace sends is
  unkeyed."
  "https://www2.census.gov/geo/docs/maps-data/data")

(defn client
  "Returns a fetcher for the relationship files: `census.client/client` with
  :base-uri at `files-root` and no key, so these requests travel the one Fetcher
  seam the rest of this library travels, with its retry policy, its redirect
  policy and its single body read. The client holds no key, whatever
  CENSUS_API_KEY or :key says.

  opts are `census.client/client`'s."
  ([] (client {}))
  ([opts]
   (client/client (assoc opts :key false :base-uri (:base-uri opts files-root)))))

(def ^:private default-fetcher
  "The client the shorter arities use, built once for the process on first use."
  (delay (client)))

;; ---------------------------------------------------------------------------
;; Addressing one file

(def ^:private PathPart
  [:and schema/NonEmptyString
   [:fn {:error/message "should be one path segment, carrying no /"}
    (fn [s] (not (str/includes? s "/")))]])

(def ^:private File
  "One relationship file, addressed by the parts of the path the host serves it
  under: :census/vintage is the relationship vintage's own directory name, as
  \"rel2020\"; :census/entity is the entity directory under it, as \"tract\",
  and is absent for a file the vintage directory carries itself; :census/file is
  the Bureau's own file name.

  Which vintages, entities and files the host carries is the host's to say: a
  path it does not carry answers 404 and arrives as :census/kind :not-found."
  [:map {:closed true}
   [:census/vintage PathPart]
   [:census/entity {:optional true} [:maybe PathPart]]
   [:census/file PathPart]])

(defn path
  "Returns the path one file sits at under `files-root`, as
  \"rel2020/tract/tab20_tract20_tract10_st06.txt\"."
  [file]
  (let [{:census/keys [vintage entity] nm :census/file}
        (schema/validate File file #:census{:kind :relationship})]
    (str/join "/" (remove nil? [vintage entity nm]))))

(defn uri
  "Returns the absolute URL of one file, for a caller who fetches it with
  something other than this namespace."
  [file]
  (str files-root "/" (path file)))

(defn file-name
  "Returns the name of one file of the per-state family: a base name with the
  state's own FIPS code behind it, as `file-name` of \"tab20_tract20_tract10\"
  and \"06\" gives \"tab20_tract20_tract10_st06.txt\", and nil for the state
  gives \"tab20_tract20_tract10_natl.txt\". Both of those sit under rel2020/tract
  (read 2026-12-22).

  Whether the host carries that file is the host's to say. A vintage-to-vintage
  file under rel2020/zcta520 is served nationally with no state file beside it,
  and `tab20_zcta520_county20_natl.txt` is one (read 2026-12-22)."
  ([base] (file-name base nil))
  ([base state]
   (str base (if state (str "_st" state) "_natl") ".txt")))

;; ---------------------------------------------------------------------------
;; One request

(def ^:private text-content-type
  "What a relationship file answers with. This host answers 200 with text/html
  for a directory index, and 200 with text/html for a refusal of its own:
  rel2020/ua/ answered 200 with a \"Request Rejected\" page (measured
  2026-12-22). So a 200 is a file only where the content type says text/plain."
  "text/plain")

(defn- refuse!
  "Throws one failed request, drained, carrying `census.client`'s own
  classification of the status."
  [resp]
  (let [{:census/keys [status uri headers] ct :census/content-type} resp
        kind (client/classify status headers)]
    (force (:census/body resp))
    (throw
     (if (= 200 status)
       (ex-info (str "The file host answered 200 with content type " ct " for " uri
                     ", which is not a relationship file.")
                #:census{:kind :unexpected :status status :content-type ct :uri uri})
       (ex-info (str "The file host answered " status " for " uri
                     (when (= :not-found kind) ", which is a path it does not carry"))
                #:census{:kind kind :status status :content-type ct :uri uri})))))

(defn- stream-of
  "Returns an InputStream over one file's body, which the caller closes. The
  status is read first and the content type second, as everywhere in this
  library. A fetcher that answers with a body and no stream, which is what a
  recorded fixture does, gets a stream over that body."
  [fetcher path]
  (let [resp (client/fetch fetcher #:census{:path path :query {} :keyed? false})
        {:census/keys [status] ct :census/content-type} resp]
    (if (and (= 200 status) (= text-content-type ct))
      (or (:census/stream resp)
          (some-> ^String @(:census/body resp) (.getBytes "UTF-8") io/input-stream))
      (refuse! resp))))

;; ---------------------------------------------------------------------------
;; The reader

(def ^:private bom
  "The UTF-8 byte order mark, read as text. The tab20 and acs families begin with
  it and the 2010-vintage files under rel/ do not (measured 2026-12-22). Left in
  place it becomes part of the first column's name, and every lookup keyed on
  that name misses."
  \uFEFF)

(defn- strip-bom
  [^String line]
  (if (and line (pos? (count line)) (= bom (.charAt line 0)))
    (subs line 1)
    line))

(def ^:private pipe \|)
(def ^:private comma \,)

(defn- delimiter-of
  "Returns the character a file delimits its fields with, read from its first
  line: a line carrying a pipe is pipe-delimited, and one carrying a comma and no
  pipe is comma-delimited. Both families are served under this root,
  rel2020/tract/tab20_tract20_tract10_st06.txt on the pipe and
  rel2020/2020_Census_Tract_to_2020_PUMA.txt on the comma (both measured
  2026-12-22), so it is read rather than assumed."
  [line uri]
  (cond
    (str/includes? line (str pipe))  pipe
    (str/includes? line (str comma)) comma
    :else
    (throw (ex-info (str "The first line of " uri " carries neither a pipe nor a comma, so the"
                         " delimiter cannot be read from it.")
                    #:census{:kind :relationship :uri uri :line line}))))

(defn- split-line
  "Returns one line's fields, splitting on delimiter and reading the double quote
  as the quoting the comma family uses: a quoted field carries the delimiter as
  text and a doubled quote inside one is a quote. rel/ua_county_rel_10.txt serves
  \"Abbeville, LA Urban Cluster\" as one field (measured 2026-12-22)."
  [^String line delimiter]
  (let [n (count line)
        d (char delimiter)]
    (loop [i       0
           sb      (StringBuilder.)
           fields  (transient [])
           quoted? false]
      (if (= i n)
        (persistent! (conj! fields (.toString sb)))
        (let [c (.charAt line i)]
          (cond
            (= c \")
            (if (and quoted? (< (inc i) n) (= \" (.charAt line (inc i))))
              (recur (+ i 2) (.append sb \") fields true)
              (recur (inc i) sb fields (not quoted?)))

            (and (= c d) (not quoted?))
            (recur (inc i) (StringBuilder.) (conj! fields (.toString sb)) false)

            :else
            (recur (inc i) (.append sb c) fields quoted?)))))))

(defn- string-keys
  "The row builder that keys a row by the file's own column names, as Strings."
  [columns]
  (fn [fields] (zipmap columns fields)))

(defn- refuse-ragged!
  [uri line-number fields columns]
  (throw (ex-info (str "Line " line-number " of " uri " carries " (count fields)
                       " fields against " (count columns) " column names, so the line and the"
                       " header disagree about this file.")
                  #:census{:kind    :relationship
                           :uri     uri
                           :line    line-number
                           :fields  fields
                           :columns columns})))

(def ^:private default-encoding
  "What these files are read as. The host sends `text/plain` with no charset
  parameter, so no response says which a file is, and several under `rel/` are
  ISO-8859-1 rather than UTF-8: of the `ua_*_rel_10` family, `ua_county_rel_10`,
  `ua_place_rel_10`, `ua_zcta_rel_10` and `ua_cbsa_rel_10` are ISO-8859-1 while
  `ua_cousub_rel_10` is ASCII (measured 2026-12-22). Java's decoder replaces rather than throws, so reading
  one of those as UTF-8 answers mojibake and no error: pass
  :encoding \"ISO-8859-1\" for them."
  "UTF-8")

(defn- read-rows
  "Reduces f over one file's rows, closing the body where the fold stops."
  [fetcher file {:keys [columns builder-fn encoding]} f init]
  (let [u (uri file)
        p (path file)]
    (with-open [^BufferedReader r (io/reader (stream-of fetcher p)
                                             :encoding (or encoding default-encoding))]
      (let [lines (line-seq r)
            head  (strip-bom (first lines))]
        (if (nil? head)
          init
          (let [delimiter (delimiter-of head u)
                cols      (vec (or columns (split-line head delimiter)))
                ;; A file whose columns the caller named carries data on its
                ;; first line, so that line is a row rather than a header.
                body      (if columns (cons head (rest lines)) (rest lines))
                first-line (if columns 1 2)
                build     ((or builder-fn string-keys) cols)]
            (reduce (fn [acc [n line]]
                      (let [fields (split-line line delimiter)]
                        (when (not= (count fields) (count cols))
                          (refuse-ragged! u n fields cols))
                        (f acc (build fields))))
                    init
                    ;; `sequence` and not `into`: the lines arrive as the body is
                    ;; read, and a vector of them would be the file held.
                    (sequence (comp (map-indexed (fn [i line] [(+ i first-line) line]))
                                    (remove (fn [[_ line]] (str/blank? line))))
                              body))))))))

;; ---------------------------------------------------------------------------
;; The reads

(defn reducible
  "Returns an `IReduceInit` over one file's rows as maps, which is the primitive
  `rows` and `geoid-pairs` are built on. Nothing is sent until it is reduced, and
  the body is read a line at a time off the stream the client holds, so a fold
  over a national file never holds the file. A fold that stops early closes the
  body where it stopped.

  A row is keyed by the file's own column names as Strings, with the byte order
  mark stripped from the first of them, and carries the file's own strings.
  A line carrying a different number of fields than the header has column names
  is refused, naming the line. An empty line is not a row.

  opts: :columns, the column names for a file whose data carries no header line
  of its own, under which the first line is a row; :builder-fn, a function from
  the column vector to a function from one line's fields to a row, which is
  `census.data`'s own :builder-fn contract, so `census.data/keyword-keys` builds
  rows here too; :encoding, UTF-8 by default, which the ISO-8859-1 files
  under rel/ need, since the host sends no charset and Java's decoder replaces a
  byte it cannot read rather than refusing it.

  The two-argument arity uses one process-wide client."
  ([file opts] (reducible @default-fetcher file opts))
  ([fetcher file opts]
   (reify IReduceInit
     (reduce [_ f init] (read-rows fetcher file opts f init)))))

(defn rows
  "Returns one file's rows as a realized vector of maps, each keyed by the file's
  own column names as Strings. It is `into []` over `reducible` and takes
  everything that call takes. A national file is the large case, and a fold over
  `reducible` is what reads one without holding its rows.

  The two-argument arity uses one process-wide client."
  ([file opts] (rows @default-fetcher file opts))
  ([fetcher file opts] (into [] (reducible fetcher file opts))))

(defn columns
  "Returns one file's own column names, in its own order, read from its header
  line with the byte order mark stripped.

  A file whose data carries no header line takes its names from the header file
  the Bureau serves beside it: rel/trfheader.txt is one such line, and `columns`
  of it gives the names the files under rel/trf_txt are read with under
  :columns (read 2026-12-22).

  The one-argument arity uses one process-wide client. :encoding is what
  `reducible` takes."
  ([file] (columns @default-fetcher file nil))
  ([fetcher file] (columns fetcher file nil))
  ([fetcher file {:keys [encoding]}]
   (let [u (uri file)]
     (with-open [^BufferedReader r (io/reader (stream-of fetcher (path file))
                                              :encoding (or encoding default-encoding))]
       (when-let [head (strip-bom (first (line-seq r)))]
         (split-line head (delimiter-of head u)))))))

;; ---------------------------------------------------------------------------
;; The join these files exist for

(def ^:private geoid-prefix "GEOID")

(defn- geoid-indices
  [columns]
  (into [] (keep-indexed (fn [i c] (when (str/starts-with? (str c) geoid-prefix) i))) columns))

(defn geoid-columns
  "Returns the column names beginning with GEOID, in the header's own order. The
  tab20 family names each for its entity and its vintage, as GEOID_TRACT_20 beside
  GEOID_TRACT_10 (read 2026-12-22)."
  [columns]
  (let [columns (vec columns)]
    (mapv columns (geoid-indices columns))))

(defn geoid-pairs
  "Returns one file's GEOID pairs as [left right] vectors in the file's own
  order, left taken from the first GEOID column of the header and right from the
  second. The GEOID is what joins to a `census.data` row and to a TIGERweb
  feature, so this is the convenience beside the rows: everything else a row
  carries comes from `rows`.

  A relationship holds both ways and on both sides: a 2020 tract reaches several
  2010 tracts and a 2010 tract reaches several 2020 tracts, so `group-by` over
  the pairs indexes one side by the other.

  Refuses a file whose header does not carry two GEOID columns, naming the
  columns it carries: rel2020/2020_Census_Tract_to_2020_PUMA.txt names its
  geography as STATEFP, COUNTYFP, TRACTCE and PUMA5CE, which are components
  rather than GEOIDs (read 2026-12-22), and `rows` is what reads it.

  Takes everything `reducible` takes. The two-argument arity uses one
  process-wide client."
  ([file opts] (geoid-pairs @default-fetcher file opts))
  ([fetcher file opts]
   (let [pair-builder
         (fn [cols]
           (let [idx (geoid-indices cols)]
             (when (not= 2 (count idx))
               (throw (ex-info (str "A GEOID pair comes from the two GEOID columns of a file's own"
                                    " header, and " (uri file) " carries "
                                    (if (seq idx)
                                      (str/join ", " (map pr-str (mapv (vec cols) idx)))
                                      "none")
                                    " among its columns "
                                    (str/join ", " (map pr-str cols)) ".")
                               #:census{:kind    :relationship
                                        :uri     (uri file)
                                        :columns (vec cols)
                                        :geoids  (mapv (vec cols) idx)})))
             (let [[l r] idx]
               (fn [fields] [(nth fields l) (nth fields r)]))))]
     (into [] (reducible fetcher file (assoc opts :builder-fn pair-builder))))))
