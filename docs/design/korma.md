# Compared with Korma

[Korma](https://github.com/korma/Korma) was the earlier attempt to make SQL "tasty"
in Clojure: a DSL with entities and relations on clojure.java.jdbc. Its last
release, 0.5.0-RC1, came out in February 2018. The two libraries share a goal and
differ in nearly every design decision:

| | Korma | clooq |
|---|---|---|
| Core idea | Entities: ORM-style declarations of tables and relations | The database schema as data; SQL stays SQL |
| Where the schema comes from | Written by hand (`defentity`, `pk`, `fields`, `has-many`, …) | Introspected into an EDN snapshot; code generated from it |
| When code and DB disagree | At runtime, from the database | Unresolved var in the editor, plus a CI drift check |
| SQL generation | Its own engine, which has to cover every SQL feature itself | HoneySQL; anything it renders works, raw maps included |
| Query shape | Macros (`(select users (where {...}))`) | Plain HoneySQL maps; the DSL is functions |
| Type checks | None | Comparisons, assignments (malli schemas), scope, NULL; problems as data |
| Value conversion | Hand-written `prepare` / `transform` per entity | Derived from column types: one malli transformer, both directions |
| Result shapes | Unknown | Inferred per query, outer-join NULLs included; validated on request |
| Relations | Declared (`has-many`, `belongs-to`, `many-to-many`), fetched with `with` | Derived from foreign keys, fetched with `q/with`: one query per relation, nested, schema-checked; no many-to-many shortcut yet |
| Connections | Global `defdb` with a built-in C3P0 pool | Any next.jdbc connectable; no global configuration |
| JDBC layer | clojure.java.jdbc | next.jdbc |
| API schemas, test data | — | Insert/patch/result schemas, a named registry, generators |
| Databases | Many (MySQL, PostgreSQL, Oracle, …) | PostgreSQL only (H2 used in tests) |
| Maturity | Years of production use; unmaintained | New, no users yet |

Why Korma faded, and what clooq does about each reason:

1. **Its own SQL engine fell behind** on window functions, CTEs, upserts and
   dialects. clooq has no SQL engine of its own; that's HoneySQL's job.
2. **An ORM-style layer between you and SQL.** clooq keeps SQL visible and adds
   checks around it. A clooq query is still a HoneySQL map.
3. **Hand-declared entities drift from the database.** clooq derives everything
   from the database and checks for drift. The cost is a code-generation step,
   which Korma didn't need.
4. **Global configuration and macros** made Korma code hard to compose and test.
   clooq uses functions over data and has no global configuration (only internal caches).

What Korma still does better:

- **Faster to start:** `(defentity users)` and you're running. A clooq snapshot
  (`s/load-snapshot`) gets close, without code generation.
- **More databases**, and a connection pool included.
- **A many-to-many shortcut.** In clooq you nest two `q/with`s through the join table.
