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

## License

Copyright © 2026 Mike Shevchuk. Distributed under the Eclipse Public License 1.0, the
same license as Clojure. See [LICENSE](LICENSE).
