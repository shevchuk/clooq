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

## Why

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

## Should you use it?

clooq doesn't make SQL easier to write. HoneySQL already does that. What clooq changes
is **when you find out that your code and your database disagree**. The most
valuable part is static: columns are vars. After you regenerate, typos and dropped
columns show up in the editor, and "find references" on `users/email` is exact,
unlike grepping for `:users.email` / `:email` / `"email"`. The type checks and the
schema-driven boundary are the next layer.

**Good fit:**
- Large or shared schemas (100+ tables, migrations written by other people or services) where schema drift is a recurring problem.
- Database refactorings. Renaming a column becomes a linter-guided job, not grep and hope.
- CRUD APIs that want request validation, OpenAPI docs and test data from the same schema as the database.
- Teams coming from jOOQ who miss this workflow.

**Poor fit:**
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

### Drift check (CI)

```bash
clojure -X:postgres:check :jdbc-url '"jdbc:postgresql://localhost/app?user=app"' :ns-prefix myapp.db
```

`clooq.codegen/check!` introspects the database, compares it with the snapshot and
the generated code, and exits with status 1 on drift:

```
clooq: generated code does NOT match the database (regenerate it with clooq.codegen/generate!):
  table without generated code: coupons (src/myapp/db/coupons.clj)
  generated code of a table that is gone: src/myapp/db/order_items.clj
  users (src/myapp/db/users.clj):
    column added: users.phone varchar(20) NOT NULL DEFAULT
    column dropped: age
  schema snapshot differs
```

`(codegen/check opts)` returns the same result as data. `(codegen/check! (assoc
opts :exit? false))` throws instead of exiting, which suits a test. Point the check
at a database built from your migrations, and it also catches migrations that were
added without regenerating.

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
| Validate + coerce + render a join/aggregate query | 54 µs |
| Bind the same query, prepared | 0.23 µs |
| Validate a result row: schema built each time / compiled and cached | 23.6 µs / 0.22 µs |

The tests assert ratios, not times:
- prepared clooq stays under 2× a hand-written next.jdbc call;
- reading and decoding stay under 3× next.jdbc;
- binding is more than 20× cheaper than rendering;
- cached validators are more than 20× faster than uncached ones.

## Namespaces

| Namespace | What |
|---|---|
| `clooq.core` | DSL, `validate` / `coerce` / `render` / `prepare` / `execute!` |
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
- performance tests

Next:
- [ ] FK-aware test data graphs
- [ ] Generation from migration files without a live database
- [ ] clj-kondo hooks / exported config for richer static checks
- [ ] Window functions, CTE helpers, UNION in the DSL (they already work as raw HoneySQL data)
- [ ] reitit/OpenAPI example
