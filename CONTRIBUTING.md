# Contributing to us-census

## Discussions

Use [Discussions](https://github.com/dcj/us-census/discussions) for questions about using the library, API and design ideas, and sharing what you build with it. A Discussion that reaches a clear, agreed scope can become an Issue.

## Issues

Use [Issues](https://github.com/dcj/us-census/issues) for actionable changes: a response the library misreads, a geography it refuses that the API accepts or accepts that the API refuses, a metadata shape that has changed upstream, or a documentation error. Include the dataset path and vintage, the request, and what you expected, so the query can be run again.

Report security vulnerabilities privately, as described in [SECURITY.md](SECURITY.md).

## Pull requests

Small fixes can go straight to a pull request. For a new function, option or behavior, open a Discussion or Issue first so the scope is agreed before you invest the effort.

Every change passes:

```bash
clj-kondo --lint src test dev
clojure -M:test
```

A behavior change comes with a test that states it. Contributions are accepted under the [MIT License](LICENSE).

## Development

```bash
clojure -M:test     # Kaocha test suite
clojure -M:nrepl    # nREPL on port 7897
clojure -M:cli ...  # run the CLI from source
```

## Important notice

This library is provided on an "as-is" basis. Maintenance, including responses to issues, happens as time and resources permit.
