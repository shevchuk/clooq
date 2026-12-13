# Related rows (`q/with`)

Relations come from the foreign keys clooq already knows; nothing is declared.
`q/with` fetches the rows related to every result row with **one extra query per
relation** (`WHERE fk IN (…)`, in chunks of 1000), never one per row, and attaches
them:

- **has-many** (the other table has a FK to this one): a vector of rows;
- **belongs-to** (this table has a FK to the other one): a row or `nil`.

```clojure
;; users with their orders (has-many), each order with its items (nested)
(q/execute! ds
  (q/select [users/email] (q/from users/table)
            (q/where (q/= users/status "active"))
            (q/with orders/table
                    {:query (q/query (q/where (q/> orders/total 10M))
                                     (q/order-by orders/placed-at :desc))
                     :with  [(q/with order-items/table)]})))
;; => [{:users/email "ann@x.io"
;;      :users/orders [{:orders/id 100 :orders/total 30.00M :orders/placed_at #inst ...
;;                      :orders/order_items [{:order_items/sku "A" ...} ...]}]}
;;     {:users/email "cid@x.io" :users/orders []}]
;; 3 queries in total, whatever the number of users and orders.

;; orders with their user (belongs-to: named after orders.user_id -> :orders/user)
(q/execute! ds (q/select [orders/id] (q/from orders/table)
                         (q/with users/table {:query (q/select [users/email])})))
;; => [{:orders/id 100 :orders/user {:users/email "ann@x.io"}} ...]

;; several FKs to the same table, or a self-reference: say which one
(q/with addresses/table {:fk "orders_ship_to_fkey" :as :ship-to})
(q/with users/table {:kind :one :as :manager})     ; users.manager_id -> users.id
(q/with users/table {:kind :many :as :reports})    ; the other direction
```

Things to know:

- **Link columns.** The columns the relation links on (`users.id`,
  `orders.user_id`) are selected again under private aliases, read through those
  (never through the columns' own keys, which can collide), and removed afterwards,
  so rows have the shape you asked for.
- **`q/execute-one!`** limits the parent query to one row (unless it has a LIMIT), so
  related rows are fetched for that row only.
- **Options.** `:query` is a fragment for the related rows: WHERE, ORDER BY,
  SELECT, LIMIT … (a LIMIT applies to all related rows together, not per parent).
  `:as` names the key, `:fk` / `:kind` pick the relation, `:with` nests further.
- **Keys, decoding and validation.** Related rows are decoded and keyed like any
  other rows. `cm/result` describes them: `[:vector row]` for has-many,
  `[:maybe row]` for belongs-to. With `{:validate? true}` the whole tree is checked.
- **Problems are data.** Missing or ambiguous relations, and errors in a
  relation's own query, show up in `q/validate` like other problems.
- **Composite foreign keys** match on all their columns.
- **GROUP BY and DISTINCT.** A parent query with GROUP BY must group by its link columns.
  `q/with` on a `SELECT DISTINCT` (or `DISTINCT ON`) query is an error
  (`:distinct-with-relations`): the link columns it selects would change which rows are
  distinct. The query needs a `:select` (`:with-needs-select`): the link columns are added to it.
- **Key clashes.** If a relation's key is also the key of a selected column (selecting
  `post.author` and `(q/with author)`), it's an error (`:relation-key-conflict`); name the
  relation with `:as`; so is giving two relations the same key.
- **Query shapes.** The list of link values is padded to the next power of two (the last value
  repeated), so queries for 1 to 1000 parents use a handful of cached shapes. Ad hoc `IN` lists
  of 3 to 1024 values are padded the same way.
