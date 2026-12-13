# Related rows and errors

## 9. Related rows

`q/with` fetches rows related through foreign keys, nested as deep as you like, with **one
extra query per relation**, never one per row:

```clojure
(q/execute! ds
  (q/select [users/email]
            (q/from users/table)
            (q/where (q/in users/id [1 2]))
            (q/order-by users/id)
            (q/with orders/table
                    {:query (q/query (q/select [orders/id orders/total]) (q/order-by orders/id))
                     :with  [(q/with order-items/table
                                     {:query (q/select [order-items/product-id order-items/quantity])})]})))
;; => [{:users/email "ann@x.io"
;;      :users/orders [{:orders/id 1 :orders/total 17.00M
;;                      :orders/order_items [{:order_items/product_id 1 :order_items/quantity 2}]}
;;                     {:orders/id 2 :orders/total 199.00M
;;                      :orders/order_items [{:order_items/product_id 3 :order_items/quantity 1}]}]}
;;     {:users/email "bob@x.io"
;;      :users/orders [{:orders/id 3 :orders/total 2.40M
;;                      :orders/order_items [{:order_items/product_id 2 :order_items/quantity 2}]}
;;                     {:orders/id 4 :orders/total 35.00M
;;                      :orders/order_items [{:order_items/product_id 4 :order_items/quantity 1}]}]}]
;; 3 queries in total, however many users and orders there are.
```

[Related rows](../guides/related-rows.md#related-rows-qwith) covers belongs-to, several foreign keys to one
table, and limits.

## 10. When something is wrong

This is what clooq is for. These mistakes are reported with a clear message **before** the
query reaches the database. The DSL functions throw as soon as you call them:

```clojure
(q/= users/id "42")
;; throws: Type mismatch in [:= :users.id "42"]: users.id is bigint (numeric), but "42" is text

(q/insert-into users/table {users/age 30})
;; throws: INSERT into users is missing required (NOT NULL, no default) columns: email, name

(q/insert-into users/table {users/email (apply str (repeat 300 "x")) users/name "X"})
;; throws: Value too long for users.email varchar(255): 300 characters

(q/insert-into users/table {users/email "z@x.io" users/name nil})
;; throws: Cannot assign NULL to NOT NULL column users.name

(q/= orders/status "cancelled")
;; throws: Invalid value "cancelled" for enum column orders.status; allowed: new, paid, shipped

(q/= users/age nil)
;; throws: Comparison with NULL in [:= :users.age nil] is never true in SQL; use (q/is-null x) or (q/not-null x)

(q/format (q/select [orders/total] (q/from users/table)))
;; throws: Column orders.total is used, but orders is not in FROM/JOIN (in scope: users)

(q/select [users/emial] (q/from users/table))
;; does not compile: No such var: users/emial
```

Each exception carries the problems as data in `ex-data` (`:clooq/error`, `:message`, and
details). For query maps, including hand-written HoneySQL maps that use the generated
vars, `q/validate` returns the same problems as data without throwing:

```clojure
(q/validate {:select [users/id] :from [users/table] :where [:= users/id "42"]})
;; => [{:clooq/error :type-mismatch
;;      :message "Type mismatch in [:= :users.id \"42\"]: users.id is bigint (numeric), but \"42\" is text"
;;      ...}]
```

The same applies to changes in the database. After a migration, regenerate and the
compiler shows you every place that used a column that is gone; in CI the
[drift check](../schema/drift-check.md#how-the-check-works) fails the build when the code and the database disagree.
