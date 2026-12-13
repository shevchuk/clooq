# Status / roadmap

Done:

- introspection, snapshot and codegen
- SELECT / JOIN / WHERE / GROUP BY / HAVING / ORDER BY / LIMIT
- INSERT / UPDATE / DELETE / ON CONFLICT / RETURNING
- validation as data
- prepared queries with typed parameters
- the schema-driven DB boundary (java.time, enums, arrays, json)
- malli schemas for tables and results
- PostgreSQL-safe generators
- drift check
- related rows through foreign keys (`q/with`)
- performance tests

Next:

- [ ] FK-aware test data graphs
- [ ] Many-to-many shortcut for `q/with` (through a join table in one step)
- [ ] Per-parent limits in `q/with` (top N related rows per parent, via a window function)
- [ ] Check migrations without managing a database: start a throwaway PostgreSQL automatically, apply the migrations, run the check
- [ ] Other databases (MySQL, SQLite, …): a dialect for enums, arrays, json and result rules, plus a test suite per database
- [ ] clj-kondo hooks / exported config for richer static checks
- [ ] Window functions, CTE helpers, UNION in the DSL (they already work as raw HoneySQL data)
- [ ] reitit/OpenAPI example
