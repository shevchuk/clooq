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

> **The idea:** want the thinking before the code? [docs/idea.md](docs/idea.md) explains the
> problem clooq solves, how it works, and what it deliberately is not (in short: the database
> schema becomes part of your Clojure code).
>
> **Version 0.0.2**: early; the API may still change. On Clojars as
> [`net.clojars.shevchuk/clooq`](https://clojars.org/net.clojars.shevchuk/clooq).
>
> **Database support:** PostgreSQL only, for now. See [Database support](#database-support).

## Contents

**Learn it, step by step**

1. [A first look](#a-first-look): one query, read line by line.
2. Why it exists: [Why not just HoneySQL?](#why-not-just-honeysql),
   [Why clooq is not an ORM](#why-clooq-is-not-an-orm), [Should you use it?](#should-you-use-it)
   and [Database support](#database-support).
3. [Getting started](#getting-started): add the dependency and generate the code.
4. [Tutorial: your first queries](#tutorial-your-first-queries): select, filter, aggregate, join,
   write, parameters, transactions, related rows, and what a mistake looks like.
5. [SQL to clooq cookbook](#sql-to-clooq-cookbook): about 90 SQL statements next to their clooq
   equivalents.
6. [Moving from HoneySQL to clooq](#moving-from-honeysql-to-clooq): convert an existing project one
   query at a time, and what changes when you do.

**Understand it**

- How queries run: [How clooq works](#how-clooq-works), [Steps](#steps),
  [Two styles, one validator](#two-styles-one-validator).
- Results and values: [Related rows](#related-rows-qwith), [Keys](#keys),
  [The database boundary](#the-database-boundary), [Malli](#malli),
  [What else clooq checks and does](#what-else-clooq-checks-and-does).
- The schema as code: [Code generation and the snapshot](#code-generation-and-the-snapshot),
  [How the check works](#how-the-check-works) (the CI drift check).
- Background: [Design principles](#design-principles), [Performance](#performance),
  [Compared with Korma](#compared-with-korma), [Namespaces](#namespaces).

**The project**

- [Development](#development), [Releasing](#releasing), [License](#license),
  [Status / roadmap](#status--roadmap).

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

## Why clooq is not an ORM

An ORM (object-relational mapper) turns database rows into objects and then manages those
objects for you: it gives them identity, tracks their changes, loads their relations on
access, saves whole object graphs, and usually hides the SQL behind an API. clooq does none
of that. It is closer to jOOQ than to Hibernate: a generated model of your schema, and
queries checked against it.

| What an ORM typically does | What clooq does instead |
|---|---|
| Turns rows into entity objects with an identity | Rows are **plain Clojure maps**. They are values: two rows with the same contents are equal, and nothing remembers where they came from. |
| Tracks changes and saves them for you | **Nothing is tracked.** Changing a map changes only the map. You write the statement: `(q/update users/table (q/set {...}) (q/where ...))`. |
| Loads related objects lazily, when you touch them | **Nothing loads on access.** Without `q/with` a row has no related rows. With it, you get one extra query per relation, and you asked for it. |
| Saves an object graph (a parent and its children) | **One statement writes to one table.** A parent and its children are separate statements in a transaction (example below). |
| Needs entities declared by hand | **Nothing is declared.** Tables, columns and relations are read from the database. |
| Hides SQL behind an object API | **SQL stays visible.** A query is a HoneySQL map, and `q/format` shows the SQL and parameters before anything runs. |
| Keeps a session or unit of work, often global | **No session, no global configuration.** Any next.jdbc connectable works, including a transaction. The only shared state is internal caches of compiled queries and schemas (`q/clear-caches!` empties them). |

Saving a parent with its children, without an object graph:

```clojure
(jdbc/with-transaction [tx ds]
  (let [user (q/execute-one! tx (q/insert-into users/table {users/email "fay@x.io" users/name "Fay"}
                                               (q/returning users/id)))
        id   (:users/id user)]
    (q/execute! tx (q/insert-into orders/table [{orders/user-id id orders/total 10.00M}
                                                {orders/user-id id orders/total 5.50M}]))))
```

Reading it back shows plain rows, with no hidden loading:

```clojure
(q/execute! ds (q/select [users/email orders/total] (q/from users/table)
                         (q/join orders/table (q/on-fk orders/table users/table))
                         (q/where (q/= users/id id)) (q/order-by orders/total)))
;; => [{:users/email "fay@x.io" :orders/total 5.50M}
;;     {:users/email "fay@x.io" :orders/total 10.00M}]
```

### What it shares with ORMs

Two things come close to what ORMs do, so be clear about them:
- **Mapping values.** clooq converts values between SQL and Clojure types by column type
  (`timestamptz` ↔ `Instant`, `jsonb` ↔ Clojure data, enums, arrays). That is the *mapping*
  half of "object-relational mapping", without objects. See
  [The database boundary](#the-database-boundary).
- **Knowing the relations.** It reads foreign keys and uses them for `q/on-fk` and
  `q/with`, which nests related rows under their parents. You still ask for each of them in
  the query, and the result is plain nested maps. See [Related rows](#related-rows-qwith).

### Why this matters

- **What you see is what runs.** There are no queries you didn't write, so no N+1 queries
  appear by surprise.
- **Nothing to get out of sync.** There is no session to flush, no detached or stale
  object, and no cache between your code and the database.
- **Results are data.** Rows print, compare, serialize and go straight into tests.
- **You keep SQL's power.** Anything HoneySQL can render still works, so window functions,
  CTEs and upserts are not limited by an object model.

The cost is that you do the work an ORM would do for you: you write the `UPDATE`, you decide
when to fetch related rows, and you order parent and child writes yourself. If you want that
done automatically, an ORM may suit you better; clooq is for people who want SQL, with the
schema checked.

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
| Arrays | `CAST(ARRAY[…] AS t[])`, or one PostgreSQL array literal `CAST(? AS t[])` when the vector is bound as a parameter |
| json / jsonb | `CAST(? AS jsonb)` |
| Result inference | SUM/AVG result types and the names of unaliased columns follow PostgreSQL's rules |
| Test data generators | Value ranges, precision and text rules are PostgreSQL's |

Supporting another database means one dialect implementation per row of this
table, plus a test suite against that database. It's on the roadmap, not done.

## Getting started

This section gets clooq into a project. The [tutorial](#tutorial-your-first-queries) after it
shows the everyday calls, and the [cookbook](#sql-to-clooq-cookbook) maps SQL you know to clooq.

clooq needs a **PostgreSQL** database (see [Database support](#database-support)),
a JDK and the Clojure CLI tools.

### 1. Add the dependency

clooq is on [Clojars](https://clojars.org/net.clojars.shevchuk/clooq). In your project's
`deps.edn`:

```clojure
{:deps {net.clojars.shevchuk/clooq {:mvn/version "0.0.2"}
        org.postgresql/postgresql   {:mvn/version "42.7.7"}}}  ; the JDBC driver
```

clooq needs Clojure 1.11 or newer. HoneySQL, next.jdbc, malli and clojure.data.json (the default
codec for json/jsonb columns) come in with clooq; the JDBC
driver is yours to choose. Add `org.clojure/test.check` to your test alias if you want
[generated test data](#malli).

To use a checkout instead (to try a change, for example), depend on its path:
`clooq/clooq {:local/root "../clooq"}`, or on a revision of the repository:
`io.github.shevchuk/clooq {:git/url "https://github.com/shevchuk/clooq" :git/sha "<sha>"}`.

### 2. Add aliases for generation and the drift check

The aliases in this repository's `deps.edn` belong to clooq itself. In your project,
define your own:

```clojure
{:aliases
 {:clooq/gen   {:exec-fn clooq.codegen/generate!
                :exec-args {:ns-prefix myapp.db :out-dir "src"}}
  :clooq/regen {:exec-fn clooq.codegen/generate-from-snapshot!   ; no database needed
                :exec-args {:ns-prefix myapp.db :out-dir "src"}}
  :clooq/check {:exec-fn clooq.codegen/check!
                :exec-args {:ns-prefix myapp.db :out-dir "src"}}}}
```

`:ns-prefix` is the namespace prefix of the generated code (`myapp.db.users`,
`myapp.db.orders`, ...). The JDBC driver and clooq must be on the classpath, which
they are when they're in the top-level `:deps`.

### 3. Generate the code from your database

Point it at a database whose schema is current (for example your local development
database):

```bash
clojure -X:clooq/gen :jdbc-url '"jdbc:postgresql://localhost/app?user=app"'
```

This writes two things. **Commit both.**

| File | What |
|---|---|
| `resources/clooq/schema.edn` | The snapshot of the schema |
| `src/myapp/db/<table>.clj` | One namespace per table, with a `table` var and one var per column |

`:schemas`, `:include` / `:exclude` (table-name regexes), `:snapshot` and
`:clean?` are described in [Code generation and the snapshot](#code-generation-and-the-snapshot).
Never edit the generated files by hand: the drift check reports edited files.

### 4. Create a datasource

Any next.jdbc connectable works:

```clojure
(require '[next.jdbc :as jdbc])

(def ds (jdbc/get-datasource {:dbtype "postgresql" :dbname "app" :user "app"}))
;; or a connection pool such as HikariCP, or a transaction
```

### 5. Keep it in sync

After every migration, regenerate the code and review the diff:

```bash
clojure -X:clooq/gen :jdbc-url '"jdbc:postgresql://localhost/app?user=app"'
```

A column that disappears from the database becomes an unresolved var in your code,
so the compiler and clj-kondo point at every place that used it.

In CI, apply your migrations to an empty database and run the drift check. It
writes nothing and exits with status 1 if the database, the snapshot and the
generated code disagree (see [How the check works](#how-the-check-works)):

```bash
createdb app_ci
your-migration-tool migrate --url postgresql://localhost/app_ci
clojure -X:clooq/check :jdbc-url '"jdbc:postgresql://localhost/app_ci"'
```

To get the generated code back without a database (a fresh checkout, a CI job that
only builds), run `clojure -X:clooq/regen` from the committed snapshot.

You can also skip code generation and read the snapshot at runtime; see
[Code generation and the snapshot](#code-generation-and-the-snapshot).

### Adopting it gradually

A clooq query is a HoneySQL map, so you don't have to convert everything at once.
Pass an existing map to `q/execute!`: it runs, but plain keywords aren't checked, and the
result values and keys can differ from next.jdbc's (see the migration section). Replace keywords with generated vars query by query, and those
queries get the checks.

[Moving from HoneySQL to clooq](#moving-from-honeysql-to-clooq) walks through it step by
step, including what changes in the results.

## Tutorial: your first queries

This tutorial builds up from one table to joins, writes and related rows. Every example
was run against a real PostgreSQL database, and the results shown are the real output.
For a quick lookup of a particular SQL construct, use the [cookbook](#sql-to-clooq-cookbook).

### The example database

A small shop. You can paste this into an empty PostgreSQL database to follow along.

```sql
CREATE TYPE order_status AS ENUM ('new', 'paid', 'shipped');

CREATE TABLE users (
  id         BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
  email      VARCHAR(255) NOT NULL UNIQUE,
  name       TEXT NOT NULL,
  age        INTEGER,
  status     TEXT NOT NULL DEFAULT 'active',
  manager_id BIGINT REFERENCES users(id),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE products (
  id    BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
  sku   VARCHAR(32) NOT NULL UNIQUE,
  name  TEXT NOT NULL,
  price NUMERIC(10,2) NOT NULL,
  tags  TEXT[] NOT NULL DEFAULT '{}',
  attrs JSONB
);

CREATE TABLE orders (
  id        BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
  user_id   BIGINT NOT NULL REFERENCES users(id),
  total     NUMERIC(10,2) NOT NULL,
  status    order_status NOT NULL DEFAULT 'new',
  placed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE order_items (
  order_id   BIGINT NOT NULL REFERENCES orders(id),
  line_no    INTEGER NOT NULL,
  product_id BIGINT NOT NULL REFERENCES products(id),
  quantity   INTEGER NOT NULL,
  PRIMARY KEY (order_id, line_no)
);
```

<details>
<summary>Sample data used for the results below</summary>

```sql
INSERT INTO users (id, email, name, age, status, manager_id, created_at) VALUES
 (1, 'ann@x.io', 'Ann', 30, 'active',  NULL, '2026-01-10T09:00:00Z'),
 (2, 'bob@x.io', 'Bob', 25, 'active',  1,    '2026-02-01T09:00:00Z'),
 (3, 'cid@x.io', 'Cid', 41, 'blocked', 1,    '2026-03-15T09:00:00Z'),
 (4, 'dee@x.io', 'Dee', NULL, 'active', 2,   '2026-04-20T09:00:00Z'),
 (5, 'eli@x.io', 'Eli', 19, 'active',  2,    '2026-05-05T09:00:00Z');
INSERT INTO products (id, sku, name, price, tags, attrs) VALUES
 (1, 'MUG-1',  'Mug',      8.50, '{kitchen,gift}', '{"color":"red","size":{"h":9}}'),
 (2, 'PEN-1',  'Pen',      1.20, '{office}',       '{"color":"blue"}'),
 (3, 'DESK-1', 'Desk',   199.00, '{office,big}',   NULL),
 (4, 'LAMP-1', 'Lamp',    35.00, '{}',             '{"color":"red"}');
INSERT INTO orders (id, user_id, total, status, placed_at) VALUES
 (1, 1,  17.00, 'paid',    '2026-02-01T10:00:00Z'),
 (2, 1, 199.00, 'shipped', '2026-03-01T10:00:00Z'),
 (3, 2,   2.40, 'new',     '2026-03-02T10:00:00Z'),
 (4, 2,  35.00, 'paid',    '2026-04-01T10:00:00Z'),
 (5, 3,   8.50, 'new',     '2026-04-02T10:00:00Z');
INSERT INTO order_items (order_id, line_no, product_id, quantity) VALUES
 (1,1,1,2),(2,1,3,1),(3,1,2,2),(4,1,4,1),(5,1,1,1);
SELECT setval(pg_get_serial_sequence('users','id'), 5);
SELECT setval(pg_get_serial_sequence('products','id'), 4);
SELECT setval(pg_get_serial_sequence('orders','id'), 5);
```

</details>

Generating the code (see [Getting started](#getting-started)) with `:ns-prefix myapp.db`
gives one namespace per table. Each has a `table` var and one var per column, with
underscores turned into dashes:

| Namespace | Vars |
|---|---|
| `myapp.db.users` | `table` `id` `email` `name` `age` `status` `manager-id` `created-at` |
| `myapp.db.orders` | `table` `id` `user-id` `total` `status` `placed-at` |
| `myapp.db.order-items` | `table` `order-id` `line-no` `product-id` `quantity` |
| `myapp.db.products` | `table` `id` `sku` `name` `price` `tags` `attrs` |

The examples in the tutorial and the cookbook assume these aliases:

```clojure
(require '[clooq.core :as q]
         '[clooq.schema :as s]
         '[next.jdbc :as jdbc]
         '[myapp.db.users :as users]
         '[myapp.db.orders :as orders]
         '[myapp.db.order-items :as order-items]
         '[myapp.db.products :as products])

(def ds (jdbc/get-datasource {:dbtype "postgresql" :dbname "shop" :user "postgres"}))
```

### 1. Select and from

`q/select` takes a vector of columns, then any number of clauses such as `q/from`.
It returns a query: plain data, nothing is sent to the database yet. `q/execute!` runs it.

```sql
SELECT email, age FROM users ORDER BY id
```

```clojure
(q/select [users/email users/age]
          (q/from users/table)
          (q/order-by users/id))
```

```clojure
;; (q/format query) => ["SELECT users.email, users.age FROM users ORDER BY users.id ASC"]
;; => [{:users/email "ann@x.io" :users/age 30}
;;     {:users/email "bob@x.io" :users/age 25}
;;     {:users/email "cid@x.io" :users/age 41}
;;     {:users/email "dee@x.io" :users/age nil}
;;     ... (5 rows in all)]
```

Three things to notice:
- The columns are the generated vars. A typo like `users/emial` doesn't compile.
- Rows are maps with **table-qualified keys** (`:users/email`), so columns of different
  tables can't clash in a join. [Keys](#keys) shows the other styles.
- `q/format` shows the SQL and the parameters without running anything. In the results
  below, the first comment line is what `q/format` returns for that query, and the
  rest is what `q/execute!` returns.

To select every column, pass the table itself:

```sql
SELECT * FROM users
```

```clojure
(q/select users/table (q/from users/table))
```

### 2. Filtering with where

`q/where` takes any number of conditions and joins them with AND. The comparison functions
are `q/=`, `q/not=`, `q/<`, `q/>`, `q/<=` and `q/>=`; combine them with `q/and`, `q/or` and `q/not`.

```sql
SELECT email FROM users WHERE status = 'active' AND age >= 21 ORDER BY id
```

```clojure
(q/select [users/email]
          (q/from users/table)
          (q/where (q/= users/status "active") (q/>= users/age 21))
          (q/order-by users/id))
```

```clojure
;; (q/format query) => ["SELECT users.email FROM users WHERE (users.status = ?) AND (users.age >= ?) ORDER BY users.id ASC" "active" 21]
;; => [{:users/email "ann@x.io"}
;;     {:users/email "bob@x.io"}]
```

Here are the other conditions. They are all covered with SQL beside them in the
[cookbook](#filtering-where):

| SQL | clooq |
|---|---|
| `a IN (1, 2, 3)` / `a NOT IN (...)` | `(q/in a [1 2 3])` / `(q/not-in a [...])` |
| `a BETWEEN 20 AND 35` | `(q/between a 20 35)` |
| `a LIKE 'x%'` / `a ILIKE 'x%'` | `(q/like a "x%")` / `(q/ilike a "x%")` |
| `a IS NULL` / `a IS NOT NULL` | `(q/is-null a)` / `(q/not-null a)` |
| `a = b OR c = d` | `(q/or (q/= a b) (q/= c d))` |
| `NOT (a = b)` | `(q/not (q/= a b))` |

Because `q/where` drops `nil` conditions, optional filters are one line each:

```sql
SELECT email FROM users WHERE age >= 21 AND name LIKE 'A%' ORDER BY id
```

```clojure
(let [search (fn [{:keys [min-age name-like]}]
               (q/select [users/email] (q/from users/table)
                         (q/where (when min-age (q/>= users/age min-age))
                                  (when name-like (q/like users/name name-like)))
                         (q/order-by users/id)))]
  (search {:min-age 21 :name-like "A%"}))
```

```clojure
(search {})   ;; no filters: no WHERE at all
```

### 3. Sorting, paging, distinct

```sql
SELECT email FROM users ORDER BY created_at DESC, id
```

```clojure
(q/select [users/email] (q/from users/table) (q/order-by users/created-at :desc users/id))
```

```sql
SELECT email FROM users ORDER BY id LIMIT 2 OFFSET 1
```

```clojure
(q/select [users/email] (q/from users/table) (q/order-by users/id) (q/limit 2) (q/offset 1))
```

`q/select-distinct` is `SELECT DISTINCT`. The cookbook has [all of these](#selecting).

### 4. Aggregates and grouping

The aggregate functions are `q/count` (no argument for `COUNT(*)`), `q/count-distinct`,
`q/sum`, `q/avg`, `q/min` and `q/max`. `q/as` names a result column, and the name becomes
its key in the result.

```sql
SELECT status, COUNT(*) AS n FROM users GROUP BY status ORDER BY status
```

```clojure
(q/select [users/status (q/as (q/count) :n)]
          (q/from users/table)
          (q/group-by users/status)
          (q/order-by users/status))
```

```clojure
;; (q/format query) => ["SELECT users.status, COUNT(*) AS n FROM users GROUP BY users.status ORDER BY users.status ASC"]
;; => [{:users/status "active" :n 4}
;;     {:users/status "blocked" :n 1}]
```

`q/having` filters groups; see the [cookbook](#aggregates-and-grouping).

### 5. Joins

`q/on-fk` builds the join condition from the foreign key between two tables, in either
direction. Nothing is declared by hand: clooq read the foreign keys from the database.

```sql
SELECT u.email, o.total FROM users u JOIN orders o ON o.user_id = u.id ORDER BY o.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/join orders/table (q/on-fk orders/table users/table))
          (q/order-by orders/id))
```

```clojure
;; (q/format query) => ["SELECT users.email, orders.total FROM users INNER JOIN orders ON orders.user_id = users.id ORDER BY orders.id ASC"]
;; => [{:users/email "ann@x.io" :orders/total 17.00M}
;;     {:users/email "ann@x.io" :orders/total 199.00M}
;;     {:users/email "bob@x.io" :orders/total 2.40M}
;;     {:users/email "bob@x.io" :orders/total 35.00M}
;;     ... (5 rows in all)]
```

`q/left-join`, `q/right-join` and `q/full-join` work the same way. A join can also take
explicit conditions, which are joined with AND. This sums a user's orders, and keeps users
without any:

```sql
SELECT u.email, SUM(o.total) AS spent
FROM users u LEFT JOIN orders o ON o.user_id = u.id
GROUP BY u.email ORDER BY u.email
```

```clojure
(q/select [users/email (q/as (q/sum orders/total) :spent)]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table))
          (q/group-by users/email)
          (q/order-by users/email))
```

```clojure
;; (q/format query) => ["SELECT users.email, SUM(orders.total) AS spent FROM users LEFT JOIN orders ON orders.user_id = users.id GROUP BY users.email ORDER BY users.email ASC"]
;; => [{:users/email "ann@x.io" :spent 216.00M}
;;     {:users/email "bob@x.io" :spent 37.40M}
;;     {:users/email "cid@x.io" :spent 8.50M}
;;     {:users/email "dee@x.io" :spent nil}
;;     ... (5 rows in all)]
```

`spent` is `nil` for Dee and Eli, the users without orders. clooq knows an outer-join
column can be NULL, and the inferred result schema says `[:maybe :clooq/decimal]`.
See [joins in the cookbook](#joins), including three- and four-table joins and self joins.

### 6. Changing data

`q/insert-into`, `q/update` and `q/delete-from` take the same clauses. `q/returning`
gives back columns of the changed rows. Without it, you get next.jdbc's update count.

```sql
INSERT INTO users (email, name, age) VALUES ('fay@x.io', 'Fay', 33) RETURNING id, status
```

```clojure
(q/execute! ds (q/insert-into users/table {users/email "fay@x.io" users/name "Fay" users/age 33}
                              (q/returning users/id users/status)))
;; => [{:users/id 6 :users/status "active"}]
```

```sql
UPDATE orders SET status = 'shipped' WHERE id = 3 RETURNING id, status
```

```clojure
(q/execute! ds (q/update orders/table (q/set {orders/status "shipped"}) (q/where (q/= orders/id 3))
                         (q/returning orders/id orders/status)))
;; => [{:orders/id 3 :orders/status "shipped"}]
```

```sql
DELETE FROM order_items WHERE order_id = 5
```

```clojure
(q/delete-from order-items/table (q/where (q/= order-items/order-id 5)))
```

Values are encoded by the column's type, so you write Clojure data: a vector for an
array column, a map for `jsonb`, a string for an enum label. See
[the database boundary](#the-database-boundary).

```sql
INSERT INTO products (sku, name, price, tags, attrs)
VALUES ('CUP-1', 'Cup', 4.00, ARRAY['kitchen'], '{"color": "white"}')
```

```clojure
(q/insert-into products/table {products/sku "CUP-1" products/name "Cup" products/price 4.00M
                               products/tags ["kitchen"]
                               products/attrs {:color "white"}})
```

Upserts, multi-row inserts and the rest are in the cookbook:
[insert](#insert), [update](#update), [delete](#delete).

### 7. Parameters and prepared queries

`q/param` marks a named parameter. A prepared query is validated, coerced and rendered
once, then reused with different values.

```sql
SELECT email FROM users WHERE age >= 20 ORDER BY id LIMIT 2
```

```clojure
(q/prepare (q/select [users/email] (q/from users/table)
                     (q/where (q/>= users/age (q/param :min)))
                     (q/order-by users/id)
                     (q/limit (q/param :n))))
```

```clojure
;; (:sql prepared) => "SELECT users.email FROM users WHERE users.age >= ? ORDER BY users.id ASC LIMIT ?"
;; => [{:users/email "ann@x.io"}
;;     {:users/email "bob@x.io"}]
```

`q/execute-one!` is like `q/execute!` but returns the first row, or `nil`:

```clojure
(q/execute-one! ds (q/select [users/email] (q/from users/table) (q/where (q/= users/id 2))))
;; => {:users/email "bob@x.io"}
```

### 8. Transactions

`ds` can be a next.jdbc transaction. Everything runs in it, and an exception rolls it back.

```clojure
(jdbc/with-transaction [tx ds]
  (q/execute! tx (q/insert-into users/table {users/email "fay@x.io" users/name "Fay"}))
  (q/execute! tx (q/update orders/table (q/set {orders/status "paid"}) (q/where (q/= orders/id 3))))
  (q/execute-one! tx (q/select [(q/count)] (q/from users/table))))
;; => {:count 6}
```

Mistakes in values are caught when a statement is built, so build your queries before you
open the transaction if you want them reported before any statement runs.

### 9. Related rows

`q/with` fetches rows related through foreign keys, nested as deep as you like, with **one
extra query per relation**, never one per row:

```clojure
(q/execute! ds
  (q/select [users/email]
            (q/from users/table)
            (q/where (q/in users/id [1 2]))
            (q/order-by users/id)
            (q/with orders/table
                    {:query (q/query (q/select [orders/id orders/total]) (q/order-by orders/id))
                     :with  [(q/with order-items/table
                                     {:query (q/select [order-items/product-id order-items/quantity])})]})))
;; => [{:users/email "ann@x.io"
;;      :users/orders [{:orders/id 1 :orders/total 17.00M
;;                      :orders/order_items [{:order_items/product_id 1 :order_items/quantity 2}]}
;;                     {:orders/id 2 :orders/total 199.00M
;;                      :orders/order_items [{:order_items/product_id 3 :order_items/quantity 1}]}]}
;;     {:users/email "bob@x.io"
;;      :users/orders [{:orders/id 3 :orders/total 2.40M
;;                      :orders/order_items [{:order_items/product_id 2 :order_items/quantity 2}]}
;;                     {:orders/id 4 :orders/total 35.00M
;;                      :orders/order_items [{:order_items/product_id 4 :order_items/quantity 1}]}]}]
;; 3 queries in total, however many users and orders there are.
```

[Related rows](#related-rows-qwith) covers belongs-to, several foreign keys to one
table, and limits.

### 10. When something is wrong

This is what clooq is for. These mistakes are reported with a clear message **before** the
query reaches the database. The DSL functions throw as soon as you call them:

```clojure
(q/= users/id "42")
;; throws: Type mismatch in [:= :users.id "42"]: users.id is bigint (numeric), but "42" is text

(q/insert-into users/table {users/age 30})
;; throws: INSERT into users is missing required (NOT NULL, no default) columns: email, name

(q/insert-into users/table {users/email (apply str (repeat 300 "x")) users/name "X"})
;; throws: Value too long for users.email varchar(255): 300 characters

(q/insert-into users/table {users/email "z@x.io" users/name nil})
;; throws: Cannot assign NULL to NOT NULL column users.name

(q/= orders/status "cancelled")
;; throws: Invalid value "cancelled" for enum column orders.status; allowed: new, paid, shipped

(q/= users/age nil)
;; throws: Comparison with NULL in [:= :users.age nil] is never true in SQL; use (q/is-null x) or (q/not-null x)

(q/format (q/select [orders/total] (q/from users/table)))
;; throws: Column orders.total is used, but orders is not in FROM/JOIN (in scope: users)

(q/select [users/emial] (q/from users/table))
;; does not compile: No such var: users/emial
```

Each exception carries the problems as data in `ex-data` (`:clooq/error`, `:message`, and
details). For query maps, including hand-written HoneySQL maps that use the generated
vars, `q/validate` returns the same problems as data without throwing:

```clojure
(q/validate {:select [users/id] :from [users/table] :where [:= users/id "42"]})
;; => [{:clooq/error :type-mismatch
;;      :message "Type mismatch in [:= :users.id \"42\"]: users.id is bigint (numeric), but \"42\" is text"
;;      ...}]
```

The same applies to changes in the database. After a migration, regenerate and the
compiler shows you every place that used a column that is gone; in CI the
[drift check](#how-the-check-works) fails the build when the code and the database disagree.

### Where to go next

- **Looking for a specific query?** The [cookbook](#sql-to-clooq-cookbook).
- **Want to know what each step does?** [How clooq works](#how-clooq-works) and [Steps](#steps).
- **Already have HoneySQL queries?** [Moving from HoneySQL to clooq](#moving-from-honeysql-to-clooq),
  and [Two styles, one validator](#two-styles-one-validator).
- **API payloads, OpenAPI, test data?** [Malli](#malli).
- **CI?** [How the check works](#how-the-check-works).

## SQL to clooq cookbook

Each entry shows the SQL you would write, then the clooq query that does the same. All of
them were run against PostgreSQL and checked to return the same rows as the SQL (writes
were checked by comparing the tables afterwards). They use the
[example database](#the-example-database) and the aliases from the [tutorial](#tutorial-your-first-queries).

How to read them:
- `q/execute!` runs any of these queries. `q/format` shows the SQL and parameters instead.
- Table-qualified column names are rendered for you (`users.email`).
- Values become parameters (`?`), and are encoded by the column type.
- The `FROM` clause is always written explicitly with `q/from`. `q/select` takes the columns first.
- Clauses can come in any order; `q/select`, `q/update` and the others merge them.

Jump to: [Selecting](#selecting) · [Filtering](#filtering-where) ·
[Expressions and functions](#expressions-and-functions) ·
[Aggregates](#aggregates-and-grouping) · [Joins](#joins) ·
[Subqueries and CTEs](#subqueries-and-ctes) · [Set operations](#set-operations) ·
[Window functions and PostgreSQL features](#window-functions-and-postgresql-features) ·
[Parameters](#parameters) · [Insert](#insert) · [Update](#update) · [Delete](#delete) ·
[What clooq rejects](#what-clooq-rejects) · [Where the DSL ends](#where-the-dsl-ends)


### Selecting

Columns, aliases, ordering and paging.

**Every column: pass the table**

```sql
SELECT * FROM users
```

```clojure
(q/select users/table (q/from users/table))
```

**Some columns**

```sql
SELECT email, age FROM users
```

```clojure
(q/select [users/email users/age] (q/from users/table))
```

**Column alias**

```sql
SELECT email AS login FROM users
```

```clojure
(q/select [(q/as users/email :login)] (q/from users/table))
```

**DISTINCT**

```sql
SELECT DISTINCT status FROM users
```

```clojure
(q/select-distinct [users/status] (q/from users/table))
```

**ORDER BY, several keys and directions**

```sql
SELECT email FROM users ORDER BY created_at DESC, id
```

```clojure
(q/select [users/email] (q/from users/table) (q/order-by users/created-at :desc users/id))
```

**LIMIT and OFFSET**

```sql
SELECT email FROM users ORDER BY id LIMIT 2 OFFSET 1
```

```clojure
(q/select [users/email] (q/from users/table) (q/order-by users/id) (q/limit 2) (q/offset 1))
```

### Filtering (WHERE)

Several conditions in `q/where` are joined with AND; `nil` conditions are dropped.

**Equality**

```sql
SELECT email FROM users WHERE status = 'active'
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/= users/status "active")))
```

**Not equal**

```sql
SELECT email FROM users WHERE status <> 'active'
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/not= users/status "active")))
```

**AND (several conditions in one `q/where`)**

```sql
SELECT email FROM users WHERE status = 'active' AND age >= 21
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/= users/status "active") (q/>= users/age 21)))
```

**OR**

```sql
SELECT email FROM users WHERE age < 21 OR status = 'blocked'
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/or (q/< users/age 21) (q/= users/status "blocked"))))
```

**NOT, with AND and OR**

```sql
SELECT email FROM users WHERE NOT (status = 'blocked') AND (age < 21 OR age > 28)
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/not (q/= users/status "blocked"))
                   (q/or (q/< users/age 21) (q/> users/age 28))))
```

**IN a list**

```sql
SELECT email FROM users WHERE id IN (1, 2, 3)
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/in users/id [1 2 3])))
```

**NOT IN a list**

```sql
SELECT email FROM users WHERE id NOT IN (1, 2, 3)
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/not-in users/id [1 2 3])))
```

**BETWEEN**

```sql
SELECT email FROM users WHERE age BETWEEN 20 AND 35
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/between users/age 20 35)))
```

**LIKE**

```sql
SELECT email FROM users WHERE email LIKE '%@x.io'
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/like users/email "%@x.io")))
```

**ILIKE**

```sql
SELECT email FROM users WHERE name ILIKE 'a%'
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/ilike users/name "a%")))
```

**IS NULL**

```sql
SELECT email FROM users WHERE age IS NULL
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/is-null users/age)))
```

**IS NOT NULL**

```sql
SELECT email FROM users WHERE age IS NOT NULL
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/not-null users/age)))
```

**Timestamps: pass an `Instant`**

```sql
SELECT email FROM users WHERE created_at >= TIMESTAMPTZ '2026-03-01T00:00:00Z'
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/>= users/created-at (java.time.Instant/parse "2026-03-01T00:00:00Z"))))
```

**Enum columns: pass the labels as strings; clooq adds the cast**

```sql
SELECT id, total FROM orders WHERE status IN ('new', 'paid')
```

```clojure
(q/select [orders/id orders/total] (q/from orders/table)
          (q/where (q/in orders/status ["new" "paid"])))
```

**Optional filters: `nil` conditions disappear**

```sql
SELECT email FROM users WHERE age >= 21 AND name LIKE 'A%' ORDER BY id
```

```clojure
(let [search (fn [{:keys [min-age name-like]}]
               (q/select [users/email] (q/from users/table)
                         (q/where (when min-age (q/>= users/age min-age))
                                  (when name-like (q/like users/name name-like)))
                         (q/order-by users/id)))]
  (search {:min-age 21 :name-like "A%"}))
```

**The same function with no filters: no WHERE**

```sql
SELECT email FROM users ORDER BY id
```

```clojure
(let [search (fn [{:keys [min-age name-like]}]
               (q/select [users/email] (q/from users/table)
                         (q/where (when min-age (q/>= users/age min-age))
                                  (when name-like (q/like users/name name-like)))
                         (q/order-by users/id)))]
  (search {}))
```

### Expressions and functions

Anything HoneySQL can write is allowed in a selection; `q/call` calls a SQL function, a vector is an expression.

**COALESCE**

```sql
SELECT COALESCE(age, 0) AS age FROM users
```

```clojure
(q/select [(q/as (q/coalesce users/age 0) :age)] (q/from users/table))
```

**SQL functions with `q/call`**

```sql
SELECT lower(email) AS email, upper(name) AS shout, length(name) AS len FROM users
```

```clojure
(q/select [(q/as (q/call :lower users/email) :email)
           (q/as (q/call :upper users/name) :shout)
           (q/as (q/call :length users/name) :len)]
          (q/from users/table))
```

**Arithmetic: a HoneySQL vector**

```sql
SELECT id, age + 1 AS next_age FROM users
```

```clojure
(q/select [users/id (q/as [:+ users/age 1] :next_age)] (q/from users/table))
```

**CASE WHEN**

```sql
SELECT email, CASE WHEN age >= 21 THEN 'adult' ELSE 'minor' END AS kind FROM users
```

```clojure
(q/select [users/email
           (q/as [:case (q/>= users/age 21) "adult" :else "minor"] :kind)]
          (q/from users/table))
```

**String concatenation**

```sql
SELECT name || ' <' || email || '>' AS label FROM users
```

```clojure
(q/select [(q/as [:|| users/name " <" users/email ">"] :label)] (q/from users/table))
```

**CAST**

```sql
SELECT CAST(age AS text) AS age_text FROM users
```

```clojure
(q/select [(q/as [:cast users/age :text] :age_text)] (q/from users/table))
```

**Arithmetic on an aggregate**

```sql
SELECT SUM(total) * 2 AS double_total FROM orders
```

```clojure
(q/select [(q/as [:* (q/sum orders/total) 2] :double_total)] (q/from orders/table))
```

**Array operators: `q/raw` for SQL clooq has no function for**

```sql
SELECT sku FROM products WHERE tags @> ARRAY['office']
```

```clojure
(q/select [products/sku] (q/from products/table)
          (q/where [:raw "products.tags @> ARRAY['office']"]))
```

**JSON operators: `q/raw`**

```sql
SELECT sku, attrs->>'color' AS color FROM products WHERE attrs->>'color' = 'red'
```

```clojure
(q/select [products/sku (q/as (q/raw "products.attrs->>'color'") :color)]
          (q/from products/table)
          (q/where (q/= (q/raw "products.attrs->>'color'") "red")))
```

### Aggregates and grouping

Aggregate calls are `q/count`, `q/count-distinct`, `q/sum`, `q/avg`, `q/min`, `q/max`.

**COUNT(*)**

```sql
SELECT COUNT(*) FROM users
```

```clojure
(q/select [(q/count)] (q/from users/table))
```

**COUNT(column) and COUNT(DISTINCT ...)**

```sql
SELECT COUNT(age) AS with_age, COUNT(DISTINCT status) AS statuses FROM users
```

```clojure
(q/select [(q/as (q/count users/age) :with_age)
           (q/as (q/count-distinct users/status) :statuses)]
          (q/from users/table))
```

**MIN, MAX, AVG, SUM**

```sql
SELECT MIN(age) AS youngest, MAX(age) AS oldest, AVG(age) AS mean, SUM(age) AS total FROM users
```

```clojure
(q/select [(q/as (q/min users/age) :youngest)
           (q/as (q/max users/age) :oldest)
           (q/as (q/avg users/age) :mean)
           (q/as (q/sum users/age) :total)]
          (q/from users/table))
```

**GROUP BY**

```sql
SELECT status, COUNT(*) AS n FROM users GROUP BY status
```

```clojure
(q/select [users/status (q/as (q/count) :n)] (q/from users/table) (q/group-by users/status))
```

**GROUP BY with HAVING**

```sql
SELECT user_id, SUM(total) AS spent FROM orders GROUP BY user_id HAVING SUM(total) > 20
```

```clojure
(q/select [orders/user-id (q/as (q/sum orders/total) :spent)]
          (q/from orders/table)
          (q/group-by orders/user-id)
          (q/having (q/> (q/sum orders/total) 20)))
```

### Joins

`q/on-fk` builds the join condition from a foreign key (pass the key name if there are several between two tables).

**INNER JOIN on a foreign key**

```sql
SELECT u.email, o.total FROM users u JOIN orders o ON o.user_id = u.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/join orders/table (q/on-fk orders/table users/table)))
```

**INNER JOIN with explicit conditions (joined with AND)**

```sql
SELECT u.email, o.total FROM users u JOIN orders o ON o.user_id = u.id AND o.total > 10
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/join orders/table (q/= orders/user-id users/id) (q/> orders/total 10)))
```

**LEFT JOIN**

```sql
SELECT u.email, o.total FROM users u LEFT JOIN orders o ON o.user_id = u.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table)))
```

**LEFT JOIN ... IS NULL: rows without a match**

```sql
SELECT u.email FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.id IS NULL
```

```clojure
(q/select [users/email]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table))
          (q/where (q/is-null orders/id)))
```

**LEFT JOIN with an extra condition in ON**

```sql
SELECT u.email, o.total FROM users u LEFT JOIN orders o ON o.user_id = u.id AND o.status = 'paid'
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/left-join orders/table
                       (q/on-fk orders/table users/table)
                       (q/= orders/status "paid")))
```

**RIGHT JOIN**

```sql
SELECT u.email, o.total FROM users u RIGHT JOIN orders o ON o.user_id = u.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/right-join orders/table (q/on-fk orders/table users/table)))
```

**FULL JOIN**

```sql
SELECT u.email, o.total FROM users u FULL JOIN orders o ON o.user_id = u.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/full-join orders/table (q/on-fk orders/table users/table)))
```

**CROSS JOIN: HoneySQL data in the query**

```sql
SELECT u.id AS user_id, p.id AS product_id FROM users u CROSS JOIN products p
```

```clojure
(q/select [(q/as users/id :user_id) (q/as products/id :product_id)]
          (q/from users/table)
          {:cross-join [products/table]})
```

**Four tables**

```sql
SELECT u.email, p.name, i.quantity
FROM users u
JOIN orders o ON o.user_id = u.id
JOIN order_items i ON i.order_id = o.id
JOIN products p ON p.id = i.product_id
WHERE o.status = 'paid'
```

```clojure
(q/select [users/email products/name order-items/quantity]
          (q/from users/table)
          (q/join orders/table (q/on-fk orders/table users/table))
          (q/join order-items/table (q/on-fk order-items/table orders/table))
          (q/join products/table (q/on-fk order-items/table products/table))
          (q/where (q/= orders/status "paid")))
```

**Join, aggregate, group**

```sql
SELECT u.email, SUM(o.total) AS spent
FROM users u LEFT JOIN orders o ON o.user_id = u.id
GROUP BY u.email
```

```clojure
(q/select [users/email (q/as (q/sum orders/total) :spent)]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table))
          (q/group-by users/email))
```

**All columns of a table plus an aggregate**

```sql
SELECT u.*, COUNT(o.id) AS n FROM users u LEFT JOIN orders o ON o.user_id = u.id GROUP BY u.id
```

```clojure
(q/select [users/table (q/as (q/count orders/id) :n)]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table))
          (q/group-by users/id))
```

**Self join: `s/aliased` and `s/of`**

```sql
SELECT e.email, m.email AS manager FROM users e JOIN users m ON e.manager_id = m.id
```

```clojure
(let [e (s/aliased users/table :e)
      m (s/aliased users/table :m)]
  (q/select [(s/of e users/email) (q/as (s/of m users/email) :manager)]
            (q/from e)
            (q/join m (q/on-fk e m))))
```

### Subqueries and CTEs

A query is a value, so it can be an argument: in `q/in`, `q/exists`, a selection or `q/from`.

**IN (subquery)**

```sql
SELECT email FROM users WHERE id IN (SELECT user_id FROM orders WHERE total > 100)
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/in users/id
                         (q/select [orders/user-id] (q/from orders/table)
                                   (q/where (q/> orders/total 100))))))
```

**EXISTS (correlated)**

```sql
SELECT u.email FROM users u
WHERE EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id AND o.status = 'paid')
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/exists (q/select [1] (q/from orders/table)
                                       (q/where (q/= orders/user-id users/id)
                                                (q/= orders/status "paid"))))))
```

**NOT EXISTS**

```sql
SELECT u.email FROM users u
WHERE NOT EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id)
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/not (q/exists (q/select [1] (q/from orders/table)
                                              (q/where (q/= orders/user-id users/id)))))))
```

**Scalar subquery in the selection**

```sql
SELECT u.email, (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id) AS order_count FROM users u
```

```clojure
(q/select [users/email
           (q/as (q/select [(q/count)] (q/from orders/table)
                           (q/where (q/= orders/user-id users/id)))
                 :order_count)]
          (q/from users/table))
```

**Subquery in FROM (plain keywords for the derived columns)**

```sql
SELECT t.user_id, t.spent FROM (SELECT user_id, SUM(total) AS spent FROM orders GROUP BY user_id) t WHERE t.spent > 20
```

```clojure
(q/select [:t.user_id :t.spent]
          (q/from [(q/select [orders/user-id (q/as (q/sum orders/total) :spent)]
                             (q/from orders/table) (q/group-by orders/user-id))
                   :t])
          (q/where [:> :t.spent 20]))
```

**WITH (common table expression)**

```sql
WITH spenders AS (SELECT user_id, SUM(total) AS spent FROM orders GROUP BY user_id)
SELECT u.email, spenders.spent FROM users u JOIN spenders ON spenders.user_id = u.id
```

```clojure
(q/select [users/email :spenders.spent]
          (q/with-cte :spenders
            (q/select [orders/user-id (q/as (q/sum orders/total) :spent)]
                      (q/from orders/table) (q/group-by orders/user-id)))
          (q/from users/table)
          (q/join :spenders [:= :spenders.user_id users/id]))
```

**WITH ... VALUES (rows as a CTE)**

`q/values` is the VALUES clause fragment, for a CTE body or a hand-written INSERT
(`q/insert-into` takes the rows directly).

```sql
WITH pairs AS (VALUES (1, 'a'), (2, 'b')) SELECT * FROM pairs
```

```clojure
(q/query {:with [[:pairs (q/values [1 "a"] [2 "b"])]]}
         (q/select [:*]) (q/from :pairs))
```

### Set operations

Not in the DSL: write them as HoneySQL data, with clooq queries inside. `q/execute!` accepts them.

**UNION**

```sql
SELECT email FROM users WHERE status = 'blocked' UNION SELECT email FROM users WHERE age < 21
```

```clojure
{:union [(q/select [users/email] (q/from users/table) (q/where (q/= users/status "blocked")))
         (q/select [users/email] (q/from users/table) (q/where (q/< users/age 21)))]}
```

**UNION ALL**

```sql
SELECT id FROM users UNION ALL SELECT user_id FROM orders
```

```clojure
{:union-all [(q/select [users/id] (q/from users/table))
             (q/select [orders/user-id] (q/from orders/table))]}
```

**INTERSECT**

```sql
SELECT id FROM users INTERSECT SELECT user_id FROM orders
```

```clojure
{:intersect [(q/select [users/id] (q/from users/table))
             (q/select [orders/user-id] (q/from orders/table))]}
```

**EXCEPT**

```sql
SELECT id FROM users EXCEPT SELECT user_id FROM orders
```

```clojure
{:except [(q/select [users/id] (q/from users/table))
          (q/select [orders/user-id] (q/from orders/table))]}
```

### Window functions and PostgreSQL features

Also HoneySQL data. Note the `:over` form: a vector of `[expression window alias]`.

**ROW_NUMBER() OVER (PARTITION BY ...)**

```sql
SELECT user_id, id, ROW_NUMBER() OVER (PARTITION BY user_id ORDER BY placed_at DESC) AS rn FROM orders
```

```clojure
(q/select [orders/user-id orders/id
           [:over [[:row_number] {:partition-by [orders/user-id]
                                  :order-by [[orders/placed-at :desc]]} :rn]]]
          (q/from orders/table))
```

**DISTINCT ON**

```sql
SELECT DISTINCT ON (user_id) user_id, id, total FROM orders ORDER BY user_id, placed_at DESC
```

```clojure
(q/query {:select-distinct-on [[orders/user-id] orders/user-id orders/id orders/total]}
         (q/from orders/table)
         (q/order-by orders/user-id (q/raw "placed_at") :desc))
```

**FOR UPDATE**

```sql
SELECT id FROM users WHERE id = 1 FOR UPDATE
```

```clojure
(q/select [users/id] (q/from users/table) (q/where (q/= users/id 1)) {:for [:update]})
```

### Parameters

`q/param` names a value that is supplied when the query runs. Use `q/prepare` to validate and render once.

**One named parameter**

```sql
SELECT email FROM users WHERE id = 2
```

```clojure
(q/prepare (q/select [users/email] (q/from users/table) (q/where (q/= users/id (q/param :id)))))
```

**Several parameters, including LIMIT**

```sql
SELECT email FROM users WHERE age >= 20 ORDER BY id LIMIT 2
```

```clojure
(q/prepare (q/select [users/email] (q/from users/table)
                     (q/where (q/>= users/age (q/param :min)))
                     (q/order-by users/id)
                     (q/limit (q/param :n))))
```

### Insert

Rows are maps from column to value. A vector of maps inserts several rows. Missing columns use their defaults.

**One row**

```sql
INSERT INTO users (email, name) VALUES ('fay@x.io', 'Fay')
```

```clojure
(q/insert-into users/table {users/email "fay@x.io" users/name "Fay"})
```

**RETURNING**

```sql
INSERT INTO users (email, name, age) VALUES ('fay@x.io', 'Fay', 33) RETURNING id, status
```

```clojure
(q/insert-into users/table {users/email "fay@x.io" users/name "Fay" users/age 33}
               (q/returning users/id users/status))
```

**Several rows in one statement**

```sql
INSERT INTO users (email, name) VALUES ('fay@x.io', 'Fay'), ('gus@x.io', 'Gus')
```

```clojure
(q/insert-into users/table [{users/email "fay@x.io" users/name "Fay"}
                            {users/email "gus@x.io" users/name "Gus"}])
```

**Enum column: the label as a string**

```sql
INSERT INTO orders (user_id, total, status) VALUES (2, 10.00, 'paid')
```

```clojure
(q/insert-into orders/table {orders/user-id 2 orders/total 10.00M orders/status "paid"})
```

**Array and jsonb columns: vector and map**

```sql
INSERT INTO products (sku, name, price, tags, attrs)
VALUES ('CUP-1', 'Cup', 4.00, ARRAY['kitchen'], '{"color": "white"}')
```

```clojure
(q/insert-into products/table {products/sku "CUP-1" products/name "Cup" products/price 4.00M
                               products/tags ["kitchen"]
                               products/attrs {:color "white"}})
```

**INSERT ... SELECT: HoneySQL data; the column list uses plain keywords**

```sql
INSERT INTO users (email, name) SELECT sku || '@shop.io', name FROM products WHERE price < 10
```

```clojure
(q/query {:insert-into [[users/table [:email :name]]
                        (q/select [(q/as [:|| products/sku "@shop.io"] :email) products/name]
                                  (q/from products/table)
                                  (q/where (q/< products/price 10)))]})
```

**ON CONFLICT DO NOTHING**

```sql
INSERT INTO users (email, name) VALUES ('ann@x.io', 'Another Ann') ON CONFLICT (email) DO NOTHING
```

```clojure
(q/insert-into users/table {users/email "ann@x.io" users/name "Another Ann"}
               (q/on-conflict users/email) (q/do-nothing))
```

**ON CONFLICT DO UPDATE (sets the columns from the new row)**

```sql
INSERT INTO users (email, name, age) VALUES ('ann@x.io', 'Ann', 31)
ON CONFLICT (email) DO UPDATE SET age = EXCLUDED.age
```

```clojure
(q/insert-into users/table {users/email "ann@x.io" users/name "Ann" users/age 31}
               (q/on-conflict users/email) (q/do-update-set users/age))
```

**Several rows with ON CONFLICT: every row is upserted**

```sql
INSERT INTO users (email, age) VALUES ('a@b.c', 1), ('d@e.f', 2)
ON CONFLICT (email) DO UPDATE SET age = EXCLUDED.age
```

```clojure
(q/insert-into users/table [{users/email "a@b.c" users/age 1}
                            {users/email "d@e.f" users/age 2}]
               (q/on-conflict users/email) (q/do-update-set users/age))
```

### Update

`q/set` takes a map of column to value or expression. Without `q/where`, every row is updated.

**One column**

```sql
UPDATE users SET status = 'blocked' WHERE id = 2
```

```clojure
(q/update users/table (q/set {users/status "blocked"}) (q/where (q/= users/id 2)))
```

**Several columns**

```sql
UPDATE users SET status = 'blocked', age = 26 WHERE email = 'bob@x.io'
```

```clojure
(q/update users/table
          (q/set {users/status "blocked" users/age 26})
          (q/where (q/= users/email "bob@x.io")))
```

**Expression: `age = age + 1`**

```sql
UPDATE users SET age = age + 1 WHERE age IS NOT NULL
```

```clojure
(q/update users/table (q/set {users/age [:+ users/age 1]}) (q/where (q/not-null users/age)))
```

**RETURNING**

```sql
UPDATE orders SET status = 'shipped' WHERE id = 3 RETURNING id, status
```

```clojure
(q/update orders/table (q/set {orders/status "shipped"}) (q/where (q/= orders/id 3))
          (q/returning orders/id orders/status))
```

**Array function**

```sql
UPDATE products SET tags = array_append(tags, 'sale') WHERE sku = 'PEN-1'
```

```clojure
(q/update products/table
          (q/set {products/tags [:array_append products/tags "sale"]})
          (q/where (q/= products/sku "PEN-1")))
```

**WHERE ... IN (subquery)**

```sql
UPDATE orders SET status = 'paid' WHERE user_id IN (SELECT id FROM users WHERE status = 'blocked')
```

```clojure
(q/update orders/table
          (q/set {orders/status "paid"})
          (q/where (q/in orders/user-id
                         (q/select [users/id] (q/from users/table)
                                   (q/where (q/= users/status "blocked"))))))
```

**UPDATE ... FROM: `{:from [...]}` as a fragment**

```sql
UPDATE orders SET status = 'paid' FROM users WHERE orders.user_id = users.id AND users.status = 'blocked'
```

```clojure
(q/update orders/table
          (q/set {orders/status "paid"})
          {:from [users/table]}
          (q/where (q/= orders/user-id users/id) (q/= users/status "blocked")))
```

### Delete

**DELETE with a condition**

```sql
DELETE FROM order_items WHERE order_id = 5
```

```clojure
(q/delete-from order-items/table (q/where (q/= order-items/order-id 5)))
```

**RETURNING**

```sql
DELETE FROM order_items WHERE quantity > 1 RETURNING order_id, line_no
```

```clojure
(q/delete-from order-items/table (q/where (q/> order-items/quantity 1))
               (q/returning order-items/order-id order-items/line-no))
```

**DELETE ... USING: `{:using [...]}` as a fragment**

```sql
DELETE FROM order_items USING orders WHERE order_items.order_id = orders.id AND orders.status = 'new'
```

```clojure
(q/delete-from order-items/table
               {:using [orders/table]}
               (q/where (q/= order-items/order-id orders/id) (q/= orders/status "new")))
```

### What clooq rejects

These are the same mistakes, one per line. They throw when you build or format the
query, so they never reach the database. See also [the tutorial](#10-when-something-is-wrong).

| You write | clooq says |
|---|---|
| `(q/= users/id "42")` | `Type mismatch in [:= :users.id "42"]: users.id is bigint (numeric), but "42" is text` |
| `(q/insert-into users/table {users/age 30})` | `INSERT into users is missing required (NOT NULL, no default) columns: email, name` |
| `(q/insert-into users/table {users/email <300 chars> users/name "X"})` | `Value too long for users.email varchar(255): 300 characters` |
| `(q/insert-into users/table {users/email "z@x.io" users/name nil})` | `Cannot assign NULL to NOT NULL column users.name` |
| `(q/= orders/status "cancelled")` | `Invalid value "cancelled" for enum column orders.status; allowed: new, paid, shipped` |
| `(q/= users/age nil)` | `Comparison with NULL in [:= :users.age nil] is never true in SQL; use (q/is-null x) or (q/not-null x)` |
| `(q/format (q/select [orders/total] (q/from users/table)))` | `Column orders.total is used, but orders is not in FROM/JOIN (in scope: users)` |
| `(q/select [users/emial] ...)` | compile error: `No such var: users/emial` |


### Where the DSL ends

clooq's functions build HoneySQL maps, so anything HoneySQL can render works, and you can
mix both. Know what is checked:
- **Checked:** the clooq vars you use, wherever they appear (even inside a plain
  vector): that the column exists, and that its table is in `FROM`/`JOIN`. Also comparisons
  (`q/=`, or a hand-written `[:= users/id "42"]`), assignment values (`q/set`, inserts):
  types, NULLs, enum labels, lengths and required columns.
- **Not checked:** plain keywords (`:nonexistent` renders as written), `q/raw` SQL, and the
  types inside arithmetic or function expressions (`[:+ users/age "x"]` renders). HoneySQL
  renders those, and the database is the one to complain.
- **No function in `clooq.core` (yet), so write HoneySQL data:** `UNION`/`INTERSECT`/`EXCEPT`,
  window functions (`:over`), `DISTINCT ON`, `FOR UPDATE`, `CROSS JOIN`, `UPDATE ... FROM`,
  `DELETE ... USING`, and `INSERT ... SELECT`. The examples above show each one.
- **JSON operators:** `->`, `->>` and `@>` have to go through `q/raw`: this HoneySQL version
  renders `[:->> a b]` as a function call, not as an operator.
- **PostgreSQL only.** `RETURNING`, `ON CONFLICT`, casts and `ILIKE` are PostgreSQL syntax.

## Moving from HoneySQL to clooq

You don't have to rewrite anything at once. A clooq query is a HoneySQL map, and for the
same query the SQL is the same, so you can move **one query at a time** and keep the rest
as it is. Two things change as you go, and it helps to keep them apart:

1. **How you name things:** keywords (`:user`, `:email`) become generated vars
   (`user/table`, `user/email`). This is where the checks come from.
2. **How you run them:** `honey.sql/format` plus `next.jdbc/execute!` becomes
   `q/execute!`. This is where **the result values change** (see
   [Step 4](#step-4-switch-execution-and-fix-the-callers)).

The examples below use a small example project built on HoneySQL, next.jdbc and
PostgreSQL, with a schema reduced to what the examples need:

```sql
CREATE TABLE "user" (
  id         SERIAL PRIMARY KEY,
  email      TEXT NOT NULL UNIQUE,
  password   TEXT NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,   -- no time zone
  token      TEXT NOT NULL DEFAULT encode(gen_random_bytes(32), 'base64'));

CREATE TABLE device (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  ext_device_id TEXT UNIQUE,
  name          TEXT,
  location      TEXT,
  last_message  JSONB,
  created_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  user_id       INTEGER REFERENCES "user"(id));

CREATE TABLE observation (
  id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  device_id         UUID NOT NULL REFERENCES device(id),
  observations      JSONB NOT NULL,
  event_type        TEXT NOT NULL,
  payload_timestamp TIMESTAMP NOT NULL,
  ingested_at       TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP);
```

The example project has a helper that every query goes through. That is typical, and it is
the place where the switch happens:

```clojure
(def ^:private sql-params
  {:builder-fn jdbc-rs/as-unqualified-kebab-maps
   :return-keys true})

(defn exec-one! [db query]
  (jdbc/execute-one! db (honey/format query {:quoted true}) sql-params))
```

### What stays the same, and what doesn't

| | Moving to clooq |
|---|---|
| The SQL | **Same.** A plain HoneySQL map gives the identical SQL through `q/format` and `honey.sql/format`. With vars, columns come out table-qualified (`"user"."email"`). |
| Query shape | **Same.** Still a map: you can merge, print and test it. Maps built with `honey.sql.helpers` and plain keywords work as they are. |
| HoneySQL format options | **Kept**, through `:format`: `{:format {:quoted true}}`. |
| Result keys | **You choose** with `:keys`, so the same `:unqualified-kebab` is possible. |
| Result value types | **Change**, see [Step 4](#step-4-switch-execution-and-fix-the-callers). |
| Mistakes | Found when the query is built, not when it runs. |
| `SELECT *` | Becomes the column list known at generation time. |
| `ON CONFLICT ... DO UPDATE` | Check what you set: [Step 5](#step-5-things-that-change-meaning). |

### Step 1: Generate the code. Nothing else changes

Follow [Getting started](#getting-started): add the dependency, define the aliases,
generate, and commit `resources/clooq/schema.edn` and the generated namespaces.
Nothing uses them yet, so behaviour is unchanged.

For the example project the generated namespaces are `myapp.db.user`, `myapp.db.device` and
`myapp.db.observation`. A table called `user` is no problem as a namespace; it is a
reserved word in the SQL, which [Step 5](#step-5-things-that-change-meaning) comes back to.

```clojure
(require '[clooq.core :as q]
         '[clooq.schema :as s]
         '[myapp.db.user :as user]
         '[myapp.db.device :as device]
         '[myapp.db.observation :as observation])
```

### Step 2: Put a second helper next to the old one

Keep the old helper for queries you haven't converted. Add one for converted queries.
The options of the old one map directly:

| HoneySQL + next.jdbc | clooq |
|---|---|
| `{:builder-fn as-unqualified-kebab-maps}` | `{:keys :unqualified-kebab}` |
| `{:builder-fn as-unqualified-maps}` | `{:keys :unqualified}` |
| next.jdbc's default qualified keys | `{:keys :default}` (the default) |
| `(honey/format query {:quoted true})` | `{:format {:quoted true}}` |
| `{:return-keys true}` | not needed: `q/returning` returns the columns |

```clojure
(defn exec-one!   [db query] (jdbc/execute-one! db (honey/format query {:quoted true}) sql-params))  ; old, unchanged

(defn q-exec-one! [db query] (q/execute-one! db query {:keys :unqualified-kebab :format {:quoted true}}))
(defn q-exec!     [db query] (q/execute!     db query {:keys :unqualified-kebab :format {:quoted true}}))
```

Don't send unconverted maps through the new helper. They run, but their results change
anyway, and without the checks (see [Step 4](#step-4-switch-execution-and-fix-the-callers)).
Converted queries go to the new helper, the rest stay on the old one. When none are left,
delete the old helper.

### Step 3: Convert one query

Each query has three forms. You can stop at any of them, and every one runs.

```clojure
;; 1. HoneySQL, as it is today
(exec-one! db {:select [:id :email :token]
               :from [:user]
               :where [:= :email email]})

;; 2. Half-converted: still a HoneySQL map, with generated vars instead of keywords
(q-exec-one! db {:select [user/id user/email user/token]
                 :from [user/table]
                 :where [:= user/email email]})

;; 3. The clooq functions
(q-exec-one! db (q/select [user/id user/email user/token]
                          (q/from user/table)
                          (q/where (q/= user/email email))))
```

Form 2 is the quick one: it's a search and replace, and it already gives you the
unresolved-var check, the scope check and the type checks on `[:= ...]` conditions. The
generated SQL of form 2 and 3 is identical, and it returned the same rows as form 1.

Cheat sheet:

| HoneySQL | clooq |
|---|---|
| `:user` in `:from` | `user/table`, or `(q/from user/table)` |
| `:email`, `:user.email` | `user/email` |
| `[:user :u]` | `(s/aliased user/table :u)`, and `(s/of u user/email)` for its columns ([example](#joins)) |
| `{:select [:*] ...}` | `(q/select user/table ...)`: all the table's columns |
| `:returning [:*]` | `(q/returning user/table)` |
| `{:name n :location l}` in `:set` or `:values` | `{device/name n device/location l}` |
| `[:= :a b]`, `[:and ...]`, `[:in ...]` | `(q/= a b)`, `(q/and ...)`, `(q/in ...)`, or keep the vectors |
| `[:lift (->jsonb m)]` | `m`: just the Clojure data |
| `[:cast x :my_enum]` for enums, arrays | not needed |
| `:order-by [[:ingested_at :desc]]` | `(q/order-by observation/ingested-at :desc)` |
| `[:inline x]`, `[:raw s]`, functions | unchanged (`q/call`, `q/raw`) |

A converted write from the example project (the `payload_timestamp` argument is a
`LocalDateTime`, see Step 4):

```clojure
;; before
(exec-one! db {:insert-into :observation
               :values [{:device_id device-id
                         :observations [:lift (->jsonb observations)]
                         :event_type event-type
                         :payload_timestamp payload-timestamp}]
               :returning [:*]})

;; after
(q-exec-one! db (q/insert-into observation/table
                               {observation/device-id device-id
                                observation/observations observations
                                observation/event-type event-type
                                observation/payload-timestamp payload-timestamp}
                               (q/returning observation/table)))
```

Which queries first? The ones that gain most: those with enums, arrays or `jsonb`,
inserts and updates with many columns, and queries on tables that change often.

### Step 4: Switch execution and fix the callers

This is where code outside the query can break, because the **values change**. They are
decoded by the column type (see [The database boundary](#the-database-boundary)):

| Column | Before (next.jdbc) | clooq |
|---|---|---|
| `timestamp` (no time zone) | `java.sql.Timestamp` | `java.time.LocalDateTime` |
| `timestamptz` | `java.sql.Timestamp` | `java.time.Instant` |
| `jsonb` / `json` | `PGobject` | Clojure data, keyword keys |
| arrays | `PgArray` | a vector |
| `uuid`, integers, text | unchanged | unchanged |

What to do about it:
- **Delete the hand-written conversions** that this replaces: `PGobject` construction and
  reading, `[:lift ...]` for json, helpers like `pg-json->map`, casts for enums and
  arrays, and the `PGobject` imports. In a project that wrote these by hand, that can touch
  several namespaces.
- **Check the callers of changed types.** A response encoder or a date formatter that
  expected `Timestamp` now receives `LocalDateTime` or `Instant`.
- **Don't pass an `Instant` to a `timestamp` (no time zone) column.** clooq rejects it:
  `Invalid value #object[java.time.Instant ...] for observation.payload_timestamp timestamp:
  ["should be a local date time"]`. Pass a `LocalDateTime`, or change the column to
  `timestamptz`.
- **Pass real UUIDs, not strings,** to `uuid` columns. `(q/= device/id "not-a-uuid")` is
  rejected with a type mismatch; use `(java.util.UUID/fromString s)`.

### Step 5: Things that change meaning

These are the cases where the converted query runs, but not exactly as before:

1. **`ON CONFLICT ... DO UPDATE`.** `(q/do-update-set device/name)` writes the *new*
   value (`SET "name" = EXCLUDED."name"`). A HoneySQL map such as
   `:do-update-set {:name :device.name}` renders `SET "name" = "device"."name"`, which
   keeps the stored value. That is a common trick to make `RETURNING` work on an
   existing row. Upserting `"changed"` over a row named `"Dev 1"`, the map form
   left `Dev 1`, and `q/do-update-set` made it `changed`. To keep the old behaviour, pass
   the map as a fragment:

   ```clojure
   (q-exec-one! db (q/insert-into device/table {device/ext-device-id ext-id device/name ext-id}
                                  (q/on-conflict device/ext-device-id)
                                  {:do-update-set {:name :device.name}}
                                  (q/returning device/table)))
   ```

2. **Reserved words as table names.** A table called `user` renders unquoted
   (`SELECT user.id FROM user`), and PostgreSQL rejects it:
   `syntax error at or near "."`. Pass the same option you pass to HoneySQL today:
   `{:format {:quoted true}}`. Put it in the helper and you're done.
3. **`SELECT *` becomes a column list.** `(q/select user/table ...)` selects the columns
   that existed when you generated the code. After a migration that adds a column,
   regenerate; the [drift check](#how-the-check-works) tells you when you forgot.
4. **Don't render a clooq query with `honey.sql/format` directly.** It contains schema
   values that clooq has to check and encode first. Use `q/format`, `q/render` or
   `q/execute!`.
5. **Plain-keyword maps through `q/execute!`.** It works, but nothing is checked, keys
   follow the query text, and the values differ from both worlds: `jsonb` comes back as a
   JSON *string* (not a `PGobject`, not data). That is why Step 2 keeps two helpers.
6. **`honey.sql.helpers` and clooq vars don't mix.** A bare var is a map, so
   `(h/select user/id user/email)` takes it for the query being built and produces a broken
   map. Helpers with plain keywords are fine. For a query built with helpers, convert it to
   the clooq functions (form 3 in Step 3), which also accept HoneySQL fragments:
   `(q/query helper-built-map (q/where (q/= user/email email)))`.
7. **Update and delete without `RETURNING`** still return next.jdbc's
   `{:next.jdbc/update-count n}`, as before.

### Step 6: Lock it in

When the last query is converted:
- delete the old helper, and the requires it needed (`honey.sql`, `PGobject`, any
  `next.jdbc.date-time` setup you only had for these conversions);
- add the [drift check](#how-the-check-works) to CI, against a database built from your
  migrations;
- regenerate after every migration. A column that is gone becomes an unresolved var in
  the code that used it.

### What can stay as HoneySQL

Anything clooq has no function for stays a HoneySQL map, with generated vars inside
(`UNION`, window functions, `DISTINCT ON`, `FOR UPDATE`, `UPDATE ... FROM`,
`INSERT ... SELECT`; see [Where the DSL ends](#where-the-dsl-ends)). Those queries still
get the name, scope and comparison checks wherever they use vars, and run through the same
helper. Only the parts written as plain keywords or `q/raw` are unchecked.

### Going back

Every converted query is independent. To undo one, restore its map and send it through
the old helper again. Nothing else depends on it: the generated code and the snapshot are
extra files, and clooq never changes your schema.

### Checklist

- [ ] Code and snapshot generated and committed; drift check passing locally
- [ ] Helper(s) with `:keys` and `:format` options chosen to match the old ones
- [ ] One query converted, results compared with the old query
- [ ] Callers checked for `Timestamp` → `LocalDateTime`/`Instant`, `PGobject` → data,
      `PgArray` → vector
- [ ] Hand-written json, enum and array conversions for converted queries deleted
- [ ] Every `ON CONFLICT ... DO UPDATE` reviewed (EXCLUDED or not)
- [ ] Reserved-word table names covered by `{:format {:quoted true}}`
- [ ] Drift check in CI; regeneration part of your migration workflow

## How clooq works

![How clooq works](docs/architecture.svg)

1. **Build time.** The live database is introspected into a snapshot
   (`schema.edn`), and table namespaces are generated from it. The drift check
   compares the database, the snapshot and the code in CI.
2. **Run time.** Your queries use the generated tables and columns. Each query is
   validated, coerced, rendered by HoneySQL and prepared once, then executed.
3. **The boundary.** The same column schemas check what you write, encode it for
   JDBC and decode what comes back, keyed and shaped as the query says.

Diagram source: [`docs/architecture.puml`](docs/architecture.puml).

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
prepared and cached by their shape: values next to a column (comparisons, `LIKE`, `IN`, `BETWEEN`,
`SET`, `VALUES`, `DO UPDATE SET`) and `LIMIT`/`OFFSET` become parameters, so a new value reuses the
cached query. A value that meets no column (`[:= [:lower users/email] "x"]`) stays part of the
cached shape: for such queries with many different values, use `q/prepare` and `q/param`. Options:
- `:params`: values for the named parameters.
- `:keys`: the key strategy. Queries are cached per strategy: define a function once with `def`
  (a new `fn` at every call never hits the cache; `clooq.keys/prefixed` with the same arguments
  returns the same function).
- `:overrides`: `{column schema}`.
- `:decode? false`: skip decoding by the result schema; values come as clooq's row reader produces
  them (java.time, vectors, json as text, for json columns and json expressions alike).
- `:validate? true`: check the rows against the inferred schema.
- `:format`: HoneySQL options. With `{:inline true}` values are written into the SQL text:
  nothing is lifted into a parameter, and a named parameter is an error (`q/prepare` has no
  value for it yet).
- Anything else is passed to next.jdbc.

`q/format` also takes the values of named parameters, as HoneySQL's `:params`:
`(q/format query {:params {:id 1}})`.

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
  `orders.user_id`) are selected again under private aliases, read through those
  (never through the columns' own keys, which can collide), and removed afterwards,
  so rows have the shape you asked for.
- **`q/execute-one!`** limits the parent query to one row (unless it has a LIMIT), so
  related rows are fetched for that row only.
- **Options.** `:query` is a fragment for the related rows: WHERE, ORDER BY,
  SELECT, LIMIT … (a LIMIT applies to all related rows together, not per parent).
  `:as` names the key, `:fk` / `:kind` pick the relation, `:with` nests further.
- **Keys, decoding and validation.** Related rows are decoded and keyed like any
  other rows. `cm/result` describes them: `[:vector row]` for has-many,
  `[:maybe row]` for belongs-to. With `{:validate? true}` the whole tree is checked.
- **Problems are data.** Missing or ambiguous relations, and errors in a
  relation's own query, show up in `q/validate` like other problems.
- **Composite foreign keys** match on all their columns.
- **GROUP BY and DISTINCT.** A parent query with GROUP BY must group by its link columns.
  `q/with` on a `SELECT DISTINCT` (or `DISTINCT ON`) query is an error
  (`:distinct-with-relations`): the link columns it selects would change which rows are
  distinct. The query needs a `:select` (`:with-needs-select`): the link columns are added to it.
- **Key clashes.** If a relation's key is also the key of a selected column (selecting
  `post.author` and `(q/with author)`), it's an error (`:relation-key-conflict`); name the
  relation with `:as`; so is giving two relations the same key.
- **Query shapes.** The list of link values is padded to the next power of two (the last value
  repeated), so queries for 1 to 1000 parents use a handful of cached shapes. Ad hoc `IN` lists
  of 3 to 1024 values are padded the same way.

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
styles (`:manager-id`, `:managerId`, `:addr-1` for a column `addr1`), and they are rendered
as the real column name.

A table outside the default schema is named with its schema: `audit.users` gives
`:audit.users/id`, so it can't collide with `users`. A strategy function receives that
name as its `table` argument.

A prepared query fixes `:keys`, `:overrides` and `:format` when it is made: pass them to
`q/prepare`. Passing a different value to `q/execute!` is an error; passing the same value
(or one that means the same, like `{:keys :default}` or `{:format {}}`) is fine.

## The database boundary

| Column | Written as | Read as |
|---|---|---|
| timestamptz | `Instant` (sent as `OffsetDateTime`) | `Instant` |
| timestamp / date / time / timetz | `LocalDateTime` / `LocalDate` / `LocalTime` / `OffsetTime` | same, read without loss |
| enum | string, `CAST(? AS mood)`, checked against the labels | string |
| array | vector (nested for more dimensions). `q/format` and `q/prepare` render a literal as `CAST(ARRAY[?, …] AS t[])`; `q/execute!` of a query map and named parameters send the vector as one PG array literal, `CAST(? AS t[])`. The stored value is the same. A vector that holds a column or an expression always stays `ARRAY[…]` | vector, each element read like a column of its type (bytea elements as byte arrays) |
| json / jsonb | any Clojure data, sent as JSON text with a cast | Clojure data (keyword keys) |
| real | `Double` | `Double`, widened without float noise |
| numeric(p,s) | number, checked against p and s | `BigDecimal` |
| bit(n) / varbit, and arrays of them | a string of 0s and 1s, sent as `CAST(? AS varbit)` (`varbit[]` for arrays) | string |
| money | a string or a number, sent as `CAST(? AS money)`; compared with a string or a number the same way | string (the text form depends on the server's locale) |

Values PostgreSQL accepts are accepted as written: any number for a float column, a `BigInt`
for an integer column, an `OffsetDateTime`, `ZonedDateTime` or `java.util.Date` for timestamptz.
Lengths count characters as PostgreSQL does (an emoji is one).

Known limits: a `bit(n)[]` column can be written but not compared with a literal (PostgreSQL has
no operator for `bit[] = varbit[]`); json elements of arrays with two or more dimensions are read as JSON text (one
dimension is decoded); a map next to a json column is always data, so a subquery written as a
bare map can't be compared with or assigned to a json column (wrap it in `[:raw ...]`); a plain
`java.util.Date` can't be compared with a `timestamp` or `date` column (the driver can't bind it:
use a `LocalDateTime`, a `java.sql.Timestamp` or an `Instant` for timestamptz). Arrays of three or
more dimensions are read from their text when the driver's result set can't read them.

JSON goes through jsonista or cheshire when one is on the classpath, otherwise through
clojure.data.json, which comes with clooq; or through a codec set with `clooq.json/set-codec!`.
Namespaced keys keep their namespace (`:user/id` is stored as `"user/id"`), and sets are
stored as arrays.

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

## Code generation and the snapshot

```bash
# introspect -> resources/clooq/schema.edn -> src/myapp/db/*.clj
clojure -X:clooq/gen :jdbc-url '"jdbc:postgresql://localhost/app?user=app"' :ns-prefix myapp.db

# regenerate code from the snapshot, no database needed
clojure -X:clooq/regen :ns-prefix myapp.db
```

Options:
- `:schemas`: which schemas to read.
- `:include` / `:exclude`: table-name regexes.
- `:snapshot`: the path (default `resources/clooq/schema.edn`).
- `:table-types`: JDBC table types to read (default `["TABLE" "PARTITIONED TABLE" "VIEW"]`; add
  `"MATERIALIZED VIEW"` or `"FOREIGN TABLE"` to read those).
- `:clean?`: delete the generated files of tables that are gone. On by default, off when
  `:include`, `:exclude`, `:schemas` or `:table-types` limit what was read (the other files
  belong to tables that were just not read).

A run that limits what is read updates only its tables in the snapshot, drops the tables of the
part it read that are gone, and keeps the others, so a later `generate-from-snapshot!` still knows
every table. Two details: the snapshot doesn't tell a table from a partitioned table, so a
`:table-types` run removes dropped tables only when it names both `"TABLE"` and
`"PARTITIONED TABLE"`; and a run without `:partitions? true` removes partitions that an earlier
run with it had added. With no snapshot yet, the one it writes
is marked `:partial?`, and generating from a partial snapshot deletes nothing unless you pass
`:clean? true`.

Tables whose names map to the same namespace (`UserRoles` and `user_roles`), and columns
whose names map to the same var (`user_id` and `userId`), get a short tag derived from their
own name: `user-roles-<tag>`. It doesn't depend on their order, so adding or dropping one
never makes another name point elsewhere. Names in any script are kept (`таблица`).

Introspection reads the type of each column through its OID, so enum labels and type names
don't depend on the connection's `search_path`. A type from another schema keeps its own name
even when it looks like a built-in (an enum called `string` is an enum, not text); a domain over
an enum is written like the enum. It is developed and tested on PostgreSQL 18; the catalog
queries adapt to older servers (generated columns from 12, identity columns from 10) but that is
not tested. Partitioned tables are read and their
partitions are not (`:partitions? true` reads them too). Generated columns
(`GENERATED ALWAYS AS`, also `GENERATED ALWAYS AS IDENTITY`) are marked `:generated?`: they are left out of insert schemas and
test data, and writing one is an error. The snapshot carries a `:format-version`.

Without code generation, use the snapshot at runtime:

```clojure
(def db (clooq.schema/load-snapshot "clooq/schema.edn"))   ; classpath resource or file
(q/select [(s/col (db "users") :email)] (q/from (db "users")))
```

Generated namespaces are plain `def`s of the same data. Introspection uses JDBC
`DatabaseMetaData`, plus the PostgreSQL catalog for types, enums and partitions. The
`public` schema is rendered unqualified, other schemas become `myapp.db.<schema>.<table>`.

The drift check is described in [How the check works](#how-the-check-works).

## How the check works

(The *Build time* part of the [diagram](#how-clooq-works).)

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
- **Columns:** name, type, size/precision, nullability, whether there is a default, enum labels,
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
clojure -X:clooq/check :jdbc-url '"jdbc:postgresql://localhost/app_ci"' :ns-prefix myapp.db
```

The database applies the migrations itself, so any migration tool and any DDL
works. The cost: generating and checking need a running database. Regenerating
from the snapshot (`clojure -X:clooq/regen`) doesn't. The `:clooq/...` aliases are the ones
from [Getting started](#getting-started).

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

## Performance

`clojure -M:test:perf` runs ratio-based performance tests (H2 in memory) and
prints a report. One run on a laptop:

| Scenario | Median |
|---|---|
| Fetch one row by primary key: next.jdbc | 5.0 µs |
| Fetch one row by primary key: clooq, prepared | 5.1 µs |
| Fetch one row by primary key: clooq, ad hoc query, a new id each call (cached by shape) | about 1.9× next.jdbc (another run) |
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
| Connections | Global `defdb` with a built-in C3P0 pool | Any next.jdbc connectable; no global configuration |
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
   clooq uses functions over data and has no global configuration (only internal caches).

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
clojure -T:build jar   # target/clooq-0.0.2.jar (the version lives in build.clj)
pg-down
```

The PostgreSQL tests run only when `CLOOQ_PG_URL` is set. The dev shell sets it. In CI, also
set `CLOOQ_REQUIRE_PG=1`: then a missing `CLOOQ_PG_URL` fails the run instead of skipping
those tests.
The tests recreate the `public` and `billing` schemas of that database.

## Releasing

For maintainers. A version on Clojars can never be replaced or removed, so releases go through
checks: `clojure -T:build deploy` refuses to run unless the working tree is clean and the tag
`v<version>` points at the commit being released.

1. Set `version` in `build.clj`. Run the tests, with `CLOOQ_PG_URL` set so the PostgreSQL
   tests run too (see [Development](#development)).
2. Commit, then tag that commit: `git tag -a v0.0.2 -m v0.0.2`. The pom's SCM entry points at
   this tag. Push the commit and the tag.
3. Create a deploy token at clojars.org (Dashboard, Deploy Tokens). A token scoped to the group
   `net.clojars.shevchuk` works for a first release, when the artifact doesn't exist yet. Clojars
   no longer accepts your password for deploys. Keep the token out of the repository.
4. Check, then deploy:

   ```bash
   CLOJARS_USERNAME=<your clojars user> CLOJARS_PASSWORD=<deploy token> clojure -T:build check
   CLOJARS_USERNAME=<your clojars user> CLOJARS_PASSWORD=<deploy token> clojure -T:build deploy
   ```

   `check` runs the release checks and builds nothing; `deploy` runs them again, builds the jar
   and pushes it.

   A maintainer may keep a local helper, `scripts/deploy_to_clojars.sh`, that reads the
   credentials from `~/.clojars` and asks before deploying. It is git-ignored, so it isn't
   part of the repository.

To look at the artifact first without publishing, `clojure -T:build jar` writes
`target/clooq-<version>.jar` and `clojure -T:build install` puts it in your local `~/.m2`
(remove `~/.m2/repository/net/clojars/shevchuk` afterwards, so it can't hide the published one).

## License

Copyright © 2026 Mike Shevchuk. Distributed under the Eclipse Public License 1.0, the same
license as Clojure. See [LICENSE](LICENSE).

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
