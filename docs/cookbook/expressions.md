# Expressions and aggregates

## Expressions and functions

Anything HoneySQL can write is allowed in a selection; `q/call` calls a SQL function, a vector is an expression.

**COALESCE**

```sql
SELECT COALESCE(age, 0) AS age FROM users
```

```clojure
(q/select [(q/as (q/coalesce users/age 0) :age)] (q/from users/table))
```

**SQL functions with `q/call`**

```sql
SELECT lower(email) AS email, upper(name) AS shout, length(name) AS len FROM users
```

```clojure
(q/select [(q/as (q/call :lower users/email) :email)
           (q/as (q/call :upper users/name) :shout)
           (q/as (q/call :length users/name) :len)]
          (q/from users/table))
```

**Arithmetic: a HoneySQL vector**

```sql
SELECT id, age + 1 AS next_age FROM users
```

```clojure
(q/select [users/id (q/as [:+ users/age 1] :next_age)] (q/from users/table))
```

**CASE WHEN**

```sql
SELECT email, CASE WHEN age >= 21 THEN 'adult' ELSE 'minor' END AS kind FROM users
```

```clojure
(q/select [users/email
           (q/as [:case (q/>= users/age 21) "adult" :else "minor"] :kind)]
          (q/from users/table))
```

**String concatenation**

```sql
SELECT name || ' <' || email || '>' AS label FROM users
```

```clojure
(q/select [(q/as [:|| users/name " <" users/email ">"] :label)] (q/from users/table))
```

**CAST**

```sql
SELECT CAST(age AS text) AS age_text FROM users
```

```clojure
(q/select [(q/as [:cast users/age :text] :age_text)] (q/from users/table))
```

**Arithmetic on an aggregate**

```sql
SELECT SUM(total) * 2 AS double_total FROM orders
```

```clojure
(q/select [(q/as [:* (q/sum orders/total) 2] :double_total)] (q/from orders/table))
```

**Array operators: `q/raw` for SQL clooq has no function for**

```sql
SELECT sku FROM products WHERE tags @> ARRAY['office']
```

```clojure
(q/select [products/sku] (q/from products/table)
          (q/where [:raw "products.tags @> ARRAY['office']"]))
```

**JSON operators: `q/raw`**

```sql
SELECT sku, attrs->>'color' AS color FROM products WHERE attrs->>'color' = 'red'
```

```clojure
(q/select [products/sku (q/as (q/raw "products.attrs->>'color'") :color)]
          (q/from products/table)
          (q/where (q/= (q/raw "products.attrs->>'color'") "red")))
```

## Aggregates and grouping

Aggregate calls are `q/count`, `q/count-distinct`, `q/sum`, `q/avg`, `q/min`, `q/max`.

**COUNT(*)**

```sql
SELECT COUNT(*) FROM users
```

```clojure
(q/select [(q/count)] (q/from users/table))
```

**COUNT(column) and COUNT(DISTINCT ...)**

```sql
SELECT COUNT(age) AS with_age, COUNT(DISTINCT status) AS statuses FROM users
```

```clojure
(q/select [(q/as (q/count users/age) :with_age)
           (q/as (q/count-distinct users/status) :statuses)]
          (q/from users/table))
```

**MIN, MAX, AVG, SUM**

```sql
SELECT MIN(age) AS youngest, MAX(age) AS oldest, AVG(age) AS mean, SUM(age) AS total FROM users
```

```clojure
(q/select [(q/as (q/min users/age) :youngest)
           (q/as (q/max users/age) :oldest)
           (q/as (q/avg users/age) :mean)
           (q/as (q/sum users/age) :total)]
          (q/from users/table))
```

**GROUP BY**

```sql
SELECT status, COUNT(*) AS n FROM users GROUP BY status
```

```clojure
(q/select [users/status (q/as (q/count) :n)] (q/from users/table) (q/group-by users/status))
```

**GROUP BY with HAVING**

```sql
SELECT user_id, SUM(total) AS spent FROM orders GROUP BY user_id HAVING SUM(total) > 20
```

```clojure
(q/select [orders/user-id (q/as (q/sum orders/total) :spent)]
          (q/from orders/table)
          (q/group-by orders/user-id)
          (q/having (q/> (q/sum orders/total) 20)))
```
