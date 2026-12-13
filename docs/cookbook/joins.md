# Joins

## Joins

`q/on-fk` builds the join condition from a foreign key (pass the key name if there are several between two tables).

**INNER JOIN on a foreign key**

```sql
SELECT u.email, o.total FROM users u JOIN orders o ON o.user_id = u.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/join orders/table (q/on-fk orders/table users/table)))
```

**INNER JOIN with explicit conditions (joined with AND)**

```sql
SELECT u.email, o.total FROM users u JOIN orders o ON o.user_id = u.id AND o.total > 10
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/join orders/table (q/= orders/user-id users/id) (q/> orders/total 10)))
```

**LEFT JOIN**

```sql
SELECT u.email, o.total FROM users u LEFT JOIN orders o ON o.user_id = u.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table)))
```

**LEFT JOIN ... IS NULL: rows without a match**

```sql
SELECT u.email FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.id IS NULL
```

```clojure
(q/select [users/email]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table))
          (q/where (q/is-null orders/id)))
```

**LEFT JOIN with an extra condition in ON**

```sql
SELECT u.email, o.total FROM users u LEFT JOIN orders o ON o.user_id = u.id AND o.status = 'paid'
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/left-join orders/table
                       (q/on-fk orders/table users/table)
                       (q/= orders/status "paid")))
```

**RIGHT JOIN**

```sql
SELECT u.email, o.total FROM users u RIGHT JOIN orders o ON o.user_id = u.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/right-join orders/table (q/on-fk orders/table users/table)))
```

**FULL JOIN**

```sql
SELECT u.email, o.total FROM users u FULL JOIN orders o ON o.user_id = u.id
```

```clojure
(q/select [users/email orders/total]
          (q/from users/table)
          (q/full-join orders/table (q/on-fk orders/table users/table)))
```

**CROSS JOIN: HoneySQL data in the query**

```sql
SELECT u.id AS user_id, p.id AS product_id FROM users u CROSS JOIN products p
```

```clojure
(q/select [(q/as users/id :user_id) (q/as products/id :product_id)]
          (q/from users/table)
          {:cross-join [products/table]})
```

**Four tables**

```sql
SELECT u.email, p.name, i.quantity
FROM users u
JOIN orders o ON o.user_id = u.id
JOIN order_items i ON i.order_id = o.id
JOIN products p ON p.id = i.product_id
WHERE o.status = 'paid'
```

```clojure
(q/select [users/email products/name order-items/quantity]
          (q/from users/table)
          (q/join orders/table (q/on-fk orders/table users/table))
          (q/join order-items/table (q/on-fk order-items/table orders/table))
          (q/join products/table (q/on-fk order-items/table products/table))
          (q/where (q/= orders/status "paid")))
```

**Join, aggregate, group**

```sql
SELECT u.email, SUM(o.total) AS spent
FROM users u LEFT JOIN orders o ON o.user_id = u.id
GROUP BY u.email
```

```clojure
(q/select [users/email (q/as (q/sum orders/total) :spent)]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table))
          (q/group-by users/email))
```

**All columns of a table plus an aggregate**

```sql
SELECT u.*, COUNT(o.id) AS n FROM users u LEFT JOIN orders o ON o.user_id = u.id GROUP BY u.id
```

```clojure
(q/select [users/table (q/as (q/count orders/id) :n)]
          (q/from users/table)
          (q/left-join orders/table (q/on-fk orders/table users/table))
          (q/group-by users/id))
```

**Self join: `s/aliased` and `s/of`**

```sql
SELECT e.email, m.email AS manager FROM users e JOIN users m ON e.manager_id = m.id
```

```clojure
(let [e (s/aliased users/table :e)
      m (s/aliased users/table :m)]
  (q/select [(s/of e users/email) (q/as (s/of m users/email) :manager)]
            (q/from e)
            (q/join m (q/on-fk e m))))
```
