# Querying

## 1. Select and from

`q/select` takes a vector of columns, then any number of clauses such as `q/from`.
It returns a query: plain data, nothing is sent to the database yet. `q/execute!` runs it.

```sql
SELECT email, age FROM users ORDER BY id
```

```clojure
(q/select [users/email users/age]
          (q/from users/table)
          (q/order-by users/id))
```

```clojure
;; (q/format query) => ["SELECT users.email, users.age FROM users ORDER BY users.id ASC"]
;; => [{:users/email "ann@x.io" :users/age 30}
;;     {:users/email "bob@x.io" :users/age 25}
;;     {:users/email "cid@x.io" :users/age 41}
;;     {:users/email "dee@x.io" :users/age nil}
;;     ... (5 rows in all)]
```

Three things to notice:

- The columns are the generated vars. A typo like `users/emial` doesn't compile.
- Rows are maps with **table-qualified keys** (`:users/email`), so columns of different
  tables can't clash in a join. [Keys](../guides/keys.md#keys) shows the other styles.
- `q/format` shows the SQL and the parameters without running anything. In the results
  below, the first comment line is what `q/format` returns for that query, and the
  rest is what `q/execute!` returns.

To select every column, pass the table itself:

```sql
SELECT * FROM users
```

```clojure
(q/select users/table (q/from users/table))
```

## 2. Filtering with where

`q/where` takes any number of conditions and joins them with AND. The comparison functions
are `q/=`, `q/not=`, `q/<`, `q/>`, `q/<=` and `q/>=`; combine them with `q/and`, `q/or` and `q/not`.

```sql
SELECT email FROM users WHERE status = 'active' AND age >= 21 ORDER BY id
```

```clojure
(q/select [users/email]
          (q/from users/table)
          (q/where (q/= users/status "active") (q/>= users/age 21))
          (q/order-by users/id))
```

```clojure
;; (q/format query) => ["SELECT users.email FROM users WHERE (users.status = ?) AND (users.age >= ?) ORDER BY users.id ASC" "active" 21]
;; => [{:users/email "ann@x.io"}
;;     {:users/email "bob@x.io"}]
```

Here are the other conditions. They are all covered with SQL beside them in the
[cookbook](../cookbook/select.md#filtering-where):

| SQL | clooq |
|---|---|
| `a IN (1, 2, 3)` / `a NOT IN (...)` | `(q/in a [1 2 3])` / `(q/not-in a [...])` |
| `a BETWEEN 20 AND 35` | `(q/between a 20 35)` |
| `a LIKE 'x%'` / `a ILIKE 'x%'` | `(q/like a "x%")` / `(q/ilike a "x%")` |
| `a IS NULL` / `a IS NOT NULL` | `(q/is-null a)` / `(q/not-null a)` |
| `a = b OR c = d` | `(q/or (q/= a b) (q/= c d))` |
| `NOT (a = b)` | `(q/not (q/= a b))` |

Because `q/where` drops `nil` conditions, optional filters are one line each:

```sql
SELECT email FROM users WHERE age >= 21 AND name LIKE 'A%' ORDER BY id
```

```clojure
(let [search (fn [{:keys [min-age name-like]}]
               (q/select [users/email] (q/from users/table)
                         (q/where (when min-age (q/>= users/age min-age))
                                  (when name-like (q/like users/name name-like)))
                         (q/order-by users/id)))]
  (search {:min-age 21 :name-like "A%"}))
```

```clojure
(search {})   ;; no filters: no WHERE at all
```

## 3. Sorting, paging, distinct

```sql
SELECT email FROM users ORDER BY created_at DESC, id
```

```clojure
(q/select [users/email] (q/from users/table) (q/order-by users/created-at :desc users/id))
```

```sql
SELECT email FROM users ORDER BY id LIMIT 2 OFFSET 1
```

```clojure
(q/select [users/email] (q/from users/table) (q/order-by users/id) (q/limit 2) (q/offset 1))
```

`q/select-distinct` is `SELECT DISTINCT`. The cookbook has [all of these](../cookbook/select.md#selecting).

## 4. Aggregates and grouping

The aggregate functions are `q/count` (no argument for `COUNT(*)`), `q/count-distinct`,
`q/sum`, `q/avg`, `q/min` and `q/max`. `q/as` names a result column, and the name becomes
its key in the result.

```sql
SELECT status, COUNT(*) AS n FROM users GROUP BY status ORDER BY status
```

```clojure
(q/select [users/status (q/as (q/count) :n)]
          (q/from users/table)
          (q/group-by users/status)
          (q/order-by users/status))
```

```clojure
;; (q/format query) => ["SELECT users.status, COUNT(*) AS n FROM users GROUP BY users.status ORDER BY users.status ASC"]
;; => [{:users/status "active" :n 4}
;;     {:users/status "blocked" :n 1}]
```

`q/having` filters groups; see the [cookbook](../cookbook/expressions.md#aggregates-and-grouping).

## 5. Joins

`q/on-fk` builds the join condition from the foreign key between two tables, in either
direction. Nothing is declared by hand: clooq read the foreign keys from the database.

```sql
SELECT u.email, o.total FROM users u JOIN orders o ON o.user_id = u.id ORDER BY o.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/join orders/table (q/on-fk orders/table users/table))
          (q/order-by orders/id))
```

```clojure
;; (q/format query) => ["SELECT users.email, orders.total FROM users INNER JOIN orders ON orders.user_id = users.id ORDER BY orders.id ASC"]
;; => [{:users/email "ann@x.io" :orders/total 17.00M}
;;     {:users/email "ann@x.io" :orders/total 199.00M}
;;     {:users/email "bob@x.io" :orders/total 2.40M}
;;     {:users/email "bob@x.io" :orders/total 35.00M}
;;     ... (5 rows in all)]
```

`q/left-join`, `q/right-join` and `q/full-join` work the same way. A join can also take
explicit conditions, which are joined with AND. This sums a user's orders, and keeps users
without any:

```sql
SELECT u.email, SUM(o.total) AS spent
FROM users u LEFT JOIN orders o ON o.user_id = u.id
GROUP BY u.email ORDER BY u.email
```

```clojure
(q/select [users/email (q/as (q/sum orders/total) :spent)]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table))
          (q/group-by users/email)
          (q/order-by users/email))
```

```clojure
;; (q/format query) => ["SELECT users.email, SUM(orders.total) AS spent FROM users LEFT JOIN orders ON orders.user_id = users.id GROUP BY users.email ORDER BY users.email ASC"]
;; => [{:users/email "ann@x.io" :spent 216.00M}
;;     {:users/email "bob@x.io" :spent 37.40M}
;;     {:users/email "cid@x.io" :spent 8.50M}
;;     {:users/email "dee@x.io" :spent nil}
;;     ... (5 rows in all)]
```

`spent` is `nil` for Dee and Eli, the users without orders. clooq knows an outer-join
column can be NULL, and the inferred result schema says `[:maybe :clooq/decimal]`.
See [joins in the cookbook](../cookbook/joins.md#joins), including three- and four-table joins and self joins.
