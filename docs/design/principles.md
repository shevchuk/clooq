# Design principles

These are the rules the code follows. When they conflict with convenience,
they win.

1. **Information is data.** A query is a HoneySQL map. Tables and columns are
   records that print and read back as the data they are. The schema is an EDN
   snapshot. Nothing hides behind objects or custom printers.
2. **Maps are open.** Schemas accept keys they don't know, so a system can grow
   by adding things. Remove unknown keys at the boundary (malli's
   `strip-extra-keys-transformer`); don't reject them. Closed maps are opt-in.
3. **Keys mean the same thing everywhere.** One key strategy (`clooq.keys`)
   decides the keys of rows, result schemas, INSERT/UPDATE payloads and named
   schemas. Result keys come from the query, not from what a JDBC driver happens
   to report, so they are the same on every database.
4. **Separate steps, each a function of data.**
   `validate` → `coerce` → `render` → `prepare` → `execute!`. Each step can be
   called and inspected on its own; `format` is just their composition.
5. **Validation returns data.** `validate` returns every problem as a map
   (`:clooq/error`, `:message`, details). Throwing is the caller's choice
   (`validate!`).
6. **No meaning in metadata.** Two equal values render the same SQL. Selection
   shapes are settled when a query is built, and `q/as` is plain data.
7. **The database is a boundary, handled by schemas.** The same malli column schema
   does three jobs:
   - it validates what you write;
   - it encodes literals and parameters for JDBC;
   - it decodes what comes back, via `db-transformer`.

    Nothing is extended globally.

8. **Compile once, run many.** Prepared queries, validators, decoders, encoders
   and row readers are built once and reused. A clooq query should cost about
   what the hand-written next.jdbc call costs (see [Performance](performance.md#performance)).
9. **The snapshot is the source of truth.** The database is introspected into
   `resources/clooq/schema.edn`. Generated code is derived from the snapshot, and
   so is runtime use without codegen. The drift check compares all three.
10. **Change freely until 1.0.** Nobody depends on clooq yet, so the design is
    fixed rather than worked around. After 1.0, existing names keep their
    meaning: things are added, not changed.
