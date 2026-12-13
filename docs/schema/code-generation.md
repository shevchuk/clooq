# Code generation and the snapshot

```bash
# introspect -> resources/clooq/schema.edn -> src/myapp/db/*.clj
clojure -X:clooq/gen :jdbc-url '"jdbc:postgresql://localhost/app?user=app"' :ns-prefix myapp.db

# regenerate code from the snapshot, no database needed
clojure -X:clooq/regen :ns-prefix myapp.db
```

Options:

- `:schemas`: which schemas to read.
- `:include` / `:exclude`: table-name regexes.
- `:snapshot`: the path (default `resources/clooq/schema.edn`).
- `:table-types`: JDBC table types to read (default `["TABLE" "PARTITIONED TABLE" "VIEW"]`; add
  `"MATERIALIZED VIEW"` or `"FOREIGN TABLE"` to read those).
- `:clean?`: delete the generated files of tables that are gone. On by default, off when
  `:include`, `:exclude`, `:schemas` or `:table-types` limit what was read (the other files
  belong to tables that were just not read).

A run that limits what is read updates only its tables in the snapshot, drops the tables of the
part it read that are gone, and keeps the others, so a later `generate-from-snapshot!` still knows
every table. Two details: the snapshot doesn't tell a table from a partitioned table, so a
`:table-types` run removes dropped tables only when it names both `"TABLE"` and
`"PARTITIONED TABLE"`; and a run without `:partitions? true` removes partitions that an earlier
run with it had added. With no snapshot yet, the one it writes
is marked `:partial?`, and generating from a partial snapshot deletes nothing unless you pass
`:clean? true`.

Tables whose names map to the same namespace (`UserRoles` and `user_roles`), and columns
whose names map to the same var (`user_id` and `userId`), get a short tag derived from their
own name: `user-roles-<tag>`. It doesn't depend on their order, so adding or dropping one
never makes another name point elsewhere. Names in any script are kept (`таблица`).

Introspection reads the type of each column through its OID, so enum labels and type names
don't depend on the connection's `search_path`. A type from another schema keeps its own name
even when it looks like a built-in (an enum called `string` is an enum, not text); a domain over
an enum is written like the enum. It is developed and tested on PostgreSQL 18; the catalog
queries adapt to older servers (generated columns from 12, identity columns from 10) but that is
not tested. Partitioned tables are read and their
partitions are not (`:partitions? true` reads them too). Generated columns
(`GENERATED ALWAYS AS`, also `GENERATED ALWAYS AS IDENTITY`) are marked `:generated?`: they are left out of insert schemas and
test data, and writing one is an error. The snapshot carries a `:format-version`.

Without code generation, use the snapshot at runtime:

```clojure
(def db (clooq.schema/load-snapshot "clooq/schema.edn"))   ; classpath resource or file
(q/select [(s/col (db "users") :email)] (q/from (db "users")))
```

Generated namespaces are plain `def`s of the same data. Introspection uses JDBC
`DatabaseMetaData`, plus the PostgreSQL catalog for types, enums and partitions. The
`public` schema is rendered unqualified, other schemas become `myapp.db.<schema>.<table>`.

The drift check is described in [How the check works](drift-check.md#how-the-check-works).
