# Limits

## What clooq rejects

These are the same mistakes, one per line. They throw when you build or format the
query, so they never reach the database. See also [the tutorial](../tutorial/related-rows-and-errors.md#10-when-something-is-wrong).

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


## Where the DSL ends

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
