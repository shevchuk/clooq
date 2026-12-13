# Should you use it?

clooq doesn't make SQL easier to write. HoneySQL already does that. What clooq changes
is **when you find out that your code and your database disagree** (see
[Why not just HoneySQL?](why-not-honeysql.md#why-not-just-honeysql)). The type checks and the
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

# Database support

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
