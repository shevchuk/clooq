(ns clooq.core-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.walk]
            [clooq.core :as q]
            [clooq.malli]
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

(deftest values-clause
  (is (= {:values [[1 2] [3 4]]} (q/values [1 2] [3 4])))
  (testing "merges with q/query into an INSERT"
    (is (= ["INSERT INTO users (email) VALUES (?)" "a@b.c"]
           (q/format (q/query {:insert-into users} (q/values {:email "a@b.c"}))))))
  (testing "several values fragments are concatenated"
    (is (= {:values [[1] [2]]} (q/query (q/values [1]) (q/values [2]))))))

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
  (testing "values of DO UPDATE SET are encoded for their columns, like SET's (R2-20)"
    (is (= ["INSERT INTO tickets (code, mood) VALUES (?, CAST(? AS mood)) ON CONFLICT (code) DO UPDATE SET mood = CAST(? AS mood)"
            "a" "happy" "sad"]
           (q/format (q/insert-into tickets {t-code "a" t-mood "happy"} (q/on-conflict t-code)
                                    {:do-update-set {t-mood "sad"}}))))
    (is (= ["INSERT INTO tickets (code, mood) VALUES (?, CAST(? AS mood)) ON CONFLICT (code) DO UPDATE SET mood = CAST(? AS mood)"
            "a" "happy" "sad"]
           (q/format (q/insert-into tickets {t-code "a" t-mood "happy"} (q/on-conflict t-code)
                                    {:do-update-set {:mood "sad"}}))))
    (throws-kind? :invalid-enum-value
                  (q/validate! (q/insert-into tickets {t-code "a" t-mood "happy"} (q/on-conflict t-code)
                                              {:do-update-set {t-mood "nope"}}))))
  (testing "every form that holds a {column value} map is treated the same"
    (let [sql ["INSERT INTO tickets (code, mood) VALUES (?, CAST(? AS mood)) ON CONFLICT (code) DO UPDATE SET mood = CAST(? AS mood)"
               "a" "happy" "sad"]
          ins (fn [upd] (q/insert-into tickets {t-code "a" t-mood "happy"} (q/on-conflict t-code) upd))]
      (is (= sql (q/format (ins (q/do-update-set {t-mood "sad"})))) "the helper with a map")
      (is (= sql (q/format (ins {:do-update-set {:fields {t-mood "sad"}}}))) ":fields as a map")
      (throws-kind? :invalid-enum-value (ins (q/do-update-set {t-mood "nope"})))
      (throws-kind? :value-too-long (ins {:do-update-set {:fields {t-code "123456789"} :where [:= t-code "a"]}}))))
  (testing "columns followed by a clause map (HoneySQL's own form) are not assignments"
    (let [sql ["INSERT INTO users (email, age) VALUES (?, ?) ON CONFLICT (email) DO UPDATE SET age = EXCLUDED.age WHERE users.status = ?"
               "a@b.c" 1 "active"]]
      (is (= sql (q/format (q/insert-into users {u-email "a@b.c" u-age 1} (q/on-conflict u-email)
                                          {:do-update-set [u-age {:where [:= u-status "active"]}]}))))
      (is (= sql (q/format (q/insert-into users {u-email "a@b.c" u-age 1} (q/on-conflict u-email)
                                          (q/do-update-set u-age {:where (q/= u-status "active")})))))))
  (testing "EXCLUDED as an aliased table is in scope"
    (let [ex (s/aliased users :excluded)]
      (is (= [(str "INSERT INTO users (email, age) VALUES (?, ?) ON CONFLICT (email) "
                   "DO UPDATE SET age = excluded.age WHERE users.age <> excluded.age")
              "a@b.c" 1]
             (q/format (q/insert-into users {u-email "a@b.c" u-age 1} (q/on-conflict u-email)
                                      {:do-update-set {:fields {u-age (s/of ex u-age)}
                                                       :where [:<> u-age (s/of ex u-age)]}}))))))
  (testing "the WHERE of DO UPDATE SET is validated"
    (throws-kind? :type-mismatch
                  (q/insert-into users {u-email "a@b.c" u-age 1} (q/on-conflict u-email)
                                 {:do-update-set {:fields [u-age] :where [:= u-age "x"]}}))
    (throws-kind? :column-not-in-scope
                  (q/insert-into users {u-email "a@b.c" u-age 1} (q/on-conflict u-email)
                                 {:do-update-set {:fields [u-age] :where [:= o-total 1]}})))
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
  (testing "type names are rendered as identifiers, never as raw SQL"
    (is (= "mood" (q/type-sql "mood")))
    (is (= "\"Mood\"" (q/type-sql "Mood")) "mixed case keeps its case")
    (is (= "\"order status\"" (q/type-sql "order status")))
    (is (= "\"user\"" (q/type-sql "user")) "keywords are quoted")
    (is (= "\"text)); DROP TABLE victim; --\"" (q/type-sql "text)); DROP TABLE victim; --")))
    (is (= "\"a\"\"b\"" (q/type-sql "a\"b")) "an embedded quote is doubled")
    (is (= "\"billing\".\"state\"" (q/type-sql "\"billing\".\"state\"")))
    (is (= "\"we\"\"ird\".\"Mood\"[]" (q/type-sql "\"we\"\"ird\".\"_Mood\"" true)))
    (is (= "\"Mood\"[]" (q/type-sql "_Mood" true)))
    (is (= "\"\"\"x\"" (q/type-sql "\"x") ) "a malformed quoted name is one identifier"))
  (testing "casts with such type names"
    (let [t (s/table {:name "prisma"
                      :columns [{:name "id" :type :integer :db-type "int4" :primary-key? true}
                                {:name "mood" :type :enum :db-type "Mood" :enum-values ["happy" "sad"]}
                                {:name "moods" :type :array :db-type "_Mood" :element-type :enum
                                 :enum-values ["happy" "sad"] :nullable? true}
                                {:name "st" :type :enum :db-type "text)); DROP TABLE victim; --"
                                 :enum-values ["a"] :nullable? true}]})]
      (is (= ["INSERT INTO prisma (id, mood) VALUES (?, CAST(? AS \"Mood\"))" 1 "happy"]
             (q/format (q/insert-into t {(s/col t "id") 1 (s/col t "mood") "happy"}))))
      (is (= ["SELECT prisma.id FROM prisma WHERE prisma.mood = CAST(? AS \"Mood\")" "sad"]
             (q/format (q/select [(s/col t "id")] (q/from t) (q/where (q/= (s/col t "mood") "sad"))))))
      (is (= ["UPDATE prisma SET moods = CAST(ARRAY[?] AS \"Mood\"[])" "sad"]
             (q/format (q/update t (q/set {(s/col t "moods") ["sad"]})))))
      (is (= ["INSERT INTO prisma (id, mood, st) VALUES (?, CAST(? AS \"Mood\"), CAST(? AS \"text)); DROP TABLE victim; --\"))" 1 "sad" "a"]
             (q/format (q/insert-into t {(s/col t "id") 1 (s/col t "mood") "sad" (s/col t "st") "a"}))))))
  (testing "array-cast-type"
    (is (= "int4[]" (q/array-cast-type {:db-type "_int4"})))
    (is (= "\"billing\".\"state\"[]" (q/array-cast-type {:db-type "\"billing\".\"_state\""})))
    (is (= "INTEGER ARRAY" (q/array-cast-type {:db-type "INTEGER ARRAY"})))))

(deftest json-values
  (testing "json values are encoded by the column's schema: data -> JSON text, cast to the column type"
    (is (= ["INSERT INTO docs (data) VALUES (CAST(? AS jsonb))" "{\"a\":1,\"tags\":[\"x\"]}"]
           (q/format (q/insert-into docs {d-data {:a 1 :tags ["x"]}}))))
    (is (= ["UPDATE docs SET data = CAST(? AS jsonb)" "[1,2]"]
           (q/format (q/update docs (q/set {d-data [1 2]}))))))
  (testing "a string is a JSON string value, like any other data"
    (is (= ["UPDATE docs SET data = CAST(? AS jsonb)" "\"hello\""]
           (q/format (q/update docs (q/set {d-data "hello"}))))))
  (testing "json maps are data, not subqueries: clause-like keys are not validated"
    (is (string? (first (q/format (q/insert-into docs {d-data {:values [1] :where "x" :select nil}})))))))

(deftest values-are-encoded-for-their-columns
  (let [inst (java.time.Instant/parse "2026-01-02T03:04:05Z")
        odt  (java.time.OffsetDateTime/ofInstant inst java.time.ZoneOffset/UTC)]
    (is (= ["UPDATE users SET created_at = ? WHERE users.created_at < ?" odt odt]
           (q/format (q/update users (q/set {u-created-at inst}) (q/where (q/< u-created-at inst)))))
        "Instant -> OffsetDateTime, in assignments and comparisons")))

(deftest assignments-use-the-column-schema
  (testing "values must be what the column's schema says"
    (throws-kind? :type-mismatch (q/set {u-created-at (java.time.LocalDate/of 2026 1 1)}))
    (throws-kind? :type-mismatch (q/set {u-age 1.5}))
    (throws-kind? :type-mismatch (q/set {u-age 3000000000}) )
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid value 1.5 for users.age .*should be an int"
                          (q/set {u-age 1.5}))))
  (testing "expressions are checked for type compatibility only"
    (is (map? (q/set {u-age [:+ u-age 1]})))
    (throws-kind? :type-mismatch (q/set {u-age u-email}))))

(deftest problems-are-data
  (let [problems (q/validate {:select [o-total]
                              :from [users]
                              :where [:and [:= u-id "x"] [:= u-age nil]]})]
    (is (= #{:column-not-in-scope :type-mismatch :null-comparison} (set (map :clooq/error problems)))
        "every problem is reported, not just the first")
    (is (every? string? (map :message problems))))
  (is (= [] (q/validate (q/select [u-id] (q/from users)))))
  (testing "validate! throws the first problem with all of them attached"
    (let [e (try (q/validate! {:select [o-total] :from [users] :where [:= u-id "x"]}) nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= :column-not-in-scope (:clooq/error (ex-data e))))
      (is (= 2 (count (:problems (ex-data e)))))
      (is (re-find #"and 1 more problem" (ex-message e)))))
  (testing "INSERT problems are all collected too"
    (is (= #{:missing-required-columns :unknown-column :type-mismatch}
           (set (map :clooq/error (q/validate {:insert-into users
                                               :values [{:age "x" :nickname "y"}]})))))))

(deftest steps-are-separate
  (let [qm (q/select [t-id] (q/from tickets) (q/where (q/= t-mood "sad")))]
    (testing "coerce encodes literals into their SQL shape, as data"
      (is (= [:= t-mood [:cast "sad" [:raw "mood"]]] (:where (q/coerce qm)))))
    (testing "render only renders"
      (is (= ["SELECT tickets.id FROM tickets WHERE tickets.mood = ?" "sad"] (q/render qm))))
    (testing "format = validate! + coerce + render"
      (is (= (q/render (q/coerce qm)) (q/format qm))))))

(deftest selections-are-plain-data
  (testing "DSL expressions in a SELECT list are wrapped at construction ([expr]), aliases are pairs"
    (is (= [[[:count :*]] [u-email :mail] [[:max u-age]]]
           (:select (q/select [(q/count) (q/as u-email :mail) (q/max u-age)] (q/from users))))))
  (is (= ["SELECT COUNT(*), users.email AS mail FROM users"]
         (q/format (q/select [(q/count) (q/as u-email :mail)] (q/from users)))))
  (is (= ["SELECT users.age > ? FROM users" 18] (q/format (q/select [(q/> u-age 18)] (q/from users)))))
  (is (= ["SELECT users.email FROM users GROUP BY users.email ORDER BY COUNT(*) ASC, MAX(users.age) ASC"]
         (q/format (q/select [u-email] (q/from users) (q/group-by u-email)
                             (q/order-by (q/count) :asc (q/max u-age))))))
  (is (= ["INSERT INTO users (email) VALUES (?) RETURNING users.id, NOW()" "a"]
         (q/format (q/insert-into users {u-email "a"} (q/returning u-id (q/call :now))))))
  (testing "q/as is data and works in a hand-written map too"
    (is (= [:clooq/as u-email :mail] (q/as u-email :mail)))
    (is (= ["SELECT users.email AS mail FROM users"]
           (q/format {:select [(q/as u-email :mail)] :from [users]}))))
  (testing "no meaning in metadata: a query that went through pr-str/read-string renders the same"
    (let [qm   (q/select [(q/count) (q/as (q/sum o-total) :spent)] (q/from orders))
          ->kw (fn [x] (clojure.walk/postwalk #(if (s/column? %) (keyword (str (:table %) "." (:name %))) %) x))
          read (read-string (pr-str (->kw qm)))]
      (is (= (q/format (->kw qm)) (q/format read))))))

(deftest prepared-queries
  (let [p (q/prepare (q/select [u-email] (q/from users)
                               (q/where (q/= u-id (q/param :id)) (q/> u-created-at (q/param :since)))))]
    (is (q/prepared? p))
    (is (= "SELECT users.email FROM users WHERE (users.id = ?) AND (users.created_at > ?)" (:sql p)))
    (let [inst (java.time.Instant/parse "2026-01-01T00:00:00Z")]
      (is (= [(:sql p) 7 (java.time.OffsetDateTime/ofInstant inst java.time.ZoneOffset/UTC)]
             (q/bind p {:id 7 :since inst}))
          "parameters next to a column are encoded for it"))
    (is (= :missing-param (error-kind #(q/bind p {:id 1}))))
    (is (= [:users/email] (:result-keys p)) "result keys are decided once"))
  (testing "parameters for enum, json and array columns get the column's cast and encoding"
    (let [p (q/prepare (q/update docs (q/set {d-moods (q/param :moods) d-data (q/param :data)})
                                 (q/where (q/= d-id (q/param :id)))))]
      (is (= "UPDATE docs SET moods = CAST(? AS mood[]), data = CAST(? AS jsonb) WHERE docs.id = ?" (:sql p)))
      (is (= [(:sql p) "{\"sad\",NULL}" "{\"a\":1}" 3] (q/bind p {:moods ["sad" nil] :data {:a 1} :id 3})))))
  (testing "literals are encoded at prepare time, parameters at bind time"
    (let [p (q/prepare (q/select [t-id] (q/from tickets)
                                 (q/where (q/= t-mood "sad") (q/= t-code (q/param :code)))))]
      (is (= [(:sql p) "sad" "x1"] (q/bind p {:code "x1"}))))))

(deftest pg-array-literals
  (is (= "{}" (q/pg-array-literal [])))
  (is (= "{\"a\",NULL,\"b\\\"c\",\"d\\\\e\"}" (q/pg-array-literal ["a" nil "b\"c" "d\\e"])))
  (is (= "{{\"1\",\"2\"},{\"3\",\"4\"}}" (q/pg-array-literal [[1 2] [3 4]])))
  (is (= "{\"\\\\x0102ff\",NULL,\"\\\\x\"}"
         (q/pg-array-literal [(byte-array [1 2 -1]) nil (byte-array 0)]))
      "bytea elements in hex format, not the byte array's toString"))

(deftest dialect-options-pass-through
  (is (= ["SELECT \"users\".\"email\" FROM \"users\""]
         (q/format (q/select [u-email] (q/from users)) {:quoted true}))))

(deftest order-by-forms
  (is (= ["SELECT users.id FROM users ORDER BY users.id DESC"]
         (q/format (q/select [u-id] (q/from users) (q/order-by [u-id :desc])))))
  (is (= ["SELECT users.id FROM users ORDER BY users.age DESC NULLS LAST, users.id ASC"]
         (q/format (q/select [u-id] (q/from users) (q/order-by u-age :desc :nulls-last u-id)))))
  (is (= ["SELECT users.id FROM users ORDER BY users.age NULLS FIRST"]
         (q/format (q/select [u-id] (q/from users) (q/order-by u-age :nulls-first)))))
  (is (= ["SELECT users.id FROM users ORDER BY users.age ASC NULLS FIRST"]
         (q/format (q/select [u-id] (q/from users) (q/order-by [u-age :asc :nulls-first])))))
  (is (= ["SELECT users.id FROM users ORDER BY LOWER(users.email) ASC"]
         (q/format (q/select [u-id] (q/from users) (q/order-by [:lower u-email]))))
      "an expression vector is still an expression"))

(deftest join-by-brings-tables-into-scope
  (is (= [] (q/validate {:select [u-email o-total] :from [users]
                         :join-by [:left-join [orders [:= o-user-id u-id]]]}))))

(deftest keys-in-any-style-render-the-column-name
  (is (= ["INSERT INTO \"users\" (\"email\", \"manager_id\") VALUES (?, ?)" "a@x.io" 1]
         (q/format (q/insert-into users {:email "a@x.io" :manager-id 1}) {:quoted true})))
  (is (= ["INSERT INTO users (email, manager_id) VALUES (?, ?)" "a@x.io" 1]
         (q/format (q/insert-into users {:email "a@x.io" :managerId 1}))))
  (let [t (s/table {:name "quoty" :columns [{:name "id" :type :integer :db-type "int4"}
                                            {:name "addr1" :type :text :db-type "text" :nullable? true}
                                            {:name "sha256_hash" :type :text :db-type "text" :nullable? true}]})]
    (is (= ["INSERT INTO quoty (id, addr1, sha256_hash) VALUES (?, ?, ?)" 2 "a" "h"]
           (q/format (q/insert-into t {:id 2 :addr-1 "a" :sha-256-hash "h"})))
        "a row read with :unqualified-kebab keys can be written back")))

(deftest schema-qualified-tables-get-their-own-keys
  (let [pub   (s/table {:name "users" :columns [{:name "id" :type :integer :db-type "int4"}]})
        audit (s/table {:name "users" :schema "audit" :columns [{:name "id" :type :integer :db-type "int4"}]})]
    (is (= [:users/id] (mapv first (drop 2 (clooq.malli/row-form pub)))))
    (is (= [:audit.users/id] (mapv first (drop 2 (clooq.malli/row-form audit)))))
    (is (= [:audit.users/id] (mapv :key (clooq.malli/result-columns (q/select [(s/col audit "id")] (q/from audit))))))))

(deftest columns-next-to-json-columns-are-not-json-data
  (testing "a column assigned to a json column is an expression, not its own definition as JSON"
    (is (= ["UPDATE docs SET data = docs.data"] (q/format (q/update docs (q/set {d-data d-data}))))))
  (testing "compared with another json column"
    (is (= ["SELECT docs.id FROM docs WHERE docs.data = docs.data"]
           (q/format {:select [d-id] :from [docs] :where [:= d-data d-data]}))))
  (testing "data still is data"
    (is (= ["UPDATE docs SET data = CAST(? AS jsonb)" "{\"a\":1}"] (q/format (q/update docs (q/set {d-data {:a 1}})))))))

(deftest money-is-only-compatible-with-literals
  (let [t (s/table {:name "m" :columns [{:name "price" :type :money :db-type "money" :nullable? true}
                                        {:name "n" :type :integer :db-type "int4" :nullable? true}
                                        {:name "txt" :type :text :db-type "text" :nullable? true}]})
        price (s/col t "price") n (s/col t "n") txt (s/col t "txt")]
    (is (some? (q/> price 5)))
    (is (some? (q/= price "$5.00")))
    (is (some? (q/between price 1 "10")))
    (is (some? (q/in price [1 "2" 3.5M])))
    (throws-kind? :type-mismatch (q/set {n price}))
    (is (map? (q/set {price n})) "PostgreSQL assigns an integer or numeric expression to money")
    (is (map? (q/set {price [:coalesce n 0]})))
    (throws-kind? :type-mismatch
                  (q/set {price (s/col (s/table {:name "m" :columns [{:name "sm" :type :smallint :db-type "int2"}]}) "sm")}))
    (is (map? (q/set {(s/col (s/table {:name "m" :columns [{:name "d" :type :decimal :db-type "numeric"}]}) "d") price}))
        "money is assigned to numeric")
    (throws-kind? :type-mismatch (q/set {price txt}))
    (throws-kind? :type-mismatch (q/set {price (s/col (s/table {:name "m" :columns [{:name "f" :type :double :db-type "float8"}]}) "f")}))
    (throws-kind? :type-mismatch (q/= price n))
    (throws-kind? :type-mismatch (q/= price txt))
    (throws-kind? :type-mismatch (q/= price [:count :*]))))

(deftest named-parameters-in-format
  (is (= ["SELECT users.id FROM users WHERE users.id = ?" 1]
         (q/format (q/select [u-id] (q/from users) (q/where (q/= u-id (q/param :id)))) {:params {:id 1}}))
      "a parameter next to a column")
  (is (= ["SELECT tickets.id FROM tickets WHERE (tickets.mood = CAST(? AS mood)) AND (tickets.code = ?)" "sad" "x"]
         (q/format (q/select [t-id] (q/from tickets)
                             (q/where (q/= t-mood (q/param :m)) (q/= t-code (q/param :c))))
                   {:params {:m "sad" :c "x"}}))
      "casts and encoding apply, as for prepared queries")
  (is (= ["UPDATE docs SET moods = CAST(? AS mood[]) WHERE docs.id = ?" "{\"sad\"}" 1]
         (q/format (q/update docs (q/set {d-moods (q/param :m)}) (q/where (q/= d-id (q/param :id))))
                   {:params {:m ["sad"] :id 1}}))
      "an array parameter is encoded for its column")
  (throws-kind? :missing-param (q/format (q/select [u-id] (q/from users) (q/where (q/= u-id (q/param :id)))) {:params {}}))
  (throws-kind? :missing-param (q/format (q/select [u-id] (q/from users) (q/where (q/= u-id (q/param :id))))))
  (is (= ["SELECT users.id FROM users WHERE LOWER(users.email) = ?" "a"]
         (q/format {:select [u-id] :from [users] :where [:= [:lower u-email] [:param :e]]} {:params {:e "a"}}))
      "a parameter that meets no column keeps working"))

(deftest keys-for-the-same-column-are-reported
  (throws-kind? :duplicate-column (q/insert-into users {:email "a@x.io" :manager-id 1 :manager_id 2}))
  (throws-kind? :duplicate-column (q/update users (q/set {u-age 1 :age 2})))
  (is (= [:duplicate-column]
         (map :clooq/error (q/validate {:insert-into users :values [{:email "a" :managerId 1 :manager-id 2}]})))))

(deftest maps-in-lists-and-ranges-next-to-json-columns-are-data
  (is (= [] (q/validate {:select [d-id] :from [docs] :where [:in d-data [{:set "x"} {:select 1}]]})))
  (is (= [] (q/validate {:select [d-id] :from [docs] :where [:not-in d-data [{:from "x"}]]})))
  (is (= [] (q/validate {:select [d-id] :from [docs] :where [:between d-data {:select "a"} [1 2]]})))
  (is (= ["SELECT docs.id FROM docs WHERE docs.data IN (CAST(? AS jsonb), CAST(? AS jsonb))" "{\"set\":\"x\"}" "{\"a\":1}"]
         (q/format {:select [d-id] :from [docs] :where [:in d-data [{:set "x"} {:a 1}]]}))))

(deftest relations-need-a-plain-select
  (let [with-orders (q/with orders)]
    (is (= [:with-needs-select] (map :clooq/error (q/validate (merge {:from [users]} with-orders)))))
    (is (= [:distinct-with-relations]
           (map :clooq/error (q/validate (merge {:select-distinct-on [[u-id] u-email] :from [users]} with-orders)))))
    (is (= [] (q/validate (merge {:select [u-id] :from [users]} with-orders))))))

(deftest type-names-of-arrays-and-money
  (is (= "varbit[]" (q/array-cast-type {:db-type "_bit" :element-type :bitstring})))
  (is (= "\"public\".\"x\"[]" (q/array-cast-type {:db-type "\"public\".\"x\"[]" :element-type :enum}))
      "an array type named by its element")
  (is (= "\"public\".\"\"\"a\"\".\"\"b\"\"\"" (q/type-sql "\"public\".\"\"\"a\"\".\"\"b\"\"\"" false)
         ) "a quoted public name stays one name")
  (let [t (s/table {:name "m" :columns [{:name "price" :type :money :db-type "money"}
                                        {:name "j" :type :jsonb :db-type "JSON"}]})]
    (is (= ["UPDATE m SET price = CAST(? AS money)" 12.34M]
           (q/format (q/update t (q/set {(s/col t "price") 12.34M})))))
    (is (= ["UPDATE m SET price = CAST(? AS money)" "12.34"]
           (q/format (q/update t (q/set {(s/col t "price") "12.34"})))))
    (is (= ["UPDATE m SET j = CAST(? AS jsonb)" "{\"a\":1}"]
           (q/format (q/update t (q/set {(s/col t "j") {:a 1}}))))
        "json is cast by its type, not by the driver's spelling of the name")))

(deftest decimals-in-array-text-have-no-exponent
  (is (= "{\"1000\",\"0.00001\"}" (q/pg-array-literal [1E+3M 1E-5M]))))
