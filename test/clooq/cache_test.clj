(ns clooq.cache-test
  "Prepared-query and schema caches: keyed by shape and by column definition."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [clooq.core :as q]
            [clooq.introspect :as introspect]
            [clooq.schema :as s]))

(def ^:dynamic *ds* nil)
(def ^:dynamic *users* nil)

(use-fixtures :once
  (fn [f]
    (let [ds (jdbc/get-datasource {:jdbcUrl (str "jdbc:h2:mem:cache" (System/nanoTime)
                                                 ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")})]
      (jdbc/execute! ds ["CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(20) NOT NULL, secret VARCHAR(200))"])
      (jdbc/execute! ds ["INSERT INTO users VALUES (1, 'ann@x.io', NULL), (2, 'bob@x.io', NULL)"])
      (binding [*ds* ds
                *users* (s/table (first (:tables (introspect/introspect ds))))]
        (f)))))

(defn- cache ^java.util.Map [] @#'clooq.core/prepared-cache)
(defn- c [n] (s/col *users* n))
(defn- by-id [id] (q/select [(c "email")] (q/from *users*) (q/where (q/= (c "id") id))))

(deftest ad-hoc-queries-are-cached-by-shape
  (q/clear-caches!)
  (testing "300 queries that differ only in a value share one cache entry"
    (dotimes [i 300] (q/execute-one! *ds* (by-id i)))
    (is (= 1 (.size (cache)))))
  (testing "and each one still gets its own value"
    (is (= {:users/email "bob@x.io"} (q/execute-one! *ds* (by-id 2))))
    (is (= {:users/email "ann@x.io"} (q/execute-one! *ds* (by-id 1)))))
  (testing "LIMIT values are lifted too"
    (q/clear-caches!)
    (doseq [n [1 2]]
      (is (= n (count (q/execute! *ds* {:select [(c "id")] :from [*users*] :limit n})))))
    (is (= 1 (.size (cache))))))

(deftest values-are-not-kept-in-the-cache
  (q/clear-caches!)
  (let [secret (str "s3cret-" (random-uuid))]
    (jdbc/with-transaction [tx *ds* {:rollback-only true}]
      (q/execute! tx (q/insert-into *users* {(c "id") 3 (c "email") "c@x.io" (c "secret") secret})))
    (is (pos? (.size (cache))))
    (is (not-any? #(re-find (re-pattern secret) (pr-str %)) (concat (keys (cache)) (vals (cache)))))))

(deftest lifted-values-are-still-checked
  (q/clear-caches!)
  (let [ins (fn [email] {:insert-into *users* :values [{(c "id") 9 (c "email") email}]})]
    (jdbc/with-transaction [tx *ds* {:rollback-only true}]
      (q/execute! tx (ins "ok@x.io")))
    (is (= :value-too-long
           (try (q/execute! *ds* (ins (apply str (repeat 30 "x")))) nil
                (catch clojure.lang.ExceptionInfo e (:clooq/error (ex-data e)))))
        "the same shape, now with a value that's too long")
    (is (= :type-mismatch
           (try (q/execute! *ds* {:select [(c "id")] :from [*users*] :where [:= (c "id") "x"]}) nil
                (catch clojure.lang.ExceptionInfo e (:clooq/error (ex-data e))))))))

(deftest the-cache-is-bounded-and-keeps-recent-entries
  (q/clear-caches!)
  (let [recent (q/select [(c "email")] (q/from *users*) (q/where (q/= (c "email") "ann@x.io")))]
    (dotimes [i 2100]
      ;; distinct shapes: a different number of conditions each time is too slow; vary a column alias
      (q/execute-one! *ds* (q/select [(q/as (c "email") (keyword (str "e" i)))] (q/from *users*) (q/limit 1)))
      (when (zero? (mod i 100)) (q/execute-one! *ds* recent)))
    (is (<= (.size (cache)) 2048))
    (is (boolean (some #(:where (first %)) (keys (cache))))
        "a recently used query (the only one with a WHERE) survives")))

(deftest column-caches-are-keyed-by-definition
  (let [mk (fn [n] (s/table {:name "cache_t" :columns [{:name "code" :type :varchar :db-type "varchar"
                                                        :size n :nullable? true}]}))]
    (is (= [:value-too-long] (mapv :clooq/error (q/validate {:insert-into (mk 3) :values [{:code "abcdef"}]}))))
    (is (= [] (q/validate {:insert-into (mk 10) :values [{:code "abcdef"}]})))
    (is (= [:value-too-long] (mapv :clooq/error (q/validate {:insert-into (mk 2) :values [{:code "abc"}]}))))))

(deftest in-lists-of-any-length-share-a-few-shapes
  (q/clear-caches!)
  (doseq [n (range 1 41)]
    (is (= (min 2 (max 0 (dec n)))
           (count (q/execute! *ds* (q/select [(c "id")] (q/from *users*) (q/where (q/in (c "id") (range n)))))))
        (str "a list of " n " ids")))
  (is (<= (.size (cache)) 7) "lists of 1..40 values: shapes of 1, 2, 4, 8, 16, 32 and 64")
  (testing "NOT IN gives the same answers"
    (is (= [{:users/id 2}]
           (q/execute! *ds* (q/select [(c "id")] (q/from *users*) (q/where (q/not-in (c "id") [1 0 0 0 0]))))))))

(deftest padding-does-not-touch-user-parameters
  ;; the extra parameters of a padded list repeat a lifted value, never a user's parameter (a NULL
  ;; there would make NOT IN match nothing)
  (is (= [{:users/id 1}]
         (q/execute! *ds* (q/select [(c "id")] (q/from *users*)
                                    (q/where [:not-in (c "id") [(q/param :a) (q/param :b) (q/param :c)]]))
                     {:params {:a 2 :b 3 :c 4}})))
  (is (= [{:users/id 1}]
         (q/execute! *ds* (q/select [(c "id")] (q/from *users*)
                                    (q/where [:not-in (c "id") [2 3 (q/param :c)]]))
                     {:params {:c 4}})))
  (is (= [{:users/id 2}]
         (q/execute! *ds* (q/select [(c "id")] (q/from *users*) (q/where (q/not-in (c "id") [1 0 0 0 0])))))))

(deftest like-patterns-share-a-shape
  (q/clear-caches!)
  (doseq [[pattern n] [["ann%" 1] ["bob%" 1] ["%@x.io" 2] ["zzz%" 0]]]
    (is (= n (count (q/execute! *ds* (q/select [(c "id")] (q/from *users*) (q/where (q/like (c "email") pattern))))))))
  (is (= 1 (.size (cache))))
  (is (not-any? #(re-find #"ann|bob|zzz" (pr-str %)) (keys (cache)))))

(deftest comparisons-with-more-operands-are-left-alone
  ;; HoneySQL renders [:< a b c] as a chain; nothing of it may be dropped by lifting
  (let [qm {:select [(c "id")] :from [*users*] :where [:< 0 (c "id") 2]}]
    (is (= (q/execute! *ds* (q/prepare qm)) (q/execute! *ds* qm)))
    (is (= (:sql (q/prepare qm)) (:sql (first (#'clooq.core/prepared-for qm {})))))))

(deftest problems-show-the-values-as-written
  (q/clear-caches!)
  (let [msg (fn [qm] (try (q/execute! *ds* qm) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))
        bad {:select [(c "id")] :from [*users*] :where [:not-in (c "id") [1 2 nil]]}]
    (is (re-find #"\[1 2 nil\]" (msg bad)) "a new shape: the query as written, not its parameters")
    (is (not (re-find #"clooq.literal" (msg bad))))
    (q/execute! *ds* {:select [(c "id")] :from [*users*] :where [:in (c "id") [1 2]]})
    (is (re-find #"\[:in :users.id \[\"x\"\]\]" (msg {:select [(c "id")] :from [*users*] :where [:in (c "id") [1 "x"]]}))
        "a known shape with a bad value: the IN it came from")))
