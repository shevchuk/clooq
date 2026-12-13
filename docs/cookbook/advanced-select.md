# Subqueries, set operations, window functions

## Subqueries and CTEs

A query is a value, so it can be an argument: in `q/in`, `q/exists`, a selection or `q/from`.

**IN (subquery)**

```sql
SELECT email FROM users WHERE id IN (SELECT user_id FROM orders WHERE total > 100)
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/in users/id
                         (q/select [orders/user-id] (q/from orders/table)
                                   (q/where (q/> orders/total 100))))))
```

**EXISTS (correlated)**

```sql
SELECT u.email FROM users u
WHERE EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id AND o.status = 'paid')
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/exists (q/select [1] (q/from orders/table)
                                       (q/where (q/= orders/user-id users/id)
                                                (q/= orders/status "paid"))))))
```

**NOT EXISTS**

```sql
SELECT u.email FROM users u
WHERE NOT EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id)
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/not (q/exists (q/select [1] (q/from orders/table)
                                              (q/where (q/= orders/user-id users/id)))))))
```

**Scalar subquery in the selection**

```sql
SELECT u.email, (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id) AS order_count FROM users u
```

```clojure
(q/select [users/email
           (q/as (q/select [(q/count)] (q/from orders/table)
                           (q/where (q/= orders/user-id users/id)))
                 :order_count)]
          (q/from users/table))
```

**Subquery in FROM (plain keywords for the derived columns)**

```sql
SELECT t.user_id, t.spent FROM (SELECT user_id, SUM(total) AS spent FROM orders GROUP BY user_id) t WHERE t.spent > 20
```

```clojure
(q/select [:t.user_id :t.spent]
          (q/from [(q/select [orders/user-id (q/as (q/sum orders/total) :spent)]
                             (q/from orders/table) (q/group-by orders/user-id))
                   :t])
          (q/where [:> :t.spent 20]))
```

**WITH (common table expression)**

```sql
WITH spenders AS (SELECT user_id, SUM(total) AS spent FROM orders GROUP BY user_id)
SELECT u.email, spenders.spent FROM users u JOIN spenders ON spenders.user_id = u.id
```

```clojure
(q/select [users/email :spenders.spent]
          (q/with-cte :spenders
            (q/select [orders/user-id (q/as (q/sum orders/total) :spent)]
                      (q/from orders/table) (q/group-by orders/user-id)))
          (q/from users/table)
          (q/join :spenders [:= :spenders.user_id users/id]))
```

**WITH ... VALUES (rows as a CTE)**

`q/values` is the VALUES clause fragment, for a CTE body or a hand-written INSERT
(`q/insert-into` takes the rows directly).

```sql
WITH pairs AS (VALUES (1, 'a'), (2, 'b')) SELECT * FROM pairs
```

```clojure
(q/query {:with [[:pairs (q/values [1 "a"] [2 "b"])]]}
         (q/select [:*]) (q/from :pairs))
```

## Set operations

Not in the DSL: write them as HoneySQL data, with clooq queries inside. `q/execute!` accepts them.

**UNION**

```sql
SELECT email FROM users WHERE status = 'blocked' UNION SELECT email FROM users WHERE age < 21
```

```clojure
{:union [(q/select [users/email] (q/from users/table) (q/where (q/= users/status "blocked")))
         (q/select [users/email] (q/from users/table) (q/where (q/< users/age 21)))]}
```

**UNION ALL**

```sql
SELECT id FROM users UNION ALL SELECT user_id FROM orders
```

```clojure
{:union-all [(q/select [users/id] (q/from users/table))
             (q/select [orders/user-id] (q/from orders/table))]}
```

**INTERSECT**

```sql
SELECT id FROM users INTERSECT SELECT user_id FROM orders
```

```clojure
{:intersect [(q/select [users/id] (q/from users/table))
             (q/select [orders/user-id] (q/from orders/table))]}
```

**EXCEPT**

```sql
SELECT id FROM users EXCEPT SELECT user_id FROM orders
```

```clojure
{:except [(q/select [users/id] (q/from users/table))
          (q/select [orders/user-id] (q/from orders/table))]}
```

## Window functions and PostgreSQL features

Also HoneySQL data. Note the `:over` form: a vector of `[expression window alias]`.

**ROW_NUMBER() OVER (PARTITION BY ...)**

```sql
SELECT user_id, id, ROW_NUMBER() OVER (PARTITION BY user_id ORDER BY placed_at DESC) AS rn FROM orders
```

```clojure
(q/select [orders/user-id orders/id
           [:over [[:row_number] {:partition-by [orders/user-id]
                                  :order-by [[orders/placed-at :desc]]} :rn]]]
          (q/from orders/table))
```

**DISTINCT ON**

```sql
SELECT DISTINCT ON (user_id) user_id, id, total FROM orders ORDER BY user_id, placed_at DESC
```

```clojure
(q/query {:select-distinct-on [[orders/user-id] orders/user-id orders/id orders/total]}
         (q/from orders/table)
         (q/order-by orders/user-id (q/raw "placed_at") :desc))
```

**FOR UPDATE**

```sql
SELECT id FROM users WHERE id = 1 FOR UPDATE
```

```clojure
(q/select [users/id] (q/from users/table) (q/where (q/= users/id 1)) {:for [:update]})
```
