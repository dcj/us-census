<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# us-census

[![Clojars Project](https://img.shields.io/clojars/v/com.dcj/us-census.svg)](https://clojars.org/com.dcj/us-census)
[![md-docs](https://img.shields.io/badge/md--docs-included-green)](https://github.com/dcj/codox-md)
[![build-provenance](https://img.shields.io/badge/build--provenance-included-blue)](https://github.com/dcj/build-provenance)

Obtain US Census Bureau data from Clojure: the [Data API](https://www.census.gov/data/developers/data-sets.html) in full, the geography model the API publishes about itself, and the identifiers that join a row to a polygon somebody else owns.

Nothing here is implemented yet. [doc/design.md](doc/design.md) is the specification being built from, and the work is tracked as an epic in this repository's issue database.

## What it is for

A request names a level and its parents as data, and the geography is validated against that dataset's own `geography.json` before anything is sent:

```clojure
(require '[census.data :as d])

(def pl #:census{:dataset "dec/pl" :vintage 2020})

(d/rows pl {:level :tract :within {:state "06" :county "087"}
            :variables ["NAME" "P1_001N"]})
```

Rows come back as plain Clojure data, with the API's own column names and the strings it sent. `census.dataset` converts to a tablecloth dataset for a caller who has one, and `census.interval` converts a period to a `com.dcj.util/time` interval; neither library is a dependency.

## Requires

Java 11 or later, for `java.net.http.HttpClient`.

A [Census API key](https://api.census.gov/data/key_signup.html) for data queries, supplied to `census.client/client` or read from `CENSUS_API_KEY`. Metadata and geography validation need none.

## License

Copyright © 2026 Clark Communications Corporation. MIT, see [LICENSE](LICENSE).
