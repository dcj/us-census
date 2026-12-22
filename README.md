<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# us-census

[![Clojars Project](https://img.shields.io/clojars/v/com.dcj/us-census.svg)](https://clojars.org/com.dcj/us-census)
[![md-docs](https://img.shields.io/badge/md--docs-included-green)](https://github.com/dcj/codox-md)
[![build-provenance](https://img.shields.io/badge/build--provenance-included-blue)](https://github.com/dcj/build-provenance)

Obtain US Census Bureau data from Clojure: the [Data API](https://www.census.gov/data/developers/data-sets.html) in full, the geography model the API publishes about itself, and the identifiers that join a row to a polygon somebody else owns.

A request names a level and its parents as data, and the geography is validated against that dataset's own `geography.json` before anything is sent:

```clojure
(require '[census.client :as client]
         '[census.data :as d])

(def api  (client/client))                          ; :key, else CENSUS_API_KEY
(def pl   #:census{:dataset "dec/pl"   :vintage 2020})
(def acs5 #:census{:dataset "acs/acs5" :vintage 2023})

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

Rows come back as plain Clojure data, with the API's own column names and the strings it sent. Nothing is coerced: a sentinel such as `-666666666` is a String like any other value, and `census.coerce/numeric` parses the columns you name and leaves the sentinels alone.

`census.data/reducible` is the primitive the others are built over, so a query wider than the API's 50-variable cap, or deeper than one request, is reduced a chunk at a time:

```clojure
(transduce (comp (census.coerce/numeric ["P1_001N"])
                 (map #(get % "P1_001N")))
           + 0
           (d/reducible api pl {:level :tract :within {:state "06"}
                                :variables ["P1_001N"]}))
```

`:moe true` reads each estimate's margin off the variable's own `attributes`, so no name is assembled by appending a letter. `:census/for`, `:census/in` and `:census/ucgid` pass through untouched for anything the geography model does not cover.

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

[doc/design.md](doc/design.md) is the specification, and [doc/sentinels.md](doc/sentinels.md) records the in-band non-values with the date they were observed.

## Requires

Java 21 or later, tested on 21 and 25.

A [Census API key](https://api.census.gov/data/key_signup.html) for data queries, supplied to `census.client/client` or read from `CENSUS_API_KEY`. Metadata and geography validation need none, so a request is refused locally before it is sent.

## License

Copyright © 2026 Clark Communications Corporation. MIT, see [LICENSE](LICENSE).
