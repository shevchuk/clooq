(ns clooq.fixtures
  "Hand-written equivalents of generated table namespaces."
  (:require [clooq.schema :as s]))

(def users
  (s/table
   {:name "users"
    :columns [{:name "id" :type :bigint :db-type "int8" :primary-key? true
               :has-default? true :auto-increment? true}
              {:name "email" :type :varchar :db-type "varchar"}
              {:name "age" :type :integer :db-type "int4" :nullable? true}
              {:name "status" :type :text :db-type "text" :has-default? true}
              {:name "manager_id" :type :bigint :db-type "int8" :nullable? true}
              {:name "created_at" :type :timestamptz :db-type "timestamptz" :has-default? true}]
    :primary-key ["id"]
    :foreign-keys [{:name "users_manager_fk" :columns ["manager_id"]
                    :references {:schema nil :table "users" :columns ["id"]}}]}))

(def orders
  (s/table
   {:name "orders"
    :columns [{:name "id" :type :bigint :primary-key? true :auto-increment? true :has-default? true}
              {:name "user_id" :type :bigint}
              {:name "total" :type :decimal}
              {:name "placed_at" :type :timestamptz :has-default? true}]
    :primary-key ["id"]
    :foreign-keys [{:name "orders_user_fk" :columns ["user_id"]
                    :references {:schema nil :table "users" :columns ["id"]}}]}))

(def tickets
  (s/table
   {:name "tickets"
    :columns [{:name "id" :type :bigint :primary-key? true :auto-increment? true :has-default? true}
              {:name "code" :type :varchar :db-type "varchar" :size 8}
              {:name "mood" :type :enum :db-type "mood" :enum-values ["happy" "sad"]}
              {:name "state" :type :enum :db-type "\"billing\".\"state\"" :enum-values ["open" "paid"]
               :nullable? true}
              {:name "amount" :type :decimal :db-type "numeric" :precision 10 :scale 2 :nullable? true}]
    :primary-key ["id"]}))

(def docs
  (s/table
   {:name "docs"
    :columns [{:name "id" :type :bigint :primary-key? true :has-default? true}
              {:name "tags" :type :array :db-type "_text" :element-type :text :nullable? true}
              {:name "moods" :type :array :db-type "_mood" :element-type :enum
               :enum-values ["happy" "sad"] :nullable? true}
              {:name "states" :type :array :db-type "\"billing\".\"_state\"" :element-type :enum
               :enum-values ["open" "paid"] :nullable? true}
              {:name "data" :type :jsonb :db-type "jsonb" :nullable? true}]
    :primary-key ["id"]}))

(def d-id (s/col docs "id"))
(def d-tags (s/col docs "tags"))
(def d-moods (s/col docs "moods"))
(def d-states (s/col docs "states"))
(def d-data (s/col docs "data"))

(def t-id (s/col tickets "id"))
(def t-code (s/col tickets "code"))
(def t-mood (s/col tickets "mood"))
(def t-state (s/col tickets "state"))

(def u-id (s/col users "id"))
(def u-email (s/col users "email"))
(def u-age (s/col users "age"))
(def u-status (s/col users "status"))
(def u-created-at (s/col users "created_at"))
(def o-id (s/col orders "id"))
(def o-user-id (s/col orders "user_id"))
(def o-total (s/col orders "total"))
