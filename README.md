# clooq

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

> **Version 0.0.1**: early and unpublished; the API may still change.
>
> **Database support:** PostgreSQL only, for now. See [Database support](#database-support).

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

## How it works

![How clooq works](docs/architecture.svg)

1. **Build time.** The live database is introspected into a snapshot
   (`schema.edn`), and table namespaces are generated from it. The drift check
   compares the database, the snapshot and the code in CI.
2. **Run time.** Your queries use the generated tables and columns. Each query is
   validated, coerced, rendered by HoneySQL and prepared once, then executed.
3. **The boundary.** The same column schemas check what you write, encode it for
   JDBC and decode what comes back, keyed and shaped as the query says.

Diagram source: [`docs/architecture.puml`](docs/architecture.puml).

## Database support

**PostgreSQL is the only supported database.** It's what clooq is tested against,
including property tests with every column type.

H2 is used in the test suite, in PostgreSQL compatibility mode, to run fast
tests without a server. It is not a supported target.

Other databases (MySQL, SQLite, SQL Server, …) aren't supported. The generic
parts would probably work: introspection through JDBC metadata, query building,
validation of names, scope and basic types. These parts assume PostgreSQL:

| Feature | PostgreSQL-specific because |
|---|---|
| Enums | Labels are read from `pg_enum`; values are sent as `CAST(? AS type)` |
| Arrays | `CAST(ARRAY[…] AS t[])` and PostgreSQL array literals for parameters |
| json / jsonb | `CAST(? AS jsonb)` |
| Result inference | SUM/AVG result types and the names of unaliased columns follow PostgreSQL's rules |
| Test data generators | Value ranges, precision and text rules are PostgreSQL's |

Supporting another database means one dialect implementation per row of this
table, plus a test suite against that database. It's on the roadmap, not done.

## Why not just HoneySQL?

HoneySQL is excellent at turning Clojure data into SQL, and clooq uses it for
exactly that. But HoneySQL has no idea what your database looks like. To HoneySQL,
`:users.email` is just a keyword. Nothing checks that the table `users` exists,
that it has a column `email`, or that the value you compare it with has the right
type. **Your code and your database can drift apart, and nothing tells you until
the query runs.**

A typical example: a migration renames `users.email` to `users.email_address`.

```clojure
;; With HoneySQL: compiles, renders, passes code review, ships.
(sql/format {:select [:users.email] :from [:users] :where [:= :users.id 42]})
;; It fails in production the first time this code path runs:
;; ERROR: column users.email does not exist
```

With clooq, the database schema is part of the code. You regenerate after the
migration, and the same mistake is caught three times before production:

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/= users/id 42)))
```

1. **In the editor and at compile time.** `users/email` is now an unresolved var.
   clj-kondo marks it, the compiler refuses it, and "find references" lists every
   place that used the old column.
2. **In CI.** `clooq.codegen/check!` compares the live database (for example one
   built from your migrations) with the snapshot and the generated code. A
   migration merged without regenerating fails the build and names the column.
3. **When the query is built.** Mistakes that are about types, not names, are
   reported before the query reaches the database, for example `(q/= users/id "42")`,
   a string longer than `varchar(255)`, NULL into a NOT NULL column, an enum label
   that no longer exists, or a required column missing from an INSERT.

Plain HoneySQL catches none of these drifts:

| The database changed… | Plain HoneySQL | clooq |
|---|---|---|
| A column was renamed or dropped | Runtime SQL error, in the code path that hits it | Unresolved var in the editor; drift check fails CI |
| A table was dropped | Runtime SQL error | Its generated namespace is deleted on regeneration: every `require` breaks |
| A NOT NULL column without default was added | Every INSERT that omits it fails at runtime | `:missing-required-columns` when the INSERT is built |
| A column's type changed (e.g. `int` → `uuid`) | Runtime SQL error, or a silent wrong cast | `:type-mismatch` where the value meets the column |
| An enum label was removed | Runtime error for rows using it | `:invalid-enum-value` listing the labels that still exist |
| `varchar(255)` became `varchar(50)` | Runtime "value too long", halfway through a transaction | `:value-too-long` before the transaction starts |
| A migration was merged without updating the code | Nothing notices | The drift check fails the build |

To get this with HoneySQL alone, you'd need integration tests that run every query
path against a database with the current schema. That's possible, but it's work,
and coverage is rarely complete. clooq gets the same assurance from the schema
itself, so it covers code that no test exercises.

Adopting clooq doesn't mean leaving HoneySQL. A clooq query *is* a HoneySQL map
with table and column values in it. A hand-written map that uses those values goes
through the same validation. Maps with plain keywords still work, but only the
parts that use clooq values are checked. Everything HoneySQL can render still
works, so you can move one query at a time.

**When HoneySQL alone is enough:** small schemas that change rarely, owned by the
same people who write the queries, with tests that run every query against a real
database. There, schema drift is cheap to notice anyway.

## How the check works

(The *Build time* part of the [diagram](#how-it-works).)

clooq checks a **real database**, not your migration scripts. It connects with
JDBC, reads the structure the database reports (plus enum labels on PostgreSQL),
and compares three things that must agree:

```
live database  ──introspect──>  resources/clooq/schema.edn  ──generate──>  src/myapp/db/*.clj
                                (the snapshot, in git)                     (generated vars, in git)
```

Your code refers to the generated vars. When a column disappears from the
database, regenerating removes its var, and every use of it becomes an unresolved
var for the compiler and clj-kondo.

`clooq.codegen/check!` compares the live database with the snapshot and the
generated code, writes nothing, and exits with status 1 on any difference:

```
clooq: generated code does NOT match the database (regenerate it with clooq.codegen/generate!):
  table without generated code: coupons (src/myapp/db/coupons.clj)
  generated code of a table that is gone: src/myapp/db/order_items.clj
  users (src/myapp/db/users.clj):
    column added: users.phone varchar(20) NOT NULL DEFAULT
    column dropped: age
  schema snapshot differs
```

It compares:
- **Tables:** present, missing or gone.
- **Columns:** name, type, size/precision, nullability, default, enum labels,
  array element type.
- **Keys:** primary, unique and foreign keys.
- **Generated files:** files that were edited by hand.

**What you check depends on which database you point it at:**

| Database | A passing check means |
|---|---|
| A fresh one, built from your migrations (CI) | The migrations in the repo and the code agree. **Use this one in CI.** |
| Your local dev database | Your code matches your database, including changes not in the migrations |
| Staging / production (read-only user) | The code matches what's deployed, so manual hotfixes and unapplied migrations show up |

To check migrations, apply them to an empty database and run the check:

```bash
createdb app_ci
your-migration-tool migrate --url postgresql://localhost/app_ci   # Flyway, Liquibase, migratus, ragtime, ...
clojure -X:postgres:check :jdbc-url '"jdbc:postgresql://localhost/app_ci"' :ns-prefix myapp.db
```

The database applies the migrations itself, so any migration tool and any DDL
works. The cost: generating and checking need a running database. Regenerating
from the snapshot (`clojure -X:codegen`) doesn't.

**Not covered:**
- Queries written with plain keywords (`:users.email`) and SQL inside `q/raw`.
- Check constraints, triggers, view definitions and permissions.
- Changes in meaning when the type stays the same (e.g. a column that now holds
  cents instead of euros).

From Clojure: `(codegen/check opts)` returns the result as data.
`(codegen/check! (assoc opts :exit? false))` throws instead of exiting, which
suits a test.

## Design principles

These are the rules the code follows. When they conflict with convenience,
they win.

1. **Information is data.** A query is a HoneySQL map. Tables and columns are
   records that print and read back as the data they are. The schema is an EDN
   snapshot. Nothing hides behind objects or custom printers.
2. **Maps are open.** Schemas accept keys they don't know, so a system can grow
   by adding things. Remove unknown keys at the boundary (malli's
   `strip-extra-keys-transformer`); don't reject them. Closed maps are opt-in.
3. **Keys mean the same thing everywhere.** One key strategy (`clooq.keys`)
   decides the keys of rows, result schemas, INSERT/UPDATE payloads and named
   schemas. Result keys come from the query, not from what a JDBC driver happens
   to report, so they are the same on every database.
4. **Separate steps, each a function of data.**
   `validate` → `coerce` → `render` → `prepare` → `execute!`. Each step can be
   called and inspected on its own; `format` is just their composition.
5. **Validation returns data.** `validate` returns every problem as a map
   (`:clooq/error`, `:message`, details). Throwing is the caller's choice
   (`validate!`).
6. **No meaning in metadata.** Two equal values render the same SQL. Selection
   shapes are settled when a query is built, and `q/as` is plain data.
7. **The database is a boundary, handled by schemas.** The same malli column schema
   does three jobs:
   - it validates what you write;
   - it encodes literals and parameters for JDBC;
   - it decodes what comes back, via `db-transformer`.

   Nothing is extended globally.
8. **Compile once, run many.** Prepared queries, validators, decoders, encoders
   and row readers are built once and reused. A clooq query should cost about
   what the hand-written next.jdbc call costs (see [Performance](#performance)).
9. **The snapshot is the source of truth.** The database is introspected into
   `resources/clooq/schema.edn`. Generated code is derived from the snapshot, and
   so is runtime use without codegen. The drift check compares all three.
10. **Change freely until 1.0.** Nobody depends on clooq yet, so the design is
    fixed rather than worked around. After 1.0, existing names keep their
    meaning: things are added, not changed.

## What else clooq checks and does

Beyond keeping code and database in sync:

| Problem | clooq |
|---|---|
| Table and column names typed by hand as keywords | Generated vars. A typo or a dropped column is an *unresolved var*, so the compiler and clj-kondo catch it |
| `[:= :users.id "42"]` fails only at runtime in the DB | `Type mismatch in [:= :users.id "42"]: users.id is bigint (numeric), but "42" is text`, raised where you build the query |
| `INSERT` with a string too long, a NULL into NOT NULL, an unknown enum label, a missing column | All problems are reported as data before the query runs |
| `[:= :age nil]` | Error with a hint to use `q/is-null` |
| A column from a table that isn't in FROM/JOIN | `Column orders.total is used, but orders is not in FROM/JOIN` |
| Enums, arrays, jsonb, timestamptz need casts and conversions | Done from the column type: `CAST(? AS mood)`, `CAST(ARRAY[?, ?] AS int4[])`, `Instant` in and out, json data in and out |
| You have to work out the result shape and its NULLs from outer joins yourself | `cm/result` infers it; `{:validate? true}` checks real rows against it |
| Multi-row INSERT with differing keys silently writes NULL over defaults | Missing values become `DEFAULT` |
| Join conditions written by hand | `q/on-fk` builds them from the foreign keys |
| Nested related rows mean either N+1 queries or hand-written grouping code | `q/with` fetches them through foreign keys with one query per relation |

## Should you use it?

clooq doesn't make SQL easier to write. HoneySQL already does that. What clooq changes
is **when you find out that your code and your database disagree** (see
[Why not just HoneySQL?](#why-not-just-honeysql)). The type checks and the
schema-driven boundary come on top of that.

**Good fit:**
- Large or shared schemas (100+ tables, migrations written by other people or services) where schema drift is a recurring problem.
- Database refactorings. Renaming a column becomes a linter-guided job, not grep and hope.
- CRUD APIs that want request validation, OpenAPI docs and test data from the same schema as the database.
- Teams coming from jOOQ who miss this workflow.

**Poor fit:**
- Databases other than PostgreSQL (see [Database support](#database-support)).
- Small apps with a dozen tables and good integration tests. Those tests already hit the DB, so clooq's errors would arrive only slightly earlier.
- Teams that prefer SQL in `.sql` files (HugSQL style).

**Honest limitations:**
- Type checks run when a query is *constructed*. That's before execution, but it's still runtime, not compile time. Only the unresolved-var check is truly static.
- In a hand-written HoneySQL map, HoneySQL's own rules apply. `{:select [(q/count)]}` means `count AS *`; use `[[(q/count)]]` or `q/as`. The `q/select` DSL handles this for you.

## Steps

```clojure
(def query (q/select [users/email] (q/from users/table)
                     (q/where (q/= users/status "blocked"))))

(q/validate query)  ;; => [] or [{:clooq/error :type-mismatch :message "..." ...} ...]
(q/coerce query)    ;; literals encoded for their columns, as data:
                    ;; {... :where [:= users/status [:cast "blocked" [:raw "user_status"]]]}
(q/render (q/coerce query))
;; => ["SELECT users.email FROM users WHERE users.status = CAST(? AS user_status)" "blocked"]
(q/format query)    ;; validate! + coerce + render

(def p (q/prepare (q/select [users/email] (q/from users/table)
                            (q/where (q/= users/id (q/param :id))))))
(q/execute-one! ds p {:params {:id 42}})  ;; validated, coerced and rendered once
```

`q/execute!` / `q/execute-one!` take a query map or a `Prepared`. Query maps are
prepared and cached. Options:
- `:params`: values for the named parameters.
- `:keys`: the key strategy.
- `:overrides`: `{column schema}`.
- `:decode? false`: get the values as read from JDBC.
- `:validate? true`: check the rows against the inferred schema.
- `:format`: HoneySQL options.
- Anything else is passed to next.jdbc.

## Two styles, one validator

The DSL in `clooq.core` builds ordinary HoneySQL maps. Plain HoneySQL data with
schema values in it goes through the same steps:

```clojure
(q/format {:select [users/email] :from [users/table] :where [:= users/id 1]})
;; => ["SELECT users.email FROM users WHERE users.id = ?" 1]
```

Composition works by merging fragments. `nil` fragments and `nil` conditions are dropped:

```clojure
(defn search [{:keys [min-age email-like]}]
  (q/query base-query
           (q/where (when min-age (q/>= users/age min-age))
                    (when email-like (q/like users/email email-like)))
           (q/limit 10)))
```

Aliases and self joins:

```clojure
(let [e (clooq.schema/aliased users/table :e)
      m (clooq.schema/aliased users/table :m)]
  (q/select [(clooq.schema/of e users/email) (q/as (clooq.schema/of m users/email) :manager)]
            (q/from e)
            (q/join m (q/on-fk e m))))
;; SELECT e.email, m.email AS manager FROM users AS e INNER JOIN users AS m ON e.manager_id = m.id
```

DML:

```clojure
(q/insert-into users/table {users/email "a@b.c" users/age 30}
               (q/on-conflict users/email) (q/do-update-set users/age))
(q/update users/table (q/set {users/status "blocked"}) (q/where (q/= users/id 7)))
(q/delete-from orders/table (q/where (q/< orders/total 0)) (q/returning orders/id))
```

## Related rows (`q/with`)

Relations come from the foreign keys clooq already knows; nothing is declared.
`q/with` fetches the rows related to every result row with **one extra query per
relation** (`WHERE fk IN (…)`, in chunks of 1000), never one per row, and attaches
them:
- **has-many** (the other table has a FK to this one): a vector of rows;
- **belongs-to** (this table has a FK to the other one): a row or `nil`.

```clojure
;; users with their orders (has-many), each order with its items (nested)
(q/execute! ds
  (q/select [users/email] (q/from users/table)
            (q/where (q/= users/status "active"))
            (q/with orders/table
                    {:query (q/query (q/where (q/> orders/total 10M))
                                     (q/order-by orders/placed-at :desc))
                     :with  [(q/with order-items/table)]})))
;; => [{:users/email "ann@x.io"
;;      :users/orders [{:orders/id 100 :orders/total 30.00M :orders/placed_at #inst ...
;;                      :orders/order_items [{:order_items/sku "A" ...} ...]}]}
;;     {:users/email "cid@x.io" :users/orders []}]
;; 3 queries in total, whatever the number of users and orders.

;; orders with their user (belongs-to: named after orders.user_id -> :orders/user)
(q/execute! ds (q/select [orders/id] (q/from orders/table)
                         (q/with users/table {:query (q/select [users/email])})))
;; => [{:orders/id 100 :orders/user {:users/email "ann@x.io"}} ...]

;; several FKs to the same table, or a self-reference: say which one
(q/with addresses/table {:fk "orders_ship_to_fkey" :as :ship-to})
(q/with users/table {:kind :one :as :manager})     ; users.manager_id -> users.id
(q/with users/table {:kind :many :as :reports})    ; the other direction
```

Things to know:
- **Link columns.** The columns the relation links on (`users.id`,
  `orders.user_id`) are selected automatically when you didn't select them. They
  are removed again afterwards, so rows have the shape you asked for.
- **Options.** `:query` is a fragment for the related rows: WHERE, ORDER BY,
  SELECT, LIMIT … (a LIMIT applies to all related rows together, not per parent).
  `:as` names the key, `:fk` / `:kind` pick the relation, `:with` nests further.
- **Keys, decoding and validation.** Related rows are decoded and keyed like any
  other rows. `cm/result` describes them: `[:vector row]` for has-many,
  `[:maybe row]` for belongs-to. With `{:validate? true}` the whole tree is checked.
- **Problems are data.** Missing or ambiguous relations, and errors in a
  relation's own query, show up in `q/validate` like other problems.
- **Composite foreign keys** match on all their columns.
- **GROUP BY.** A parent query with GROUP BY must select its link columns itself.

## Keys

```clojure
(q/execute! ds query {:keys :default})            ; :users/created_at (default)
(q/execute! ds query {:keys :unqualified})        ; :created_at
(q/execute! ds query {:keys :kebab})              ; :users/created-at
(q/execute! ds query {:keys :unqualified-kebab})  ; :created-at
(q/execute! ds query {:keys (clooq.keys/prefixed "myapp" clooq.keys/kebab)}) ; :myapp.users/created-at
```

The same option works for every schema function (`cm/row`, `cm/insert`, `cm/result`, …).
So rows and schemas always agree. INSERT/UPDATE maps accept keys in any of these
styles.

## The database boundary

| Column | Written as | Read as |
|---|---|---|
| timestamptz | `Instant` (sent as `OffsetDateTime`) | `Instant` |
| timestamp / date / time / timetz | `LocalDateTime` / `LocalDate` / `LocalTime` / `OffsetTime` | same, read without loss |
| enum | string, `CAST(? AS mood)`, checked against the labels | string |
| array | vector: `CAST(ARRAY[?, …] AS t[])`; a parameter is sent as a PG array literal | vector |
| json / jsonb | any Clojure data, sent as JSON text with a cast | Clojure data (keyword keys) |
| real | `Double` | `Double`, widened without float noise |
| numeric(p,s) | number, checked against p and s | `BigDecimal` |

JSON goes through jsonista, clojure.data.json or cheshire, whichever is on the
classpath, or a codec set with `clooq.json/set-codec!`.

## Code generation and the snapshot

```bash
# introspect -> resources/clooq/schema.edn -> src/myapp/db/*.clj
clojure -X:postgres:gen :jdbc-url '"jdbc:postgresql://localhost/app?user=app"' :ns-prefix myapp.db

# regenerate code from the snapshot, no database needed
clojure -X:codegen :ns-prefix myapp.db
```

Options:
- `:schemas`: which schemas to read.
- `:include` / `:exclude`: table-name regexes.
- `:snapshot`: the path (default `resources/clooq/schema.edn`).
- `:clean? false`: keep the files of dropped tables.

Without code generation, use the snapshot at runtime:

```clojure
(def db (clooq.schema/load-snapshot "clooq/schema.edn"))   ; classpath resource or file
(q/select [(s/col (db "users") :email)] (q/from (db "users")))
```

Generated namespaces are plain `def`s of the same data. Introspection uses JDBC
`DatabaseMetaData`, plus `pg_enum` on PostgreSQL. The `public`/`main`/`dbo`
schemas are rendered unqualified, other schemas become `myapp.db.<schema>.<table>`.

The drift check is described in [How the check works](#how-the-check-works).

## Malli

```clojure
(require '[clooq.malli :as cm])

(cm/insert users/table {:keys :unqualified})  ; API payload: required = NOT NULL without default
(cm/patch users/table)                        ; UPDATE payload
(cm/result recent-spenders)                   ; what the query returns, outer-join NULLs included
(cm/registry-for tables {:prefix "myapp.db"}) ; :myapp.db.users/row, /insert, /patch, /email, ...
```

Test data that PostgreSQL accepts, with unique keys respected:
`(clooq.malli.generator/sample-rows users/table 100)`. It needs test.check.

See [clooq.malli.md](clooq.malli.md) for the use cases and details.

## Performance

`clojure -M:test:perf` runs ratio-based performance tests (H2 in memory) and
prints a report. One run on a laptop:

| Scenario | Median |
|---|---|
| Fetch one row by primary key: next.jdbc | 5.0 µs |
| Fetch one row by primary key: clooq, prepared | 5.1 µs |
| Fetch one row by primary key: clooq, ad hoc query (cached) | 10.0 µs |
| Read 10,000 rows × 6 columns: next.jdbc `as-maps` | 5.57 ms |
| Read 10,000 rows × 6 columns: clooq, decoded | 5.86 ms |
| 500 users with their orders: a query per user (N+1) | 8.07 ms |
| 500 users with their orders: `q/with` (2 queries) | 1.43 ms |
| Validate + coerce + render a join/aggregate query | 54 µs |
| Bind the same query, prepared | 0.23 µs |
| Validate a result row: schema built each time / compiled and cached | 23.6 µs / 0.22 µs |

The tests assert ratios, not times:
- prepared clooq stays under 2× a hand-written next.jdbc call;
- reading and decoding stay under 3× next.jdbc;
- binding is more than 20× cheaper than rendering;
- cached validators are more than 20× faster than uncached ones;
- `q/with` is more than 2× faster than a query per row. That's measured in memory,
  where a query costs no network round trip; against a real server the gap grows
  with every row.

## Compared with Korma

[Korma](https://github.com/korma/Korma) was the earlier attempt to make SQL "tasty"
in Clojure: a DSL with entities and relations on clojure.java.jdbc. Its last
release, 0.5.0-RC1, came out in February 2018. The two libraries share a goal and
differ in nearly every design decision:

| | Korma | clooq |
|---|---|---|
| Core idea | Entities: ORM-style declarations of tables and relations | The database schema as data; SQL stays SQL |
| Where the schema comes from | Written by hand (`defentity`, `pk`, `fields`, `has-many`, …) | Introspected into an EDN snapshot; code generated from it |
| When code and DB disagree | At runtime, from the database | Unresolved var in the editor, plus a CI drift check |
| SQL generation | Its own engine, which has to cover every SQL feature itself | HoneySQL; anything it renders works, raw maps included |
| Query shape | Macros (`(select users (where {...}))`) | Plain HoneySQL maps; the DSL is functions |
| Type checks | None | Comparisons, assignments (malli schemas), scope, NULL; problems as data |
| Value conversion | Hand-written `prepare` / `transform` per entity | Derived from column types: one malli transformer, both directions |
| Result shapes | Unknown | Inferred per query, outer-join NULLs included; validated on request |
| Relations | Declared (`has-many`, `belongs-to`, `many-to-many`), fetched with `with` | Derived from foreign keys, fetched with `q/with`: one query per relation, nested, schema-checked; no many-to-many shortcut yet |
| Connections | Global `defdb` with a built-in C3P0 pool | Any next.jdbc connectable; no global state |
| JDBC layer | clojure.java.jdbc | next.jdbc |
| API schemas, test data | — | Insert/patch/result schemas, a named registry, generators |
| Databases | Many (MySQL, PostgreSQL, Oracle, …) | PostgreSQL only (H2 used in tests) |
| Maturity | Years of production use; unmaintained | New, no users yet |

Why Korma faded, and what clooq does about each reason:
1. **Its own SQL engine fell behind** on window functions, CTEs, upserts and
   dialects. clooq has no SQL engine of its own; that's HoneySQL's job.
2. **An ORM-style layer between you and SQL.** clooq keeps SQL visible and adds
   checks around it. A clooq query is still a HoneySQL map.
3. **Hand-declared entities drift from the database.** clooq derives everything
   from the database and checks for drift. The cost is a code-generation step,
   which Korma didn't need.
4. **Global configuration and macros** made Korma code hard to compose and test.
   clooq uses functions over data and has no global state.

What Korma still does better:
- **Faster to start:** `(defentity users)` and you're running. A clooq snapshot
  (`s/load-snapshot`) gets close, without code generation.
- **More databases**, and a connection pool included.
- **A many-to-many shortcut.** In clooq you nest two `q/with`s through the join table.

## Namespaces

| Namespace | What |
|---|---|
| `clooq.core` | DSL, `validate` / `coerce` / `render` / `prepare` / `execute!`, `with` |
| `clooq.relations` | Relations derived from foreign keys |
| `clooq.schema` | Table and column values, snapshots |
| `clooq.keys` | Key strategies |
| `clooq.malli` | Column/row/insert/patch/result schemas, `db-transformer`, named registry |
| `clooq.jdbc` | Row builder: per-column lossless readers, keys from the query |
| `clooq.json` | JSON codec |
| `clooq.introspect` / `clooq.codegen` | Schema reading, snapshot, code generation, drift check |
| `clooq.malli.generator` | Test data PostgreSQL accepts (needs `org.clojure/test.check`) |

## Development

All tooling comes from the Nix flake: JDK 21, Clojure CLI, clj-kondo and PostgreSQL 17.

```bash
nix develop            # or `direnv allow` (uses .envrc)
pg-up                  # local throwaway PostgreSQL cluster in ./.pg on port 54329
clojure -M:test        # unit tests, H2 end-to-end tests, PostgreSQL tests
clojure -M:test:perf   # performance tests
clj-kondo --lint src test perf
plantuml -tsvg docs/architecture.puml   # re-render the diagram
clojure -T:build jar   # target/clooq-0.0.1.jar (the version lives in build.clj)
pg-down
```

The PostgreSQL tests run only when `CLOOQ_PG_URL` is set. The dev shell sets it.
The tests recreate the `public` and `billing` schemas of that database.

## Status / roadmap

Done:
- introspection, snapshot and codegen
- SELECT / JOIN / WHERE / GROUP BY / HAVING / ORDER BY / LIMIT
- INSERT / UPDATE / DELETE / ON CONFLICT / RETURNING
- validation as data
- prepared queries with typed parameters
- the schema-driven DB boundary (java.time, enums, arrays, json)
- malli schemas for tables and results
- PostgreSQL-safe generators
- drift check
- related rows through foreign keys (`q/with`)
- performance tests

Next:
- [ ] FK-aware test data graphs
- [ ] Many-to-many shortcut for `q/with` (through a join table in one step)
- [ ] Per-parent limits in `q/with` (top N related rows per parent, via a window function)
- [ ] Check migrations without managing a database: start a throwaway PostgreSQL automatically, apply the migrations, run the check
- [ ] Other databases (MySQL, SQLite, …): a dialect for enums, arrays, json and result rules, plus a test suite per database
- [ ] clj-kondo hooks / exported config for richer static checks
- [ ] Window functions, CTE helpers, UNION in the DSL (they already work as raw HoneySQL data)
- [ ] reitit/OpenAPI example
