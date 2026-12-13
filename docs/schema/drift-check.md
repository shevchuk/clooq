# How the check works

(The *Build time* part of the [diagram](../guides/how-queries-run.md#how-clooq-works).)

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
from [Getting started](../getting-started.md#getting-started).

**Not covered:**

- Queries written with plain keywords (`:users.email`) and SQL inside `q/raw`.
- Check constraints, triggers, view definitions and permissions.
- Changes in meaning when the type stays the same (e.g. a column that now holds
  cents instead of euros).

From Clojure: `(codegen/check opts)` returns the result as data.
`(codegen/check! (assoc opts :exit? false))` throws instead of exiting, which
suits a test.
