# Parameters

## Parameters

`q/param` names a value that is supplied when the query runs. Use `q/prepare` to validate and render once.

**One named parameter**

```sql
SELECT email FROM users WHERE id = 2
```

```clojure
(q/prepare (q/select [users/email] (q/from users/table) (q/where (q/= users/id (q/param :id)))))
```

**Several parameters, including LIMIT**

```sql
SELECT email FROM users WHERE age >= 20 ORDER BY id LIMIT 2
```

```clojure
(q/prepare (q/select [users/email] (q/from users/table)
                     (q/where (q/>= users/age (q/param :min)))
                     (q/order-by users/id)
                     (q/limit (q/param :n))))
```
