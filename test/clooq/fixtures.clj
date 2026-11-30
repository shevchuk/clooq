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

(def u-id (s/col users "id"))
(def u-email (s/col users "email"))
(def u-age (s/col users "age"))
(def u-status (s/col users "status"))
(def u-created-at (s/col users "created_at"))
(def o-id (s/col orders "id"))
(def o-user-id (s/col orders "user_id"))
(def o-total (s/col orders "total"))
