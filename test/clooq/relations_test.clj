(ns clooq.relations-test
  "q/with: related rows through foreign keys, on H2 with introspected FKs."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [clooq.core :as q]
            [clooq.introspect :as introspect]
            [clooq.malli :as cm]
            [clooq.relations :as rel]
            [clooq.schema :as s]))

(def ddl
  ["CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(100) NOT NULL,
                        manager_id BIGINT REFERENCES users(id))"
   "CREATE TABLE addresses (id BIGINT PRIMARY KEY, city VARCHAR(50) NOT NULL)"
   "CREATE TABLE orders (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL REFERENCES users(id),
                         ship_to BIGINT REFERENCES addresses(id),
                         bill_to BIGINT REFERENCES addresses(id),
                         total NUMERIC(10,2) NOT NULL)"
   "CREATE TABLE order_items (order_id BIGINT NOT NULL REFERENCES orders(id), line_no INT NOT NULL,
                              sku VARCHAR(20) NOT NULL, PRIMARY KEY (order_id, line_no))"
   "CREATE TABLE shipments (id BIGINT PRIMARY KEY, order_id BIGINT NOT NULL, line_no INT NOT NULL,
                            carrier VARCHAR(20) NOT NULL,
                            FOREIGN KEY (order_id, line_no) REFERENCES order_items(order_id, line_no))"
   "INSERT INTO users VALUES (1, 'ann@x.io', NULL), (2, 'bob@x.io', 1), (3, 'cid@x.io', 1)"
   "INSERT INTO addresses VALUES (10, 'Oslo'), (11, 'Rome')"
   "INSERT INTO orders VALUES (100, 1, 10, 11, 30.00), (101, 1, NULL, 10, 5.00), (102, 2, 11, 11, 12.50)"
   "INSERT INTO order_items VALUES (100, 1, 'A'), (100, 2, 'B'), (102, 1, 'C')"
   "INSERT INTO shipments VALUES (1000, 100, 1, 'DHL'), (1001, 100, 2, 'UPS'), (1002, 100, 2, 'DHL')"])

(def ^:dynamic *ds* nil)
(def ^:dynamic *t* nil)

(use-fixtures :once
  (fn [f]
    (let [ds (jdbc/get-datasource {:jdbcUrl (str "jdbc:h2:mem:rel" (System/nanoTime)
                                                 ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")})]
      (doseq [stmt ddl] (jdbc/execute! ds [stmt]))
      (binding [*ds* ds
                *t*  (s/tables (introspect/introspect ds))]
        (f)))))

(defn- t [n] (*t* n))
(defn- c [tbl col] (s/col (t tbl) col))

(defn- counting
  "[connectable statements-atom]: counts the SQL statements executed."
  []
  (let [log (atom [])]
    [(jdbc/with-logging *ds* (fn [_ sql-params] (swap! log conj (first sql-params)))) log]))

(deftest has-many
  (let [[ds log] (counting)
        rows (q/execute! ds (q/select [(c "users" "email")] (q/from (t "users"))
                                      (q/with (t "orders") {:query (q/order-by (c "orders" "id"))})
                                      (q/order-by (c "users" "id"))))]
    (testing "each user gets a vector of its orders (empty when none)"
      (is (= [["ann@x.io" [100 101]] ["bob@x.io" [102]] ["cid@x.io" []]]
             (map (juxt :users/email #(mapv :orders/id (:users/orders %))) rows))))
    (testing "link columns that weren't selected are fetched and then removed"
      (is (= #{:users/email :users/orders} (set (keys (first rows)))))
      (is (= #{:orders/id :orders/user_id :orders/ship_to :orders/bill_to :orders/total}
             (set (keys (first (:users/orders (first rows))))))
          "the related rows are whole rows by default"))
    (testing "values are decoded like any other result"
      (is (= 30.00M (-> rows first :users/orders first :orders/total))))
    (testing "one query for the users, one for all their orders: no N+1"
      (is (= 2 (count @log)))
      (is (re-find #"WHERE orders.user_id IN \(\?, \?, \?\)" (second @log))))))

(deftest belongs-to
  (let [rows (q/execute! *ds* (q/select [(c "orders" "id")] (q/from (t "orders"))
                                        (q/with (t "users"))
                                        (q/order-by (c "orders" "id"))))]
    (testing "named after the FK column without _id; a row, not a vector"
      (is (= [[100 "ann@x.io"] [101 "ann@x.io"] [102 "bob@x.io"]]
             (map (juxt :orders/id (comp :users/email :orders/user)) rows)))))
  (testing "several FKs to the same table: pick one with :fk, name it with :as"
    (is (= :ambiguous-relation
           (:clooq/error (first (q/validate (q/select [(c "orders" "id")] (q/from (t "orders"))
                                                      (q/with (t "addresses"))))))))
    (let [fk-of (fn [col] (:name (first (filter #(= [col] (:columns %)) (:foreign-keys (t "orders"))))))
          rows  (q/execute! *ds* (q/select [(c "orders" "id")] (q/from (t "orders"))
                                           (q/with (t "addresses") {:fk (fk-of "ship_to") :as :ship-to})
                                           (q/with (t "addresses") {:fk (fk-of "bill_to") :as :bill-to})
                                           (q/order-by (c "orders" "id"))))]
      (is (= [[100 "Oslo" "Rome"] [101 nil "Oslo"] [102 "Rome" "Rome"]]
             (map (juxt :orders/id (comp :addresses/city :ship-to) (comp :addresses/city :bill-to)) rows))
          "a NULL FK gives nil"))))

(deftest nested-and-filtered
  (let [[ds log] (counting)
        rows (q/execute! ds (q/select [(c "users" "email")] (q/from (t "users"))
                                      (q/where (q/= (c "users" "id") 1))
                                      (q/with (t "orders")
                                              {:query (q/query (q/where (q/> (c "orders" "total") 10M))
                                                               (q/select [(c "orders" "total")]))
                                               :with  [(q/with (t "order_items")
                                                               {:query (q/order-by (c "order_items" "line_no"))
                                                                :with [(q/with (t "shipments")
                                                                               {:query (q/order-by (c "shipments" "id"))})]})]}))
                         {:validate? true})]
    (is (= [{:users/email "ann@x.io"
             :users/orders [{:orders/total 30.00M
                             :orders/order_items
                             [{:order_items/order_id 100 :order_items/line_no 1 :order_items/sku "A"
                               :order_items/shipments [{:shipments/id 1000 :shipments/order_id 100
                                                        :shipments/line_no 1 :shipments/carrier "DHL"}]}
                              {:order_items/order_id 100 :order_items/line_no 2 :order_items/sku "B"
                               :order_items/shipments [{:shipments/id 1001 :shipments/order_id 100
                                                        :shipments/line_no 2 :shipments/carrier "UPS"}
                                                       {:shipments/id 1002 :shipments/order_id 100
                                                        :shipments/line_no 2 :shipments/carrier "DHL"}]}]}]}]
           rows)
        "the :query of a relation filters and selects; links are added and removed at every level")
    (testing "one query per level"
      (is (= 4 (count @log))))
    (testing "a composite foreign key is matched on all its columns"
      (is (re-find #"\(shipments.order_id = \?\) AND \(shipments.line_no = \?\)" (last @log))))))

(deftest self-references
  (testing "a self-referencing FK is ambiguous until :kind says which side"
    (is (= :ambiguous-relation
           (:clooq/error (first (q/validate (q/select [(c "users" "email")] (q/from (t "users"))
                                                      (q/with (t "users")))))))))
  (let [rows (q/execute! *ds* (q/select [(c "users" "email")] (q/from (t "users"))
                                        (q/with (t "users") {:kind :one :as :manager})
                                        (q/with (t "users") {:kind :many :as :reports
                                                             :query (q/order-by (c "users" "id"))})
                                        (q/order-by (c "users" "id"))))]
    (is (= [["ann@x.io" nil ["bob@x.io" "cid@x.io"]]
            ["bob@x.io" "ann@x.io" []]
            ["cid@x.io" "ann@x.io" []]]
           (map (juxt :users/email (comp :users/email :manager) #(mapv :users/email (:reports %))) rows)))))

(deftest problems-and-schemas
  (testing "no foreign key between the tables"
    (is (= :no-relation
           (:clooq/error (first (q/validate (q/select [(c "addresses" "city")] (q/from (t "addresses"))
                                                      (q/with (t "order_items")))))))))
  (testing "problems in the related query are reported too"
    (is (= :type-mismatch
           (:clooq/error (first (q/validate {:select [(c "users" "email")] :from [(t "users")]
                                             :clooq/with [{:table (t "orders")
                                                           :query {:where [:= (c "orders" "total") "x"]}}]}))))))
  (testing "execute! throws relation problems before running anything"
    (is (thrown? clojure.lang.ExceptionInfo
                 (q/execute! *ds* (q/select [(c "users" "email")] (q/from (t "users")) (q/with (t "users")))))))
  (testing "result schemas nest: has-many -> [:vector row], belongs-to -> [:maybe row]"
    (is (= [:map {}
            [:orders/id :int]
            [:orders/user [:maybe [:map {} [:users/email [:string {:max 100}]]]]]
            [:orders/order_items [:vector [:map {} [:order_items/sku [:string {:max 20}]]]]]]
           (cm/result-row-form (q/select [(c "orders" "id")] (q/from (t "orders"))
                                         (q/with (t "users") {:query (q/select [(c "users" "email")])})
                                         (q/with (t "order_items") {:query (q/select [(c "order_items" "sku")])}))))))
  (testing "rendering ignores relations: they are run by clooq"
    (is (= ["SELECT users.email FROM users"]
           (q/format (q/select [(c "users" "email")] (q/from (t "users")) (q/with (t "orders"))))))))

(deftest key-strategies-apply
  (let [row (q/execute-one! *ds* (q/select [(c "orders" "id")] (q/from (t "orders"))
                                           (q/where (q/= (c "orders" "id") 100))
                                           (q/with (t "order_items") {:query (q/select [(c "order_items" "sku")])}))
                            {:keys :unqualified-kebab :validate? true})]
    (is (= {:id 100 :order-items [{:sku "A"} {:sku "B"}]}
           (update row :order-items #(sort-by :sku %))))))

(deftest many-parents-are-chunked
  (let [conn (jdbc/get-datasource {:jdbcUrl (str "jdbc:h2:mem:chunk" (System/nanoTime)
                                                 ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")})]
    (jdbc/execute! conn ["CREATE TABLE p (id INT PRIMARY KEY)"])
    (jdbc/execute! conn ["CREATE TABLE ch (id INT PRIMARY KEY, p_id INT NOT NULL REFERENCES p(id))"])
    (jdbc/execute! conn ["INSERT INTO p SELECT \"X\" FROM SYSTEM_RANGE(1, 2500)"])
    (jdbc/execute! conn ["INSERT INTO ch SELECT \"X\", \"X\" FROM SYSTEM_RANGE(1, 2500)"])
    (let [tables (s/tables (introspect/introspect conn))
          log    (atom 0)
          ds     (jdbc/with-logging conn (fn [_ _] (swap! log inc)))
          rows   (q/execute! ds (q/select (tables "p") (q/from (tables "p")) (q/with (tables "ch"))))]
      (is (= 2500 (count rows)))
      (is (every? #(= [(:p/id %)] (mapv :ch/p_id (:p/ch %))) rows))
      (is (= 4 @log) "1 parent query + 3 chunks of at most 1000 link values"))))

(deftest relation-resolution
  (let [users (t "users") orders (t "orders")]
    (is (= :many (:kind (:relation (rel/resolve-relation users {:table orders})))))
    (is (= :one (:kind (:relation (rel/resolve-relation orders {:table users})))))
    (is (= :no-parent-table (:clooq/error (:problem (rel/resolve-relation nil {:table users})))))
    (is (= :invalid-relation (:clooq/error (:problem (rel/resolve-relation users {:table :orders})))))))
