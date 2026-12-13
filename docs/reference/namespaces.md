# Namespaces

| Namespace | What |
|---|---|
| `clooq.core` | DSL, `validate` / `coerce` / `render` / `prepare` / `execute!`, `with` |
| `clooq.relations` | Relations derived from foreign keys |
| `clooq.schema` | Table and column values, snapshots |
| `clooq.keys` | Key strategies |
| `clooq.malli` | Column/row/insert/patch/result schemas, `db-transformer`, named registry |
| `clooq.jdbc` | Row builder: per-column lossless readers, keys from the query |
| `clooq.json` | JSON codec |
| `clooq.introspect` / `clooq.codegen` | Schema reading, snapshot, code generation, drift check |
| `clooq.malli.generator` | Test data PostgreSQL accepts (needs `org.clojure/test.check`) |
