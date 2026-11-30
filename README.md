# clooq

jOOQ-style, schema-aware SQL for Clojure, built on
[HoneySQL](https://github.com/seancorfield/honeysql) and
[next.jdbc](https://github.com/seancorfield/next-jdbc).

clooq doesn't replace HoneySQL. It adds the part jOOQ is known for: **your database
schema becomes code**. You generate one namespace per table from a live database.
You can then use the generated tables and columns anywhere HoneySQL accepts a table
or a column, and clooq checks queries against the schema before they reach the database.

```clojure
(require '[clooq.core :as q]
         '[myapp.db.users :as users]
         '[myapp.db.orders :as orders])

(q/format
 (q/select [users/id users/email orders/total]
           (q/from users/table)
           (q/left-join orders/table (q/on-fk orders/table users/table))
           (q/where (q/> users/age 18)
                    (q/= users/status "active"))
           (q/order-by users/created-at :desc)
           (q/limit 20)))
;; => ["SELECT users.id, users.email, orders.total FROM users
;;      LEFT JOIN orders ON orders.user_id = users.id
;;      WHERE (users.age > ?) AND (users.status = ?)
;;      ORDER BY users.created_at DESC LIMIT ?" 18 "active" 20]

(q/execute! ds *1)   ; via next.jdbc => [{:users/id 1 :users/email "..." :orders/total 10.5M} ...]
```

## Why

| Problem | clooq |
|---|---|
| Table and column names typed by hand as keywords | Generated vars. A typo or a dropped column is an *unresolved var*, so the compiler and clj-kondo catch it |
| `[:= :users.id "42"]` fails only at runtime in the DB | `Type mismatch in [:= :users.id "42"]: users.id is bigint (numeric), but "42" is text`, raised where you build the query |
| `[:= :age nil]` | Error with a hint to use `q/is-null` |
| A column from a table that isn't in FROM/JOIN | `Column orders.total is used, but orders is not in FROM/JOIN` |
| INSERT without a NOT NULL column, NULL into NOT NULL, unknown column | Validation error before the query runs |
| Multi-row INSERT with differing keys silently writes NULL over defaults | Missing values become `DEFAULT` |
| Join conditions written by hand | `q/on-fk` builds them from the foreign keys |

## Should you use it?

clooq doesn't make SQL easier to write. HoneySQL already does that. What clooq changes
is **when you find out that your code and your database disagree**. The most
valuable part is static: columns are vars. After you regenerate, typos and dropped
columns show up in the editor, and "find references" on `users/email` is exact,
unlike grepping for `:users.email` / `:email` / `"email"`. The type checks are
a bonus.

**Good fit:**
- Large or shared schemas (100+ tables, migrations written by other people or services) where schema drift is a recurring problem.
- Database refactorings. Renaming a column becomes a linter-guided job, not grep and hope.
- Teams coming from jOOQ who miss this workflow.
- Code where the SQL paths have thin test coverage.

**Poor fit:**
- Small apps with a dozen tables and good integration tests. Those tests already hit the DB, so clooq's errors would arrive only slightly earlier.
- Teams that prefer SQL in `.sql` files (HugSQL style).
- Teams that don't want generated code in the repo or a database at build time.

**Honest limitations:**
- Type checks run when a query is *constructed*. That's before execution, but it's still runtime, not compile time. Only the unresolved-var check is truly static, so "jOOQ-level type safety" would be an overstatement.
- Any test that executes a query catches type errors too. The type checks matter most where coverage is thin.
- Adoption costs something: a codegen step, generated files, and discipline about regenerating. All output is plain HoneySQL, so backing out is cheap.

**What would make it compelling** (see roadmap):
1. ✅ A CI drift check that fails the build when the generated code no longer matches the database or migrations. See [Drift check](#drift-check-ci).
2. Generation from migration files without a live database: apply them to a throwaway cluster, then introspect.
3. ✅ Typed results: Malli schemas for rows and query results. See [clooq.malli.md](clooq.malli.md).
4. clj-kondo hooks that move type checks from runtime into the editor.

The real test is to port a handful of queries in an existing codebase with a sizeable
PostgreSQL schema. Then see whether "unresolved var on schema change" and exact column
references pay for the codegen friction.

## Two styles, one validator

The DSL in `clooq.core` builds ordinary HoneySQL maps. Plain HoneySQL data with
schema objects in it works the same way:

```clojure
(q/format {:select [users/email] :from [users/table] :where [:= users/id 1]})
;; => ["SELECT users.email FROM users WHERE users.id = ?" 1]
```

Operator helpers (`q/=`, `q/in`, `q/like`, …) check types when you call them.
`q/format` / `q/validate!` check the whole query: types, scope (including
correlated subqueries), and INSERT/UPDATE assignments.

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
               (q/on-conflict users/email) (q/do-nothing))
(q/update users/table (q/set {users/status "blocked"}) (q/where (q/= users/id 7)))
(q/delete-from orders/table (q/where (q/< orders/total 0)))
```

## Code generation

```bash
clojure -X:postgres:gen \
  :jdbc-url '"jdbc:postgresql://localhost/app?user=app&password=secret"' \
  :ns-prefix myapp.db :out-dir '"src"'
```

Options:
- `:schemas`: which schemas to read.
- `:include` / `:exclude`: table-name regexes.
- `:snapshot "resources/schema.edn"`: also write the introspected schema as EDN, so schema changes show up in diffs.
- `:clean? false`: keep files of dropped tables. By default, stale generated files are deleted.

### Drift check (CI)

```bash
clojure -X:postgres:check \
  :jdbc-url '"jdbc:postgresql://localhost/app?user=app&password=secret"' \
  :ns-prefix myapp.db :out-dir '"src"' :snapshot '"resources/schema.edn"'
```

`clooq.codegen/check!` introspects the database the same way `generate!` does and
compares the result with the generated files, without writing anything. When they
differ it prints what changed and exits with status 1:

```
clooq: generated code does NOT match the database (regenerate it with clooq.codegen/generate!):
  table without generated code: coupons (src/myapp/db/coupons.clj)
  generated code of a table that is gone: src/myapp/db/order_items.clj
  users (src/myapp/db/users.clj):
    column added: users.phone varchar(20) NOT NULL DEFAULT
    column dropped: age
```

Point it at a database built from your migrations (e.g. a throwaway one in CI) and
it also catches migrations that were added without regenerating. From Clojure,
`(codegen/check opts)` returns the result as data (`:ok?`, `:missing`, `:changed`,
`:stale`, `:snapshot`), and `(codegen/check! (assoc opts :exit? false))` throws
ex-info `:clooq/error :schema-drift` instead of exiting, which suits a test.

Introspection uses plain JDBC `DatabaseMetaData`. The `public`/`main`/`dbo`
schemas are rendered unqualified, other schemas become `myapp.db.<schema>.<table>`.

## Development

All tooling comes from the Nix flake: JDK 21, Clojure CLI, clj-kondo and PostgreSQL 17.

```bash
nix develop        # or `direnv allow` (uses .envrc)
pg-up              # local throwaway PostgreSQL cluster in ./.pg on port 54329
clojure -M:test    # unit tests, H2 end-to-end tests, PostgreSQL tests
clj-kondo --lint src test
pg-down
```

The PostgreSQL tests run only when `CLOOQ_PG_URL` is set. The dev shell sets it.
The tests recreate the `public` and `billing` schemas of that database.

### Type notes

- **PostgreSQL enums.** Their labels are introspected from `pg_enum`. String
  literals are checked against the labels and rendered as `CAST(? AS mood)`,
  because PostgreSQL rejects varchar parameters for enums.
- **Arrays.** A vector for an array column is rendered as
  `CAST(ARRAY[?, ...] AS int4[])`. Its elements are type-checked, and enum
  elements are checked against the labels.
- **json/jsonb.** A map or vector is sent as `CAST(? AS jsonb)`. Requiring
  `clooq.types` lets JDBC serialize it.
- **varchar(n).** Assigning a longer string fails before it reaches the database.
- **Unknown types** (domains, extension types such as PostGIS) are `:other` and are not checked.

## Namespaces

| Namespace | What | Extra dependency |
|---|---|---|
| `clooq.core` | DSL, validation, rendering, `execute!` | – |
| `clooq.schema` | Table and column values | – |
| `clooq.introspect` / `clooq.codegen` | Schema reading and namespace generation | a JDBC driver |
| `clooq.types` | next.jdbc builder: java.time, json → data, arrays → vectors | a JSON library (jsonista / data.json / cheshire) |
| `clooq.malli` | Row/insert/patch/result schemas, `:validate?` | `metosin/malli` |
| `clooq.malli.generator` | Test data PostgreSQL accepts | `org.clojure/test.check` |

See [clooq.malli.md](clooq.malli.md) for use cases and the details.

## Status / roadmap

Done:
- introspection and codegen: types, sizes, precision, enums, arrays, unique keys, FKs
- SELECT / JOIN / WHERE / GROUP BY / HAVING / ORDER BY / LIMIT
- INSERT / UPDATE / DELETE / ON CONFLICT
- subqueries and FK joins
- type, NULL, scope, enum and length validation
- PostgreSQL enums, arrays and json, end to end
- malli schemas for tables and query results, with outer-join nullability
- PostgreSQL-safe test data generators
- JDBC type mapping (`clooq.types`)
- CI drift check (`clooq.codegen/check!`)

Next:
- [ ] FK-aware test data graphs
- [ ] clj-kondo hooks / exported config for richer static checks
- [ ] Window functions, CTE helpers, UNION in the DSL (they already work as raw HoneySQL data)
- [ ] reitit/OpenAPI example
