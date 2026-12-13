# Keys

```clojure
(q/execute! ds query {:keys :default})            ; :users/created_at (default)
(q/execute! ds query {:keys :unqualified})        ; :created_at
(q/execute! ds query {:keys :kebab})              ; :users/created-at
(q/execute! ds query {:keys :unqualified-kebab})  ; :created-at
(q/execute! ds query {:keys (clooq.keys/prefixed "myapp" clooq.keys/kebab)}) ; :myapp.users/created-at
```

The same option works for every schema function (`cm/row`, `cm/insert`, `cm/result`, …).
So rows and schemas always agree. INSERT/UPDATE maps accept keys in any of these
styles (`:manager-id`, `:managerId`, `:addr-1` for a column `addr1`), and they are rendered
as the real column name.

A table outside the default schema is named with its schema: `audit.users` gives
`:audit.users/id`, so it can't collide with `users`. A strategy function receives that
name as its `table` argument.

A prepared query fixes `:keys`, `:overrides` and `:format` when it is made: pass them to
`q/prepare`. Passing a different value to `q/execute!` is an error; passing the same value
(or one that means the same, like `{:keys :default}` or `{:format {}}`) is fine.
