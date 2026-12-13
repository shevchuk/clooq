# Moving from HoneySQL to clooq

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

## What stays the same, and what doesn't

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

## Step 1: Generate the code. Nothing else changes

Follow [Getting started](getting-started.md#getting-started): add the dependency, define the aliases,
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

## Step 2: Put a second helper next to the old one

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

## Step 3: Convert one query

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
| `[:user :u]` | `(s/aliased user/table :u)`, and `(s/of u user/email)` for its columns ([example](cookbook/joins.md#joins)) |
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

## Step 4: Switch execution and fix the callers

This is where code outside the query can break, because the **values change**. They are
decoded by the column type (see [The database boundary](guides/database-boundary.md#the-database-boundary)):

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

## Step 5: Things that change meaning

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
   regenerate; the [drift check](schema/drift-check.md#how-the-check-works) tells you when you forgot.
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

## Step 6: Lock it in

When the last query is converted:

- delete the old helper, and the requires it needed (`honey.sql`, `PGobject`, any
  `next.jdbc.date-time` setup you only had for these conversions);
- add the [drift check](schema/drift-check.md#how-the-check-works) to CI, against a database built from your
  migrations;
- regenerate after every migration. A column that is gone becomes an unresolved var in
  the code that used it.

## What can stay as HoneySQL

Anything clooq has no function for stays a HoneySQL map, with generated vars inside
(`UNION`, window functions, `DISTINCT ON`, `FOR UPDATE`, `UPDATE ... FROM`,
`INSERT ... SELECT`; see [Where the DSL ends](cookbook/limits.md#where-the-dsl-ends)). Those queries still
get the name, scope and comparison checks wherever they use vars, and run through the same
helper. Only the parts written as plain keywords or `q/raw` are unchecked.

## Going back

Every converted query is independent. To undo one, restore its map and send it through
the old helper again. Nothing else depends on it: the generated code and the snapshot are
extra files, and clooq never changes your schema.

## Checklist

- [ ] Code and snapshot generated and committed; drift check passing locally
- [ ] Helper(s) with `:keys` and `:format` options chosen to match the old ones
- [ ] One query converted, results compared with the old query
- [ ] Callers checked for `Timestamp` → `LocalDateTime`/`Instant`, `PGobject` → data,
      `PgArray` → vector
- [ ] Hand-written json, enum and array conversions for converted queries deleted
- [ ] Every `ON CONFLICT ... DO UPDATE` reviewed (EXCLUDED or not)
- [ ] Reserved-word table names covered by `{:format {:quoted true}}`
- [ ] Drift check in CI; regeneration part of your migration workflow
