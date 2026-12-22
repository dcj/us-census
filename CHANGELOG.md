<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# Changelog

Notable changes to [`com.dcj/us-census`](https://clojars.org/com.dcj/us-census). The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/); the project is pre-1.0, so a minor bump is the strongest compatibility signal available and is used for breaking changes.

## [Unreleased]

### Fixed

- **A fourth relationship file is ISO-8859-1.** `census.relationship`'s docstrings named three files under `rel/` as needing `:encoding`; probing the `ua_*_rel_10` family found `ua_cbsa_rel_10.txt` as well, which fails a UTF-8 decode on Puerto Rico and Colorado place names, so a caller on the UTF-8 default read mojibake and got no error. `ua_cousub_rel_10` is ASCII, so the family name predicts nothing (measured 2026-12-22). The reader itself is unchanged: `:encoding` already covered it, and now the docstrings and the fixtures do too.

## [0.7.0] - 2026-12-22

### Added

- **The group-addressing request kind.** A variable written `group(P1)` is one item of the get list whatever the group's width, and the group's own `groups/<GROUP>.json` is read before the request: those names are what tells an expanded column from a column the server added, which is what the chunks of a wide request are joined on. A request naming a group more than once is refused before anything is sent, which is what the API answers `error: Invalid syntax only one group is allowed in the 'get' parameter` for (measured 2026-12-22), and so is a group the dataset serves no document for.

### Fixed

- **A group beside enough variables to chunk the get list.** Every variable the group expanded to read as a column the server added, so the chunks disagreed about what they were joined on and the request failed rather than answering rows.

## [0.6.0] - 2026-12-22

### Added

- **`census.relationship`**, the files that tie a geography of one vintage to another and a non-nesting level to a parent at all. The reader reads each file's own shape: the delimiter comes from the first line, a byte order mark is stripped where there is one, a quoted field carrying a comma stays one field, column names can be supplied for a file whose data starts on line one, and `:encoding` is named for the files under `rel/` that are ISO-8859-1 while the host sends no charset (all measured 2026-12-22). `reducible` reads a line at a time, so a national file is never held.
- **The timeseries request kind.** A dataset carrying no vintage requires predicates declared in its own `variables.json`, read rather than assumed: `required` is the String `"true"` and `"default displayed"` is not required, `timeseries/eits/ftd` requires six predicates beside `time`, and every missing one is named in a single refusal where the API names one at a time. The components `time` accepts are the declaration's own: nine datasets accept a quarter as `2024-Q1` and none accepts a day (surveyed 2026-12-22).

### Fixed

- **A `:within` naming no level is refused.** On a timeseries request it reached no `in` predicate and the query answered for the whole nation, which is a wrong answer rather than a refused one.

## [0.5.0] - 2026-12-22

### Added

- **`census.geocoder`**, an address or a coordinate to the geographies containing it, which is how a caller holding a street address reaches a GEOID this library can key a row by. `benchmarks` and `vintages` come from the service: more than one benchmark reports `isDefault` (measured 2026-12-22), so there is no one default and the pair is named on every call. An address matching nothing is HTTP 200 with an empty `addressMatches` and a point outside every boundary is 200 with an empty `geographies`, so absence arrives as `:census/outcome :no-match` beside `census.data`'s `:no-rows`; a benchmark or vintage the service does not carry is a real 400 whose own sentence the refusal carries. No layer name is read or branched on, because the layer set differs between the two endpoints and moves with the vintage.
- **`census.dataset`**, rows as a tablecloth dataset, with tablecloth read from the consumer's own classpath and named in a `:dataset` test alias rather than in `:deps`. Columns arrive in the order the request asked for them, because a `fetch` response carries `:census/columns` and a row map carries no order; over rows or a reducible `{:columns [...]}` supplies it, and the columns it does not name follow in the response's own order. Nothing is coerced.

## [0.4.0] - 2026-12-22

### Added

- **`census.geometry`**, which knows where Census polygons live and not what a polygon is. A layer is addressed by the triple (service, group, layer name) and resolved from the server's own manifest, never by a pinned id: `Census Tracts` names four layers in `Tracts_Blocks` alone, and layers sharing a triple are scale bands carrying the same geometry for a query. `geojson` returns the FeatureCollection as text, `features` as Clojure data, `count-features` sizes a query before you ask for it, and `attach` joins your rows to the features on the GEOID both carry. No geometry dependency enters the closure, and the geometry a feature arrives with is the identical object it leaves with.
- A failed TIGERweb query answers **HTTP 200** with an `error` object in the body, and a successful one answers `application/geo+json`, so `census.geometry` classifies for itself over `census.client`'s transport and screens the body on the text path and the parsed path both. An error cannot reach a caller as a FeatureCollection.

### Changed

- **`clojure -T:build release` asks cljdoc for the documentation** and waits for it, through cljdoc's own build API, rather than leaving it to cljdoc's poll of Clojars. It never fails the build: the artifact is published before it runs. `clojure -T:build docs` triggers one on its own, for any published version.

## [0.3.0] - 2026-12-22

### Added

- **`census.interval`**, a period as an interval of whichever date library the caller holds: `as-util-interval` and `as-util-day` for [`com.dcj/util-time`](https://clojars.org/com.dcj/util-time), `as-tick-interval` and `as-tick-bounds` for tick. Both are read from the consumer's own classpath and named in neither `:deps`, so the published closure is unchanged; calling an adapter without its library refuses by naming the coordinate to add. This is what makes the vintage question answerable: whether a level's reference date falls inside the period the estimates describe is one of Allen's thirteen relations, and [doc/walkthrough.md](doc/walkthrough.md) works it through.

### Fixed

- **A `:within` that names the level itself says where the code goes.** It was refused with the ambiguity message naming every summary level that level's name carries, which explains the wrong problem and which passing `:census/sumlevel` does not solve. A specific code is now pointed at `:census/for` and a wildcard at dropping the key.

## [0.2.1] - 2026-12-22

### Added

- **[doc/walkthrough.md](doc/walkthrough.md)**, drilling from a vintage down to every tract in the nine Bay Area counties: the margin of error, the sentinels and their coercion, block groups, `geoinfo` area and density, the chunked reducible, and every `datafy` and `nav` target. Every value in it is what the API returned on 2026-12-22.
- **`geoinfo` needs no geometry code.** It is a dataset of its own at `<vintage>/geoinfo`, carried in the catalog for 2020 through 2025 (read 2026-12-21), so `#:census{:dataset "geoinfo" :vintage 2023}` answers `AREALAND`, `AREAWATR`, `INTPTLAT` and `INTPTLON` through `census.data/rows` today. A live test asserts it.
- **[doc/metadata-shapes.md](doc/metadata-shapes.md)**, the shapes of the Bureau's own metadata documents as observations with the date each was measured, since no OpenAPI or JSON Schema exists for any of them and that is why `census.schema` types each as an open map.

## [0.2.0] - 2026-12-21

### Added

- **`:chunk-by` splits a deep geography**, naming a parent level, and `census.data/reducible` then issues one request per chunk and hands each chunk's rows over as it arrives. A parent named as `"*"` is every one of them, which is how a statewide block group query is reached. Measured 2026-12-21 over 600,000 rows with a counting fold: 30 MB held and released per chunk, against 343 MB held for the whole fold without it.
- **The client's `:concurrency` bounds the chunk requests in flight**, at 4 by default, so it bounds the footprint with the parallelism: a fold holds as many geography chunks as the bound keeps requests in flight, and one at a bound of 1. Chunks reach the fold in the order they were enumerated whatever order their requests complete in. A step function that stops, and a chunk that throws, cancels what is still in flight, so `(take 1)` over a split query sends at most as many chunk requests as the bound.

### Fixed

- **`census.data/reducible` issues requests as it goes.** It executed the whole query and stitched it into a realized vector before reducing over it, so a fold held every row from its first step, which `doc/design.md` section 3 says it does not.

## [0.1.1] - 2026-12-21

### Fixed

- **The published pom names `clojars` alone.** `deps.edn` carried an `:mvn/repos` entry for a private repository that nothing in this project resolves from, and `tools.build` copies that key into the generated pom, so 0.1.0 shipped pointing consumers at it.

## [0.1.0] - 2026-12-21

### Added

- **`census.data`**: `reducible`, returning an `IReduceInit` and the primitive the others are built over; `fetch` for the single-request case; `rows` for a realized vector of row maps. `:census/columns` is ordered, because a predicate repeated in `get` duplicates its column. Rows are keyed by the API's own column names as Strings, with `keyword-keys` beside the default, which refuses a munge collision rather than dropping a column. A `GEOID` column derived from the component columns, from the `ucgid` column's GEOIDFQ under that addressing, and from nothing under a verbatim `:census/for`. `descriptive=true` surfaces as `:census/labels`. `datafy` and `nav` attached to each row as metadata, so a row stays a plain map and a caller who never navigates fetches nothing.
- **`census.geography`**: the level registry keyed on `geoLevelDisplay`, the request planner, and `parse-geoid` and `parse-geoidfq`. A level keyword carried by more than one summary level is decided by the parents the request supplies, and is an error naming every candidate only where they fit none or more than one: in `2023/acs/acs5` the name `county` is carried by summary levels 050, 313, 316, 322 and 324 (measured 2026-12-21).
- **`census.schema`**: the Malli layer, including the per-level `:within` schema compiled from that dataset's own `requires` and `wildcard` and cached beside the level. The request map is the one closed schema; every schema over a Bureau document is open, because an upstream addition must not become a failure.
- **`census.catalog`**: `data.json`, one dataset's entry, `vintages`, `latest`, `period` and `family`. Every lookup groups on the pair `(c_dataset, c_vintage)`, because `c_dataset` alone is not a key. `period` is derived from the product; the catalog's own `temporal` is not surfaced.
- **`census.variables`**: one variable, the whole `variables.json` read through a `Reader`, `groups.json`, one group, and value domains under `values.item`. `:moe true` reads the margin's name off the variable's own `attributes`.
- **`census.client`**: the one `HttpClient`, built with `Redirect/NEVER`; the key; the retry policy; and the five outcomes classified on status first and content type second. The body is read exactly once through a `delay`, and every URI that escapes carries `key=REDACTED`.
- **`census.coerce`**: sentinel-aware numeric coercion and estimate/margin pairing, both as transducers.
- **`census.cache`**: the three-state metadata cache. Documents are keyed on the catalog entry's `modified` field; the catalog documents that carry it are held for the life of the client and never written to disk.
- **[doc/design.md](doc/design.md), the specification this is built from**, with every claim about the live API re-measured on 2026-12-21 and the corrections recorded in it.
- **[doc/sentinels.md](doc/sentinels.md)**, the in-band non-values with the date each was observed.

[Unreleased]: https://github.com/dcj/us-census/compare/v0.7.0...HEAD
[0.7.0]: https://github.com/dcj/us-census/releases/tag/v0.7.0
[0.6.0]: https://github.com/dcj/us-census/releases/tag/v0.6.0
[0.5.0]: https://github.com/dcj/us-census/releases/tag/v0.5.0
[0.4.0]: https://github.com/dcj/us-census/releases/tag/v0.4.0
[0.3.0]: https://github.com/dcj/us-census/releases/tag/v0.3.0
[0.2.1]: https://github.com/dcj/us-census/releases/tag/v0.2.1
[0.2.0]: https://github.com/dcj/us-census/releases/tag/v0.2.0
[0.1.1]: https://github.com/dcj/us-census/releases/tag/v0.1.1
[0.1.0]: https://github.com/dcj/us-census/releases/tag/v0.1.0
