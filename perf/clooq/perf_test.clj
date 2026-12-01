(ns clooq.perf-test
  "Performance tests: clojure -M:test:perf

  Each test compares two ways of doing the same work and asserts a ratio,
  not an absolute time, so the tests hold on any machine. Thresholds are
  deliberately loose; the printed report shows the actual numbers."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [malli.core :as m]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [clooq.core :as q]
            [clooq.malli :as cm]
            [clooq.schema :as s])
  (:import (java.time Instant)))

;; ---------------------------------------------------------------------------
;; Harness

(defn- measure
  "Median nanoseconds per call of `f`: warm up, then 7 rounds of `n` calls."
  [f n]
  (let [deadline (+ (System/nanoTime) 300000000)]
    (while (< (System/nanoTime) deadline) (f)))
  (let [rounds (sort (for [_ (range 7)]
                       (let [t0 (System/nanoTime)]
                         (dotimes [_ n] (f))
                         (/ (double (- (System/nanoTime) t0)) n))))]
    (nth rounds 3)))

(def ^:private report (atom []))

(defn- record! [scenario label ns]
  (swap! report conj [scenario label ns])
  ns)

(defn- fmt-ns [ns]
  (cond (>= ns 1e6) (format "%.2f ms" (/ ns 1e6))
        (>= ns 1e3) (format "%.1f µs" (/ ns 1e3))
        :else (format "%.0f ns" ns)))

(defn- print-report []
  (println "\nclooq performance (median per call)")
  (println (str/join (repeat 78 "-")))
  (doseq [[scenario label ns] @report]
    (println (format "%-44s %-20s %12s" scenario label (fmt-ns ns))))
  (println (str/join (repeat 78 "-"))))

;; ---------------------------------------------------------------------------
;; Data

(def users
  (s/table {:name "users"
            :columns [{:name "id" :type :bigint :db-type "BIGINT" :primary-key? true}
                      {:name "email" :type :varchar :db-type "CHARACTER VARYING" :size 255}
                      {:name "age" :type :integer :db-type "INTEGER" :nullable? true}
                      {:name "score" :type :decimal :db-type "NUMERIC" :precision 10 :scale 2}
                      {:name "active" :type :boolean :db-type "BOOLEAN"}
                      {:name "created_at" :type :timestamptz :db-type "TIMESTAMP WITH TIME ZONE"}]
            :primary-key ["id"]}))

(def orders
  (s/table {:name "orders"
            :columns [{:name "id" :type :bigint :db-type "BIGINT" :primary-key? true}
                      {:name "user_id" :type :bigint :db-type "BIGINT"}
                      {:name "total" :type :decimal :db-type "NUMERIC" :precision 10 :scale 2}]
            :primary-key ["id"]
            :foreign-keys [{:name "fk" :columns ["user_id"]
                            :references {:schema nil :table "users" :columns ["id"]}}]}))

(defn- u [c] (s/col users c))
(defn- o [c] (s/col orders c))

(defn- report-query
  "A realistic query: join, aggregates, filters, ordering."
  [min-age since]
  (q/select [(u "email") (q/as (q/count (o "id")) :n) (q/as (q/sum (o "total")) :spent)]
            (q/from users)
            (q/left-join orders (q/on-fk orders users))
            (q/where (q/>= (u "age") min-age)
                     (q/= (u "active") true)
                     (q/> (u "created_at") since))
            (q/group-by (u "email"))
            (q/order-by (u "email"))
            (q/limit 50)))

(def ^:dynamic *ds* nil)
(def rows 10000)

(use-fixtures :once
  (fn [t]
    (with-open [conn (jdbc/get-connection
                      (jdbc/get-datasource {:jdbcUrl "jdbc:h2:mem:perf;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"}))]
      (jdbc/execute! conn ["CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(255) NOT NULL,
                            age INTEGER, score NUMERIC(10,2) NOT NULL, active BOOLEAN NOT NULL,
                            created_at TIMESTAMP WITH TIME ZONE NOT NULL)"])
      (jdbc/execute! conn [(str "INSERT INTO users SELECT \"X\", 'user' || \"X\" || '@x.io', MOD(\"X\", 90),"
                                " \"X\" / 100.0, MOD(\"X\", 2) = 0,"
                                " TIMESTAMP WITH TIME ZONE '2026-01-01 00:00:00+00'"
                                " FROM SYSTEM_RANGE(1, " rows ")")])
      (binding [*ds* conn]
        (t)
        (print-report)))))

;; ---------------------------------------------------------------------------
;; Tests

(deftest prepared-vs-ad-hoc-rendering
  (let [since (Instant/parse "2025-01-01T00:00:00Z")
        p     (q/prepare (report-query (q/param :min-age) (q/param :since)))
        built (report-query 18 since)
        adhoc (record! "build + validate + coerce + render" "ad hoc"
                       (measure #(q/format (report-query 18 since)) 2000))
        fmt   (record! "validate + coerce + render (query built)" "format"
                       (measure #(q/format built) 2000))
        bind  (record! "bind a prepared query" "prepared"
                       (measure #(q/bind p {:min-age 18 :since since}) 20000))]
    (testing "binding a prepared query is much cheaper than rendering one"
      (is (> (/ fmt bind) 20) (str "format " (fmt-ns fmt) " vs bind " (fmt-ns bind))))
    (testing "building the query is not the bottleneck"
      (is (< adhoc (* 3 fmt))))))

(deftest cached-schemas
  (let [qm       (q/select users (q/from users))
        row      {:users/id 1 :users/email "a" :users/age nil :users/score 1M :users/active true
                  :users/created_at (Instant/now)}
        uncached (record! "validate a result row" "schema each time"
                          (measure #(m/validate (cm/result-row qm) row) 500))
        explain  (cm/row-explainer qm {})
        cached   (record! "validate a result row" "compiled, cached"
                          (measure #(explain row) 50000))
        lookup   (record! "validate a result row" "via explain-result"
                          (measure #(cm/explain-result qm [row] {}) 20000))]
    (is (> (/ uncached cached) 20) (str "uncached " (fmt-ns uncached) " vs cached " (fmt-ns cached)))
    (is (> (/ uncached lookup) 10) "the cache lookup (query hash) keeps most of the win")))

(deftest compiled-column-encoders
  (let [col  (u "created_at")
        v    (Instant/now)
        slow (record! "encode a column value" "schema each time"
                      (measure #(m/encode (cm/column col) v cm/db-transformer) 1000))
        enc  (cm/column-encoder col)
        fast (record! "encode a column value" "compiled, cached"
                      (measure #(enc v) 100000))]
    (is (> (/ slow fast) 5) (str "schema each time " (fmt-ns slow) " vs compiled " (fmt-ns fast)))))

(deftest reading-many-rows
  (let [plain    (record! (str "read " rows " rows x 6 columns") "next.jdbc as-maps"
                          (measure #(jdbc/execute! *ds* ["SELECT * FROM users"] {:builder-fn rs/as-maps}) 5))
        qm       (q/select users (q/from users))
        raw      (record! (str "read " rows " rows x 6 columns") "clooq, no decode"
                          (measure #(q/execute! *ds* qm {:decode? false}) 5))
        decoded  (record! (str "read " rows " rows x 6 columns") "clooq, decoded"
                          (measure #(q/execute! *ds* qm) 5))
        p        (q/prepare qm)
        prepared (record! (str "read " rows " rows x 6 columns") "clooq, prepared"
                          (measure #(q/execute! *ds* p) 5))]
    (testing "the reader (one reader per column, decided once) costs about what next.jdbc does"
      (is (< raw (* 1.5 plain)) (str "clooq " (fmt-ns raw) " vs next.jdbc " (fmt-ns plain))))
    (testing "decoding into application values stays a small multiple"
      (is (< decoded (* 3 plain)) (str "decoded " (fmt-ns decoded) " vs next.jdbc " (fmt-ns plain)))
      (is (< prepared (* 3 plain))))))

(deftest single-row-round-trips
  (let [sql      ["SELECT id, email, created_at FROM users WHERE id = ?" 42]
        plain    (record! "fetch one row by primary key" "next.jdbc"
                          (measure #(jdbc/execute-one! *ds* sql) 2000))
        p        (q/prepare (q/select [(u "id") (u "email") (u "created_at")] (q/from users)
                                      (q/where (q/= (u "id") (q/param :id)))))
        prepared (record! "fetch one row by primary key" "clooq prepared"
                          (measure #(q/execute-one! *ds* p {:params {:id 42}}) 2000))
        ;; a new id on every call, more than the cache holds entries (2048): ad hoc queries
        ;; are cached by shape, not by value (ids past the last row just find nothing)
        n        (atom 0)
        adhoc    (record! "fetch one row by primary key" "clooq ad hoc (cached by shape)"
                          (measure #(q/execute-one! *ds* (q/select [(u "id") (u "email") (u "created_at")]
                                                                   (q/from users)
                                                                   (q/where (q/= (u "id") (swap! n inc)))))
                                   2000))]
    (testing "a prepared clooq query adds little to a hand-written next.jdbc call"
      (is (< prepared (* 2 plain)) (str "prepared " (fmt-ns prepared) " vs next.jdbc " (fmt-ns plain))))
    (testing "ad hoc queries hit the prepared cache"
      (is (< adhoc (* 4 plain)) (str "ad hoc " (fmt-ns adhoc) " vs next.jdbc " (fmt-ns plain))))))

(deftest related-rows-without-n+1
  (jdbc/execute! *ds* ["CREATE TABLE IF NOT EXISTS orders (id BIGINT PRIMARY KEY,
                        user_id BIGINT NOT NULL REFERENCES users(id), total NUMERIC(10,2) NOT NULL)"])
  (jdbc/execute! *ds* ["DELETE FROM orders"])
  (jdbc/execute! *ds* [(str "INSERT INTO orders SELECT \"X\", MOD(\"X\", " rows ") + 1, \"X\" / 10.0"
                            " FROM SYSTEM_RANGE(1, " (* 2 rows) ")")])
  (let [parents  500
        users-q  (q/select [(u "id") (u "email")] (q/from users)
                           (q/where (q/<= (u "id") parents)))
        orders-q (fn [id] (q/select [(o "id") (o "total")] (q/from orders) (q/where (q/= (o "user_id") id))))
        naive    (record! (str parents " users with their orders") "query per user (N+1)"
                          (measure #(mapv (fn [row] (assoc row :orders (q/execute! *ds* (orders-q (:users/id row)))))
                                          (q/execute! *ds* users-q))
                                   3))
        with     (record! (str parents " users with their orders") "q/with (2 queries)"
                          (measure #(q/execute! *ds* (q/query users-q
                                                              (q/with orders {:query (q/select [(o "id") (o "total")])})))
                                   3))]
    (is (= parents (count (q/execute! *ds* (q/query users-q (q/with orders))))))
    (is (> (/ naive with) 2) (str "N+1 " (fmt-ns naive) " vs q/with " (fmt-ns with)))))

(deftest validation-scales-linearly
  (let [query-with (fn [n] (q/select [(u "email")] (q/from users)
                                     (apply q/where (for [i (range n)] (q/= (u "age") i)))))
        small (record! "validate a query" "10 conditions" (measure #(q/validate (query-with 10)) 2000))
        large (record! "validate a query" "100 conditions" (measure #(q/validate (query-with 100)) 200))]
    (is (< large (* 20 small)) "10x the conditions costs well under 20x the time")))
