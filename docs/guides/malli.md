# Malli


```clojure
(require '[clooq.malli :as cm])

(cm/insert users/table {:keys :unqualified})  ; API payload: required = NOT NULL without default
(cm/patch users/table)                        ; UPDATE payload
(cm/result recent-spenders)                   ; what the query returns, outer-join NULLs included
(cm/registry-for tables {:prefix "myapp.db"}) ; :myapp.db.users/row, /insert, /patch, /email, ...
```

Test data that PostgreSQL accepts, with unique keys respected:
`(clooq.malli.generator/sample-rows users/table 100)`. It needs test.check.


> Status: **implemented** (see [Status](#status)). Use cases 1–5 below work today.

clooq already knows every column's type, nullability, defaults and keys.
[Malli](https://github.com/metosin/malli) is how the rest of a Clojure app
expresses that kind of knowledge. `clooq.malli` connects the two, so the database
schema becomes **the single source of truth for API validation, docs, test data
and query result shapes**.

Malli is a dependency of clooq: `clooq.core` uses these schemas to check, encode and decode
values.

## What it gives the developer

### 1. API endpoints without hand-written schemas

**Today:** a migration creates `users`, and a malli schema for the POST body
repeats the same columns by hand. Later someone adds `NOT NULL phone`. The API
schema isn't updated, so requests pass validation and then fail in the DB with a 500.

**With clooq.malli:**

```clojure
["/users" {:post {:parameters {:body (cm/insert users/table {:keys :unqualified})}
                  :handler create-user}}]
```

- Required and optional fields follow from NOT NULL and DEFAULT. After you
  regenerate, the API requires `phone`.
- Client errors are a 400 with a precise message
  (`email: should be at most 255 characters`), not a DB exception turned into a 500.
- OpenAPI / JSON Schema (`malli.json-schema`, reitit) is built from the same
  schema, so the docs show the real constraints.

**Benefit:** one source of truth (the DB) instead of three that drift apart:
migration, API schema and docs.

### 2. Test data in one line

**Today:** a hand-written `test/factories.clj` with
`(defn make-user [] {:email "test@x.io" ...})`, which breaks on every schema change.

**With clooq.malli:**

```clojure
(cg/generate-insert users/table)
;; => {:users/email "xK3@..." :users/age 41 :users/status "active"}
```

- Fixtures that always satisfy the current constraints: lengths, enums, NOT NULL.
- Property-based tests, e.g. "any valid user survives insert + select". They
  find encoding bugs (unicode, max lengths, numeric precision) that hand-made
  fixtures never hit.
- Later, FK-aware generation: "give me an order" inserts a user, the order and
  its items in the right order.

**Benefit:** less fixture maintenance, and tests that probe edge cases.

### 3. Knowing what a query returns, including nulls

**Today:** you work out the result shape in your head. A classic bug:
`orders.total` is NOT NULL, so you call `(+ total tax)`. But the query uses a
LEFT JOIN, and users without orders get `nil`. The result is an NPE in
production for the first user with no orders.

**With clooq.malli:**

```clojure
(cm/result (q/select [users/email (q/as (q/count) :n) orders/total]
                     (q/from users/table)
                     (q/left-join orders/table (q/on-fk orders/table users/table))
                     (q/group-by users/email orders/total)))
;; [:vector [:map
;;   [:users/email :string]
;;   [:n :int]
;;   [:orders/total [:maybe :clooq/decimal]]]]   ; nullable because of the LEFT JOIN
```

- Nullability is inferred **per query**, including through outer joins.
- In dev and tests, `(q/execute! ds query {:validate? true})` checks real results,
  so you see JDBC surprises right away (a `PGobject` instead of a map, a
  `Timestamp` instead of an `Instant`).
- The schema doubles as executable documentation of the query.

**Benefit:** catches outer-join nulls and type-mapping bugs that tests miss
when their data happens to have no gaps.

### 4. Safe API responses

**Today:** a handler returns `(execute! ...)` straight as JSON. Someone adds
`password_hash` to the table, a select-all query picks it up, and it leaks.

**With clooq.malli:** response schemas come from the query's result schema, and
closed maps or malli's `strip-extra-keys` transformer let only the declared
fields out. The response docs match what the handler actually returns.

**Benefit:** less risk of accidental data exposure, and correct response docs.

### 5. Precise value checks before the DB

These replace clooq's current coarse check ("a string is fine for a text column"):

- `varchar(255)` → `[:string {:max 255}]`. No more `value too long for type
  character varying(255)` from deep inside a transaction.
- PostgreSQL enums → `[:enum "active" "blocked"]`. A typo like `"actve"` is
  rejected with the list of valid values. This also closes the current enum gap,
  where enums are `:other` and not checked.
- `numeric(10,2)` → precision and scale checks.

**Benefit:** errors name the field and the rule, and they're raised before a
transaction starts, not halfway through it.

### 6. Data leaving the database

Rows that leave the app (events to Kafka, exports, cached JSON) are validated
and described by the same row schemas. Consumers get a schema derived from the
DB instead of reverse-engineering one.

### Summary

| Use case | Value | Who notices it |
|---|---|---|
| API validation and docs from the DB (1) | **High**: removes duplication and drift | Every web app with CRUD endpoints |
| Test data generation (2) | **High**: kills fixture maintenance | Anyone with a growing test suite |
| Result schemas and join nullability (3) | **Medium–high**, unique to clooq | Codebases with complex queries |
| Safe responses (4) | Medium | Public APIs |
| Precise value checks (5) | Medium: nicer errors, mostly convenience | Everyone, a little |
| Event/export schemas (6) | Niche | Event-driven systems |

## API

```clojure
(require '[clooq.malli :as cm]
         '[clooq.malli.generator :as cg])  ; needs org.clojure/test.check

;; Table schemas (open maps; keys follow the :keys strategy, default :users/email)
(cm/column users/email)   ; [:string {:max 255}]
(cm/row users/table)      ; what SELECT returns: every column present
(cm/insert users/table)   ; INSERT payload: required = NOT NULL, no default, not identity
(cm/patch users/table)    ; UPDATE payload: all optional, NOT NULL not nilable

;; Query result schemas (SELECT and RETURNING)
(cm/result-columns query) ; [{:key :users/email :table "users" :label "email" :form ...} ...]
(cm/result-row query)     ; [:map ...] for one row
(cm/result query)         ; [:vector [:map ...]]

;; execute! decodes rows with the inferred schema; :validate? checks them
(q/execute! ds query {:validate? true})
(cm/explain-result query rows {})   ; problems as data, nil when valid

;; Named schemas for an application registry
(cm/registry-for tables {:prefix "myapp.db"})  ; :myapp.db.users/row, /insert, /patch, /email ...

;; The boundary itself
(m/decode (cm/row users/table) jdbc-row cm/db-transformer)
((cm/column-encoder users/created-at) (java.time.Instant/now))  ; => OffsetDateTime

;; Test data PostgreSQL accepts
(cg/generate-insert users/table)
(cg/sample-rows users/table 100)        ; unique keys don't collide
(cg/insert-generator users/table opts)  ; test.check generator
```

Options for `row` / `insert` / `patch` / `column` / `result`:

- `:keys`: a key strategy from `clooq.keys`: `:default` (`:users/email`),
  `:unqualified`, `:kebab`, `:unqualified-kebab`, `(keys/prefixed "myapp")` or
  `(fn [table label] key)`. Rows read by `execute!` use the same option, so the two
  always agree.
- `:closed?`: closed maps. Off by default: unknown keys pass, and you can remove
  them with malli's `strip-extra-keys-transformer`.
- `:only` / `:exclude`: pick columns by var or name.
- `:overrides`: `{column schema}`, e.g. a real schema for a jsonb column. It keeps
  the json marker, so the value is still parsed and serialized.
- `:registry`: an extra malli registry for override schemas.
- `:nullable?` (`column` only): force or drop `[:maybe]`.

Schemas are malli Schema instances bound to `cm/registry`: malli defaults, plus the
`:time/*` schemas from `malli.experimental.time`, plus `:clooq/decimal`.

### Type mapping

| clooq type | Malli schema | Read as | Written as |
|---|---|---|---|
| `:smallint` `:integer` `:tinyint` | `[:int {:min .. :max ..}]` (the type's range) | `Integer` / `Short` | as is |
| `:bigint` | `:int` | `Long` | as is |
| `:decimal` numeric(p,s) | `[:clooq/decimal {:precision p :scale s}]` | `BigDecimal` | as is |
| `:real` `:double` | `:double` | `Double` (float4 widened without noise) | as is |
| `:varchar` `:char` | `[:string {:max n}]` | `String` | as is |
| `:text` `:clob` | `:string` | `String` | as is |
| `:boolean` / `:uuid` | `:boolean` / `:uuid` | | as is |
| `:date` | `:time/local-date` | `LocalDate` | as is |
| `:time` / `:timetz` | `:time/local-time` / `:time/offset-time` | `LocalTime` / `OffsetTime`, read without loss | as is |
| `:timestamp` | `:time/local-date-time` | `LocalDateTime` | as is |
| `:timestamptz` | `:time/instant` | `Instant` | `OffsetDateTime` (UTC) |
| `:json` `:jsonb` | `[:any {:clooq/json true}]` (or an override) | Clojure data, keyword keys | JSON text, `CAST(? AS jsonb)` |
| `:bytes` | `bytes?` | `byte[]` | as is |
| `:array` | `[:vector [:maybe <element>]]` | vector (elements decoded) | `CAST(ARRAY[…] AS t[])`, or `CAST(? AS t[])` with a PG array literal when bound as a parameter |
| PG enum (`:enum`) | `[:enum "a" "b"]` | `String` | `CAST(? AS mood)` |
| `:other` | `:any` | driver default | as is |

Nullable columns are wrapped in `[:maybe ...]`. PostgreSQL array elements are
always nullable. The PG round-trip test found that.

`:clooq/decimal` checks what PostgreSQL checks. Values with too many integer digits
are rejected. Extra fractional digits are allowed, because PG rounds them. The
error message names the limit (`should be a number fitting numeric(10,2): at most 8
integer digits`), and JSON Schema output gets `minimum`/`maximum`/`multipleOf`.

### How the boundary works

Reading happens in two steps:

1. **`clooq.jdbc` reads each value without loss.** It picks one reader per column
   from the column's SQL type, once per result set. Time types are read as
   java.time (pgjdbc's `java.sql.Time` would drop microseconds and offsets), arrays
   become vectors, json and citext become text.
2. **`cm/db-transformer` decodes by schema.** The schema is the result schema the
   query infers: json is parsed, array elements are turned into java.time,
   `Float` becomes `Double`.

Writing uses the column schema with the same transformer, then the SQL shape the
column needs (the casts in the table above). For a named parameter, the column it
is compared with or assigned to is remembered when the query is prepared, and the
value is encoded when it is bound.

### Result inference rules

- A column keeps its column schema. It becomes `[:maybe ...]` if the column is
  nullable **or** its table is on the optional side of an outer join: the joined
  table for LEFT JOIN, the earlier tables for RIGHT JOIN, both sides for FULL JOIN.
  Joins are evaluated in HoneySQL's rendering order.
- `COUNT` → `:int`, never NULL. `SUM` / `AVG` follow PostgreSQL's result types:
  SUM(int) → bigint `:int`, SUM(bigint/numeric) and AVG(integer types) →
  `:clooq/decimal`, real/double → `:double`. They are always nilable (NULL over no
  rows). `MIN` / `MAX` keep the argument's type and are nilable. `COALESCE` is
  nilable only if all its arguments are.
- `EXISTS` → `:boolean`. Comparisons → `[:maybe :boolean]`. A scalar subquery →
  its single column, nilable. Unknown expressions → `:any`.
- **Keys come from the query**, as `(strategy table label)`:
  - A column belongs to its *real* table, even when aliased: `m.email AS manager`
    → `:users/manager`. A computed expression belongs to no table.
  - The label is the alias as HoneySQL renders it: `(q/as x :row-count)` is
    `AS row_count`, so its label is `row_count`.
  - Without an alias, the label is the name PostgreSQL gives the column: a function
    call is named after the function (`count`, `max`, `coalesce`, `exists`, `case`),
    a scalar subquery after its column, anything else `?column?`.
  - When two columns map to the same key, the later one wins, as in the row
    (e.g. a self join without aliases).
- RETURNING is described like a SELECT from the INSERT/UPDATE/DELETE target.
- The row builder uses these keys by position. So rows and schemas agree on every
  database, including H2, which reports no table for aliased columns. Only `*`
  selections fall back to the driver's metadata, through the same strategy.

## How the catches were handled

1. **Introspection** records `:size`, `:precision`/`:scale`, PG enum labels (from
   `pg_enum`, including enums in other schemas), array element types and unique
   keys. Drivers report "unbounded" as `Integer/MAX_VALUE` or `0`, and
   introspection turns both into nil.
2. **JDBC conversions** are part of the schema. There is no separate type-mapping
   layer and nothing is extended globally: `clooq.jdbc` reads values without loss,
   and `db-transformer` turns them into application values and back. Casts for
   enums, arrays and json are rendered from the column type, because PostgreSQL
   rejects varchar parameters for enums.
3. **Generators** are built from the columns, not from the public schemas. Plain
   malli generation produces values PostgreSQL rejects or alters: years like -21364,
   nanosecond timestamps, non-JSON data in jsonb, float4 precision loss, padded
   `char(n)`, duplicate values in UNIQUE columns.
4. **Static checking** stays out of scope.

## Status

1. ✅ Introspection: size, precision/scale, PG enums, array element types, unique keys.
2. ✅ `clooq.malli`: `column`, `row`, `insert`, `patch`, with key/selection/override options; open maps.
3. ✅ `clooq.malli.generator`. A test.check property inserts generated rows of
   every type into real PostgreSQL and requires them to read back unchanged.
   A mutation check confirmed that the property fails when it should.
4. ✅ The boundary: `db-transformer` plus `clooq.jdbc`, the lossless reader with
   keys taken from the query. Rows are decoded by default.
5. ✅ `cm/result` / `cm/result-row` with outer-join nullability, covering RETURNING too,
   plus `:validate?` and `explain-result`. Checked against real PostgreSQL results.
6. ✅ Named registry schemas (`cm/registry-for`).
7. ✅ Key strategies (`clooq.keys`), shared by schemas and rows.
8. Later: FK-aware graph generation (a user, its orders and their items), a reitit/OpenAPI example.
