# Writing data

## 6. Changing data

`q/insert-into`, `q/update` and `q/delete-from` take the same clauses. `q/returning`
gives back columns of the changed rows. Without it, you get next.jdbc's update count.

```sql
INSERT INTO users (email, name, age) VALUES ('fay@x.io', 'Fay', 33) RETURNING id, status
```

```clojure
(q/execute! ds (q/insert-into users/table {users/email "fay@x.io" users/name "Fay" users/age 33}
                              (q/returning users/id users/status)))
;; => [{:users/id 6 :users/status "active"}]
```

```sql
UPDATE orders SET status = 'shipped' WHERE id = 3 RETURNING id, status
```

```clojure
(q/execute! ds (q/update orders/table (q/set {orders/status "shipped"}) (q/where (q/= orders/id 3))
                         (q/returning orders/id orders/status)))
;; => [{:orders/id 3 :orders/status "shipped"}]
```

```sql
DELETE FROM order_items WHERE order_id = 5
```

```clojure
(q/delete-from order-items/table (q/where (q/= order-items/order-id 5)))
```

Values are encoded by the column's type, so you write Clojure data: a vector for an
array column, a map for `jsonb`, a string for an enum label. See
[the database boundary](../guides/database-boundary.md#the-database-boundary).

```sql
INSERT INTO products (sku, name, price, tags, attrs)
VALUES ('CUP-1', 'Cup', 4.00, ARRAY['kitchen'], '{"color": "white"}')
```

```clojure
(q/insert-into products/table {products/sku "CUP-1" products/name "Cup" products/price 4.00M
                               products/tags ["kitchen"]
                               products/attrs {:color "white"}})
```

Upserts, multi-row inserts and the rest are in the cookbook:
[insert](../cookbook/dml.md#insert), [update](../cookbook/dml.md#update), [delete](../cookbook/dml.md#delete).

## 7. Parameters and prepared queries

`q/param` marks a named parameter. A prepared query is validated, coerced and rendered
once, then reused with different values.

```sql
SELECT email FROM users WHERE age >= 20 ORDER BY id LIMIT 2
```

```clojure
(q/prepare (q/select [users/email] (q/from users/table)
                     (q/where (q/>= users/age (q/param :min)))
                     (q/order-by users/id)
                     (q/limit (q/param :n))))
```

```clojure
;; (:sql prepared) => "SELECT users.email FROM users WHERE users.age >= ? ORDER BY users.id ASC LIMIT ?"
;; => [{:users/email "ann@x.io"}
;;     {:users/email "bob@x.io"}]
```

`q/execute-one!` is like `q/execute!` but returns the first row, or `nil`:

```clojure
(q/execute-one! ds (q/select [users/email] (q/from users/table) (q/where (q/= users/id 2))))
;; => {:users/email "bob@x.io"}
```

## 8. Transactions

`ds` can be a next.jdbc transaction. Everything runs in it, and an exception rolls it back.

```clojure
(jdbc/with-transaction [tx ds]
  (q/execute! tx (q/insert-into users/table {users/email "fay@x.io" users/name "Fay"}))
  (q/execute! tx (q/update orders/table (q/set {orders/status "paid"}) (q/where (q/= orders/id 3))))
  (q/execute-one! tx (q/select [(q/count)] (q/from users/table))))
;; => {:count 6}
```

Mistakes in values are caught when a statement is built, so build your queries before you
open the transaction if you want them reported before any statement runs.
