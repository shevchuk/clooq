# clooq

[![Clojars Project](https://img.shields.io/clojars/v/net.clojars.shevchuk/clooq.svg)](https://clojars.org/net.clojars.shevchuk/clooq)

jOOQ-style, schema-aware SQL for Clojure, built on
[HoneySQL](https://github.com/seancorfield/honeysql),
[next.jdbc](https://github.com/seancorfield/next-jdbc) and
[malli](https://github.com/metosin/malli).

clooq doesn't replace HoneySQL. It adds the part jOOQ is known for: **your database
schema becomes code and data**. One snapshot of the schema drives four things:

- generated table namespaces;
- checks on queries before they reach the database;
- encoding values on the way in and decoding them on the way out;
- malli schemas for API payloads, query results and test data.

> **The idea:** want the thinking before the code? [The idea behind clooq](background/idea.md)
> explains the problem clooq solves, how it works, and what it deliberately is not.

> **Version 0.0.2**: early; the API may still change. On Clojars as
> [`net.clojars.shevchuk/clooq`](https://clojars.org/net.clojars.shevchuk/clooq).

> **Database support:** PostgreSQL only, for now. See
> [Database support](background/should-you-use-it.md#database-support).

## A first look

```clojure
(require '[clooq.core :as q]
         '[myapp.db.users :as users]
         '[myapp.db.orders :as orders])

(def recent-spenders
  (q/select [users/email (q/as (q/sum orders/total) :spent)]
            (q/from users/table)
            (q/left-join orders/table (q/on-fk orders/table users/table))
            (q/where (q/> users/created-at (q/param :since))
                     (q/= users/status "active"))
            (q/group-by users/email)))

(q/execute! ds recent-spenders {:params {:since (java.time.Instant/parse "2026-01-01T00:00:00Z")}})
;; => [{:users/email "ann@x.io" :spent 30.50M} {:users/email "bob@x.io" :spent nil}]
;;    keys from the query, values decoded by the inferred schema:
;;    [:map [:users/email :string] [:spent [:maybe :clooq/decimal]]]
```

Read it from the top:

- **`users/email`, `users/table`, `orders/total` are ordinary vars.** clooq generates one
  namespace per table from your database. If a column is renamed or dropped, regenerating
  removes its var, and every use of it becomes an "unresolved var" error in the editor and
  the compiler.
- **`q/select`, `q/from`, `q/where` build data.** The result is a plain HoneySQL map.
  Nothing has touched the database yet, and you can print it, merge it with other
  fragments, or render it with `q/format`. (Render it with clooq, not `honey.sql/format`
  directly: the schema values inside it need clooq's checks and encoding first.)
- **`q/on-fk` writes the join condition** from the foreign key between the two tables.
- **`q/param`** marks a named parameter, bound when the query runs.
- **`q/execute!` does the rest:** it checks the query against the schema (types,
  columns in scope, NULLs), renders SQL with HoneySQL, runs it through next.jdbc, and
  decodes the values. The `Instant` goes in as a timestamp and `30.50M` comes back as a
  `BigDecimal`, because the column types say so. `spent` is `nil` for a user without
  orders, and clooq knew that it could be.

## Where to go next

- [Getting started](getting-started.md): add the dependency, generate the code, connect.
- [Tutorial](tutorial/index.md): your first queries, step by step, on a small example database.
- [SQL to clooq cookbook](cookbook/index.md): common SQL next to its clooq form.
- [Background](background/idea.md): why clooq exists and what it deliberately is not.
