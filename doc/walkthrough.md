<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# Drilling into the San Francisco Bay Area

A worked example that starts with no knowledge of what the API holds and ends with every tract in nine counties. Every value below is what the API returned on 2026-12-22 from the `2023/acs/acs5` and `2023/geoinfo` datasets; rerun it and the estimates will differ as the Bureau reissues them.

```clojure
(require '[census.client :as client]
         '[census.catalog :as cat]
         '[census.variables :as v]
         '[census.data :as d]
         '[census.coerce :as coerce]
         '[clojure.datafy :refer [datafy nav]])

(def api (client/client {:cache "/tmp/census"}))
```

The cache matters here. This walkthrough asks for the same geography and variable documents repeatedly, and a path keeps them between runs.

## Which vintage

```clojure
(cat/latest api "acs/acs5")   ;; => 2024
```

The newest is 2024, but this walkthrough pins 2023, because a vintage you intend to keep should be written down rather than resolved:

```clojure
(def acs5 #:census{:dataset "acs/acs5" :vintage 2023})

(cat/period acs5)
;; => #:census{:kind :interval :from #object[LocalDate "2019-01-01"]
;;                            :to   #object[LocalDate "2023-12-31"]}
```

That interval is the thing to read before anything else. A five-year estimate labeled 2023 describes 2019 through 2023, so these are not 2023 figures and joining them to 2023 boundaries or to a single-year series is a mistake the API itself will not stop.

## Which variable

```clojure
(get (v/variable api acs5 "B19013_001E") "label")
;; => "Estimate!!Median household income in the past 12 months (in 2023 inflation-adjusted dollars)"
```

## The nine counties

The Bay Area is nine county codes. Ask for every county in California and keep them:

```clojure
(def bay #{"001" "013" "041" "055" "075" "081" "085" "095" "097"})

(def counties
  (filterv #(bay (get % "county"))
           (d/rows api acs5 {:level :county :within {:state "06"}
                             :variables ["NAME" "B19013_001E"] :moe true})))

(count counties)   ;; => 9

(first (sort-by #(get % "NAME") counties))
;; => {"NAME" "Alameda County, California"
;;     "B19013_001E" "126240"
;;     "B19013_001M" "1364"
;;     "state" "06" "county" "001" "GEOID" "06001"}
```

`:moe true` added `B19013_001M` by reading the margin's name off the variable's own `attributes`, so nothing here assembled a name by appending a letter. The margin is an estimate's error bound, not a second estimate: Alameda's median is 126,240 give or take 1,364.

A GEOID came along for free, derived from the component columns. The API never accepts one, so it is for joining to everything else that keys on it.

## Down to tracts, where the data starts refusing

```clojure
(def sf-tracts
  (d/rows api acs5 {:level :tract :within {:state "06" :county "075"}
                    :variables ["NAME" "B19013_001E"] :moe true}))

(count sf-tracts)   ;; => 244

(count (filter #(= "-666666666" (get % "B19013_001E")) sf-tracts))   ;; => 7
```

Seven of San Francisco's 244 tracts carry `-666666666` where an income should be:

```clojure
;; => {"NAME" "Census Tract 161.01; San Francisco County; California"
;;     "B19013_001E" "-666666666"
;;     "B19013_001M" "-222222222"
;;     "state" "06" "county" "075" "tract" "016101" "GEOID" "06075016101"}
```

That is a sentinel, not a number, and it is why nothing in this library coerces anything by default. Parsed as a long it is a median income of minus six hundred million. [sentinels.md](sentinels.md) carries the published set with the date each was observed.

Coerce the column when you are ready to, and say what a sentinel should become:

```clojure
(->> sf-tracts
     (into [] (coerce/numeric ["B19013_001E"] {:on-sentinel :nil}))
     (filter #(nil? (get % "B19013_001E")))
     count)
;; => 7
```

The other 237 are now longs: `101974` rather than `"101974"`. `census.coerce/numeric` is a transducer, so the same step works here over a vector, over a `reducible` without realizing, and inside a `comp` of your own.

## Down to block groups

```clojure
(d/rows api acs5 {:level :block-group
                  :within {:state "06" :county "075" :tract "016101"}
                  :variables ["NAME" "B19013_001E"]})
;; => [{"NAME" "Block Group 1; Census Tract 161.01; San Francisco County; California"
;;      "B19013_001E" "30595" ... "block group" "1" "GEOID" "060750161011"}
;;     {"NAME" "Block Group 2; Census Tract 161.01; San Francisco County; California"
;;      "B19013_001E" "158958" ... "block group" "2" "GEOID" "060750161012"}]
```

The tract whose median the Bureau would not compute is made of two block groups it would, at 30,595 and 158,958. Reported as observed; the Bureau's suppression and computation rules are its own.

## Area and a point, with no geometry library

`geoinfo` is a dataset of its own, so land area and a representative point are ordinary columns:

```clojure
(def gi #:census{:dataset "geoinfo" :vintage 2023})

(first (filter #(= "075" (get % "county"))
               (d/rows api gi {:level :county :within {:state "06"}
                               :variables ["NAME" "AREALAND" "AREAWATR" "INTPTLAT" "INTPTLON"]})))
;; => {"NAME" "San Francisco County, California"
;;     "AREALAND" "120951669" "AREAWATR" "479702222"
;;     "INTPTLAT" "37.7272391" "INTPTLON" "-123.0322294"
;;     "state" "06" "county" "075" "GEOID" "06075"}
```

Areas are square meters. San Francisco's water area is nearly four times its land area, and its interior point at -123.03 lies well west of the city, outside anywhere anybody lives. An interior point is a point the Bureau publishes for the geography it names, and reading it as a center of population will mislead you.

That is enough to compute density without a polygon, joining on the GEOID both datasets carry:

```clojure
(def gi-rows (d/rows api gi {:level :county :within {:state "06"}
                             :variables ["NAME" "AREALAND"]}))
(def pop-rows (d/rows api acs5 {:level :county :within {:state "06"}
                                :variables ["NAME" "B01003_001E"]}))

(let [area (into {} (map (juxt #(get % "GEOID") #(parse-long (get % "AREALAND")))) gi-rows)]
  (->> pop-rows
       (filter #(bay (get % "county")))
       (map (fn [r] [(get r "NAME")
                     (Math/round (/ (* 2589988.0 (parse-long (get r "B01003_001E")))
                                    (double (area (get r "GEOID")))))]))
       (sort-by second >)))
;; => (["San Francisco County, California" 17908]
;;     ["Alameda County, California"        2240]
;;     ["San Mateo County, California"      1661]
;;     ["Contra Costa County, California"   1620]
;;     ["Santa Clara County, California"    1474]
;;     ["Solano County, California"          549]
;;     ["Marin County, California"           497]
;;     ["Sonoma County, California"          308]
;;     ["Napa County, California"            181])
```

## Every tract in the Bay Area, one county at a time

A statewide tract query is one request returning every row at once. `:chunk-by` splits it into one request per county and hands each county's rows over as it arrives, so the fold holds a county rather than a state:

```clojure
(transduce (comp (filter #(bay (get % "county")))
                 (coerce/numeric ["B01003_001E"] {:on-sentinel :nil})
                 (keep #(get % "B01003_001E")))
           (completing (fn [[n sum] x] [(inc n) (+ sum x)]))
           [0 0]
           (d/reducible api acs5 {:level :tract :within {:state "06"}
                                  :variables ["B01003_001E"] :chunk-by :county}))
;; => [1772 7629426]
```

1,772 tracts and 7,629,426 people, in 60 requests: one enumerating California's counties and one per county. The client's `:concurrency` decides how many of those are in flight, four by default, and the rows arrive in the order the counties were enumerated whatever order the requests complete in.

## The polygons those tracts sit in

The Data API serves no geometry, and the GEOIDs it serves are the join to the service that does. `census.geometry` resolves a TIGERweb layer by name and fetches it:

```clojure
(require '[census.geometry :as g])

(def tiger  (g/client))
(def tracts #:census{:service "Tracts_Blocks" :group "Census 2020" :layer "Census Tracts"})

(g/resolve-layer tiger tracts)   ;; => 10
```

Never by that number. `Census Tracts` is the name of four layers in `Tracts_Blocks` alone, one per boundary vintage plus one belonging to no group, and other services repeat a name ten times as scale bands for a renderer:

```clojure
(->> (g/layers tiger "Tracts_Blocks")
     (take 4)
     (map #(select-keys % [:census/id :census/layer :census/group])))
;; => (#:census{:id 0 :layer "Census Tracts"       :group nil}
;;     #:census{:id 1 :layer "Census Block Groups" :group nil}
;;     #:census{:id 2 :layer "2020 Census Blocks"  :group nil}
;;     #:census{:id 4 :layer "Census Tracts"       :group "ACS 2026"})
```

Each entry also carries `:census/min-scale` and `:census/max-scale`, which is what tells two layers of one name apart.

Size the query before asking for it, and the count agrees with what the Data API served:

```clojure
(g/count-features tiger tracts {:within {:state "06" :county "087"}})
;; => 70
```

Then take the features, generalized by the server:

```clojure
(def fc (g/features tiger tracts {:within {:state "06" :county "087"}
                                  :max-allowable-offset 0.001}))

(count (get fc "features"))                                 ;; => 70
(get (first (get fc "features")) "properties")
;; => {"GEOID" "06087120901" "NAME" "Census Tract 1209.01"}
```

`geojson` is the same query returned as a String, for a reader that parses GeoJSON text, so only one party pays a parse.

## Joining the data to the polygons

The GEOID is the whole join, and `attach` is a map lookup:

```clojure
(def by-geoid
  (into {} (map (juxt #(get % "GEOID") #(get % "P1_001N")))
        (d/rows api pl {:level :tract :within {:state "06" :county "087"}
                        :variables ["NAME" "P1_001N"]})))

(def attached (g/attach fc "P1_001N" by-geoid))

(get (first (get attached "features")) "properties")
;; => {"GEOID" "06087120901" "NAME" "Census Tract 1209.01" "P1_001N" "3450"}
```

Every one of the 70 features carries its population, because the two GEOID sets are equal. And the geometry is untouched, not rebuilt:

```clojure
(identical? (get (first (get fc "features")) "geometry")
            (get (first (get attached "features")) "geometry"))
;; => true
```

That identity is the rule this library holds to: no namespace in it dereferences a feature's geometry, measures a coordinate, or constructs one. Parsing to JTS, spatial predicates, areal interpolation and reprojection belong to a separate artifact, so a consumer who wants census tables inherits none of that closure.

One thing it will refuse, because the alternative is a quiet wrong answer:

```clojure
(g/count-features tiger tracts {:within {:state "06"} :census/where "STATE='06'"})
;; A query names its features through :within or through :census/where, and
;; this one carries both ... Drop whichever is not the one you meant.
```

## Asking whether the boundaries fit the data

The interval this walkthrough opened with is the one that decides whether a join is sound. A tract's boundaries carry a reference date, the estimates describe a period, and whether the first falls inside the second is one of Allen's thirteen relations rather than a yes or no.

This library depends on no date library, so `census.interval` hands both sides to whichever one you hold:

```clojure
(require '[census.interval :as ci]
         '[util.time.interval :as ti])     ;; com.dcj/util-time, yours not ours

(def r (d/fetch api acs5 {:level :tract :within {:state "06" :county "075"}
                          :variables ["NAME"]}))

(:census/period r)
;; => #:census{:kind :interval :from #time/date "2019-01-01" :to #time/date "2023-12-31"}

(:census/reference-date (:census/level r))
;; => #time/date "2023-01-01"

(ci/as-util-interval (:census/period r))
;; => #util.time.interval.Interval{:beginning #time/date "2019-01-01"
;;                                 :end       #time/date "2023-12-31"
;;                                 :beginning-inclusive? true
;;                                 :end-inclusive? true
;;                                 :empty? false}
```

Both endpoints are members, which is what a census period is and what a pair of years cannot say. A reference date becomes the interval of that single day, so the two are comparable:

```clojure
(ti/relation (ci/as-util-day (:census/reference-date (:census/level r)))
             (ci/as-util-interval (:census/period r)))
;; => :during
```

`:during` is the answer you want: these boundaries were current within the span the estimates describe. The failure the design warns about reads differently:

```clojure
(require '[tick.core :as t])

(ti/relation (ci/as-util-day (t/date "2010-01-01"))
             (ci/as-util-interval (:census/period r)))
;; => :precedes
```

`tick.core/date` is the shorter way to write a date, and it needs no conversion: on the JVM it returns a `java.time.LocalDate`, equal to the one `LocalDate/parse` gives, so it feeds either adapter. `com.dcj/util-time` depends on tick, so a caller holding that one already has it.

A 2010 boundary set `:precedes` a 2019-2023 estimate entirely. Nothing in the API or in a bare response says so, which is why the period rides in the response map.

A decennial period is a point, and arrives as the one day it names:

```clojure
(ci/as-util-interval (cat/period pl))
;; => #util.time.interval.Interval{:beginning #time/date "2020-04-01"
;;                                 :end #time/date "2020-04-01" ...}
```

tick is the same question in its own vocabulary, and its own rendering of the extent:

```clojure
(require '[tick.alpha.interval :as tai])

(ci/as-tick-interval (:census/period r))
;; => #:tick{:beginning #time/date-time "2019-01-01T00:00"
;;           :end       #time/date-time "2024-01-01T00:00"}

(tai/contains? (ci/as-tick-interval (:census/period r))
               (ci/as-tick-bounds (:census/reference-date (:census/level r))))
;; => true
```

tick puts the end at the following midnight, covering the same days. Neither library is a dependency of this one, and calling an adapter without its library refuses by naming the coordinate to add.

## Starting from an address instead

Everything so far started from a geography and went down. `census.geocoder` goes the other way, from a street address or a coordinate to the geographies containing it, and needs no key:

```clojure
(require '[census.geocoder :as gc])

(def geo (gc/client))
(def q   {:benchmark "Public_AR_Current" :vintage "Census2020_Current"})

(-> (gc/address geo "1600 Pennsylvania Ave NW, Washington, DC 20500" q)
    :census/matches first gc/geoids
    (select-keys ["States" "Counties" "Census Tracts"]))
;; => {"States" ["11"] "Counties" ["11001"] "Census Tracts" ["11001980000"]}
```

A benchmark pins which address ranges are searched and a vintage pins which geographies are reported, and both are read from the service rather than guessed:

```clojure
(map #(select-keys % ["benchmarkName" "isDefault"]) (gc/benchmarks geo))
;; => ({"benchmarkName" "Public_AR_Current"    "isDefault" true}
;;     {"benchmarkName" "Public_AR_ACS2026"    "isDefault" false}
;;     {"benchmarkName" "Public_AR_LUCA"       "isDefault" true}
;;     {"benchmarkName" "Public_AR_Census2020" "isDefault" false})
```

Two of them say `isDefault`. There is no one default to fall back on, so the pair is named on every call.

Give it a point instead of an address, and it answers the same way. Feeding back the interior point `geoinfo` published for Santa Cruz County earlier:

```clojure
(-> (gc/point geo {:x -122.0077889 :y 37.0123466} q)
    gc/geoids
    (select-keys ["States" "Counties" "Census Tracts"]))
;; => {"States" ["06"] "Counties" ["06087"] "Census Tracts" ["06087121200"]}
```

`06087` is the county this walkthrough has been working in, arrived at from a coordinate through a different host entirely. Those GEOIDs are the same keys `census.data` gives a row and `census.geometry` gives a feature, so an address reaches an estimate in two calls.

An address matching nothing is a value, not an error, as a geography absent from a vintage is:

```clojure
(gc/address geo "99999 Nowhere Rd, Nowhere, ZZ" q)
;; => #:census{:outcome :no-match :matches [] ...}
```

A benchmark or vintage the service does not carry is a real HTTP 400, and the refusal carries the server's own sentence:

```clojure
(gc/address geo "1600 Pennsylvania Ave NW" (assoc q :benchmark "NOPE"))
;; :census/kind :bad-query, :census/errors ["Invalid benchmark in request"]
```

## The same rows as a dataset

```clojure
(require '[census.dataset :as ds]
         '[tablecloth.api :as tc])     ;; yours, not ours

(def counties (d/fetch api acs5 {:level :county :within {:state "06"}
                                 :variables ["NAME" "B19013_001E"] :moe true}))

(tc/column-names (ds/as-dataset counties))
;; => ("NAME" "B19013_001E" "B19013_001M" "state" "county" "GEOID")

(tc/shape (ds/as-dataset counties))
;; => [58 6]
```

The columns arrive in the order the request asked for them, including the margin `:moe true` added and the GEOID the library derived, because a `fetch` response carries `:census/columns` and a row map carries no order at all. Over `rows` or a `reducible`, `{:columns [...]}` supplies it, and the columns it does not name follow in the response's own order rather than the row maps' iteration.

Nothing is coerced here either: the values are the API's own strings, and `census.coerce/numeric` is how that changes, before this call as a transducer or after it on the dataset's own columns.

tablecloth is 35 transitive artifacts and is read from your own classpath, not from this library's dependencies. Without it, `as-dataset` refuses by naming the coordinate to add.

## A series rather than a vintage

Everything so far pinned a vintage. A timeseries dataset carries none, and requires predicates of its own instead, which the library reads from that dataset's own `variables.json`:

```clojure
(def saipe #:census{:dataset "timeseries/poverty/saipe"})

(census.catalog/period saipe)   ;; => nil, because a product rule covers it and guesses at nothing

(d/rows api saipe {:level :state :variables ["NAME" "SAEPOVALL_PT"]
                   :predicates {"time" "2022"}})
;; => [{"NAME" "Alabama" "SAEPOVALL_PT" "798469" "time" "2022" "state" "01" "GEOID" "01"}
;;     {"NAME" "California" "SAEPOVALL_PT" "4673718" "time" "2022" "state" "06" "GEOID" "06"} ...]
```

`time` arrives as a column, and the GEOID is derived as it is anywhere else, so a series joins to the Bay Area rows and to the polygons on the same key.

Which predicates a dataset requires is its own business and varies widely: `saipe` requires `time` alone, `timeseries/asm/state` requires `time` and `NAICS`, and `timeseries/eits/ftd` requires six beside `time`. A request missing any of them is refused with all of them named at once, where the API answers one at a time.

So is which components `time` accepts:

```clojure
(d/rows api saipe {:level :state :variables ["NAME"] :predicates {"time" "2022-Q1"}})
;; refused: it accepts time as year, and 2022-Q1 names a quarter
```

Nine timeseries datasets do accept a quarter, written `2024-Q1` with a capital Q. Neither the components nor the required predicates are a vocabulary this library carries; both are read from the dataset.

## Tying one vintage to another

A 2020 tract is not a 2010 tract, and nothing in a row says how they relate. The relationship files do:

```clojure
(require '[census.relationship :as rel])

(def files (rel/client))
(def ct    #:census{:vintage "rel2022" :file "acs22_cousub22_tract22_st09.txt"})

(rel/geoid-pairs files ct nil)
;; => (["0911001080" "09110528100"] ...)
```

The pairs are the two GEOID columns of a file that has exactly two, and `rows` is what reads one that does not. `reducible` reads a line at a time off the stream, so a national file is never held, and a fold that stops early closes the body where it stopped.

Almost nothing about these files is uniform, and the reader reads each file's own shape rather than assuming one: the delimiter comes from the first line, a byte order mark is stripped where there is one, a quoted field carrying a comma stays one field, and column names can be supplied for a file whose data starts on line one. Three files under `rel/` are ISO-8859-1 while the host sends `text/plain` with no charset at all, so those are read with `{:encoding "ISO-8859-1"}`; read as UTF-8 they answer `San Sebasti\uFFFDn` and no error.

## Following a row back to what it means

Every row carries `datafy` and `nav` as metadata, so it stays a plain map and a caller who never navigates pays nothing:

```clojure
(def row (first (d/rows api acs5 {:level :tract :within {:state "06" :county "075"}
                                  :variables ["NAME" "B19013_001E"]})))
;; => {"NAME" "Census Tract 101.01; San Francisco County; California"
;;     "B19013_001E" "101974"
;;     "state" "06" "county" "075" "tract" "010101" "GEOID" "06075010101"}

(map? row)            ;; => true
(= row (datafy row))  ;; => true
```

A geography component column goes to that level's own entry, read from the dataset's `geography.json`:

```clojure
(nav (datafy row) "county" (get row "county"))
;; => #:census{:sumlevel "050" :name "county" :requires ["state"]
;;             :reference-date #object[LocalDate "2023-01-01"]}
```

A variable column goes to its definition, fetched when you ask and not before:

```clojure
(nav (datafy row) "B19013_001E" (get row "B19013_001E"))
;; => {"name" "B19013_001E"
;;     "label" "Estimate!!Median household income in the past 12 months (in 2023 inflation-adjusted dollars)"
;;     "predicateType" "int"
;;     "attributes" "B19013_001EA,B19013_001M,B19013_001MA"}
```

The GEOID goes to its parts:

```clojure
(nav (datafy row) "GEOID" (get row "GEOID"))
;; => {"state" "06" "county" "075" "tract" "010101"}
```

A response map from `d/fetch` navigates to the dataset's catalog entry, the level it addressed and the plan it sent:

```clojure
(def resp (d/fetch api acs5 {:level :tract :within {:state "06" :county "075"}
                             :variables ["NAME"]}))

(nav (datafy resp) :census/vintage (:census/vintage resp))
;; => {"c_dataset" ["acs" "acs5"] "c_vintage" 2023 "modified" "2024-09-06 17:27:47.0"}

(nav (datafy resp) :census/level (:census/level resp))
;; => #:census{:sumlevel "140" :name "tract"}

(nav (datafy resp) :census/plan (:census/plan resp))
;; => #:census{:for "tract:*" :in "state:06 county:075"
;;             :components ["state" "county" "tract"]}
```

Because the metadata rides on the map and not on a type, it survives being worked on:

```clojure
(-> row (assoc "extra" 1) (dissoc "NAME") (select-keys ["B19013_001E" "GEOID" "extra"])
    datafy (nav "B19013_001E" "101974") (get "name"))
;; => "B19013_001E"
```

This is what makes a result explorable in Portal, REBL or Morse without the library knowing those exist.
