# SQL to clooq cookbook

Each entry shows the SQL you would write, then the clooq query that does the same. All of
them were run against PostgreSQL and checked to return the same rows as the SQL (writes
were checked by comparing the tables afterwards). They use the
[example database](../tutorial/index.md#the-example-database) and the aliases from the [tutorial](../tutorial/index.md#tutorial-your-first-queries).

How to read them:

- `q/execute!` runs any of these queries. `q/format` shows the SQL and parameters instead.
- Table-qualified column names are rendered for you (`users.email`).
- Values become parameters (`?`), and are encoded by the column type.
- The `FROM` clause is always written explicitly with `q/from`. `q/select` takes the columns first.
- Clauses can come in any order; `q/select`, `q/update` and the others merge them.

Jump to: [Selecting](select.md#selecting) · [Filtering](select.md#filtering-where) ·
[Expressions and functions](expressions.md#expressions-and-functions) ·
[Aggregates](expressions.md#aggregates-and-grouping) · [Joins](joins.md#joins) ·
[Subqueries and CTEs](advanced-select.md#subqueries-and-ctes) · [Set operations](advanced-select.md#set-operations) ·
[Window functions and PostgreSQL features](advanced-select.md#window-functions-and-postgresql-features) ·
[Parameters](parameters.md#parameters) · [Insert](dml.md#insert) · [Update](dml.md#update) · [Delete](dml.md#delete) ·
[What clooq rejects](limits.md#what-clooq-rejects) · [Where the DSL ends](limits.md#where-the-dsl-ends)
