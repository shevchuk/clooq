(ns clooq.result-test
  "Result schema inference (clooq.malli/result-row-form) and :validate?."
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [next.jdbc :as jdbc]
            [clojure.string]
            [clooq.core :as q]
            [clooq.malli :as cm]
            [clooq.schema :as s]
            [clooq.fixtures :refer [users orders u-id u-email u-age u-created-at
                                    o-id o-user-id o-total]]))

(def int4 [:int {:min Integer/MIN_VALUE :max Integer/MAX_VALUE}])
(def dec-free :clooq/decimal)

(defn- entries [q & [opts]] (drop 2 (cm/result-row-form q opts)))
(defn- entry-map [q & [opts]] (into {} (map vec) (entries q opts)))

(deftest plain-columns
  (is (= [:map {}
          [:users/id :int]
          [:users/email :string]
          [:users/age [:maybe int4]]]
         (cm/result-row-form (q/select [u-id u-email u-age] (q/from users)))))
  (testing "a Table in the selection expands to all its columns, in order"
    (is (= [:users/id :users/email :users/age :users/status :users/manager_id :users/created_at]
           (map first (entries (q/select users (q/from users))))))))

(deftest outer-join-nullability
  (let [sel [u-email o-total]]
    (testing "INNER JOIN: nothing becomes nullable"
      (is (= {:users/email :string :orders/total dec-free}
             (entry-map (q/select sel (q/from users) (q/join orders (q/on-fk orders users)))))))
    (testing "LEFT JOIN: the joined table's columns become nullable"
      (is (= {:users/email :string :orders/total [:maybe dec-free]}
             (entry-map (q/select sel (q/from users) (q/left-join orders (q/on-fk orders users)))))))
    (testing "RIGHT JOIN: the tables before it become nullable"
      (is (= {:users/email [:maybe :string] :orders/total dec-free}
             (entry-map (q/select sel (q/from users) (q/right-join orders (q/on-fk orders users)))))))
    (testing "FULL JOIN: both sides"
      (is (= {:users/email [:maybe :string] :orders/total [:maybe dec-free]}
             (entry-map (q/select sel (q/from users) (q/full-join orders (q/on-fk orders users)))))))
    (testing "data-first maps are inferred the same way"
      (is (= {:users/email :string :orders/total [:maybe dec-free]}
             (entry-map {:select sel :from [users] :left-join [orders [:= o-user-id u-id]]}))))))

(deftest aggregates
  (let [m (entry-map (q/select [(q/as (q/count) :n)
                                (q/as (q/count-distinct u-email) :emails)
                                (q/as (q/sum o-total) :spent)
                                (q/as (q/sum (s/col users :age)) :ages)
                                (q/as (q/sum o-id) :ids)
                                (q/as (q/avg u-age) :avg_age)
                                (q/as (q/min u-email) :first_email)
                                (q/as (q/max u-created-at) :last_seen)
                                (q/as (q/coalesce u-age 0) :age0)
                                (q/as (q/coalesce u-age (s/col users :manager_id)) :either)]
                               (q/from users)
                               (q/join orders (q/on-fk orders users))))]
    (is (= :int (:n m)) "COUNT is never NULL")
    (is (= :int (:emails m)))
    (is (= [:maybe dec-free] (:spent m)) "SUM(numeric) -> numeric, NULL over no rows")
    (is (= [:maybe :int] (:ages m)) "SUM(int) -> bigint")
    (is (= [:maybe dec-free] (:ids m)) "SUM(bigint) -> numeric")
    (is (= [:maybe dec-free] (:avg_age m)) "AVG(int) -> numeric")
    (is (= [:maybe :string] (:first_email m)) "MIN keeps the column type, nilable")
    (is (= [:maybe :time/instant] (:last_seen m)))
    (is (= int4 (:age0 m)) "COALESCE with a non-null argument is not nilable")
    (is (= [:maybe int4] (:either m)) "COALESCE of nullable columns stays nilable")))

(deftest keys-follow-the-query
  (testing "aliased column: qualified by the real table; computed expression: unqualified"
    (is (= [:users/mail :n]
           (map first (entries (q/select [(q/as u-email :mail) (q/as (q/count) :n)]
                                         (q/from users) (q/group-by u-email)))))))
  (testing "self join through aliases"
    (let [e (s/aliased users :e) mgr (s/aliased users :m)]
      (is (= {:users/email :string :users/manager [:maybe :string]}
             (entry-map (q/select [(s/of e u-email) (q/as (s/of mgr u-email) :manager)]
                                  (q/from e)
                                  (q/left-join mgr (q/on-fk e mgr))))))))
  (testing "duplicate keys: the later column wins (as in next.jdbc)"
    (let [e (s/aliased users :e) mgr (s/aliased users :m)]
      (is (= [[:users/email [:maybe :string]]]
             (entries (q/select [(s/of e u-email) (s/of mgr u-email)]
                                (q/from e) (q/left-join mgr (q/on-fk e mgr))))))))
  (testing ":keys :unqualified matches as-unqualified-maps"
    (is (= [:email :total]
           (map first (entries (q/select [u-email (q/as (q/sum o-total) :total)]
                                         (q/from users) (q/join orders (q/on-fk orders users))
                                         (q/group-by u-email))
                               {:keys :unqualified})))))
  (testing "an alias is the SQL label HoneySQL renders: dashes become underscores"
    (is (= ["SELECT users.email AS e_mail, COUNT(*) AS row_count FROM users"]
           (q/format (q/select [(q/as u-email :e-mail) (q/as (q/count) :row-count)] (q/from users)))))
    (is (= [:users/e_mail :row_count]
           (map first (entries (q/select [(q/as u-email :e-mail) (q/as (q/count) :row-count)]
                                         (q/from users)))))))
  (testing ":keys :kebab / :unqualified-kebab match as-kebab-maps / as-unqualified-kebab-maps"
    (let [q (q/select [u-email u-created-at (q/as (q/count) :row_count)]
                      (q/from users) (q/group-by u-email u-created-at))]
      (is (= [:users/email :users/created-at :row-count] (map first (entries q {:keys :kebab}))))
      (is (= [:email :created-at :row-count] (map first (entries q {:keys :unqualified-kebab}))))))
  (testing ":keys as a function of [table label]"
    (is (= [:EMAIL] (map first (entries (q/select [u-email] (q/from users))
                                        {:keys (fn [_ label] (keyword (clojure.string/upper-case label)))})))))
  (testing "unaliased expressions get the column name PostgreSQL gives them"
    (is (= [:count :max :now :coalesce :exists :case :?column?]
           (map first (entries (q/select [(q/count) (q/max u-age) (q/call :now) (q/coalesce u-age 0)
                                          (q/exists (q/select [o-id] (q/from orders)))
                                          [:case [:> u-age 1] 1 :else 2]
                                          [:+ u-age 1] (q/> u-age 1)]
                                         (q/from users) (q/group-by u-age)))))
        "(two ?column? entries: the later one wins, as in next.jdbc)")
    (is (= [:max] (map first (entries (q/select [(q/select [(q/max o-total)] (q/from orders))] (q/from users)))))
        "a scalar subquery is named after its column"))
  (testing "raw HoneySQL keywords: qualified keys, unknown type"
    (is (= {:users/email :any :email :any}
           (entry-map {:select [:users.email :email] :from [:users]})))))

(deftest order-is-kept-beyond-eight-columns
  (let [wide (s/table {:name "w" :columns (for [i (range 12)] {:name (str "c" i) :type :integer})})]
    (is (= (map #(keyword "w" (str "c" %)) (range 12))
           (map first (entries (q/select wide (q/from wide))))))))

(deftest subqueries-and-booleans
  (let [top (q/select [(q/max o-total)] (q/from orders) (q/where (q/= o-user-id u-id)))
        m   (entry-map (q/select [u-email
                                  (q/as top :top)
                                  (q/as (q/exists (q/select [1] (q/from orders) (q/where (q/= o-user-id u-id)))) :has_orders)
                                  (q/as (q/> u-age 18) :adult)]
                                 (q/from users)))]
    (is (= [:maybe dec-free] (:top m)) "scalar subquery: its single column, nilable")
    (is (= :boolean (:has_orders m)))
    (is (= [:maybe :boolean] (:adult m)))))

(deftest options
  (is (= {} (second (cm/result-row-form (q/select [u-id] (q/from users))))) "open by default")
  (is (= {:closed true} (second (cm/result-row-form (q/select [u-id] (q/from users)) {:closed? true}))))
  (testing "overrides apply to result columns"
    (let [t (s/table {:name "p" :columns [{:name "profile" :type :jsonb :nullable? true}]})
          c (s/col t :profile)]
      (is (= [[:p/profile [:maybe [:map {:clooq/json true} [:theme :string]]]]]
             (entries (q/select [c] (q/from t)) {:overrides {c [:map [:theme :string]]}})))))
  (is (thrown? clojure.lang.ExceptionInfo (cm/result-row-form (q/delete-from users))))
  (is (m/schema? (cm/result (q/select [u-id] (q/from users)))))
  (is (= :vector (m/type (cm/result (q/select [u-id] (q/from users)))))))

(deftest select-renders-dsl-expressions-correctly
  (testing "HoneySQL reads [:count :*] in a SELECT list as `count AS *`; DSL expressions are wrapped"
    (is (= ["SELECT COUNT(*) FROM users"] (q/format (q/select [(q/count)] (q/from users)))))
    (is (= ["SELECT users.email, MAX(users.age) FROM users GROUP BY users.email"]
           (q/format (q/select [u-email (q/max u-age)] (q/from users) (q/group-by u-email)))))
    (is (= ["SELECT users.age > ? FROM users" 18]
           (q/format (q/select [(q/> u-age 18)] (q/from users)))))
    (is (= ["SELECT COUNT(*) AS n FROM users"] (q/format (q/select [(q/as (q/count) :n)] (q/from users)))))
    (is (= ["SELECT users.email AS mail FROM users"] (q/format (q/select [(q/as u-email :mail)] (q/from users)))))
    (is (= ["INSERT INTO users (email) VALUES (?) RETURNING users.id, NOW()" "a"]
           (q/format (q/insert-into users {u-email "a"} (q/returning u-id (q/call :now))))))))

(def h2-ddl
  ["CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(255) NOT NULL, age INTEGER,
                        status TEXT NOT NULL DEFAULT 'a', manager_id BIGINT,
                        created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP)"
   "CREATE TABLE orders (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, total NUMERIC NOT NULL,
                         placed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP)"
   "INSERT INTO users (id, email, age) VALUES (1, 'ann@x.io', 30), (2, 'bob@x.io', NULL)"
   "INSERT INTO orders (id, user_id, total) VALUES (1, 1, 10.5)"])

(deftest returning-rows
  (testing "RETURNING is described like a SELECT from the target table"
    (is (= {:users/id :int :users/created_at :time/instant :now :any}
           (entry-map (q/insert-into users {u-email "a"} (q/returning u-id u-created-at (q/call :now))))))
    (is (= {:orders/total dec-free}
           (entry-map (q/delete-from orders (q/where (q/= o-id 1)) (q/returning o-total)))))))

(deftest validate-option
  (with-open [conn (jdbc/get-connection
                    (jdbc/get-datasource {:jdbcUrl (str "jdbc:h2:mem:res" (System/nanoTime)
                                                        ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")}))]
    (doseq [stmt h2-ddl] (jdbc/execute! conn [stmt]))
    (let [left (q/select [u-email u-created-at o-total] (q/from users)
                         (q/left-join orders (q/on-fk orders users)) (q/order-by u-email))]
      (testing "decoded rows match their schema, including LEFT JOIN NULLs"
        (let [rows (q/execute! conn left {:validate? true})]
          (is (= 2 (count rows)))
          (is (instance? java.time.Instant (:users/created_at (first rows))))
          (is (nil? (:orders/total (second rows))))))
      (testing "execute-one! validates a single row"
        (is (map? (q/execute-one! conn left {:validate? true}))))
      (testing "key strategies, with aliases: keys come from the query, so H2 and PostgreSQL agree"
        (let [q (q/select [u-email u-created-at (q/as o-total :order-total) (q/as (q/count) :row-count)]
                          (q/from users) (q/left-join orders (q/on-fk orders users))
                          (q/group-by u-email u-created-at o-total))]
          (is (= #{:users/email :users/created_at :orders/order_total :row_count}
                 (set (keys (first (q/execute! conn q {:validate? true}))))))
          (is (= #{:email :created-at :order-total :row-count}
                 (set (keys (first (q/execute! conn q {:validate? true :keys :unqualified-kebab}))))))
          (is (= #{:users/email :users/created-at :orders/order-total :row-count}
                 (set (keys (first (q/execute! conn q {:validate? true :keys :kebab}))))))))
      (testing "rows that don't match the schema are reported as :invalid-result"
        (let [e (try (q/execute! conn left {:validate? true :overrides {o-total :string}}) nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= :invalid-result (:clooq/error (ex-data e))))
          (is (= [0] (:rows (ex-data e))) "the offending row indexes")))
      (testing "explain-result returns the problem as data"
        (is (nil? (cm/explain-result left [{:users/email "a" :users/created_at (java.time.Instant/now)
                                            :orders/total nil}] {})))
        (is (= :invalid-result
               (:clooq/error (cm/explain-result (q/select [u-email o-total] (q/from users)
                                                          (q/join orders (q/on-fk orders users)))
                                                [{:users/email "bob@x.io" :orders/total nil}]
                                                {})))
            "an INNER JOIN schema rejects NULLs a LEFT JOIN produces"))
      (testing ":validate? is ignored for statements without rows"
        (is (= 1 (:next.jdbc/update-count
                  (q/execute-one! conn (q/update users (q/set {u-age 31}) (q/where (q/= u-id 1)))
                                  {:validate? true}))))))))
