# What else clooq checks and does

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
