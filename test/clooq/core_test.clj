(ns clooq.core-test
  (:require [clojure.test :refer [deftest is testing]]
            [clooq.core :as q]
            [clooq.schema :as s]
            [clooq.fixtures :refer [users orders u-id u-email u-age u-status
                                    u-created-at o-user-id o-total
                                    tickets t-id t-code t-mood t-state
                                    docs d-id d-tags d-moods d-states d-data]]))

(defn- error-kind [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (:clooq/error (ex-data e)))))

(defmacro throws-kind? [kind & body]
  `(is (= ~kind (error-kind (fn [] ~@body)))))

(deftest select-join-where
  (is (= ["SELECT users.id, users.email, orders.total FROM users LEFT JOIN orders ON users.id = orders.user_id WHERE (users.age > ?) AND (users.status = ?) ORDER BY users.created_at DESC LIMIT ?"
          18 "active" 20]
         (q/format
          (q/select [u-id u-email o-total]
                    (q/from users)
                    (q/left-join orders (q/= u-id o-user-id))
                    (q/where (q/> u-age 18)
                             (q/= u-status "active"))
                    (q/order-by u-created-at :desc)
                    (q/limit 20))))))

(deftest table-expands-to-columns
  (is (= ["SELECT users.id, users.email, users.age, users.status, users.manager_id, users.created_at FROM users"]
         (q/format (q/select users (q/from users))))))

(deftest data-first-honeysql-maps
  (testing "plain HoneySQL maps with schema objects render the same"
    (is (= ["SELECT users.email FROM users WHERE users.id = ?" 1]
           (q/format {:select [u-email] :from [users] :where [:= u-id 1]}))))
  (testing "and are validated the same way"
    (throws-kind? :type-mismatch
                  (q/format {:select [u-email] :from [users] :where [:= u-id "1"]}))))

(deftest type-checks
  (throws-kind? :type-mismatch (q/= u-id "hello"))
  (throws-kind? :type-mismatch (q/= u-email o-total))
  (throws-kind? :type-mismatch (q/in u-id [1 "two"]))
  (throws-kind? :type-mismatch (q/like u-age "1%"))
  (throws-kind? :type-mismatch (q/between u-created-at 1 2))
  (is (= [:between u-created-at (java.time.LocalDate/of 2026 1 1) java.time.Instant/EPOCH]
         (q/between u-created-at (java.time.LocalDate/of 2026 1 1) java.time.Instant/EPOCH)))
  (is (= [:= u-id o-user-id] (q/= u-id o-user-id)))
  (is (= [:> [:count :*] 3] (q/> (q/count) 3)))
  (throws-kind? :type-mismatch (q/> (q/count) "3")))

(deftest error-messages-are-readable
  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                        #"Type mismatch in \[:= :users.id \"hello\"\]: users.id is bigint \(numeric\), but \"hello\" is text"
                        (q/= u-id "hello"))))

(deftest null-handling
  (throws-kind? :null-comparison (q/= u-age nil))
  (throws-kind? :null-comparison (q/in u-age [1 nil]))
  (is (= ["SELECT users.id FROM users WHERE (users.age IS NULL) OR (users.manager_id IS NOT NULL)"]
         (q/format (q/select [u-id] (q/from users)
                             (q/where (q/or (q/is-null u-age)
                                            (q/not-null (s/col users :manager_id)))))))))

(deftest scope-checks
  (throws-kind? :column-not-in-scope
                (q/format (q/select [o-total] (q/from users))))
  (testing "correlated subquery sees outer tables"
    (is (= ["SELECT users.email FROM users WHERE EXISTS (SELECT ? FROM orders WHERE orders.user_id = users.id)" 1]
           (q/format (q/select [u-email] (q/from users)
                               (q/where (q/exists (q/select [1] (q/from orders)
                                                            (q/where (q/= o-user-id u-id)))))))))))

(deftest aliases-and-foreign-keys
  (is (= ["SELECT orders.total FROM orders INNER JOIN users ON orders.user_id = users.id"]
         (q/format (q/select [o-total] (q/from orders) (q/join users (q/on-fk orders users))))))
  (testing "self join through aliases"
    (let [e (s/aliased users :e)
          m (s/aliased users :m)]
      (is (= ["SELECT e.email, m.email AS manager FROM users AS e INNER JOIN users AS m ON e.manager_id = m.id"]
             (q/format (q/select [(s/of e u-email) (q/as (s/of m u-email) :manager)]
                                 (q/from e)
                                 (q/join m (q/on-fk e m))))))
      (testing "unaliased column is out of scope when only aliases are in FROM"
        (throws-kind? :column-not-in-scope
                      (q/format (q/select [u-email] (q/from e))))))))

(deftest composition
  (let [base   (q/select [u-id u-email] (q/from users) (q/where (q/= u-status "active")))
        search (fn [{:keys [min-age email-like]}]
                 (q/query base
                          (q/where (when min-age (q/>= u-age min-age))
                                   (when email-like (q/like u-email email-like)))
                          (q/limit 10)))]
    (is (= ["SELECT users.id, users.email FROM users WHERE users.status = ? LIMIT ?" "active" 10]
           (q/format (search {}))))
    (is (= ["SELECT users.id, users.email FROM users WHERE (users.status = ?) AND (users.age >= ?) LIMIT ?"
            "active" 21 10]
           (q/format (search {:min-age 21}))))))

(deftest aggregates
  (is (= ["SELECT users.email, COUNT(*) AS n, SUM(orders.total) AS spent FROM users INNER JOIN orders ON orders.user_id = users.id GROUP BY users.email HAVING COUNT(*) > ?" 2]
         (q/format (q/select [u-email (q/as (q/count) :n) (q/as (q/sum o-total) :spent)]
                             (q/from users)
                             (q/join orders (q/on-fk users orders))
                             (q/group-by u-email)
                             (q/having (q/> (q/count) 2)))))))

(deftest insert
  (is (= ["INSERT INTO users (email, age) VALUES (?, ?) RETURNING users.id" "a@b.c" 30]
         (q/format (q/insert-into users {u-email "a@b.c" u-age 30} (q/returning u-id)))))
  (is (= ["INSERT INTO users (email) VALUES (?)" "a@b.c"]
         (q/format (q/insert-into users {:email "a@b.c"}))))
  (throws-kind? :missing-required-columns (q/insert-into users {u-age 30}))
  (throws-kind? :null-into-not-null (q/insert-into users {u-email nil}))
  (throws-kind? :type-mismatch (q/insert-into users {u-email "x" u-age "thirty"}))
  (throws-kind? :unknown-column (q/insert-into users {:email "x" :nickname "y"}))
  (throws-kind? :foreign-column (q/insert-into users {u-email "x" o-total 1}))
  (testing "rows with different columns use DEFAULT, not NULL, for missing values"
    (is (= ["INSERT INTO users (email, age) VALUES (?, ?), (?, DEFAULT)" "a@b.c" 1 "d@e.f"]
           (q/format (q/insert-into users [{u-email "a@b.c" u-age 1} {u-email "d@e.f"}])))))
  (is (= ["INSERT INTO users (email) VALUES (?) ON CONFLICT (email) DO NOTHING" "a@b.c"]
         (q/format (q/insert-into users {u-email "a@b.c"}
                                  (q/on-conflict u-email) (q/do-nothing))))))

(deftest upsert-expressions-stay-qualified
  (testing "only the SET targets and the conflict columns are bare; expressions keep their table"
    (is (= [(str "INSERT INTO users (email, age) VALUES (?, ?) ON CONFLICT (email) "
                 "DO UPDATE SET age = users.age + excluded.age")
            "a@b.c" 1]
           (q/format (q/insert-into users {u-email "a@b.c" u-age 1}
                                    (q/on-conflict u-email)
                                    {:do-update-set {u-age [:+ u-age :excluded.age]}})))))
  (testing ":fields with a WHERE (the existing row is named by its table)"
    (is (= [(str "INSERT INTO users (email, age) VALUES (?, ?) ON CONFLICT (email) "
                 "DO UPDATE SET age = EXCLUDED.age WHERE users.status = ?")
            "a@b.c" 1 "active"]
           (q/format (q/insert-into users {u-email "a@b.c" u-age 1}
                                    (q/on-conflict u-email)
                                    {:do-update-set {:fields [u-age] :where (q/= u-status "active")}})))))
  (testing "the plain column list is unchanged"
    (is (= ["INSERT INTO users (email, age) VALUES (?, ?) ON CONFLICT (email) DO UPDATE SET age = EXCLUDED.age"
            "a@b.c" 1]
           (q/format (q/insert-into users {u-email "a@b.c" u-age 1} (q/on-conflict u-email) (q/do-update-set u-age)))))))

(deftest update-and-delete
  (is (= ["UPDATE users SET status = ?, age = NULL WHERE users.id = ?" "blocked" 7]
         (q/format (q/update users (q/set {u-status "blocked" u-age nil}) (q/where (q/= u-id 7))))))
  (throws-kind? :null-into-not-null (q/set {u-email nil}))
  (throws-kind? :type-mismatch (q/update users (q/set {:age "old"})))
  (is (= ["DELETE FROM orders WHERE orders.total < ?" 0]
         (q/format (q/delete-from orders (q/where (q/< o-total 0)))))))

(deftest enums
  (testing "string literals are checked against the enum labels"
    (throws-kind? :invalid-enum-value (q/= t-mood "angry"))
    (throws-kind? :invalid-enum-value (q/= "angry" t-mood))
    (throws-kind? :invalid-enum-value (q/in t-mood ["happy" "angry"]))
    (throws-kind? :invalid-enum-value (q/insert-into tickets {t-code "a" t-mood "angry"}))
    (throws-kind? :invalid-enum-value (q/set {t-mood "angry"}))
    (throws-kind? :invalid-enum-value
                  (q/format {:select [t-id] :from [tickets] :where [:= t-mood "angry"]})))
  (testing "error lists the allowed values"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"allowed: happy, sad" (q/= t-mood "angry"))))
  (testing "non-string, non-enum values are type errors"
    (throws-kind? :type-mismatch (q/= t-mood 1)))
  (testing "LIKE on an enum is rejected with a hint"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"LIKE is not defined for enum" (q/like t-mood "h%"))))
  (testing "string literals are cast to the enum type"
    (is (= ["SELECT tickets.id FROM tickets WHERE tickets.mood = CAST(? AS mood)" "happy"]
           (q/format (q/select [t-id] (q/from tickets) (q/where (q/= t-mood "happy"))))))
    (is (= ["SELECT tickets.id FROM tickets WHERE CAST(? AS mood) = tickets.mood" "happy"]
           (q/format (q/select [t-id] (q/from tickets) (q/where (q/= "happy" t-mood)))))
        "literal on the left")
    (is (= ["SELECT tickets.id FROM tickets WHERE tickets.mood IN (CAST(? AS mood), CAST(? AS mood))" "happy" "sad"]
           (q/format (q/select [t-id] (q/from tickets) (q/where (q/in t-mood ["happy" "sad"])))))))
  (testing "schema-qualified enum types are cast with the driver's quoting"
    (is (= ["SELECT tickets.id FROM tickets WHERE tickets.state <> CAST(? AS \"billing\".\"state\")" "paid"]
           (q/format (q/select [t-id] (q/from tickets) (q/where (q/not= t-state "paid")))))))
  (testing "INSERT and UPDATE values are cast, for column and keyword keys"
    (is (= ["INSERT INTO tickets (code, mood) VALUES (?, CAST(? AS mood))" "a" "sad"]
           (q/format (q/insert-into tickets {t-code "a" t-mood "sad"}))))
    (is (= ["INSERT INTO tickets (code, mood) VALUES (?, CAST(? AS mood))" "a" "sad"]
           (q/format (q/insert-into tickets {:code "a" :mood "sad"}))))
    (is (= ["UPDATE tickets SET mood = CAST(? AS mood), state = NULL WHERE tickets.id = ?" "happy" 1]
           (q/format (q/update tickets (q/set {t-mood "happy" t-state nil}) (q/where (q/= t-id 1)))))))
  (testing "enum compared to enum column: no cast"
    (is (= ["SELECT tickets.id FROM tickets WHERE tickets.mood = tickets.mood"]
           (q/format (q/select [t-id] (q/from tickets) (q/where (q/= t-mood t-mood))))))))

(deftest string-length
  (throws-kind? :value-too-long (q/insert-into tickets {t-code "123456789" t-mood "sad"}))
  (throws-kind? :value-too-long (q/set {t-code "123456789"}))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Value too long for tickets.code varchar\(8\): 9 characters"
                        (q/set {t-code "123456789"})))
  (is (map? (q/insert-into tickets {t-code "12345678" t-mood "sad"})) "exactly at the limit is fine")
  (testing "comparisons with longer strings are allowed (they just don't match)"
    (is (vector? (q/= t-code "123456789")))))

(deftest arrays
  (testing "vector literals for array columns become typed ARRAY[...] casts"
    (is (= ["INSERT INTO docs (tags) VALUES (CAST(ARRAY[?, ?] AS text[]))" "a" "b"]
           (q/format (q/insert-into docs {d-tags ["a" "b"]}))))
    (is (= ["INSERT INTO docs (moods) VALUES (CAST(ARRAY[?] AS mood[]))" "sad"]
           (q/format (q/insert-into docs {:moods ["sad"]}))))
    (is (= ["UPDATE docs SET states = CAST(ARRAY[?] AS \"billing\".\"state\"[]) WHERE docs.id = ?" "paid" 1]
           (q/format (q/update docs (q/set {d-states ["paid"]}) (q/where (q/= d-id 1))))))
    (is (= ["INSERT INTO docs (tags) VALUES (CAST(ARRAY[] AS text[]))"]
           (q/format (q/insert-into docs {d-tags []})))
        "empty array needs the cast to have a type"))
  (testing "array elements are type- and enum-checked"
    (throws-kind? :type-mismatch (q/insert-into docs {d-tags ["a" 1]}))
    (throws-kind? :invalid-enum-value (q/insert-into docs {d-moods ["sad" "angry"]}))
    (throws-kind? :invalid-enum-value (q/set {d-states ["void"]}))
    (is (map? (q/insert-into docs {d-tags ["a" nil]})) "NULL elements are allowed"))
  (testing "expressions are left alone"
    (is (= ["UPDATE docs SET tags = ARRAY_APPEND(docs.tags, ?)" "x"]
           (q/format (q/update docs (q/set {d-tags [:array_append d-tags "x"]}))))))
  (testing "array-cast-type"
    (is (= "int4[]" (q/array-cast-type {:db-type "_int4"})))
    (is (= "\"billing\".\"state\"[]" (q/array-cast-type {:db-type "\"billing\".\"_state\""})))
    (is (= "INTEGER ARRAY" (q/array-cast-type {:db-type "INTEGER ARRAY"})))))

(deftest json-values
  (testing "maps and vectors for json columns become a JsonParam cast to the column type"
    (let [[sql p] (q/format (q/insert-into docs {d-data {:a 1 :tags ["x"]}}))]
      (is (= "INSERT INTO docs (data) VALUES (CAST(? AS jsonb))" sql))
      (is (instance? clooq.core.JsonParam p))
      (is (= (q/->JsonParam {:a 1 :tags ["x"]}) p)))
    (is (= ["UPDATE docs SET data = CAST(? AS jsonb)" (q/->JsonParam [1 2])]
           (q/format (q/update docs (q/set {d-data [1 2]}))))))
  (testing "a JSON string is cast directly"
    (is (= ["UPDATE docs SET data = CAST(? AS jsonb)" "{\"a\":1}"]
           (q/format (q/update docs (q/set {d-data "{\"a\":1}"}))))))
  (testing "json maps are data, not subqueries: clause-like keys are not validated"
    (is (string? (first (q/format (q/insert-into docs {d-data {:values [1] :where "x" :select nil}})))))))

(deftest dialect-options-pass-through
  (is (= ["SELECT \"users\".\"email\" FROM \"users\""]
         (q/format (q/select [u-email] (q/from users)) {:quoted true}))))
