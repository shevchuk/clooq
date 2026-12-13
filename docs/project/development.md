# Development

All tooling comes from the Nix flake: JDK 21, Clojure CLI, clj-kondo, PostgreSQL 17 and
MkDocs (with the Material theme).

```bash
nix develop            # or `direnv allow` (uses .envrc)
pg-up                  # local throwaway PostgreSQL cluster in ./.pg on port 54329
clojure -M:test        # unit tests, H2 end-to-end tests, PostgreSQL tests
clojure -M:test:perf   # performance tests
clj-kondo --lint src test perf
plantuml -tsvg docs/architecture.puml   # re-render the diagram
mkdocs serve           # documentation site at http://127.0.0.1:8000
mkdocs build --strict  # what CI runs before deploying to GitHub Pages
clojure -T:build jar   # target/clooq-0.0.2.jar (the version lives in build.clj)
pg-down
```

The documentation lives in `docs/` (MkDocs, Material theme; navigation in `mkdocs.yml`)
and is published to <https://shevchuk.github.io/clooq/> by
`.github/workflows/docs.yml` on every push to `main` that touches it.

The PostgreSQL tests run only when `CLOOQ_PG_URL` is set. The dev shell sets it. In CI, also
set `CLOOQ_REQUIRE_PG=1`: then a missing `CLOOQ_PG_URL` fails the run instead of skipping
those tests.
The tests recreate the `public` and `billing` schemas of that database.
