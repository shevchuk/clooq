# clooq.malli: design proposal

> Status: **proposed**, not implemented yet.

clooq already knows every column's type, nullability, defaults and keys.
[Malli](https://github.com/metosin/malli) is how the rest of a Clojure app
expresses that kind of knowledge. `clooq.malli` connects the two, so the database
schema becomes **the single source of truth for API validation, docs, test data
and query result shapes**.

Malli stays an optional dependency: `clooq.core` doesn't require it.

## What it gives the developer

### 1. API endpoints without hand-written schemas

**Today:** a migration creates `users`, and a malli schema for the POST body
repeats the same columns by hand. Later someone adds `NOT NULL phone`. The API
schema isn't updated, so requests pass validation and then fail in the DB with a 500.

**With clooq.malli:**

```clojure
["/users" {:post {:parameters {:body (cm/insert users/table)}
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
(mg/generate (cm/insert users/table))
;; => {:email "xK3@..." :age 41 :status "active"}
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
;;   [:orders/total [:maybe decimal?]]]]   ; nullable because of the LEFT JOIN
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

## Proposed API

```clojure
(require '[clooq.malli :as cm])

(cm/row users/table)
;; What a SELECT of the table returns. Qualified keys, as next.jdbc returns them.
;; [:map [:users/id :int] [:users/email [:string {:max 255}]]
;;       [:users/age [:maybe :int]] [:users/status [:enum "active" "blocked"]] ...]

(cm/insert users/table)
;; INSERT payload. Unqualified keys, closed map.
;; Required = NOT NULL, no default, not identity. Everything else is optional.
;; [:map {:closed true}
;;  [:email [:string {:max 255}]]
;;  [:age {:optional true} [:maybe :int]]
;;  [:status {:optional true} [:enum "active" "blocked"]]]

(cm/patch users/table)
;; UPDATE payload: all keys optional, NOT NULL columns are not nilable.

(cm/column users/email)
;; [:string {:max 255}]  the schema of a single column's value

(cm/result query)
;; [:vector [:map ...]] inferred from the select list, aliases and joins.

(q/execute! ds query {:validate? true})
;; Validate results against (cm/result query); meant for dev and tests.
```

Options (on each function or globally):
- `:keys`: `:qualified` (`:users/email`), `:unqualified` (`:email`) or a
  custom key function, e.g. kebab-case for APIs.
- `:closed?`: closed maps on or off.
- `:registry`: register the schemas under names (`::users/row`) instead of
  returning inline schemas.

### Type mapping

| clooq type | Malli schema | Notes |
|---|---|---|
| `:smallint` `:integer` `:bigint` | `:int` | |
| `:decimal` | `decimal?` + precision/scale check | values are `BigDecimal` |
| `:real` `:double` | `:double` | |
| `:varchar` `:char` | `[:string {:max n}]` | `n` from `COLUMN_SIZE` |
| `:text` `:clob` | `:string` | |
| `:boolean` | `:boolean` | |
| `:uuid` | `:uuid` | |
| `:date` | `inst?` / `LocalDate` | depends on read conversions (see below) |
| `:timestamp` `:timestamptz` | `inst?` / `Instant` | depends on read conversions |
| `:json` `:jsonb` | `:any` (or a user-supplied schema per column) | |
| `:array` | `[:vector <element>]` | element type from the PG array type |
| PG enum | `[:enum ...]` | values from `pg_enum` |
| `:other` | `:any` | |

Nullable columns are wrapped in `[:maybe ...]`.

### Result inference rules

- A column keeps its column schema. It becomes `[:maybe ...]` if the column is
  nullable **or** its table is on the optional side of an outer join (the right
  side of LEFT JOIN, the left side of RIGHT JOIN, both sides of FULL JOIN).
- `count` → `:int`. `sum`, `avg` → numeric, and nilable, because they're NULL on
  empty input. `min`, `max`, `coalesce` → the type of the argument (coalesce is
  non-null if any argument is).
- Aliased expressions (`q/as`) use the alias as an unqualified key.
- Unknown expressions (`q/raw`, arbitrary `q/call`) → `:any`.

## Prerequisites and catches

1. **Introspection must capture more:** column size, precision and scale
   (`COLUMN_SIZE`, `DECIMAL_DIGITS` from JDBC), PG enum values (`pg_enum`, a
   PostgreSQL-specific query) and PG array element types.
2. **Result schemas are only honest if clooq owns the JDBC conversions.** By
   default next.jdbc returns `java.sql.Timestamp` for timestamptz, `PGobject` for
   jsonb, `java.sql.Array` for arrays, and strings for enums. Before `cm/result`
   promises `Instant` or a map, clooq needs read/write mappers: timestamptz ↔
   `Instant`, jsonb ↔ map, enum ↔ keyword or string, arrays ↔ vectors. Without
   them, result schemas describe what you'd like to get, not what you get.
   Use cases 1 and 2 don't depend on this. Cases 3 and 4 do.
3. **Coercion direction matters.** API input (JSON strings) needs decoding
   transformers, e.g. string → uuid or `Instant`. DB results need validation,
   not coercion. Keep both, but separate.
4. **Static checking is out of scope.** `malli.clj-kondo` only covers function
   signatures declared with `m/=>`, not data flowing through queries.

## Implementation plan

1. Introspection: add `:size`, `:precision`, `:scale`, PG enum values and array
   element types to the schema data and to generated code.
2. `clooq.malli`: `column`, `row`, `insert`, `patch`, key options. Tests include
   round-trip property tests: generate a row, insert it, select it back, compare.
3. Generators: make sure every generated value is accepted by real PostgreSQL
   (lengths, enums, numeric precision).
4. JDBC type mappers (read/write) as an opt-in `clooq.types` namespace.
5. `cm/result` with outer-join nullability, plus `:validate?` in `execute!`.
6. Later: FK-aware graph generation, registry support, reitit/OpenAPI example.

Use cases 1 and 2 are covered by steps 1–3. Steps 4–5 unlock 3 and 4.
