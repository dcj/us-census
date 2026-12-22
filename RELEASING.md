<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# Releasing us-census

Land every change, update `CHANGELOG.md` and the README Install coordinate, set `version` in `build.clj` to the release version (no `-SNAPSHOT`), commit, then:

```bash
clojure -T:build tag
CLOJARS_PASSWORD="$CLOJARS_TOKEN_COM_DCJ" clojure -T:build release
```

`tag` tags HEAD as `v<version>`. `release` runs `ci` (tests, jar, artifact checks) and then `deploy`. `CLOJARS_TOKEN_COM_DCJ` is the Clojars deploy token scoped to `com.dcj/*`; `deps-deploy` reads only `CLOJARS_PASSWORD`, so the token is passed inline.

Afterwards, bump `version` to the next `-SNAPSHOT`, commit, and push the branch and the tag. Then ask cljdoc for the documentation and publish the GitHub release from that version's CHANGELOG section:

```bash
clojure -T:build docs :version '"X.Y.Z"'
```

```bash
awk '/^## \[X.Y.Z\]/{f=1; next} /^## \[/{f=0} f' CHANGELOG.md > /tmp/notes.md
gh release create vX.Y.Z --title vX.Y.Z --notes-file /tmp/notes.md --latest
```

## Documentation on cljdoc

`docs` asks cljdoc to build this version and waits for it. **Run it after the tag is pushed**, not as part of `release`: cljdoc reads the pom's `scm` and clones the repository to find `v<version>`, so a build triggered before the push fails with `Could not find revision v<version> in repo`. `docs` checks the remote first and refuses rather than starting a build that cannot succeed.

```bash
clojure -T:build docs                    # the version in build.clj
clojure -T:build docs :version '"0.3.0"' # any published version, to rebuild
clojure -T:build docs :wait false        # trigger and return
```

cljdoc finds new releases on its own, polling Clojars every 60 seconds and queueing a build every 10 minutes, so this changes when the docs appear rather than whether they do: a triggered build lands in a couple of minutes instead of up to ten, and prints the build's own URL and the timestamp cljdoc recorded.

`docs` never fails the build. By the time it runs the artifact is published and the release has happened, so a documentation problem is reported and nothing more. A version cljdoc does not yet see on Clojars, a `-SNAPSHOT` among them, answers 404 and says so.

## What `ci` refuses

`ci` fails unless the jar carries `META-INF/LICENSE`, the CHANGELOG among the docs, a pom naming the project description and url, a pom whose every `<repository>` is one a consumer can reach without credentials, and build provenance naming HEAD.

The repository check is there because `tools.build` copies `:mvn/repos` from `deps.edn` into the generated pom, so a private repository travels to everyone who resolves the published artifact. 0.1.0 shipped that way.

## What `deploy` refuses

`deploy` publishes whatever is in `target/` and does not build it. The jar's `build-provenance.edn` records the commit it was built from, and `deploy` checks it against HEAD.

| Refusal | Fix |
|---|---|
| version is a `-SNAPSHOT` | set a release version in `build.clj` |
| working tree has uncommitted changes | commit or stash |
| `src/` or `resources/` holds a git-ignored file | remove it, or commit it; `ci` copies those directories whole |
| no tag `v<version>` | `clojure -T:build tag` |
| tag does not point at HEAD | tag the commit you are shipping |
| no build provenance in the jar | `clojure -T:build ci` |
| jar was built at another version or commit | `target/` is stale; run `ci` |
| jar was built from a dirty tree | commit, then run `ci` |
| `CLOJARS_PASSWORD` unset | pass the token as above |

`:force true` skips these checks.

## Quality gates

`release` runs the tests. Run the rest by hand before tagging:

```bash
clj-kondo --lint src test dev
markdownlint-cli2 README.md CHANGELOG.md CONTRIBUTING.md SECURITY.md RELEASING.md
reuse lint
```

## What lands in the jar

Beyond the sources: the MIT notice at `META-INF/LICENSE`; Markdown API docs and `CHANGELOG.md` under `docs/com.dcj/us-census/`; and build provenance at `META-INF/com.dcj/us-census/build-provenance.{edn,json}`.
