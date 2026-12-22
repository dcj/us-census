<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# The Census metadata documents, as observed

No OpenAPI or JSON Schema exists for any document the Census Data API publishes about itself. Everything below is an observation of what the API served on the date beside it, which is why `census.schema` types each of these as an open map asserting only the keys this library reads: an upstream addition must not become a failure. Where a figure appears it carries the date it was measured, because all of these documents change.

The evidence is captured verbatim under `test/resources/census/api/` and the tests read it from there. A claim here that no longer holds should be settled by refetching the document and dating the new answer, not by reasoning from this page.

## The seven shapes that need a normalization or a warning

These are the ones that cost something if you assume the obvious reading.

| what | where | observed 2026-12-21 |
|---|---|---|
| `universe` carries a trailing space in its key | `groups.json`, every element | `"universe "`, which this library trims on the way in. The same field in `groups/<NAME>.json` has no trailing space. |
| `temporal` is an array of objects | a catalog entry | `[{"@type": "PeriodOfTime", "description": "2023/2023"}]`, not the bare string the nesting invites you to skip. `census.catalog` surfaces none of it: `2023/acs/acs5` says `2023/2023` for a five-year estimate describing 2019 through 2023. |
| `optionalWithWCFor` is a String | `geography.json`, every entry carrying it | One name, not an array, in both captured documents. `wildcard` beside it *is* an array. |
| `geoLevelId` does not exist | `geography.json` | Absent from every entry of both captured documents, so the summary level under `geoLevelDisplay` is the only key a level registry has. |
| `attributes` is a comma-joined String | one variable's document | `"B19013_001EA,B19013_001M,B19013_001MA"`. Split on comma; the margin is the member whose name ends in `M`. |
| `group` is a comma-joined String | one variable's document | `2020/dec/pl`'s `GEO_ID` carries `"P1,P2,P3,P4,P5,H1"`, so a variable belongs to several groups. |
| a value domain hides under `values.item` | one variable's document | `2023/acs/acs1/pums/variables/SEX.json` serves `{"values": {"item": {"1": "Male", "2": "Female"}}}`. There is no `values.json` endpoint at any level, so a domain is fetched per variable. |

Those first three are the only normalizations this library applies on the way in, and the trailing-space trim is the only one that rewrites a key.

## Sizes, and why they decide things

| document | bytes, measured 2026-12-21 |
|---|---|
| `data.json` | 5,272,716 |
| `2023/acs/acs5/variables.json` | 10,457,748 |
| `2023/acs/acs5/groups/B19013.json`, one group | 199,950 |
| `2023/acs/acs5/geography.json` | 14,160, and 1,056 gzipped |
| `2020/dec/pl.json`, one dataset's entry | 3,581 |
| `2023/acs/acs5/variables/B19013_001E.json`, one variable | 351 |

Those are the bytes the API serves uncompressed, which is the figure that holds between fetches. A compressed size does not: three fetches of `data.json` on 2026-12-21 gzipped to 333,140, 306,728 and 305,540 bytes, so take roughly a sixteenth of the plain size and measure it yourself if it matters.

The spread across those is the whole argument for three fetch granularities. One variable's definition answers an estimate-and-margin pairing for the price of a few hundred bytes against ten megabytes, which is why `:moe true` reads the sibling off `attributes` rather than reading the vintage's whole `variables.json`.

A group document is not small, and not for the reason its variable count suggests: in `2023/acs/acs5/groups/B19013.json` the `NAME` and `GEO_ID` entries each carry a `concept` field of roughly a hundred kilobytes, which is most of that document.

Every request this library sends carries `Accept-Encoding: gzip`.

## The documents

### `data.json`, the catalog

Top level is a Project Open Data envelope: `@context`, `@id`, `@type`, `conformsTo`, `describedBy`, `homepage`, and `dataset`, an array of entries.

An entry carries, across the whole catalog: `@type`, `bureauCode`, `c_dataset`, `c_examplesLink`, `c_geographyLink`, `c_groupsLink`, `c_isAggregate`, `c_isAvailable`, `c_isCube`, `c_isMicrodata`, `c_isTimeseries`, `c_sorts_url`, `c_tagsLink`, `c_variablesLink`, `c_vintage`, `contactPoint`, `description`, `distribution`, `identifier`, `keyword`, `license`, `modified`, `programCode`, `publisher`, `references`, `rights`, `spatial`, `temporal`, `title`.

This library reads `c_dataset`, `c_vintage`, `modified`, `title` and the five `c_is*` flags.

`c_dataset` is an array of path segments, `["dec" "pl"]`. It is sometimes one segment, with the product at segment zero: `acs5`, `cbp`, `zbp`, `nonemp`, `ewks`, `surname`, `sipp`, `language` and `geoinfo` all appear that way, which is why a product family is read from the `c_is*` flags and never from `c_dataset[0]`.

`(c_dataset, c_vintage)` is the key and `c_dataset` alone is not: the catalog holds one entry per pair, so the first match for `["acs" "acs5"]` is the 2009 entry.

`modified` is a String with a space where a timestamp usually has a `T`, and a trailing tenth: `2020/dec/pl.json` serves `"2020-05-28 00:00:00.0"`. It is what the cache keys a dataset's other documents on.

Measured 2026-12-21 against the live catalog: 1,808 entries, of which 71 carry no `c_vintage` and those are exactly the 71 carrying `c_isTimeseries`; 888 carry `temporal`. `acs/acs1` runs 2005 through 2025 with no 2020; `acs/acs5` runs 2009 through 2024; `dec/pl` is 2000, 2010 and 2020 only.

### `<path>.json`, one dataset's entry

The same envelope as `data.json`, holding only the entries under that path. It is an envelope and not a single entry: `2023/acs/acs5.json` carries six, being `acs5` itself plus `pums`, `pumspr`, `profile`, `subject` and `cprofile`, so a lookup selects on the pair rather than taking the first.

### `geography.json`, the level registry

One top-level key, `fips`, an array. An entry carries `name`, `geoLevelDisplay`, `referenceDate`, `requires`, `wildcard` and `optionalWithWCFor`, the last three only where the level has them.

`name` is not a key: in `2023/acs/acs5` the name `county` is carried by the entries at summary levels 050, 313, 316, 322 and 324. A level carrying neither `requires` nor `wildcard` does not nest, which in that document is ZCTA 860 and CBSA 310 among others.

`referenceDate` is the date the dataset claims for its own boundaries, and it is read rather than inferred: `2020/dec/pl` reports `2020-01-01` and `2023/acs/acs5` reports `2023-01-01` for county, tract and block group alike.

### `examples.json`, one working query per level

Top level is `get`, `tabulate` and `fips`. A `fips` entry carries `name`, `geoLevelDisplay`, `referenceDate`, `exampleValue` and `in`; an element of `in` carries `name`, `exampleValue`, `wildcard` and `isOptionalWithWCFor`.

This document states the hierarchy independently of `geography.json`, which makes it an outside check of a registry built from that one rather than a restatement of it. The smoke suite compares every level's name, requires chain, wildcard set and optional parent across both documents.

### `variables.json` and `variables/<NAME>.json`

Both carry a `variables` envelope keyed by variable name. One variable's own document carries that variable's fields at the top level instead: `name`, `label`, `concept`, `predicateType`, `group`, `limit`, `attributes`, and `values` where it has a domain. A PUMS variable adds `suggested-weight`.

`label` carries the Bureau's own `!!` separators and sometimes a leading space, as `2020/dec/pl`'s `P1_001N` does with `" !!Total:"`. ACS labels carry escaped double quotes, which `clojure.data.json` round-trips.

A variable with no margin of error says so by what `attributes` holds: `P1_001N`'s is `"P1_001NA"` alone, an annotation and no `M` sibling.

### `groups.json` and `groups/<NAME>.json`

`groups.json` has one top-level key, `groups`, an array whose elements carry `name`, `description`, `variables` (a URL) and `"universe "` with its trailing space.

`groups/<NAME>.json` has one top-level key, `variables`, a map from variable name to definition. Those definitions carry `concept`, `group`, `label`, `limit`, `predicateOnly`, `predicateType` and `universe`, the last without a trailing space.

## What this library does not assume

Unknown keys are ignored. A document that stops carrying a key this library reads fails early, through the open schema that asserts that key, rather than producing a row built on a missing field.
