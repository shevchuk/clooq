# Selecting and filtering

## Selecting

Columns, aliases, ordering and paging.

**Every column: pass the table**

```sql
SELECT * FROM users
```

```clojure
(q/select users/table (q/from users/table))
```

**Some columns**

```sql
SELECT email, age FROM users
```

```clojure
(q/select [users/email users/age] (q/from users/table))
```

**Column alias**

```sql
SELECT email AS login FROM users
```

```clojure
(q/select [(q/as users/email :login)] (q/from users/table))
```

**DISTINCT**

```sql
SELECT DISTINCT status FROM users
```

```clojure
(q/select-distinct [users/status] (q/from users/table))
```

**ORDER BY, several keys and directions**

```sql
SELECT email FROM users ORDER BY created_at DESC, id
```

```clojure
(q/select [users/email] (q/from users/table) (q/order-by users/created-at :desc users/id))
```

**LIMIT and OFFSET**

```sql
SELECT email FROM users ORDER BY id LIMIT 2 OFFSET 1
```

```clojure
(q/select [users/email] (q/from users/table) (q/order-by users/id) (q/limit 2) (q/offset 1))
```

## Filtering (WHERE)

Several conditions in `q/where` are joined with AND; `nil` conditions are dropped.

**Equality**

```sql
SELECT email FROM users WHERE status = 'active'
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/= users/status "active")))
```

**Not equal**

```sql
SELECT email FROM users WHERE status <> 'active'
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/not= users/status "active")))
```

**AND (several conditions in one `q/where`)**

```sql
SELECT email FROM users WHERE status = 'active' AND age >= 21
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/= users/status "active") (q/>= users/age 21)))
```

**OR**

```sql
SELECT email FROM users WHERE age < 21 OR status = 'blocked'
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/or (q/< users/age 21) (q/= users/status "blocked"))))
```

**NOT, with AND and OR**

```sql
SELECT email FROM users WHERE NOT (status = 'blocked') AND (age < 21 OR age > 28)
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/not (q/= users/status "blocked"))
                   (q/or (q/< users/age 21) (q/> users/age 28))))
```

**IN a list**

```sql
SELECT email FROM users WHERE id IN (1, 2, 3)
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/in users/id [1 2 3])))
```

**NOT IN a list**

```sql
SELECT email FROM users WHERE id NOT IN (1, 2, 3)
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/not-in users/id [1 2 3])))
```

**BETWEEN**

```sql
SELECT email FROM users WHERE age BETWEEN 20 AND 35
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/between users/age 20 35)))
```

**LIKE**

```sql
SELECT email FROM users WHERE email LIKE '%@x.io'
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/like users/email "%@x.io")))
```

**ILIKE**

```sql
SELECT email FROM users WHERE name ILIKE 'a%'
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/ilike users/name "a%")))
```

**IS NULL**

```sql
SELECT email FROM users WHERE age IS NULL
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/is-null users/age)))
```

**IS NOT NULL**

```sql
SELECT email FROM users WHERE age IS NOT NULL
```

```clojure
(q/select [users/email] (q/from users/table) (q/where (q/not-null users/age)))
```

**Timestamps: pass an `Instant`**

```sql
SELECT email FROM users WHERE created_at >= TIMESTAMPTZ '2026-03-01T00:00:00Z'
```

```clojure
(q/select [users/email] (q/from users/table)
          (q/where (q/>= users/created-at (java.time.Instant/parse "2026-03-01T00:00:00Z"))))
```

**Enum columns: pass the labels as strings; clooq adds the cast**

```sql
SELECT id, total FROM orders WHERE status IN ('new', 'paid')
```

```clojure
(q/select [orders/id orders/total] (q/from orders/table)
          (q/where (q/in orders/status ["new" "paid"])))
```

**Optional filters: `nil` conditions disappear**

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

**The same function with no filters: no WHERE**

```sql
SELECT email FROM users ORDER BY id
```

```clojure
(let [search (fn [{:keys [min-age name-like]}]
               (q/select [users/email] (q/from users/table)
                         (q/where (when min-age (q/>= users/age min-age))
                                  (when name-like (q/like users/name name-like)))
                         (q/order-by users/id)))]
  (search {}))
```
