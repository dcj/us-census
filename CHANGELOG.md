<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# Changelog

Notable changes to [`com.dcj/us-census`](https://clojars.org/com.dcj/us-census). The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/); the project is pre-1.0, so a minor bump is the strongest compatibility signal available and is used for breaking changes.

Where an entry states a figure about the Census API or its metadata it carries the date it was measured, because none of those documents has a published schema and all of them change.

## [Unreleased]

### Added

- **[doc/design.md](doc/design.md), the specification this is built from.** It settles the artifact and namespace layout, the return value, how geography is named and validated, how the key is supplied, what is cached, where the line falls against a geospatial library, every dependency, and an ordered plan to 0.1.0.
