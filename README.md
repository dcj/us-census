<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# us-census

[![Clojars Project](https://img.shields.io/clojars/v/com.dcj/us-census.svg)](https://clojars.org/com.dcj/us-census)
[![cljdoc](https://cljdoc.org/badge/com.dcj/us-census)](https://cljdoc.org/d/com.dcj/us-census/CURRENT)
[![md-docs](https://img.shields.io/badge/md--docs-included-green)](https://github.com/dcj/codox-md)
[![build-provenance](https://img.shields.io/badge/build--provenance-included-blue)](https://github.com/dcj/build-provenance)

Obtain US Census Bureau data from Clojure: the [Data API](https://www.census.gov/data/developers/data-sets.html) in full, the geography model the API publishes about itself, and the identifiers that join a row to a polygon somebody else owns.

Requires Java 21 or later, and a [Census API key](https://api.census.gov/data/key_signup.html) for data queries.

## Install

`deps.edn`:

```clojure
{:deps {com.dcj/us-census {:mvn/version "0.7.0"}}}
```

## Usage

One client holds the key, the cache policy and the retry policy. The key comes from `:key`, else from `CENSUS_API_KEY`.

```clojure
(require '[census.client :as client]
         '[census.catalog :as cat]
         '[census.variables :as v]
         '[census.geography :as geo]
         '[census.data :as d])

(def api (client/client {:cache "/tmp/census"}))   ; unset is per-process, false is none
```

### Which dataset, and which vintage

A dataset is a path and a vintage in one value, so a vintage cannot be forgotten. Vintages come from the catalog and never from arithmetic: `acs/acs1` has no 2020 at all, and the latest of one product is not the latest of another.

```clojure
(cat/vintages api "acs/acs1")
;; => [2005 2006 ... 2019 2021 2022 2023 2024 2025]      ; no 2020

(cat/latest api "acs/acs5")   ;; => 2024
(cat/latest api "acs/acs1")   ;; => 2025

(def acs5 #:census{:dataset "acs/acs5" :vintage 2023})
(def pl   #:census{:dataset "dec/pl"   :vintage 2020})
```

A vintage is a label, not a period. An ACS five-year estimate labeled 2023 describes 2019 through 2023, and a decennial count is one day:

```clojure
(cat/period acs5)
;; => #:census{:kind :interval :from #object[LocalDate "2019-01-01"] :to #object[LocalDate "2023-12-31"]}

(cat/period pl)
;; => #:census{:kind :instant :at #object[LocalDate "2020-04-01"]}
```

### Which variable

Variables are grouped into tables. A group's description is what a table is about, and a variable's own definition carries its label, its concept and the attributes that name its margin of error.

```clojure
(map #(select-keys % ["name" "description"]) (v/groups api pl))
;; => ({"name" "P1" "description" "RACE"}
;;     {"name" "P2" "description" "HISPANIC OR LATINO, AND NOT HISPANIC OR LATINO BY RACE"} ...)

(v/variable api acs5 "B19013_001E")
;; => {"name" "B19013_001E"
;;     "label" "Estimate!!Median household income in the past 12 months (in 2023 inflation-adjusted dollars)"
;;     "concept" "Median Household Income in the Past 12 Months (in 2023 Inflation-Adjusted Dollars)"
;;     "predicateType" "int" "group" "B19013" "limit" 0
;;     "attributes" "B19013_001EA,B19013_001M,B19013_001MA"}

(v/moe-sibling api acs5 "B19013_001E")   ;; => "B19013_001M"
```

### Which geography

Each dataset publishes its own levels, with the parents each one requires and where a wildcard is allowed. The registry is keyed on the summary level.

```clojure
(select-keys (get (geo/levels api acs5) "140")
             [:census/name :census/requires :census/wildcard :census/reference-date])
;; => #:census{:name "tract" :requires ["state" "county"] :wildcard #{"county"}
;;             :reference-date #object[LocalDate "2023-01-01"]}
```

### The query

A request names a level and its parents as data. The geography is validated against that dataset's own `geography.json` before anything is sent.

```clojure
(d/rows api pl {:level :tract :within {:state "06" :county "087"}
                :variables ["NAME" "P1_001N"]})
;; => [{"NAME" "Census Tract 1001, Santa Cruz County, California"
;;      "P1_001N" "2294" "state" "06" "county" "087" "tract" "100100"
;;      "GEOID" "06087100100"} ...]

(d/rows api acs5 {:level :county :within {:state "06"}
                  :variables ["NAME" "B19013_001E"] :moe true})
;; => [{"NAME" "Alameda County, California" "B19013_001E" "126240"
;;      "B19013_001M" "1364" "state" "06" "county" "001" "GEOID" "06001"} ...]
```

Rows are plain Clojure data, keyed by the API's own column names, holding the strings it sent. Nothing is coerced: a sentinel such as `-666666666` is a String like any other value, and `census.coerce/numeric` parses the columns you name while leaving the sentinels as they arrived. `:moe true` reads each margin's name off the variable's own `attributes`.

Where one level name covers several summary levels, the parents in `:within` decide between them. Where they fit none or more than one, the refusal names every candidate with its chain:

```clojure
(d/rows api acs5 {:level :county
                  :within {:metropolitan-statistical-area-micropolitan-statistical-area "41940"}
                  :variables ["NAME"]})
;; The level :county names more than one summary level in this dataset: 050 requires
;; state; 313 requires metropolitan statistical area/micropolitan statistical area,
;; state (or part); ... Pass :census/sumlevel to choose one.
```

### What came back

`d/fetch` is the single request, and its map says what the rows describe:

```clojure
(d/fetch api acs5 {:level :county :within {:state "06"} :variables ["NAME" "B19013_001E"]})
;; => #:census{:outcome  :rows
;;             :columns  ["NAME" "B19013_001E" "state" "county" "GEOID"]
;;             :rows     [["Alameda County, California" "126240" "06" "001" "06001"] ...]
;;             :requests 1
;;             :period   #:census{:kind :interval :from ... :to ...}
;;             :level    #:census{:sumlevel "050" :name "county" :reference-date ...}
;;             :uri      "https://api.census.gov/data/2023/acs/acs5?get=...&key=REDACTED"}
```

A geography the vintage does not carry answers `:no-rows`, which is a value rather than an empty vector:

```clojure
(:census/outcome (d/fetch api pl {:census/for "tract:010100"
                                  :census/in  "state:06 county:075"
                                  :variables  ["NAME"]}))
;; => :no-rows
```

`d/rows` throws on that outcome, carrying the plan; `{:on-absent :nil}` returns `nil` instead. `:census/for`, `:census/in` and `:census/ucgid` pass through untouched, for anything the geography model does not cover.

### Wider or deeper than one request

`census.data/reducible` is the primitive the other two are built over. It returns an `IReduceInit`, so a result composes with `transduce` and `into` with no sequence in between, and a query past the API's 50-variable cap is split across requests and stitched back on the columns the server added:

```clojure
(require '[census.coerce :as coerce])

(transduce (comp (coerce/numeric ["P1_001N"])
                 (map #(get % "P1_001N")))
           + 0
           (d/reducible api pl {:level :tract :within {:state "06"}
                                :variables ["P1_001N"]}))
;; => 39538223
```

A variable written `group(P1)` addresses a whole group. It is one item of the get list whatever the group's width, and the group's own `groups/<GROUP>.json` is read before the request, because those names are what tells an expanded column from a column the server added when a get list wide enough to be chunked is stitched:

```clojure
(d/rows api pl {:level :county :within {:state "06"} :variables ["group(P1)"]})
;; => one row per county, keyed by the P1 table's own variable names
```

The API takes one group per get list, and a request naming a group more than once is refused before anything is sent.

`:chunk-by` names a parent level to split a deep query on, and the reducible then issues one request per chunk and hands each chunk's rows over as it arrives, in the order the chunks were enumerated, holding as many of them as the client's `:concurrency` keeps requests in flight. A parent named as `"*"` is every one of them, which is how a statewide block group query is reached:

```clojure
(d/rows api pl {:level :block-group :within {:state "10" :county "*" :tract "*"}
                :variables ["P1_001N"] :chunk-by :county})
;; => 706 rows, one request per county
```

A step function that stops reaching for rows stops the requests too, so `(take 1)` over a split query sends at most as many chunk requests as that bound, and one at a bound of 1. `fetch` is the single-request case and refuses `:chunk-by`.

Each row carries `datafy` and `nav` as metadata, so a component column navigates to its level entry, a variable column to its definition, and `GEOID` to its parsed components. A caller who never navigates fetches nothing extra.

### Area and a representative point

The Data API serves no geometry, but `geoinfo` serves land and water area and an interior point as ordinary columns, so these need no geometry library:

```clojure
(d/rows api #:census{:dataset "geoinfo" :vintage 2023}
        {:level :county :within {:state "06"}
         :variables ["NAME" "AREALAND" "AREAWATR" "INTPTLAT" "INTPTLON"]})
;; => [{"NAME" "San Francisco County, California"
;;      "AREALAND" "120951669" "AREAWATR" "479702222"
;;      "INTPTLAT" "37.7272391" "INTPTLON" "-123.0322294"
;;      "state" "06" "county" "075" "GEOID" "06075"} ...]
```

Areas are square meters. Joining those to a population estimate on `GEOID` gives density without a polygon.

### Polygons, without a geometry library

`census.geometry` resolves a TIGERweb layer by name and returns GeoJSON, as text for a reader that parses text or as Clojure data:

```clojure
(require '[census.geometry :as g])

(def tiger  (g/client))
(def tracts #:census{:service "Tracts_Blocks" :group "Census 2020" :layer "Census Tracts"})

(g/count-features tiger tracts {:within {:state "06" :county "087"}})
;; => 70

(g/geojson tiger tracts {:within {:state "06" :county "087"} :max-allowable-offset 0.001})
;; => "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"g..."
```

A layer is named, never numbered: `Census Tracts` is four layers in that one service, and layers sharing a name are scale bands carrying the same geometry for a query. `:max-allowable-offset` is the generalization the server applies, which is what keeps a county's tracts to tens of kilobytes.

`attach` joins your rows to those features on the GEOID both carry, and reads no coordinate:

```clojure
(def by-geoid (into {} (map (juxt #(get % "GEOID") #(get % "P1_001N")))
                    (d/rows api pl {:level :tract :within {:state "06" :county "087"}
                                    :variables ["NAME" "P1_001N"]})))

(-> (g/features tiger tracts {:within {:state "06" :county "087"}
                              :max-allowable-offset 0.001})
    (g/attach "P1_001N" by-geoid)
    (get "features") first (get "properties"))
;; => {"GEOID" "06087120901" "NAME" "Census Tract 1209.01" "P1_001N" "3450"}
```

No namespace here dereferences a feature's geometry, measures a coordinate or constructs one: the geometry a feature arrives with is the identical object it leaves with. Parsing to JTS and anything spatial belong to a separate artifact.

### A timeseries dataset

A timeseries dataset carries no vintage and requires predicates of its own, which the library reads from that dataset's `variables.json` rather than assuming:

```clojure
(def saipe #:census{:dataset "timeseries/poverty/saipe"})

(d/rows api saipe {:level :state :variables ["NAME" "SAEPOVALL_PT"]
                   :predicates {"time" "2022"}})
;; => [{"NAME" "Alabama" "SAEPOVALL_PT" "798469" "time" "2022" "state" "01" "GEOID" "01"} ...]
```

`time` comes back as a column. `{"time" "from 2020 to 2022"}` answers one row per period per geography. Which predicates a dataset requires varies: `timeseries/eits/ftd` requires six beside `time`, and a request missing any of them is refused with all of them named, where the API names one at a time. Which components `time` accepts varies too, so a dataset declaring only a year refuses `2022-Q1`, and the nine quarterly datasets take `2024-Q1`.

### The relationship files

These tie a geography of one vintage to another, and a non-nesting level such as a ZCTA to a parent at all:

```clojure
(require '[census.relationship :as rel])

(def files (rel/client))
(def ct    #:census{:vintage "rel2022" :file "acs22_cousub22_tract22_st09.txt"})

(rel/columns files ct)
;; => ["OID_COUSUB_22" "GEOID_COUSUB_22" "NAMELSAD_COUSUB_22" ... "GEOID_TRACT_22" ...]

(rel/geoid-pairs files ct nil)      ;; the two GEOID columns, as pairs
```

`rel/reducible` reads a line at a time, so a national file is never held. Almost nothing about these files is uniform: the delimiter is read from the first line, a byte order mark is stripped where there is one, quoting is honored, and three of them are ISO-8859-1 while the host sends no charset, so `{:encoding "ISO-8859-1"}` is how those are read.

### From an address or a point to GEOIDs

`census.geocoder` is the other direction: it turns an address or a coordinate into the geographies that contain it, and needs no key.

```clojure
(require '[census.geocoder :as gc])

(def geo (gc/client))
(def q   {:benchmark "Public_AR_Current" :vintage "Census2020_Current"})

(-> (gc/address geo "1600 Pennsylvania Ave NW, Washington, DC 20500" q)
    :census/matches first gc/geoids)
;; => {"States" ["11"] "Counties" ["11001"] "Census Tracts" ["11001980000"] ...}

(gc/geoids (gc/point geo {:x -122.0077889 :y 37.0123466} q))
;; => {"States" ["06"] "Counties" ["06087"] "Census Tracts" ["06087121200"] ...}
```

Those GEOIDs are what `census.data` keys a row by and what `census.geometry` keys a feature by, so an address reaches an estimate in two calls.

A benchmark pins the address ranges and a vintage the geographies, and both come from the service: `(gc/benchmarks geo)` and `(gc/vintages geo "Public_AR_Current")`. More than one benchmark reports `isDefault`, so neither this library nor you should treat the default as one thing.

An address the geocoder matches to nothing is not an error:

```clojure
(gc/address geo "99999 Nowhere Rd, Nowhere, ZZ" q)
;; => #:census{:outcome :no-match :matches [] ...}
```

### Rows as a dataset

```clojure
(require '[census.dataset :as ds])

(ds/as-dataset (d/fetch api acs5 {:level :county :within {:state "06"}
                                  :variables ["NAME" "B19013_001E"] :moe true}))
;; _unnamed [58 6]:
;; |                       NAME | B19013_001E | B19013_001M |
;; |----------------------------|-------------|-------------|
;; | Alameda County, California |      126240 |        1364 |
```

Columns arrive in the order the request asked for them, because a `fetch` response carries that order and a row map does not. tablecloth is read from your own classpath and is in none of this library's dependencies; `as-dataset` without it refuses by naming the coordinate to add.

### Asking whether a boundary vintage fits the data

A period is a pair of `java.time.LocalDate`s, so the question of whether a level's reference date falls inside the period the data describes is an Allen relation that a library you already hold can answer. `census.interval` hands both sides over, reading that library from your own classpath and depending on neither:

```clojure
(require '[census.interval :as ci]
         '[util.time.interval :as ti])     ;; com.dcj/util-time, yours not ours

(let [r (d/fetch api acs5 {:level :tract :within {:state "06" :county "075"}
                           :variables ["NAME"]})]
  (ti/relation (ci/as-util-day (:census/reference-date (:census/level r)))
               (ci/as-util-interval (:census/period r))))
;; => :during
```

`as-tick-interval` and `as-tick-bounds` are the same thing for tick. Neither library is in this one's dependencies, and calling an adapter without its library refuses by naming the coordinate to add.

## What is in it

| namespace | holds |
|---|---|
| `census.client` | the `HttpClient`, the key, the cache policy, the retry policy |
| `census.data` | `reducible`, `fetch`, `rows`, chunking and stitching, the row builders |
| `census.geography` | the level registry, the request planner, `parse-geoid`, `parse-geoidfq` |
| `census.catalog` | `data.json`, one dataset's entry, `vintages`, `latest`, `period` |
| `census.variables` | `variables.json`, one variable, `groups.json`, one group, value domains |
| `census.schema` | the Malli schemas, including the per-level `:within` schema built from `geography.json` |
| `census.coerce` | sentinel-aware coercion and estimate/margin pairing, as transducers |
| `census.cache` | the three-state metadata cache |
| `census.interval` | a period as a `com.dcj/util-time` or tick interval, read from your own classpath |
| `census.geometry` | TIGERweb service and layer resolution, GeoJSON as text or data, and the GEOID join |
| `census.geocoder` | an address or a point to GEOIDs, with `benchmarks` and `vintages` |
| `census.dataset` | rows as a tablecloth dataset, read from your own classpath |
| `census.relationship` | the relationship files, their URLs and a reader that reads each file's own shape |

[doc/walkthrough.md](doc/walkthrough.md) drills from a vintage down to every tract in the nine Bay Area counties, through the sentinels, `geoinfo`, the chunked reducible and `datafy`/`nav`, with every value as the API returned it.

[doc/design.md](doc/design.md) is the specification. [doc/sentinels.md](doc/sentinels.md) records the in-band non-values and [doc/metadata-shapes.md](doc/metadata-shapes.md) the shapes of the Bureau's own metadata documents, both with the date each was observed.

Metadata and geography validation need no key, so the whole discovery surface above works before a credential exists, and a data query with no key is refused locally.

## License

Copyright © 2026 Clark Communications Corporation. MIT, see [LICENSE](LICENSE).
