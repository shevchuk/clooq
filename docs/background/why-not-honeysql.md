# Why not just HoneySQL?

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
