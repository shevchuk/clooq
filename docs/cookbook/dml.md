# INSERT, UPDATE, DELETE

## Insert

Rows are maps from column to value. A vector of maps inserts several rows. Missing columns use their defaults.

**One row**

```sql
INSERT INTO users (email, name) VALUES ('fay@x.io', 'Fay')
```

```clojure
(q/insert-into users/table {users/email "fay@x.io" users/name "Fay"})
```

**RETURNING**

```sql
INSERT INTO users (email, name, age) VALUES ('fay@x.io', 'Fay', 33) RETURNING id, status
```

```clojure
(q/insert-into users/table {users/email "fay@x.io" users/name "Fay" users/age 33}
               (q/returning users/id users/status))
```

**Several rows in one statement**

```sql
INSERT INTO users (email, name) VALUES ('fay@x.io', 'Fay'), ('gus@x.io', 'Gus')
```

```clojure
(q/insert-into users/table [{users/email "fay@x.io" users/name "Fay"}
                            {users/email "gus@x.io" users/name "Gus"}])
```

**Enum column: the label as a string**

```sql
INSERT INTO orders (user_id, total, status) VALUES (2, 10.00, 'paid')
```

```clojure
(q/insert-into orders/table {orders/user-id 2 orders/total 10.00M orders/status "paid"})
```

**Array and jsonb columns: vector and map**

```sql
INSERT INTO products (sku, name, price, tags, attrs)
VALUES ('CUP-1', 'Cup', 4.00, ARRAY['kitchen'], '{"color": "white"}')
```

```clojure
(q/insert-into products/table {products/sku "CUP-1" products/name "Cup" products/price 4.00M
                               products/tags ["kitchen"]
                               products/attrs {:color "white"}})
```

**INSERT ... SELECT: HoneySQL data; the column list uses plain keywords**

```sql
INSERT INTO users (email, name) SELECT sku || '@shop.io', name FROM products WHERE price < 10
```

```clojure
(q/query {:insert-into [[users/table [:email :name]]
                        (q/select [(q/as [:|| products/sku "@shop.io"] :email) products/name]
                                  (q/from products/table)
                                  (q/where (q/< products/price 10)))]})
```

**ON CONFLICT DO NOTHING**

```sql
INSERT INTO users (email, name) VALUES ('ann@x.io', 'Another Ann') ON CONFLICT (email) DO NOTHING
```

```clojure
(q/insert-into users/table {users/email "ann@x.io" users/name "Another Ann"}
               (q/on-conflict users/email) (q/do-nothing))
```

**ON CONFLICT DO UPDATE (sets the columns from the new row)**

```sql
INSERT INTO users (email, name, age) VALUES ('ann@x.io', 'Ann', 31)
ON CONFLICT (email) DO UPDATE SET age = EXCLUDED.age
```

```clojure
(q/insert-into users/table {users/email "ann@x.io" users/name "Ann" users/age 31}
               (q/on-conflict users/email) (q/do-update-set users/age))
```

**Several rows with ON CONFLICT: every row is upserted**

```sql
INSERT INTO users (email, age) VALUES ('a@b.c', 1), ('d@e.f', 2)
ON CONFLICT (email) DO UPDATE SET age = EXCLUDED.age
```

```clojure
(q/insert-into users/table [{users/email "a@b.c" users/age 1}
                            {users/email "d@e.f" users/age 2}]
               (q/on-conflict users/email) (q/do-update-set users/age))
```

## Update

`q/set` takes a map of column to value or expression. Without `q/where`, every row is updated.

**One column**

```sql
UPDATE users SET status = 'blocked' WHERE id = 2
```

```clojure
(q/update users/table (q/set {users/status "blocked"}) (q/where (q/= users/id 2)))
```

**Several columns**

```sql
UPDATE users SET status = 'blocked', age = 26 WHERE email = 'bob@x.io'
```

```clojure
(q/update users/table
          (q/set {users/status "blocked" users/age 26})
          (q/where (q/= users/email "bob@x.io")))
```

**Expression: `age = age + 1`**

```sql
UPDATE users SET age = age + 1 WHERE age IS NOT NULL
```

```clojure
(q/update users/table (q/set {users/age [:+ users/age 1]}) (q/where (q/not-null users/age)))
```

**RETURNING**

```sql
UPDATE orders SET status = 'shipped' WHERE id = 3 RETURNING id, status
```

```clojure
(q/update orders/table (q/set {orders/status "shipped"}) (q/where (q/= orders/id 3))
          (q/returning orders/id orders/status))
```

**Array function**

```sql
UPDATE products SET tags = array_append(tags, 'sale') WHERE sku = 'PEN-1'
```

```clojure
(q/update products/table
          (q/set {products/tags [:array_append products/tags "sale"]})
          (q/where (q/= products/sku "PEN-1")))
```

**WHERE ... IN (subquery)**

```sql
UPDATE orders SET status = 'paid' WHERE user_id IN (SELECT id FROM users WHERE status = 'blocked')
```

```clojure
(q/update orders/table
          (q/set {orders/status "paid"})
          (q/where (q/in orders/user-id
                         (q/select [users/id] (q/from users/table)
                                   (q/where (q/= users/status "blocked"))))))
```

**UPDATE ... FROM: `{:from [...]}` as a fragment**

```sql
UPDATE orders SET status = 'paid' FROM users WHERE orders.user_id = users.id AND users.status = 'blocked'
```

```clojure
(q/update orders/table
          (q/set {orders/status "paid"})
          {:from [users/table]}
          (q/where (q/= orders/user-id users/id) (q/= users/status "blocked")))
```

## Delete

**DELETE with a condition**

```sql
DELETE FROM order_items WHERE order_id = 5
```

```clojure
(q/delete-from order-items/table (q/where (q/= order-items/order-id 5)))
```

**RETURNING**

```sql
DELETE FROM order_items WHERE quantity > 1 RETURNING order_id, line_no
```

```clojure
(q/delete-from order-items/table (q/where (q/> order-items/quantity 1))
               (q/returning order-items/order-id order-items/line-no))
```

**DELETE ... USING: `{:using [...]}` as a fragment**

```sql
DELETE FROM order_items USING orders WHERE order_items.order_id = orders.id AND orders.status = 'new'
```

```clojure
(q/delete-from order-items/table
               {:using [orders/table]}
               (q/where (q/= order-items/order-id orders/id) (q/= orders/status "new")))
```
