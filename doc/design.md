# com.dcj/us-census, a design

A specification for a general-purpose Clojure library for obtaining US Census data, written 2026-12-21. Every figure and every claim about the API carries the date it was measured, because none of these documents has a published schema and all of them change.

Nothing here is implemented yet. The work is tracked as an epic in this repository's issue database.

A Clojure library for obtaining US Census Bureau data: the Data API in full, the geography model the API publishes about itself, and the identifiers that join a row to a polygon somebody else owns.

## 1. Artifact, repository, paths

| what | value |
|---|---|
| artifact | `com.dcj/us-census` |
| GitHub | `github.com/dcj/us-census` |
| working copy | `~/projects/dcj-clj/repo/us-census` |
| shadow repo | `~/projects/dcj-clj/shadow-repo/us-census` |
| namespace root | `census` |

`us-census` names the subject, and leaves room for TIGERweb and the geocoder, which an API-shaped name would not. The group id says whose it is and `deps.edn` says what language it is. The namespace root drops the qualifier as clj-shacl's does. Clojars returns zero hits for `census`, queried 2026-12-21.

## 2. Namespaces

| namespace | holds | release |
|---|---|---|
| `census.client` | the one `HttpClient`, the key, the cache policy, the retry policy, the concurrency bound | 0.1.0 |
| `census.geography` | the level registry keyed on `geoLevelDisplay`, `levels`, `resolve-level`, `plan`, `parse-geoid`, `parse-geoidfq` | 0.1.0 |
| `census.schema` | the Malli schemas: the request contract, the metadata shapes as open schemas, the per-level `:within` schema compiled from `geography.json`, and the period as an interval or an instant | 0.1.0 |
| `census.data` | `fetch`, `rows`, `reducible`, chunking and stitching, the row builders | 0.1.0 |
| `census.catalog` | `data.json`, one dataset's entry, `vintages`, `latest`, `period` | 0.1.0 |
| `census.variables` | `variables.json`, one variable, `groups.json`, one group, value domains under `values.item` | 0.1.0 |
| `census.cache` | the three-state metadata cache | 0.1.0 |
| `census.coerce` | sentinel-aware coercion and estimate/MOE pairing, as transducers | 0.1.0 |
| `census.geometry` | TIGERweb service and layer resolution, GeoJSON, and a GEOID attach that reads no coordinate | 0.4.0 |
| `census.geocoder` | address and point to GEOIDs; `benchmarks`, `vintages` | 0.5.0 |
| `census.dataset` | the tablecloth adapter, resolved from the consumer's own classpath | 0.5.0 |
| `census.interval` | the `com.dcj/util-time` and tick adapters, resolved the same way | 0.3.0 |
| `census.relationship` | relationship-file URLs and the delimited reader | 0.6.0 |

All `.clj`. ClojureScript shares none of the four load-bearing pieces (`java.net.http`, a JVM JSON parser, the `java.net.URI` constructor, `GZIPInputStream`), and the central function would return a value on the JVM and a promise in a browser, which is two libraries in one file.

`census.dataset` and `census.interval` are the only namespaces permitted to fail to load, and nothing else requires them.

## 3. Return values

A data response is an array of arrays of JSON strings with its column names in row zero, and the column names are not a set: a predicate repeated in `get` duplicates its column, verified 2026-12-21 against `2023/acs/acs5` with `&B19013_001E=150000:300000`, whose header came back `["NAME","B19013_001E","B19013_001E","state","county"]`. Everything else follows from refusing to lose that.

**The primitive.** `census.data/fetch` returns a map and never throws for an outcome the API considers normal.

```clojure
#:census{:outcome   :rows            ; or :no-rows
         :columns   ["NAME" "P1_001N" "state" "county" "tract"]
         :rows      [["Census Tract 1001, Santa Cruz County, California" "2294" "06" "087" "100100"] ...]
         :labels    nil              ; the descriptive=true label row, when asked for
         :requests  1
         :uri       "https://api.census.gov/data/2020/dec/pl?get=...&key=REDACTED"
         :level     #:census{:sumlevel "140" :name "tract" :reference-date "2020-01-01"}
         :vintage   2020            ; what `latest` resolved to, if it was used
         :period    #:census{:kind :instant :at #local-date "2020-04-01"}}
```

`:columns` is an ordered vector. `:rows` are vectors of exactly what the API sent: strings, and `nil` where the API sent a JSON `null`, which `get=group(B01003)` does in the empty annotation column (verified 2026-12-21). The `:uri` carries `key=REDACTED`, because it travels into logs and into `ex-data`.

**`:no-rows` is a value, not an empty vector and not an exception.** HTTP 204 with a zero-length body and `content-type: application/json;charset=utf-8` is what a geography absent from the requested vintage returns, and what a nonexistent code returns: both `for=tract:010100&in=state:06 county:075` and `for=county:999&in=state:06` against `2020/dec/pl` returned 204 with size 0 (measured 2026-12-21). The API conflates "wrong vintage" with "genuinely zero rows" and so does this library, in one named outcome a caller can branch on. The empty body never reaches the JSON reader, because the status is read first, always.

**The convenience.** `census.data/rows` returns a realized vector of maps and throws on `:no-rows`, carrying the plan in `ex-data`. Throwing is the right default because the caller who reached for the sugar has already decided absence is a bug, and a cross-vintage workflow hits 204 routinely. `{:on-absent :nil}` returns `nil` instead.

**Keys are the API's own column names, as strings, by default.** `{"NAME" "Solano County, California", "B19013_001E" "99994", "B19013_001M" "2122", "state" "06", "county" "095"}`. Two reasons, and the second is decisive: a keywordizing default silently collapses the duplicated column above, and `clojure.core/keyword` accepts `"county (or part)"` and `"block group"` and produces a keyword the reader cannot read back. Key naming is a `:builder-fn` option rather than a decision baked into the return, following `next.jdbc`, and `census.data/keyword-keys` ships beside the default: it munges spaces and parentheses to hyphens, and throws on a collision in the munged set rather than dropping a column.

**Transducers are the shape of every transformation this library offers.** `census.coerce/numeric`, `census.coerce/moe-pairs` and the row builders are transducers rather than functions over a collection, so the same step works against `reducible` without realizing, against a vector from `rows`, and inside a caller's own `comp` with steps the library never saw. Nothing in the library consumes a collection it was handed in order to return another one.

**Nothing is coerced.** `"270861"` stays a string and so does `"-666666666"`. Sentinels are in band and typed as strings: seven `-666666666` and seven `-222222222` values came back from `B19013_001E,B19013_001M` over San Francisco tracts on `2023/acs/acs5` (measured 2026-12-21), and `group(B01003)` for Santa Cruz County returned `"-555555555"` for the margin and `"*****"` for its annotation. A value column can carry a non-value, and parsing it as a long gives a median income no caller asked for. `census.coerce/numeric` takes an explicit sentinel set; the set lives in `doc/sentinels.md` with its date.

**No suffix convention.** `B19013_001E` and `B19013_001M` arrive as sibling keys under the names the caller asked for. `{:moe true}` expands a request by reading the `M` sibling off the variable's own `attributes` field, which `2023/acs/acs5/variables/B19013_001E.json` serves as the comma-joined string `"B19013_001EA,B19013_001M,B19013_001MA"`, at 351 bytes against 10,457,748 bytes for that vintage's whole `variables.json` (both re-measured 2026-12-21). A library that appends a letter owns a convention, needs a hard-coded exception list for the variables with no margin, and rejects a caller who passes a complete variable ID. One that reads the sibling off the metadata owns nothing.

**`census.data/reducible` returns an `IReduceInit`, and it is the primitive the others are built from.** `rows` realizes it into a vector; `fetch` is the single-request case. Building the eager path first and adding the lazy one later gets the dependency backwards, because the eager path then owns the chunking and the lazy one has to grow a second copy of it.

A reducible is the right primitive because a real request is already several: the 50-variable cap splits a wide query, and `:chunk-by` splits a deep one. `reduce` over a source that issues requests as it goes composes with `transduce` and `into` and supports a fold that never holds the rows at all. Verified 2026-12-21 against an `IReduceInit` over three rows: `transduce`, `into` with an xform, and a counting fold all behave.

**Splitting a deep geography is the caller's to ask for, and `:chunk-by` names the parent to split on.** The API answers a statewide tract query in one request, and a library that turned it into fifty-eight would be slower at the thing the caller asked for; nothing in the API says in advance which queries are too big. So the split is a request key rather than a policy, and the unit it streams is the geography chunk. A parent named as `"*"` is every one of them and splits; a parent pinned to a code is one chunk.

```clojure
;; every tract in the state, coerced and summed, holding one county at a time
(transduce (comp (census.coerce/numeric ["P1_001N"])
                 (map #(get % "P1_001N")))
           (completing +) 0
           (d/reducible pl {:level :tract :within {:state "06"}
                            :variables ["P1_001N"] :chunk-by :county}))
```

Measured 2026-12-21 over 600,000 rows with a counting fold: 30 MB held and released per chunk under `:chunk-by`, against 343 MB held for the whole fold without it, already at the first row, at a concurrency bound of 1. A bound of N holds N of those chunks, because a chunk in flight is a chunk held. Early termination reaches the requests: `(take 1)` over California tracts split by county sends as many county requests as the bound, and one at a bound of 1. The variable chunks of one geography chunk are still fetched and stitched before that chunk's rows are emitted, because a straddling `get` list carries the same geographies in both chunks.

**Chunking joins on the columns the server added.** The cap is 50 variables and `for` and `in` do not count against it, so the chunk size is 50 flat. Each chunk is stitched to the next on the columns present in that chunk's header and absent from that chunk's `get` list, which is the only way to identify them and which is also correct under `ucgid`, where the single added column is `ucgid` and there are no components at all. A positional recombination is censusapi #82, where `B01001H_007E` came back as 141 against a true 15: a wrong number, not a crash. The test asserts a straddling list against single-chunk fetches of the same variables rather than pinning a literal.

### Protocols, through metadata, and only two of them

`datafy` and `nav`, attached to each row as metadata rather than implemented on a type. `clojure.core.protocols/Datafiable` and `Navigable` both carry `:extend-via-metadata true`, so a plain map can answer them and stay a plain map. Verified 2026-12-21: a map carrying `` `clojure.core.protocols/nav `` in its metadata satisfies `Navigable`, dispatches through `clojure.datafy/nav`, and is still `map?`. `extends?` against its class is false, which is the documented behavior and not a problem, because nothing here asks that question.

What a row navigates to is the thing the caller would otherwise go and look up by hand:

| from | to |
|---|---|
| a geography component column, `"county"` | that level's entry in the dataset's `geography.json` |
| a variable column, `"B19013_001E"` | that variable's definition, the 208-byte fetch |
| the `GEOID` column | the parsed components, and in 0.4.0 the TIGERweb feature |
| the response map | its catalog entry, its level, its request plan |

This is what makes a result explorable in Portal, REBL or Morse without the library knowing those exist, and it costs a caller who never calls `datafy` exactly nothing.

**On rows, not on the row vector.** Metadata on a map survives `assoc`, `dissoc`, `select-keys` and `update`, and survives being carried as an element through `into`, `mapv` and `filter`. Metadata on the enclosing vector does not: `mapv`, `filterv` and `into` all drop it, though `conj` keeps it. Both measured 2026-12-21. So per-row navigation is durable and a `:census/columns` key hidden in the vector's metadata would not be, which is why the response map carries `:census/columns` as a value instead.

**The library defines one protocol of its own, and it is not about the data.** The fetcher is a seam: a test, a fixture or a cache stands in for the network. `:extend-via-metadata true` on it means a plain map can be a fetcher, so a test needs no `deftype` and no `reify`, and the production client remains a map carrying its `HttpClient`.

No protocol over rows, responses or geographies. Those are data, and the reason the return value is data is that a consumer can do anything to it without asking permission. A protocol there would take that back.

## 4. Geography

A request names a level and its parents, as data:

```clojure
(require '[census.data :as d])
(def pl   #:census{:dataset "dec/pl"   :vintage 2020})
(def acs5 #:census{:dataset "acs/acs5" :vintage 2023})

(d/rows pl {:level :tract :within {:state "06" :county "087"}
            :variables ["NAME" "P1_001N"]})

(d/rows acs5 {:level :county :within {:state "06"}
              :variables ["NAME" "B19013_001E"] :moe true})
```

A dataset is a path plus a vintage in one value, so a vintage cannot be forgotten, and `census.catalog/latest` fills the second from `data.json`'s `c_vintage` for that exact path. Never by arithmetic: `acs/acs5` runs through 2024 and `acs/acs1` through 2025 in the same catalog (measured 2026-12-21). Timeseries datasets carry no `:census/vintage`.

**The registry is keyed on `geoLevelDisplay`, the summary level, with `requires` as the disambiguator.** `name` is not a key: `2020/dec/pl` serves 96 fips entries over 49 distinct names and `2023/acs/acs5` serves 65 over 43 (parsed 2026-12-21). `geoLevelId` does not exist in any dataset probed, so there is no fallback key. A level keyword that resolves to more than one summary level is decided by the parents the request itself supplies: a candidate fits when its own `requires` and `wildcard` accept that `:within`, which is what makes `requires` the disambiguator this paragraph names. In `2023/acs/acs5` the name `county` is carried by summary levels 050, 313, 316, 322 and 324, and `{:level :county :within {:state "06"}}` fits only 050, because the other four are rooted in a CBSA (verified 2026-12-21). Where the parents fit none of the candidates or more than one, it is an error naming every candidate with its chain, and the caller answers with `{:census/sumlevel "155"}`. Nothing in the API says the shortest `requires` chain is canonical, so no candidate is preferred on its length.

**Validation is a pure function of a document the API serves, and it runs by default.** `geography.json` for `2023/acs/acs5` is 14,160 bytes plain and 1,056 gzipped (measured 2026-12-21), and its `requires`, `wildcard` and `optionalWithWCFor` reproduce the API's refusals exactly, verified against the live API on 2026-12-21:

| request | API | derivable from |
|---|---|---|
| `for=tract:*&in=state:*` | 400 `error: wildcard not allowed for 'state' in geography hierarchy` | `state` absent from tract's `wildcard` |
| `for=tract:*&in=state:06` | 200 | `optionalWithWCFor` is `county` and the `for` value is `*` |
| `for=block group:*&in=state:06` | 400 `error: unknown/unsupported geography hierarchy` | `county` required and not `optionalWithWCFor` |
| `for=block group:*&in=state:06 county:* tract:*` | 200 | both parents in `wildcard` |

Validation defaults on, against cognitect aws's precedent of making it a switch, for one reason: `error: unknown/unsupported geography hierarchy` is one English sentence covering an unknown level name, a valid level with an unsupported chain, and an ambiguous chain, and the Bureau can reword it. `{:validate false}` turns it off, and the escape hatch for anything the model does not cover is to pass `:census/for` and `:census/in` as verbatim strings, or `:census/ucgid`, which the planner leaves untouched.

**Non-nesting levels are refused rather than forwarded.** ZCTA 860 and CBSA 310 in `2023/acs/acs5` carry neither `requires` nor `wildcard` (parsed 2026-12-21), so a request for one inside a parent is answered locally with the instruction that it must be requested nationally and tied to a parent through a relationship file.

**GEOID is parsed and never built.** The API accepts decomposed components and never a GEOID, and returns both the components and `GEO_ID` when asked, so construction is never on the request path. Parsing is needed because TIGERweb, the Gazetteer, the geocoder and the relationship files all key on GEOID. `census.geography/parse-geoidfq` keeps the prefix, because the two-character geographic variant is the only field that says which boundary set a congressional district, state legislative district, CBSA, CSA, urban area, PUMA or ZCTA row belongs to, and it is not a function of summary level plus GEOID.

`fetch` adds a `GEOID` column derived from the component columns in `requires` order, and under `ucgid` addressing derives it from the `ucgid` column's GEOIDFQ instead. Under a caller-supplied verbatim `:census/for` it adds nothing.

## 5. Time

Five different things are called a date here, and conflating them is the signature error of census work. The library names each separately and derives none of them from another.

| what | where it lives | who sets it |
|---|---|---|
| dataset vintage | `:census/vintage` on the dataset value | the caller, explicitly |
| geography reference date | `referenceDate` per level in the registry | the dataset, read from `geography.json` |
| the period an estimate describes | derived from the product, not from the API | the library, and it says so |
| a timeseries instant or range | the `time` predicate | the caller, per query |
| boundary vintage for geometry | the TIGERweb service name | the caller, named separately |

**A vintage is a label, not a period, and the catalog's own `temporal` field gets this wrong.** `2023/acs/acs5` carries `temporal` as `[{"@type": "PeriodOfTime", "description": "2023/2023"}]`, and a 5-year estimate labeled 2023 describes 2019 through 2023. It is also absent before the 2020 vintage, and only 888 of the catalog's 1,808 entries carry the field at all (all measured 2026-12-21). So `temporal` is not surfaced. `census.catalog/period` derives it from the product instead, because that rule is arithmetic and stable, and its docstring says it is derived and names the rule.

That distinction is the one that bites hardest in practice. A caller asking for median income "in 2023" from `acs/acs5` is asking for a five-year average that includes 2019, and nothing in a bare response says so. `:census/period` rides in the response map beside `:census/level` for that reason.

**A period is an interval or an instant, and which one is part of the value.** A decennial count is a point: everybody where they lived on April 1, 2020. An ACS five-year estimate is an average over sixty months. Those are different kinds of measurement, not different lengths of the same one, and a caller joining them needs to know which they hold. A pair of years cannot say it, so the kind is in the value:

```clojure
;; 2023/acs/acs5
#:census{:kind :interval :from #local-date "2019-01-01" :to #local-date "2023-12-31"}

;; 2020/dec/pl
#:census{:kind :instant :at #local-date "2020-04-01"}
```

**Endpoints are `java.time.LocalDate`, and the library adds no date dependency.** `LocalDate` is in the JDK, it is comparable, and a consumer who wants tick converts with `tick.core/date`. Imposing a time library on a census client is the same mistake as imposing a dataframe, and for the same reason: the conversion out is one call and the conversion back is not.

`com.dcj/util-time` has a better interval than a pair: `util.time.interval.Interval` reports which kind of bound it was, which is the property that matters here. It is on Clojars at 2.4.0, published under `com.dcj/util-time` rather than the `com.dcj.util/time` an earlier reading of this document gave (checked 2026-12-22), so a consumer needs no credentials to hold it.

It is still not what the core returns, for the same reason tablecloth is not the return type. This artifact is for strangers: `java.time.LocalDate` is a type every Clojure and Java consumer already has, and a defrecord from a library they have not heard of is a thing they must adopt to read a date. Depending on it would also gate this artifact's Clojars release on that one arriving there first, which is the sequencing argument that put geometry in a second artifact.

So `census.interval` converts a period to whichever interval the caller holds, resolved from the consumer's own classpath exactly as `census.dataset` resolves tablecloth: `as-util-interval` and `as-util-day` for `com.dcj/util-time`, `as-tick-interval` and `as-tick-bounds` for tick. A caller already in this family gets the family's type in one call, a caller who reaches for tick gets tick, and a stranger meets neither. Both appear in the `:test` alias and in neither `:deps`.

The two differ in how they render the same extent, which the docstrings say: `util.time.interval/closed-date` keeps a period closed at both ends, and tick puts the end at the following midnight, so 2019-01-01 through 2023-12-31 arrives as `2019-01-01T00:00` to `2024-01-01T00:00` and covers the same days (measured 2026-12-22).

**The vintage question is an Allen relation, and the representation is chosen so a caller can ask it directly.** Whether a boundary vintage is sound for a dataset is not a yes or no: a reference date `during` the period the data describes is a different situation from one that `precedes` it, and both differ from two periods that `overlap`. That is the vocabulary, and `tick.alpha.interval` implements the thirteen relations with `new-interval` taking `LocalDate` endpoints, which is exactly what a period carries.

```clojure
(require '[tick.alpha.interval :as ti])

(let [{:census/keys [from to]} (:census/period response)
      boundary (:census/reference-date (:census/level response))]
  (ti/contains? (ti/new-interval from to) (ti/bounds boundary)))
```

The library implements none of this and depends on neither tick nor `util.time`. It makes the comparison possible by handing over both sides as values those libraries already accept, and says in the docstring that the relation is the question, because a caller who does not know to ask it is the one who joins 2023 estimates to 2010 boundaries without noticing.

Interval bounds are closed at both ends and said so in the schema, rather than left to a convention. The same `definitions` namespace is where that lesson is written down: a `tstzrange` does not canonicalize, so one column holds both closed and half-open values, and an interval that is faithful sometimes and silently half-open otherwise is the failure the whole namespace exists to stop.

**A vintage is chosen from the catalog, never by arithmetic.** `acs/acs5` runs 2009 through 2024 and `acs/acs1` runs 2005 through 2025 with **no 2020 at all**, and `dec/pl` exists only for 2000, 2010 and 2020 (measured 2026-12-21). So last year is not a vintage, the latest of one product is not the latest of another, and a gap is real rather than an oversight. `census.catalog/vintages` returns what exists for an exact path and `latest` takes the maximum of those.

**`latest` resolves once and reports what it resolved to.** A query that says "latest" is not reproducible by construction, so the response carries the vintage it actually used, and the docstring tells a caller to pin it once they have an answer they intend to keep. Nothing in the library treats an unpinned vintage as an error, because exploration is a legitimate use.

**`c_dataset` is not a key; `(c_dataset, c_vintage)` is.** The catalog holds one entry per pair, so taking the first match for `["acs" "acs5"]` returns the 2009 entry and not the newest (measured 2026-12-21). Every catalog lookup groups before it picks.

**The geography reference date is read, not assumed.** `2020/dec/pl` reports `2020-01-01` for county, tract and block group, and `2023/acs/acs5` reports `2023-01-01` for the same levels, so the registry carries the date the dataset itself claims rather than one inferred from the vintage. It is a `LocalDate` like the period's endpoints, so the comparison a caller actually makes, whether a boundary's reference date falls inside the period the data describes, is `(.isBefore ...)` on values they already hold rather than a parse they have to write. The answer is theirs to make: the library reports both and refuses nothing on their account.

**A timeseries dataset has no vintage.** It carries no `c_vintage`, and its `time` is a required predicate declared in its own `variables.json` with a `datetime` sub-map saying which components it accepts. A timeseries request is a different request kind for that reason, validated from that declaration rather than from a hardcoded `time` key, and it is 0.6.0 work.

## 6. The key

`(census.client/client)` takes `:key`, else reads `CENSUS_API_KEY`, else holds none. Nothing is ever written to a dotfile on the user's behalf.

Metadata needs no key: `data.json`, `geography.json`, `variables.json`, `groups.json` and `examples.json` all answer 200 unkeyed, so the whole validation and discovery surface works, and tests, before a credential exists. The key check lives at the data call and nowhere earlier.

A data query without a key is a 302 to `missing_key.html` carrying `x-datawebapi-keyerror: 1` and an empty body; an unregistered key is a 302 to `invalid_key.html` with the same header (both observed 2026-12-21). **The client is built with `HttpClient$Redirect/NEVER` and a test asserts it.** Under `NORMAL` the same request returns 200 with an HTML page titled "Missing Key" and no `x-datawebapi-keyerror` header at all, which destroys the only machine-readable signal and hands the JSON reader HTML. There is no unkeyed mode and no 500-per-day budget: request number one without a key is a redirect, and the widely quoted daily figure does not describe the live API.

## 7. Caching

`census.cache`, in 0.1.0 rather than as a later concession, with the cache location a parameter from the first release. tigris's three states, adapted to a JVM where a session is the natural unit:

| `:cache` | behavior |
|---|---|
| unset | per-process, in memory, for the life of the client |
| a path | persistent on disk under that path |
| `false` | none |

The absence of a setting is different from a request to bypass. Entries are keyed on the catalog entry's `modified` field, which `2020/dec/pl.json` serves as `"2020-05-28 00:00:00.0"`.

Metadata only. Data responses are never cached, because a caller who wants that wants it at their own granularity. Geometry is cached only under an explicit path. Three fetch granularities are exposed because the sizes demand it: `data.json` is 5,272,716 bytes plain and 333,140 gzipped, one dataset's catalog entry at `<path>.json` is a few kilobytes, and one variable's definition is a few hundred bytes (all measured 2026-12-21). Every request sends `Accept-Encoding: gzip` and inflates through `GZIPInputStream`; `variables.json` is read through `clojure.data.json/read` over a `Reader` off `BodyHandlers/ofInputStream` rather than materialized as a String.

## 8. Geometry, and the two artifacts

The Census Data API serves no geometry at all. `geoinfo` serves `AREALAND`, `AREAWATR`, `INTPTLAT` and `INTPTLON` as scalar attributes of a geography, so area and a representative point need no shapefile and no JTS.

`geoinfo` is a dataset of its own at `<vintage>/geoinfo` rather than a path under a product, and the catalog carries it for 2020 through 2025 (read 2026-12-21). So it needs nothing from this section: `#:census{:dataset "geoinfo" :vintage 2023}` is a dataset value like any other, and `census.data/rows` answers it today. Verified 2026-12-21 for `06087`, which came back `AREALAND` 1152818089, `AREAWATR` 419720203, `INTPTLAT` 37.0123466 and `INTPTLON` -122.0077889. It is a data call and needs a key; `census.catalog/period` answers `nil` for it, because the rule covers the ACS and decennial products and guesses at nothing else.

The split is by competence. **This library knows where Census polygons live; it does not know what a polygon is.**

| artifact | knows | release |
|---|---|---|
| `com.dcj/us-census` | TIGERweb service, group and layer resolution, URL construction, generalization, pagination. Returns GeoJSON as text or as Clojure data | 0.4.0 |
| `com.dcj/us-census-geo` | parsing to JTS, conforming to the geospatial library's `Featurelike`, joining rows to features | when the geospatial library exists |

Fetching a polygon is Census knowledge and belongs with the rest of it. The TIGERweb manifest is a thicket, and absorbing it once is most of the value.

**Resolution is by the triple (service, group layer name, layer name), never by layer name alone and never by a pinned number.** In the `Tracts_Blocks` service `Census Tracts` is the name of four layers and the vintage is the parent group, ids 4 and 5 under `ACS 2026`, 7 and 8 under `ACS 2025`, 10 through 12 under `Census 2020`. The fourth is id 0, whose `parentLayerId` is -1: it belongs to no group, as do `Census Block Groups` and `2020 Census Blocks` beside it, so the group is nilable and the service is part of the key (all re-measured 2026-12-22).

**Layers sharing a triple are scale bands and carry the same geometry for a query.** `State_County` carries 71 layers, with `States` appearing ten times under one group at ids 18 through 34, differing only in `minScale` and `maxScale`. Queried for `GEOID='06'`, the innermost band and the outermost returned byte-identical bodies (measured 2026-12-22), so a band is a rendering concern and `maxAllowableOffset` is how a caller chooses detail. Resolution takes the most detailed band rather than refusing; two layers over one scale range are two layers and are refused.

**The service list is read, never enumerated.** `tigerWMS_ACS2020` does not exist, the same gap `acs/acs1` has, so `tigerWMS_ACS2012` through `tigerWMS_ACS2026` is not a range. `tigerWMS_ECON2012` and `tigerWMS_PhysicalFeatures` are among the 37 services (read 2026-12-22). Vintage across services is a service name, and boundary vintage is named separately from data vintage, because they are separately wrong.

**A failed query answers HTTP 200, so section 10's table does not reach this host.** `where=NOSUCHFIELD='x'` comes back 200 with `application/geo+json` and a body of `{"error":{"code":400,"message":"Failed to execute query.","details":[]}}`; under `f=json` a missing service or layer answers 200 the same way, carrying code 404. A successful read is `application/geo+json`, which `census.client/classify` calls `:unexpected`. So `census.geometry` classifies for itself over `census.client/fetch`: it reads the status, then the content type, then screens the body for an `error` key, on the text path and the parsed path both, so an error can never reach a caller as a FeatureCollection. All measured 2026-12-22.

**No query response is cached**, which section 7's "geometry is cached only under an explicit path" anticipated differently: no document TIGERweb serves carries a field to invalidate one on, and the manifests are held for the life of the client as the catalog documents are.

In 0.4.0, with no geometry dependency:

- `census.geometry/geojson` returns the FeatureCollection as a String, for a consumer who will hand it to a library that parses GeoJSON text, so only one party pays a parse.
- `census.geometry/features` returns it parsed as Clojure data.
- `census.geometry/attach` puts a value from a GEOID-keyed map into each feature's `properties`. It is a map lookup and it reads no coordinate.

That is usable on its own, and it is why the second artifact is optional rather than a missing half: a consumer hands the string to the GeoJSON reader they already have, which for geo-grid is `geo.io/read-geojson`.

**The rule: no namespace in `us-census` dereferences a `"geometry"` value, measures a coordinate, or constructs one.** Areal interpolation, spatial predicates, the spatial index, reprojection, water erasure and dot density belong to the geospatial library that `~/projects/acn/repo/definitions/doc/stack-design.md` plans, which also records that the existing interpolation is quadratic in geometry tests and takes minutes over a county at H3 resolution 8. The prior art shows the price of crossing: tidycensus's `interpolate_pw` documents that it does not transfer ACS margins of error correctly, breaking the one invariant tidycensus will not let users turn off, and censusdis's in-download `remove_water` deleted land across six states.

**The geocoder is the other direction, and needs no key.** `census.geocoder` turns an address or a coordinate into the geographies containing it, which is how a caller with a street address reaches a GEOID this library can key a row by. Probed 2026-12-22 against `geocoding.geo.census.gov/geocoder`:

A benchmark pins the address ranges searched and a vintage pins the geographies reported, and the pair is the key, since a vintage belongs to a benchmark. **More than one benchmark reports `isDefault`**: `Public_AR_Current` and `Public_AR_LUCA` both carry it, so there is no one default to fall back on and neither this library nor a caller treats it as one. Both come from `benchmarks` and `vintages` rather than being enumerated.

An address the geocoder matches to nothing is HTTP 200 with an empty `addressMatches`, and a point outside every boundary is 200 with an empty `geographies`, so absence is a value here as it is at 204: `:census/outcome :no-match` beside `census.data`'s `:no-rows`. A benchmark or vintage the service does not carry is a real HTTP 400 whose `errors` array names which of the two was wrong, which is why it is sent rather than validated locally: `census.geography` validates a hierarchy locally for the opposite reason, that one English sentence there covers three distinct causes.

The layer set is not fixed. It differs between the address and coordinate endpoints, and it moves with the vintage: the congressional district and state legislative district layers carry the numbered session in their names, so nothing reads or branches on a layer name.

**The relationship files are flat files, and almost nothing about them is uniform.** They are how a geography of one vintage is tied to another and how a non-nesting level is tied to a parent at all, which section 4 refuses locally and points here for. Probed 2026-12-22 under `www2.census.gov/geo/docs/maps-data/data/`, which needs no key:

Four vintages, `rel`, `rel2020`, `rel2022` and `rel2024`, and only `rel2020` has entity directories; `rel2022` and `rel2024` are flat and hold `acs2x_*` files for Connecticut's planning regions alone, while `rel` mixes files and subdirectories. One file per state and one national file is the `rel2020` pattern and not a rule: `rel2020/zcta520/` is national only and holds several target entities in one directory, so the directory does not determine the file and the name is given.

The reader is not pipe-delimited, which is what that row in section 2 used to say. The `tab20_*` and `acs2x_*` families are pipe-delimited and carry a UTF-8 byte order mark; `2020_Census_Tract_to_2020_PUMA.txt` is comma-delimited; `rel/ua_county_rel_10.txt` is comma-delimited, CRLF, carries no byte order mark and quotes a field containing a comma; and `rel/trf_txt/ak02trf.txt` has no header line at all, its names living in the sibling `rel/trfheader.txt`. So the delimiter is read from the first line, a byte order mark is stripped where there is one, quoting is honored, and the column names can be supplied.

**Three of these files are ISO-8859-1 and the host says nothing about it.** `ua_county_rel_10.txt`, `ua_place_rel_10.txt` and `ua_zcta_rel_10.txt` carry Puerto Rico and Colorado place names in high bytes, and `content-type` is `text/plain` with no charset on every file. Java's decoder replaces a byte it cannot read rather than refusing it, so reading one as UTF-8 answers `San Sebasti\uFFFDn` and no error at all. The encoding is therefore the caller's to name, and the default is UTF-8 because the pipe families are. `ua_zcta_rel_10.txt` is the ZCTA join section 4 names these files for, so this is not a corner.

**The index cannot be read.** The host answers 200 with `text/html` both for a real directory listing and for a WAF refusal, repeatably, so a listing read cannot be told from a rejection by status or content type. A file is addressed by its path parts and its existence is the host's to answer with a 404.

**A timeseries request is a different kind, and `time` is not the whole of it.** Section 5 says its `time` is a required predicate read from the dataset's own `variables.json`. Probed 2026-12-22, `required` is the String `"true"` and takes a second value, `"default displayed"`, which is not required; and the datasets that require more than `time` are common rather than exceptional: `timeseries/eits/ftd` requires six predicates beside it. So the declaration is read and every missing predicate is named in one refusal, where the API names one at a time.

The components `time` accepts are the declaration's own and not a vocabulary. Three sub-maps appear across the 71 timeseries datasets: `{"year": true, "month": true}`, `{"year": true}`, and `{"year": true, "quarter": true}` on nine of them. None declares a day. A quarter is written `2024-Q1` with a capital Q, which `2024-q1` is refused for as `unsupported date/time format`, and a month against a quarterly dataset is refused as `unexpected month in date/time predicate`.

**Why a second artifact rather than a namespace.** Two reasons, both about scheduling and about who pays, and neither about whether the geospatial library can be published: that document says the destination is Clojars for everything and the private repository is a waypoint.

The geospatial library's general form is deferred behind a PROJ gate with real conditions, a bound geodesic family, a callable off-pool transform and an outside patch merged. A `us-census` that depended on it would wait on that gate for no benefit to anyone who wants census data. And a consumer fetching ACS tables would inherit its closure, which at the `proj` end is 39 jars and 105 MB, to use none of it.

`us-census-geo` depends on both and neither depends on it, so the graph stays a tree. Its surface is small, because `ovid`'s `Featurelike` is a geometry plus a properties map and a plain map satisfies it, which is the same reason the join is a map lookup on this side of the line.

Geometry is not in `fetch`. One form taking a `:geometry` flag would touch two hosts and hide a seam that matters: parsed GeoJSON is not what a GeoJSON reader consumes. Two functions and a three-line join keep the seam visible and let the caller pick which side pays the parse.

Server-side generalization is what makes this a one-call path: all tracts of `06087` as GeoJSON at `maxAllowableOffset=0.001` is 43,200 bytes (measured 2026-12-21) against a `tl_2024_06_tabblock20.zip` of 350.7 MB for blocks. Nothing generalized is a legal boundary, which the docstring says, with TIGER/Line named as where an authoritative one comes from.

## 9. Dependencies

The published artifact's runtime closure, in full:

| artifact | version | why |
|---|---|---|
| `org.clojure/clojure` | 1.12.8 | the current release, and the pin the two most recently touched siblings carry |
| `hato/hato` | 1.0.0 | wraps `java.net.http.HttpClient`; its pom carries every dependency at `scope test`, so it adds one artifact and nothing else |
| `org.clojure/data.json` | 2.5.2 | the parser; its jar holds `clojure/data/json.clj` and its pom declares no compile-scope dependency |
| `metosin/malli` | 0.20.4 | the geography schemas built from `geography.json`, the request contract, the coercion transformers; already this family's vocabulary |

Three artifacts beyond Clojure. hato and data.json drag in nothing; Malli brings six and is the one deliberate cost in the closure. Decided 2026-12-21.

**hato supplies transport, and is worth one artifact.** Measured the same day: resolved alone it adds exactly itself; its redirect default is already `NEVER`, so the credential signal survives without configuration; it decompresses gzip even when the body is taken `:as :string`, confirmed against a `content-encoding: gzip` response from `2020/dec/pl/variables/P1_001N.json`; `:query-params` encodes `for=block group:*` and `in=state:06 county:085` to a form the API accepts, leaving the asterisk, percent-encoding the colon and the comma, and writing a space as `+` (re-measured 2026-12-21, correcting an earlier reading of this document that said the colons were left); and `:throw-exceptions? false` returns failures as data with headers reachable by name, including `x-datawebapi-keyerror`. That is roughly forty lines of `java.net.URI` and `GZIPInputStream` plumbing not written, and hand-rolled URL encoding is the kind of thing that is subtly wrong once and then wrong for good.

**The body is taken `:as :string` and parsed explicitly, not through hato's `:as :json`.** Two reasons, and the second is the real one. hato's JSON path resolves `cheshire.core` by name, so `:as :json` would put jackson-core, jackson-dataformat-smile, jackson-dataformat-cbor and tigris into every consumer's classpath, and a consumer holding jsonista as well would resolve one of them at the wrong Jackson minor. And section 9 branches on status first and content type second: 204 must never reach a parser, 400 bodies are `text/plain`, 404 and 405 are Tomcat HTML. Coercion before that branch is work to be reasoned around rather than work wanted. Branch on the status, then `clojure.data.json/read-str`, is what the error table already describes.

The body is taken `:as :stream` rather than `:as :string`, because the two requirements this document states cannot both hold under `:as :string`: hato's `wrap-output-coercion` slurps the body inside its own middleware, so the status is no longer read before the body and the single read is no longer the library's to own (re-measured 2026-12-21). Under `:as :stream` the status is read first, the body is read exactly once through a `delay`, the 204 stream is closed unread, and `census.variables` gets the `Reader` it needs over the same seam. hato still inflates gzip for both, and it leaves `content-encoding: gzip` on the response after inflating it, so that header is not a signal a caller can act on.

`data.json` parses what this API serves, including the ACS labels carrying escaped double quotes: `B06009_004E`'s label round-trips (checked 2026-12-21).

**Malli is a dependency, and it earns it.** It is already this family's vocabulary: `definitions`, `database`, `asp-clj`, `swim-data` and `procedures-workbench` all pin it, `definitions` at 0.20.3 against a current 0.20.4. Four roles, and the first is the one that changes the design rather than decorating it.

**The geography planner compiles a schema per level, from `geography.json`.** A level's `requires` chain and its `wildcard` set are data fetched at runtime and different per dataset, so no schema written by hand expresses them. A schema BUILT from them does, because a Malli schema is data: `requires` becomes the required keys of a `:map` over `:within`, `wildcard` decides whether `"*"` is an allowed value at each, and the result is cached in the registry beside the level. `malli.error/humanize` then produces the refusal, which is better than a hand-rolled message and is one line rather than twenty. This is the argument that persuaded me, and it runs against my own first instinct, which was that validation here is data and therefore not a schema problem. It is data, and Malli's answer to that is to make the schema from the data.

**The request map is a contract this library owns**, unlike everything it receives, so `{:level :tract :within {...} :variables [...] :moe true}` is validated before a request is built, with the explain humanized.

**Coercion is a transformer.** The sentinel-aware string-to-number step is a `malli.transform` decoder rather than a bespoke function, so the sentinel set is data in the schema and a caller can supply their own.

**Generative testing.** Generate a level and a parent chain from the registry's own schemas and assert the planner's local refusal agrees with what the API answers. That is the part of this library a generator finds bugs in that an example does not.

What Malli is still not used for: **a closed schema over the Bureau's documents.** Those shapes are observations dated 2026-12-21, not a contract. No OpenAPI or JSON Schema exists for any of them, this library ignores unknown keys rather than rejecting them, and a closed schema would turn an upstream addition into a failure. The metadata schemas are open, assert only the keys the library reads, and exist to document the shape and to fail early when a document stops carrying something load-bearing.

The cost, accepted 2026-12-21: 11 artifacts and 5.0 MB, including `org.clojure/test.check` at compile scope and not optional, so a consumer inherits a property-testing library.

Argued and rejected:

- **`cheshire` and `jsonista`.** Each puts three or four Jackson artifacts into every consumer's classpath and they pin Jackson at different minors, so a consumer holding both resolves one wrong. Parse throughput is irrelevant against a network round trip, and nothing this library parses needs more than `data.json` gives.
- **`charred`.** Also zero-dependency (1.050 current on Clojars, checked 2026-12-21), but not an `org.clojure` artifact and not the house pin.
- **`clj-http`.** `clj_http/core.clj` hard-calls `(.setRedirectsEnabled true)`, which is the one setting that converts this API's credential error into a JSON parse error. It is the pin in `geo-grid/deps.edn` today, and converting geo-grid removes it.
- **`tech.ml.dataset` and `tablecloth`.** 34 and 35 distinct transitive artifacts (measured 2026-12-21; tablecloth's current release is 8.024). Disqualifying as a return type. `census.dataset` resolves `tablecloth.api/dataset` from the consumer's own classpath at call time and throws a message naming the coordinate if it is absent; tablecloth appears in a `:dataset` test alias and never in `:deps`.
- **A shapefile reader and JTS.** Not needed: TIGERweb serves GeoJSON and generalizes server-side, and the library computes with no coordinate.
- **`com.dcj/util-{config,json,yaml,edn,time}`.** None appear in `:deps`. geo-grid pins five of them as SNAPSHOTs under the older `com.dcj.util/<name>` coordinates, and a published artifact whose closure contains a SNAPSHOT is not installable. `census.interval` reads `util-time` from the consumer's own classpath instead, and names it only in the `:test` alias.

Build and test, absent from the published closure and unchanged from the house template: tools.build, `slipset/deps-deploy` 0.2.5, `com.dcj/codox-md` 0.4.0, `com.dcj/build-provenance` 0.2.0 under `:build`; kaocha 1.91.1392 under `:test`; nrepl, cider-nrepl and `com.dcj/clj-doc-browse` under `:nrepl`.

## 10. Errors

Five outcomes. Branch on status first and on content type second, never on the English of the message.

| condition | detection | result |
|---|---|---|
| rows | 200 | `:census/outcome :rows` |
| no rows | 204, empty body, `application/json` | `:census/outcome :no-rows` |
| credential | 3xx carrying `x-datawebapi-keyerror`; `location` separates missing from invalid | `ex-info`, `:census/kind :missing-key` or `:invalid-key` |
| query construction | 400, `text/plain` | `ex-info` whose message is the body verbatim, `:census/kind :bad-query` |
| wrong path or method | 404 or 405, Tomcat HTML | `ex-info` naming the URI and status, `:census/kind :not-found`; the HTML body is not in `ex-data` |
| refused locally | the geography planner | `ex-info`, `:census/kind :geography`, with the dataset's own candidate hierarchies |

The body is read exactly once, through a `delay` over the single `InputStream`. Reading it twice throws "closed" and replaces the server's own `error: unknown variable 'NOPE_999X'` with a message naming nothing.

Unknown metadata keys are ignored, never rejected. No OpenAPI or JSON Schema exists for any of these documents, so the shapes this library encodes are observations dated 2026-12-21, recorded in [metadata-shapes.md](metadata-shapes.md). Three normalizations are applied on the way in and are the only ones: trim the `"universe "` key that `groups.json` serves with a trailing space, split `attributes` on comma, split `group` on comma.

Retry covers 429, 500, 502, 503, 504 and `IOException`, with exponential backoff, jitter, a five-attempt cap and `Retry-After` honored when present. Every request is a GET, so retry is safe. The concurrency bound defaults to 4 and bounds the geography chunk requests `census.data/reducible` keeps in flight, which is a memory bound with it: a caller raising it for throughput raises the footprint by the same factor. Chunks reach the fold in the order they were enumerated whatever order the requests complete in, because a reducible whose row order follows network timing is not reproducible. Neither number is tuned, and the justification is request volume rather than a published rate: the 50-variable cap and one geography level per query mean a real workload is tens to thousands of requests. The only documented limits are 50 variables and the key requirement. Probing a federal API for its throttle point is not something to do uninvited, so the policy is defensive and the docstring says it is defensive.

## 11. Testing

The corpus is `examples.json`, which carries an `exampleValue` per geography level alongside its `requires` chain: `2020/dec/pl`'s is `{"get": ["NAME"], "tabulate": [], "fips": [{"name": "us", "exampleValue": "1", "geoLevelDisplay": "010", "referenceDate": "2020-01-01"}, ...]}` (parsed 2026-12-21). Each entry is a query the Bureau asserts should work, so the smoke suite regenerates and pins no count that the next vintage falsifies. Where a count is genuinely the assertion, it compares against the registry rather than a literal.

Live tests sit behind an environment guard. The validator, the planner, the row builders, the chunk stitcher, the GEOID parsers and the error classifier are all testable with no credential, against recorded fixtures under `test/resources/`.

## Scaffolding

Copy `~/projects/dcj-clj/repo/clj-shacl` rather than running `clj-lib-init`, which has drifted: it pins deps-deploy 0.2.2 and codox-md 0.1.0, omits build-provenance entirely, omits the `ci` artifact assertions, `tag`, `release` and `check-deployable!`, omits the `:pom-data` `[:description]` and `[:url]` entries without which `check-jar-pom!` fails and shows one README badge against three.

Files: `deps.edn` with `:paths ["src" "resources"]` and the four aliases `:dev :build :nrepl :test`; `build.clj` with `lib`, `version`, `description`, `url`, the `:pom-data` license block, and `test ci install deploy tag release` plus the private precondition checks; `tests.edn` byte-identical to its siblings; `.gitignore`; `.markdownlint-cli2.jsonc`; `LICENSE`; `LICENSES/MIT.txt`; `REUSE.toml` with one `[[annotations]]` block on `path = "**"` and no SPDX header in any `.clj` file; `README.md` with the three mandated badges and no prose section duplicating what they link to; `CHANGELOG.md` in Keep a Changelog 1.1.0; `CONTRIBUTING.md`; `SECURITY.md`; `RELEASING.md`; `.github/workflows/ci.yml` with pinned action versions, `permissions: contents: read`, and a Java 21 and 25 matrix running clj-kondo then kaocha. MIT, "Clark Communications Corporation". Shadow repo per the `shadow-repo-init` skill, with `.beads`, `.claude`, `AGENTS.md` and `CLAUDE.local.md` symlinked into the real repo.

Deploy with `CLOJARS_PASSWORD="$CLOJARS_TOKEN_COM_DCJ"`.

# Plan

Ordered, as beads issues under one epic. Items 1 through 7 are 0.1.0; each later item ships alone.

0. Repository and shadow repo. Copy clj-shacl's file set, change the coordinates, pin Clojure 1.12.8 and codox-md 0.4.0, run `reuse lint`, `clj-kondo --lint src test dev` and `clojure -M:test` green on an empty suite. Done when CI passes on Java 21 and 25 with nothing in `src`.

1. `census.client` and the private send path. Build the `HttpClient` with `Redirect/NEVER`; assemble the URI with the multi-argument `java.net.URI` constructor from raw values; send `Accept-Encoding: gzip` and inflate; read the status before the body and the body exactly once through a `delay`; redact `key=` in every URI that escapes. Tests: the five outcomes, each asserting `:census/kind` or `:census/outcome`, against recorded fixtures, plus one live test behind an environment guard, plus a test that asserts the redirect policy is `NEVER`.

2. `census.catalog` and `census.cache`. `data.json`, one dataset's entry at `<path>.json`, `vintages` and `latest` from `c_vintage` for the exact path, grouping by `(c_dataset, c_vintage)` because `c_dataset` alone is not a key, `period` derived from the product rather than from `temporal`, family classification from the `c_is*` flags rather than `c_dataset[0]` (three legacy paths put the product at segment zero). The three-state cache keyed on the entry's `modified`. Done when `latest` resolves `acs/acs1` and `acs/acs5` to different integers from the catalog, `vintages` for `acs/acs1` reports the gap at 2020, and nothing is written to a persistent location without an explicit path.

3. `census.schema` and `census.geography`, the registry and the planner. The per-level `:within` schema is compiled from `requires` and `wildcard` and cached beside the level; refusals are `malli.error/humanize`d. Parse `geography.json` into a registry keyed on `geoLevelDisplay` carrying `name`, `requires`, `wildcard`, `optionalWithWCFor` and `referenceDate`. `resolve-level` from a munged keyword, erroring with the candidates on ambiguity. `plan` emitting `for`, `in`, the component order, and passing `:census/for`, `:census/in` and `:census/ucgid` through untouched. Done when the four probed hierarchy cases are refused or permitted locally in agreement with the live API, and the refusal message names the offending parent as the API's own does.

4. `census.geography` identifiers. `parse-geoid` by the published digit widths, `parse-geoidfq` splitting at `US` into summary level, variant, component and bare GEOID. Parse only. Done when a 15-digit block GEOID and a `5001900US0601` both decompose, and the one-character block suffix case is either handled or documented as unhandled with its test.

5. `census.data/reducible`, `fetch` and `rows`. `reducible` first and the other two over it. The request grammar over the planner, the `:no-rows` outcome, the 50-variable pre-flight, the ordered `:columns`, the derived `GEOID` column with its ucgid branch, `descriptive=true` surfacing `:census/labels`, the default string-key builder and `keyword-keys` with collision detection. Closes the per-tract and per-county tasks. Done when a tract query and a county query with `:moe true` return the shapes in section 3.

6. `census.variables`. `variables.json` streamed through a `Reader`, one variable, `groups.json`, one group, value domains under `values.item` fetched lazily per variable since no `values.json` endpoint exists at any level. The `:moe true` expansion reads the `M` sibling from `attributes`. Done when a 208-byte per-variable fetch satisfies an MOE expansion with no large document read.

7. `census.data` chunking and `census.coerce`. Chunk at 50; stitch on the columns present in a chunk's header and absent from that chunk's `get`. Sentinel-aware coercion and MOE pairing as transducers, with `doc/sentinels.md` dated. Done when a straddling variable list stitched across chunks equals single-chunk fetches of the same variables, asserted per variable rather than by row count.

8. Smoke suite generated from `examples.json`, one query per level per dataset over a sampled set of catalog entries.

9. README, CHANGELOG, `doc/` pages for sentinels and for the metadata shapes as dated observations, then 0.1.0 to Clojars.

10. 0.2.0: `census.data/reducible` issues requests as it goes, `:chunk-by` splits a deep geography, and `:census/concurrency` bounds the chunk requests in flight.

11. 0.3.0: `census.interval`, a period as a `com.dcj/util-time` or tick interval, each read from the consumer's own classpath.

12. 0.4.0: `census.geometry`, resolving a TIGERweb layer by name from the server's own manifest and returning GeoJSON as text or as data, with the GEOID join. No geometry dependency enters the closure.

13. 0.5.0: `census.geocoder`, address and point to GEOIDs, and `census.dataset`, the tablecloth adapter resolved from the consumer's own classpath. Neither enters the closure.

14. 0.6.0: `census.relationship`, and a timeseries request kind validating required predicates from the dataset's own `variables.json` rather than hardcoding `time`.

15. 0.7.0: a group-addressing request kind whose expansion is read from `groups/<GROUP>.json` before the request, so the chunks of a wide request can be joined. The API takes one group in a `get` list and answers `error: Invalid syntax only one group is allowed in the 'get' parameter` for more (measured 2026-12-22), which is refused locally.

16. `com.dcj/us-census-geo`, its own repository, when the geospatial library exists and is published. Parses what `census.geometry` returns, conforms it to `Featurelike`, joins rows to features. Depends on both and is depended on by neither.

Converting geo-grid is not on this plan. It is a change to geo-grid, tracked in geo-grid's own issue database, where the issue that asked for this library already said geo-grid becomes its first consumer rather than its source. What this library owes that conversion is the thing it now is: a released artifact whose closure carries no SNAPSHOT and whose client does not follow a redirect.

# Re-measured on implementation, 2026-12-21

Items 1 through 8 were implemented on 2026-12-21 and every claim this document makes about the live API was probed again on that day. The figures above hold except where corrected inline. What follows is what the probes added.

**The `get` cap counts items, and `NAME` is one of them.** Fifty `P1_*` names with `for=county:087&in=state:06` against `2020/dec/pl` answered 200; fifty-one answered 400 with the body `error: 'get' is limited to 50 variables`, and so did `NAME` plus the same fifty. `for` and `in` do not count, as section 3 says. `get=group(P1)` is one item whatever the group's width, so counting items in the `get` list is the correct pre-flight.

That header carried 146 columns, and the number is two things that must not be conflated: `groups/P1.json` carries 144 variable names, and `state` and `county` are columns the server added. The stitch tells one from the other by subtracting a chunk's `get` list from its header, which cannot work for a group, since the `get` list names the group and the header names the expansion. So the group document is read before the request and its own names are what the subtraction uses. A group combined with enough variables to chunk failed until it was.

**`-333333333` is a margin sentinel and is not named above.** `B19013_001E,B19013_001M` over San Francisco tracts carries `-666666666` in the estimate column, and `-222222222` and `-333333333` in the margin column, the last paired with the top-coded estimate `250001`. Section 3 names the first two and places both in the estimate column; `-222222222` and `-333333333` are margin values. `doc/sentinels.md` carries the whole published table with its date.

**`geoinfo` is at `<vintage>/geoinfo`.** Probing it as a path under a product, `2023/acs/acs5/geoinfo`, answered 404 with the Tomcat page. The catalog settles it: every `geoinfo` entry carries `c_dataset` of `["geoinfo"]` with an `accessURL` of `https://api.census.gov/data/<vintage>/geoinfo`, for 2020 through 2025. Section 8 carries the path and the verified attributes.

**The catalog's `modified` field is what keys a cached document, and the document that carries it cannot itself be keyed on it.** A dataset's `<path>.json` and `data.json` are held for the life of the client and never written to disk, because a persistent copy of the validator would be the stale thing deciding whether the rest is stale. `geography.json`, `variables.json`, `groups.json` and the per-variable and per-group documents are keyed `[path modified]`, which costs one catalog-entry request per dataset per client.
