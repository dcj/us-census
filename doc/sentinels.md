# Census sentinel values

A value column can carry a non-value. The API serves it in band, typed as a String like every other cell, so `"-666666666"` arrives in `B19013_001E` where `"270861"` arrives in `P1_001N`, and parsing the first as a long gives a median income of negative 666,666,666. `census.coerce/numeric` leaves a value in `census.coerce/default-sentinels` as the String it arrived as, or replaces it with `nil` under `{:on-sentinel :nil}`, and parses nothing else unless a caller names the column.

## The set

The Bureau publishes the mapping from an estimate value to its annotation value, read 2026-12-21 from [Notes on ACS Estimate and Annotation Values](https://www.census.gov/data/developers/data-sets/acs-1year/notes-on-acs-estimate-and-annotation-values.html) (the page reports itself last revised 2026-07-20). The meanings below are that page's, condensed.

|value|annotation|meaning|
|---|---|---|
|`-666666666`|`-`|The estimate could not be computed: too few sample observations, or for a ratio of medians one of the medians falls in the lowest or the highest interval of an open-ended distribution, or for a 5-year median the margin of error was larger than the median itself.|
|`-999999999`|`N`|The estimate or the margin of error cannot be displayed: too few sample cases in the geography.|
|`-888888888`|`(X)`|The estimate or the margin of error is not applicable or not available.|
|`-222222222`|`**`|The margin of error could not be computed: too few sample observations.|
|`-333333333`|`***`|The margin of error could not be computed: the median falls in the lowest or the highest interval of an open-ended distribution.|
|`-555555555`|`*****`|A margin of error is not appropriate: the corresponding estimate is controlled to an independent population or housing estimate, so it carries no sampling error and the margin may be treated as zero.|
|varies|`*`|In a comparison profile, the estimate differs significantly at 90 percent confidence from the most current year's.|
|varies|`c`|In a comparison profile, this year's estimate and the current year's are both controlled, and a statistical test is not appropriate.|

The shipped set holds both halves of that table: each numeric value, and each annotation value an annotation column carries in place of one.

## What the captured responses carry

Every figure here is from a response captured 2026-12-21 and kept under `test/resources/census/api/`.

`2023/acs/acs5`, `get=NAME,B19013_001E,B19013_001M` over the tracts of state `06` county `075`, in `resp-acs5-2023-tract-06075-sentinels.json`: 7 of its 244 tracts carry the estimate `-666666666` with the margin `-222222222`, and 6 carry the estimate `250001` with the margin `-333333333`. The second pair is the top-coded median: `250001` is a real estimate whose margin is withheld because the median falls in the highest interval of an open-ended distribution, so a row carrying a sentinel margin can still carry a usable estimate.

`2023/acs/acs5`, `get=group(B01003)` for county `06087`, in `resp-acs5-2023-group-B01003.json`: `B01003_001M` is `-555555555` and its annotation `B01003_001MA` is `*****`. Total population for a county is controlled.

## Annotation columns, and `null`

An annotation column holds the character representation of its estimate or margin, and the API sends JSON `null` where there is nothing to represent: `B01003_001EA` is `null` in the response above while `B01003_001MA` is `*****`. `null` reaches a row as `nil`, which is not a sentinel and which `census.coerce/numeric` leaves alone.

An annotation column can also hold a median as text rather than a symbol, which the Bureau's table gives as `median-` and `median+`, for example `250,000+` where the estimate is top-coded. `census.coerce/numeric` refuses a value of that shape, naming the column and the value, because it reads as neither a number nor a member of the sentinel set.

## Supplying your own set

The set is data in the schema. `census.coerce/numeric` takes `{:sentinels #{...}}`, which stands in for `default-sentinels` entirely rather than adding to it, and `census.coerce/Numeric` carries it under `:census/sentinels` in the schema's properties for a caller building their own decoder.
