# Changelog

All notable changes to clooq are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and clooq uses
[Semantic Versioning](https://semver.org/): while it is 0.x, the API may still change.

## [Unreleased]

### Documentation

- The documentation is now structured for a site: MkDocs with the Material theme,
  generated from `docs/` and published to GitHub Pages
  (<https://shevchuk.github.io/clooq/>) by `.github/workflows/docs.yml`. The README
  is a landing page; the long-form content moved from it (and from `clooq.malli.md`
  and `clooq.jsonb.md`) into `docs/`, with `mkdocs.yml` holding the navigation.

## [0.0.2] - 2026-12-10

### Added

- `q/values`: the VALUES clause fragment, for a CTE body or a hand-written INSERT
  (`q/insert-into` takes the rows directly).

### Documentation

- README: a `WITH ... VALUES` example, and a multi-row
  `INSERT ... ON CONFLICT DO UPDATE` example.

## [0.0.1] - 2026-12-01

### Added

- First release: schema-aware SQL on HoneySQL, next.jdbc and malli.
- Schema introspection, the EDN snapshot and code generation, with a drift check
  (`clooq.introspect`, `clooq.codegen`).
- Query validation, coercion, rendering, preparation and execution, including
  `q/with` relations (`clooq.core`, `clooq.relations`).
- Lossless JDBC readers and writers, key strategies and the JSON codec
  (`clooq.jdbc`, `clooq.keys`, `clooq.json`).
- Malli schemas for columns, rows, inserts, patches and results, plus test-data
  generation (`clooq.malli`, `clooq.malli.generator`).
