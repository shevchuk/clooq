# clooq

[![Clojars Project](https://img.shields.io/clojars/v/net.clojars.shevchuk/clooq.svg)](https://clojars.org/net.clojars.shevchuk/clooq)

jOOQ-style, schema-aware SQL for Clojure, built on
[HoneySQL](https://github.com/seancorfield/honeysql),
[next.jdbc](https://github.com/seancorfield/next-jdbc) and
[malli](https://github.com/metosin/malli).

clooq doesn't replace HoneySQL. It adds the part jOOQ is known for: **your database
schema becomes code and data**. From one schema snapshot: generated table vars, checks
before SQL reaches the database, values encoded and decoded by column type, and malli
schemas for payloads, results and test data.

```clojure
(q/execute! ds
  (q/select [users/email (q/as (q/sum orders/total) :spent)]
            (q/from users/table)
            (q/left-join orders/table (q/on-fk orders/table users/table))
            (q/where (q/= users/status "active"))
            (q/group-by users/email)))
```

## Documentation

**<https://shevchuk.github.io/clooq/>** - the source is in [`docs/`](docs/).

- [Getting started](https://shevchuk.github.io/clooq/getting-started/) - install, generate, connect
- [Tutorial](https://shevchuk.github.io/clooq/tutorial/) and [cookbook](https://shevchuk.github.io/clooq/cookbook/)
- [Moving from HoneySQL](https://shevchuk.github.io/clooq/migrating-from-honeysql/)
- [Guides](https://shevchuk.github.io/clooq/guides/how-queries-run/) - queries, relations, keys, Malli, the DB boundary
- [Design notes](https://shevchuk.github.io/clooq/design/principles/) - principles, performance, JSONB
- [Development](https://shevchuk.github.io/clooq/project/development/) - tests, tooling, releasing

## Install

```clojure
;; deps.edn
{:deps {net.clojars.shevchuk/clooq {:mvn/version "0.0.2"}}}
```

PostgreSQL only, for now.

## Why use clooq in the agentic programming era?

An agent that cannot see the database has to guess which columns exist and what types
they have. clooq puts the schema in the repository, so a wrong guess fails locally and
early.

Agents also change code quickly, often faster than a reviewer can read every query.
clooq is an additional guardrail at that pace: each query is checked against the schema
when the code compiles and again when the query is built, whether or not anyone reads
the diff. It complements tests and review and does not replace them.

- **The schema is in the repo.** The generated table namespaces and
  `resources/clooq/schema.edn` are ordinary files an agent can read. A misspelled or
  dropped column is an unresolved var, which the compiler and clj-kondo report before
  anything runs.
- **Errors are fast and structured.** A type mismatch, a missing required column or an
  invalid enum value throws an exception that carries `:clooq/error` data when the query
  is built, not a JDBC exception after a round trip to the database.
- **Refactors get a checklist.** After a migration, regenerate the code: every use of a
  dropped column stops compiling, which gives the agent an exact list of places to fix.
- **One schema at every layer.** `clooq.malli` derives insert, patch and result schemas
  from the same snapshot, so queries, coercion and API validation come from one source
  instead of three copies kept in sync by hand.
- **Drift is checked in CI.** `clojure -X:clooq/check`, run against a database built
  from your migrations, exits with status 1 when the database, the snapshot and the
  generated code disagree.

Two things to plan for:

- **Agents do not know clooq.** A new DSL has little or no training data behind it. Put
  the [cookbook](https://shevchuk.github.io/clooq/cookbook/) in the agent's context
  (`AGENTS.md`, `CLAUDE.md`, `.cursorrules`). Otherwise it falls back to plain HoneySQL
  keywords, which clooq does not check.
- **Regeneration is a step someone has to run.** After every migration, run
  `clojure -X:clooq/gen` against the migrated database, and say so in the agent's
  instructions. The drift check in CI catches the times it is forgotten.

The `:clooq/...` aliases are the ones defined in
[Getting started](https://shevchuk.github.io/clooq/getting-started/). The API may still
change before 1.0, and agent rules written for it need the same updates as the code.

For a greenfield service or a prototype written with heavy AI assistance, this is a
strong setup. If a pre-1.0 dependency is not an option, a similar loop is possible
without clooq: a schema dump in the repo or read-only access to a development database,
malli at the boundaries, and a fast integration test suite.

## License

Copyright © 2026 Mike Shevchuk. Distributed under the Eclipse Public License 1.0, the
same license as Clojure. See [LICENSE](LICENSE).
