# How queries run

## How clooq works

![How clooq works](../architecture.svg)

1. **Build time.** The live database is introspected into a snapshot
   (`schema.edn`), and table namespaces are generated from it. The drift check
   compares the database, the snapshot and the code in CI.
2. **Run time.** Your queries use the generated tables and columns. Each query is
   validated, coerced, rendered by HoneySQL and prepared once, then executed.
3. **The boundary.** The same column schemas check what you write, encode it for
   JDBC and decode what comes back, keyed and shaped as the query says.

Diagram source: [`docs/architecture.puml`](../architecture.puml).

## Steps

```clojure
(def query (q/select [users/email] (q/from users/table)
                     (q/where (q/= users/status "blocked"))))

(q/validate query)  ;; => [] or [{:clooq/error :type-mismatch :message "..." ...} ...]
(q/coerce query)    ;; literals encoded for their columns, as data:
                    ;; {... :where [:= users/status [:cast "blocked" [:raw "user_status"]]]}
(q/render (q/coerce query))
;; => ["SELECT users.email FROM users WHERE users.status = CAST(? AS user_status)" "blocked"]
(q/format query)    ;; validate! + coerce + render

(def p (q/prepare (q/select [users/email] (q/from users/table)
                            (q/where (q/= users/id (q/param :id))))))
(q/execute-one! ds p {:params {:id 42}})  ;; validated, coerced and rendered once
```

`q/execute!` / `q/execute-one!` take a query map or a `Prepared`. Query maps are
prepared and cached by their shape: values next to a column (comparisons, `LIKE`, `IN`, `BETWEEN`,
`SET`, `VALUES`, `DO UPDATE SET`) and `LIMIT`/`OFFSET` become parameters, so a new value reuses the
cached query. A value that meets no column (`[:= [:lower users/email] "x"]`) stays part of the
cached shape: for such queries with many different values, use `q/prepare` and `q/param`. Options:

- `:params`: values for the named parameters.
- `:keys`: the key strategy. Queries are cached per strategy: define a function once with `def`
  (a new `fn` at every call never hits the cache; `clooq.keys/prefixed` with the same arguments
  returns the same function).
- `:overrides`: `{column schema}`.
- `:decode? false`: skip decoding by the result schema; values come as clooq's row reader produces
  them (java.time, vectors, json as text, for json columns and json expressions alike).
- `:validate? true`: check the rows against the inferred schema.
- `:format`: HoneySQL options. With `{:inline true}` values are written into the SQL text:
  nothing is lifted into a parameter, and a named parameter is an error (`q/prepare` has no
  value for it yet).
- Anything else is passed to next.jdbc.

`q/format` also takes the values of named parameters, as HoneySQL's `:params`:
`(q/format query {:params {:id 1}})`.

## Two styles, one validator

The DSL in `clooq.core` builds ordinary HoneySQL maps. Plain HoneySQL data with
schema values in it goes through the same steps:

```clojure
(q/format {:select [users/email] :from [users/table] :where [:= users/id 1]})
;; => ["SELECT users.email FROM users WHERE users.id = ?" 1]
```

Composition works by merging fragments. `nil` fragments and `nil` conditions are dropped:

```clojure
(defn search [{:keys [min-age email-like]}]
  (q/query base-query
           (q/where (when min-age (q/>= users/age min-age))
                    (when email-like (q/like users/email email-like)))
           (q/limit 10)))
```

Aliases and self joins:

```clojure
(let [e (clooq.schema/aliased users/table :e)
      m (clooq.schema/aliased users/table :m)]
  (q/select [(clooq.schema/of e users/email) (q/as (clooq.schema/of m users/email) :manager)]
            (q/from e)
            (q/join m (q/on-fk e m))))
;; SELECT e.email, m.email AS manager FROM users AS e INNER JOIN users AS m ON e.manager_id = m.id
```

DML:

```clojure
(q/insert-into users/table {users/email "a@b.c" users/age 30}
               (q/on-conflict users/email) (q/do-update-set users/age))
(q/update users/table (q/set {users/status "blocked"}) (q/where (q/= users/id 7)))
(q/delete-from orders/table (q/where (q/< orders/total 0)) (q/returning orders/id))
```
