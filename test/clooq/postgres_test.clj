(ns clooq.postgres-test
  "End-to-end tests against a real PostgreSQL. Skipped unless CLOOQ_PG_URL
  is set (the nix dev shell sets it; start the server with `pg-up`).
  WARNING: recreates the `public` schema of that database."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [malli.core :as m]
            [malli.error :as me]
            [next.jdbc :as jdbc]
            [clooq.codegen :as codegen]
            [clooq.core :as q]
            [clooq.introspect :as introspect]
            [clooq.malli :as cm]
            [clooq.malli.generator :as cg]
            [clojure.test.check :as tc]
            [clojure.test.check.properties :as prop]
            [clooq.schema :as s])
  (:import (java.time Instant LocalDate LocalDateTime LocalTime OffsetTime ZoneOffset)
           (java.time.temporal ChronoUnit)))

(def pg-url (System/getenv "CLOOQ_PG_URL"))

(def ^:dynamic *ds* nil)

(def ddl
  ["DROP SCHEMA IF EXISTS public CASCADE"
   "DROP SCHEMA IF EXISTS billing CASCADE"
   "CREATE SCHEMA public"
   "CREATE SCHEMA billing"
   "CREATE EXTENSION citext SCHEMA public"
   "CREATE TYPE user_status AS ENUM ('active', 'blocked')"
   "CREATE TABLE users (
      id BIGSERIAL PRIMARY KEY,
      uid UUID NOT NULL DEFAULT gen_random_uuid(),
      email TEXT NOT NULL UNIQUE,
      age INT,
      status user_status NOT NULL DEFAULT 'active',
      tags TEXT[] NOT NULL DEFAULT '{}',
      profile JSONB,
      created_at TIMESTAMPTZ NOT NULL DEFAULT now())"
   "CREATE TYPE billing.state AS ENUM ('open', 'paid')"
   "CREATE TABLE billing.invoices (
      id SERIAL PRIMARY KEY,
      user_id BIGINT NOT NULL REFERENCES public.users(id),
      number VARCHAR(16),
      amount NUMERIC(12,2) NOT NULL,
      state billing.state NOT NULL DEFAULT 'open',
      history user_status[],
      issued_on DATE NOT NULL DEFAULT current_date)"
   "CREATE TABLE all_types (
      id SERIAL PRIMARY KEY,
      tsz TIMESTAMPTZ, ts TIMESTAMP, d DATE, t TIME, ttz TIMETZ,
      js JSONB, jn JSON, r REAL, f FLOAT8, n NUMERIC(10,2), u UUID, b BYTEA, m user_status,
      ia INT4[], ta TEXT[], ea user_status[], tsa TIMESTAMPTZ[], da DATE[], ci CITEXT)"])

(use-fixtures :once
  (fn [t]
    (if pg-url
      (let [ds (jdbc/get-datasource {:jdbcUrl pg-url})]
        (doseq [stmt ddl] (jdbc/execute! ds [stmt]))
        (binding [*ds* ds] (t)))
      (println "clooq.postgres-test: CLOOQ_PG_URL not set, skipping"))))

(defn- tmp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "clooq-pg" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- v [ns-sym var-sym] @(ns-resolve ns-sym var-sym))

(deftest postgres-introspection
  (when *ds*
    (let [{:keys [tables]} (introspect/introspect *ds* {:schemas ["public" "billing"]})
          by-name (into {} (map (juxt :name identity)) tables)
          types   (into {} (map (juxt :name :type)) (:columns (by-name "users")))]
      (is (= {"id" :bigint "uid" :uuid "email" :text "age" :integer "status" :enum
              "tags" :array "profile" :jsonb "created_at" :timestamptz}
             types))
      (let [cols (into {} (map (juxt :name identity)) (:columns (by-name "users")))]
        (is (= ["active" "blocked"] (:enum-values (cols "status"))))
        (is (= :text (:element-type (cols "tags"))))
        (is (nil? (:size (cols "email"))) "text has no size"))
      (let [cols (into {} (map (juxt :name identity)) (:columns (by-name "invoices")))]
        (is (= {:precision 12 :scale 2} (select-keys (cols "amount") [:precision :scale])))
        (is (= 16 (:size (cols "number"))))
        (is (= {:type :enum :enum-values ["open" "paid"] :db-type "\"billing\".\"state\""}
               (select-keys (cols "state") [:type :enum-values :db-type])))
        (is (= {:element-type :enum :enum-values ["active" "blocked"]}
               (select-keys (cols "history") [:element-type :enum-values]))))
      (is (= "billing" (:schema (by-name "invoices"))))
      (is (= [["email"] ["id"]] (:unique-keys (by-name "users"))) "UNIQUE email + primary key")
      (is (= [["id"] ["email"]] (:unique-keys (s/table (by-name "users"))))
          "Table puts the primary key first")
      (is (= {:schema nil :table "users" :columns ["id"]}
             (-> (by-name "invoices") :foreign-keys first :references))
          "FK into the default schema is normalized to nil"))))

(defn- all-types-table []
  (->> (introspect/introspect *ds* {:include "all_types"}) :tables first s/table))

(defn- normalize-bytes [row k]
  (update row k #(some-> ^bytes % vec)))

(deftest postgres-type-round-trip
  (when *ds*
    (let [t    (all-types-table)
          col  #(s/col t %)
          inst (-> (Instant/now) (.truncatedTo ChronoUnit/MICROS))
          vals {"tsz" inst
                "ts"  (LocalDateTime/of 2026 1 2 3 4 5 123456000)
                "d"   (LocalDate/of 2026 1 2)
                "t"   (LocalTime/of 3 4 5)
                "ttz" (OffsetTime/of 3 4 5 0 (ZoneOffset/ofHours 2))
                "js"  {:a 1 :b [1 "two"] :c {:d nil}}
                "jn"  [1 "two" {:three 3}]
                "r"   0.5
                "f"   0.1
                "n"   12.34M
                "u"   (random-uuid)
                "b"   (.getBytes "bytes" "UTF-8")
                "m"   "blocked"
                "ia"  [1 2 3]
                "ta"  ["a" nil "c"]
                "ea"  ["active" "blocked"]
                "tsa" [inst]
                "da"  [(LocalDate/of 2026 1 2)]
                "ci"  "Mixed@Case.io"}
          {id :all_types/id} (q/execute-one! *ds* (q/insert-into t (update-keys vals col)
                                                                 (q/returning (col "id"))))
          row (q/execute-one! *ds* (q/select t (q/from t) (q/where (q/= (col "id") id))))]
      (testing "every value reads back as the same Clojure/java.time value"
        (is (= (-> (update-keys vals #(keyword "all_types" %)) (assoc :all_types/id id)
                   (normalize-bytes :all_types/b))
               (normalize-bytes row :all_types/b))))
      (testing "decoded rows validate against clooq.malli row schemas"
        (is (nil? (me/humanize (m/explain (cm/row t) row)))))
      (testing "NULLs and empty arrays"
        (let [{id2 :all_types/id} (q/execute-one! *ds* (q/insert-into t {(col "ia") [] (col "js") nil}
                                                                      (q/returning (col "id"))))
              row2 (q/execute-one! *ds* (q/select [(col "ia") (col "js") (col "ta")] (q/from t)
                                                  (q/where (q/= (col "id") id2))))]
          (is (= {:all_types/ia [] :all_types/js nil :all_types/ta nil} row2))))
      (testing "json values are data: a map, and a string (a JSON string value)"
        (q/execute! *ds* (q/update t (q/set {(col "js") {:k "v"} (col "jn") "hello"}) (q/where (q/= (col "id") id))))
        (is (= {:all_types/js {:k "v"} :all_types/jn "hello"}
               (q/execute-one! *ds* (q/select [(col "js") (col "jn")] (q/from t) (q/where (q/= (col "id") id))))))))))

(defn- comparable [row]
  (update-vals row #(if (bytes? %) (vec %) %)))

(deftest postgres-accepts-generated-rows
  (when *ds*
    (testing "property: generated rows of every type insert and read back unchanged"
      (let [t      (all-types-table)
            id-col (s/col t "id")
            result (tc/quick-check
                    40
                    (prop/for-all [rows (cg/rows-generator t {:num 5 :optional :all})]
                      (jdbc/with-transaction [tx *ds* {:rollback-only true}]
                        (every? (fn [row]
                                  (let [{id :all_types/id}
                                        (q/execute-one! tx (q/insert-into t row (q/returning id-col)))
                                        back (q/execute-one! tx (q/select (mapv #(s/col t %) (map name (keys row)))
                                                                          (q/from t)
                                                                          (q/where (q/= id-col id))))]
                                    (or (= (comparable row) (comparable back))
                                        (do (println "MISMATCH" (pr-str row) (pr-str back)) false))))
                                rows))))]
        (is (:pass? result) (pr-str (select-keys result [:shrunk :result-data])))
        (is (= 40 (:num-tests result)))))

    (testing "200 generated users go in with one INSERT: UNIQUE email, enum, array, jsonb"
      (let [users (->> (introspect/introspect *ds* {:include "users"}) :tables first s/table)
            rows  (cg/sample-rows users 200 {:optional :all :seed 1})]
        (is (< 150 (count rows)))
        (jdbc/with-transaction [tx *ds* {:rollback-only true}]
          (is (= (count rows)
                 (:next.jdbc/update-count (q/execute-one! tx (q/insert-into users rows))))))))))

(deftest postgres-results-match-inferred-schemas
  (when *ds*
    (let [{:keys [tables]} (introspect/introspect *ds* {:schemas ["public" "billing"]})
          table    (fn [n] (s/table (first (filter #(= n (:name %)) tables))))
          users    (table "users")
          invoices (table "invoices")
          all      (table "all_types")
          u        #(s/col users %)
          i        #(s/col invoices %)
          opts     {:validate? true}]
      (jdbc/with-transaction [tx *ds* {:rollback-only true}]
        (let [ids (mapv :users/id (q/execute! tx (q/insert-into users [{(u "email") "r1@x.io" (u "age") 20}
                                                                       {(u "email") "r2@x.io"}
                                                                       {(u "email") "r3@x.io" (u "profile") {:a 1}}]
                                                                (q/returning (u "id")))))]
          (q/execute! tx (q/insert-into invoices [{:user_id (first ids) :amount 10M :history ["active" nil]}
                                                  {:user_id (first ids) :amount 5.5M}]))
          (q/execute! tx (q/insert-into all (cg/sample-rows all 20 {:optional :all :seed 3})))
          (testing "LEFT JOIN with users that have no invoices (NULL columns)"
            (let [rows (q/execute! tx (q/select [(u "email") (u "status") (u "tags") (u "profile")
                                                 (i "amount") (i "state") (i "history") (i "issued_on")]
                                                (q/from users)
                                                (q/left-join invoices (q/on-fk invoices users))
                                                (q/where (q/in (u "id") ids)))
                                   opts)]
              (is (= 4 (count rows)))
              (is (some #(nil? (:invoices/amount %)) rows))))
          (testing "aggregates: COUNT bigint, SUM numeric, AVG int -> numeric, MAX timestamptz"
            (let [rows (q/execute! tx (q/select [(u "email")
                                                 (q/as (q/count (i "id")) :n)
                                                 (q/as (q/sum (i "amount")) :total)
                                                 (q/as (q/avg (u "age")) :avg_age)
                                                 (q/as (q/max (u "created_at")) :seen)]
                                                (q/from users)
                                                (q/left-join invoices (q/on-fk invoices users))
                                                (q/where (q/in (u "id") ids))
                                                (q/group-by (u "email")))
                                   opts)]
              (is (= 3 (count rows)))
              (is (= #{0 2} (set (map :n rows))))))
          (testing "scalar subquery, EXISTS and a boolean expression"
            (is (= 3 (count (q/execute! tx (q/select [(u "email")
                                                      (q/as (q/select [(q/max (i "amount"))] (q/from invoices)
                                                                      (q/where (q/= (i "user_id") (u "id"))))
                                                            :top)
                                                      (q/as (q/exists (q/select [1] (q/from invoices)
                                                                                (q/where (q/= (i "user_id") (u "id")))))
                                                            :has_invoices)
                                                      (q/as (q/> (u "age") 18) :adult)]
                                                     (q/from users)
                                                     (q/where (q/in (u "id") ids)))
                                        opts)))))
          (testing "every type, generated data, unqualified keys"
            (is (<= 20 (count (q/execute! tx (q/select all (q/from all))
                                         {:validate? true :keys :unqualified})))))
          (testing "kebab keys: an aliased column keeps its table, dashed aliases are labels with underscores"
            (let [q (q/select [(u "created_at") (q/as (u "email") :e-mail) (q/as (q/count (i "id")) :invoice-count)]
                              (q/from users)
                              (q/left-join invoices (q/on-fk invoices users))
                              (q/where (q/in (u "id") ids))
                              (q/group-by (u "created_at") (u "email")))]
              (is (= #{:users/created-at :users/e-mail :invoice-count}
                     (set (keys (first (q/execute! tx q {:validate? true :keys :kebab}))))))
              (is (= #{:created-at :e-mail :invoice-count}
                     (set (keys (first (q/execute! tx q {:validate? true :keys :unqualified-kebab}))))))))
          (testing "unaliased expressions are keyed as PostgreSQL names them"
            (is (= #{:count :max :pg_advisory_xact_lock}
                   (set (keys (q/execute-one! tx (q/select [(q/count) (q/max (u "age")) (q/call :pg_advisory_xact_lock 7)]
                                                           (q/from users) (q/where (q/in (u "id") ids)))
                                              (assoc opts :keys :unqualified)))))))
          (testing "execute-one! with no row returns nil and validates"
            (is (nil? (q/execute-one! tx (q/select [(u "email")] (q/from users) (q/where (q/= (u "id") -1)))
                                      opts)))))))))

(deftest postgres-prepared-queries
  (when *ds*
    (let [{:keys [tables]} (introspect/introspect *ds* {:schemas ["public" "billing"]})
          table (fn [n] (s/table (first (filter #(= n (:name %)) tables))))
          users (table "users")
          all   (table "all_types")
          u     #(s/col users %)
          a     #(s/col all %)]
      (jdbc/with-transaction [tx *ds* {:rollback-only true}]
        (let [insert (q/prepare (q/insert-into users {(u "email") (q/param :email)
                                                     (u "status") (q/param :status)
                                                     (u "tags") (q/param :tags)
                                                     (u "profile") (q/param :profile)}
                                               (q/returning (u "id") (u "created_at"))))
              by-status (q/prepare (q/select [(u "email") (u "tags") (u "profile")] (q/from users)
                                             (q/where (q/= (u "status") (q/param :status))
                                                      (q/>= (u "created_at") (q/param :since))
                                                      (q/like (u "email") "p_@x.io"))
                                             (q/order-by (u "email"))))]
          (testing "one prepared INSERT, executed with enum, text[] and jsonb parameters"
            (doseq [[i st] (map-indexed vector ["active" "blocked" "blocked"])]
              (let [row (q/execute-one! tx insert {:params {:email (str "p" i "@x.io") :status st
                                                            :tags ["a" (str i) nil] :profile {:i i}}})]
                (is (int? (:users/id row)))
                (is (instance? Instant (:users/created_at row))))))
          (testing "one prepared SELECT with an enum and a timestamptz (Instant) parameter"
            (is (= [{:users/email "p1@x.io" :users/tags ["a" "1" nil] :users/profile {:i 1}}
                    {:users/email "p2@x.io" :users/tags ["a" "2" nil] :users/profile {:i 2}}]
                   (q/execute! tx by-status {:params {:status "blocked" :since (Instant/parse "2000-01-01T00:00:00Z")}
                                             :validate? true}))))
          (testing "array parameters of other element types"
            (let [ins (q/prepare (q/insert-into all {(a "ia") (q/param :ia) (a "ea") (q/param :ea)
                                                     (a "tsa") (q/param :tsa) (a "da") (q/param :da)}
                                                (q/returning (a "ia") (a "ea") (a "tsa") (a "da"))))
                  inst (Instant/parse "2026-01-02T03:04:05.123456Z")]
              (is (= {:all_types/ia [1 nil 3] :all_types/ea ["blocked"] :all_types/tsa [inst]
                      :all_types/da [(LocalDate/of 2026 1 2)]}
                     (q/execute-one! tx ins {:params {:ia [1 nil 3] :ea ["blocked"] :tsa [inst]
                                                      :da [(LocalDate/of 2026 1 2)]}})))))
          (testing "text with quotes and backslashes survives the array literal"
            (let [row (q/execute-one! tx insert {:params {:email "q@x.io" :status "active"
                                                          :tags ["a\"b" "c\\d" "{}," "NULL"] :profile nil}})
                  back (q/execute-one! tx (q/select [(u "tags")] (q/from users)
                                                    (q/where (q/= (u "id") (:users/id row)))))]
              (is (= ["a\"b" "c\\d" "{}," "NULL"] (:users/tags back))))))))))

(deftest postgres-relations
  (when *ds*
    (let [{:keys [tables]} (introspect/introspect *ds* {:schemas ["public" "billing"]})
          table    (fn [n] (s/table (first (filter #(= n (:name %)) tables))))
          users    (table "users")
          invoices (table "invoices")
          u        #(s/col users %)
          i        #(s/col invoices %)]
      (jdbc/with-transaction [tx *ds* {:rollback-only true}]
        (let [ids (mapv :users/id (q/execute! tx (q/insert-into users [{(u "email") "rel1@x.io" (u "profile") {:vip true}}
                                                                       {(u "email") "rel2@x.io" (u "status") "blocked"}]
                                                                (q/returning (u "id")))))]
          (q/execute! tx (q/insert-into invoices [{:user_id (first ids) :amount 10M :state "paid" :history ["active"]}
                                                  {:user_id (first ids) :amount 2.5M}]))
          (testing "has-many across schemas, with enum/array/jsonb/date values decoded and validated"
            (let [rows (q/execute! tx (q/select [(u "email") (u "status") (u "profile")] (q/from users)
                                                (q/where (q/in (u "id") ids))
                                                (q/with invoices {:query (q/order-by (i "amount"))})
                                                (q/order-by (u "email")))
                                   {:validate? true})]
              (is (= [["rel1@x.io" "active" {:vip true} [[2.50M "open" nil] [10.00M "paid" ["active"]]]]
                      ["rel2@x.io" "blocked" nil []]]
                     (map (juxt :users/email :users/status :users/profile
                                #(mapv (juxt :invoices/amount :invoices/state :invoices/history) (:users/invoices %)))
                          rows)))
              (is (every? #(instance? LocalDate (:invoices/issued_on %)) (mapcat :users/invoices rows)))))
          (testing "belongs-to from a schema-qualified table back to public"
            (is (= #{"rel1@x.io"}
                   (set (map (comp :users/email :invoices/user)
                             (q/execute! tx (q/select [(i "amount")] (q/from invoices)
                                                      (q/where (q/in (i "user_id") ids))
                                                      (q/with users {:query (q/select [(u "email")])}))
                                         {:validate? true})))))))))))

(deftest postgres-generate-and-query
  (when *ds*
    (let [dir (tmp-dir)
          {:keys [written]} (codegen/generate-from-schema
                             (introspect/introspect *ds* {:schemas ["public" "billing"]})
                             {:ns-prefix 'pg.db :out-dir (str dir)})]
      (is (= 3 (count written)))
      (testing "the drift check accepts freshly generated code (introspection is stable)"
        (is (:ok? (codegen/check-schema (introspect/introspect *ds* {:schemas ["public" "billing"]})
                                        {:ns-prefix 'pg.db :out-dir (str dir)}))))
      (load-file (str (io/file dir "pg/db/users.clj")))
      (load-file (str (io/file dir "pg/db/billing/invoices.clj")))
      (let [users    (v 'pg.db.users 'table)
            u-id     (v 'pg.db.users 'id)
            u-uid    (v 'pg.db.users 'uid)
            u-email  (v 'pg.db.users 'email)
            u-age    (v 'pg.db.users 'age)
            invoices (v 'pg.db.billing.invoices 'table)
            i-amount (v 'pg.db.billing.invoices 'amount)
            i-issued (v 'pg.db.billing.invoices 'issued-on)
            {ann :users/id ann-uid :users/uid}
            (q/execute-one! *ds* (q/insert-into users {u-email "ann@x.io" u-age 31}
                                                (q/returning u-id u-uid)))
            {bob :users/id}
            (q/execute-one! *ds* (q/insert-into users {u-email "bob@x.io"} (q/returning u-id)))]
        (is (uuid? ann-uid))
        (q/execute! *ds* (q/insert-into invoices [{:user_id ann :amount 10.5M}
                                                    {:user_id ann :amount 4.5M}
                                                    {:user_id bob :amount 1M}]))

          (testing "schema-qualified table, FK join, aggregates"
            (is (= [{:users/email "ann@x.io" :total 15.00M}
                    {:users/email "bob@x.io" :total 1.00M}]
                   (q/execute! *ds* (q/select [u-email (q/as (q/sum i-amount) :total)]
                                              (q/from users)
                                              (q/join invoices (q/on-fk invoices users))
                                              (q/group-by u-email)
                                              (q/order-by u-email))))))

          (testing "uuid and date parameters"
            (is (= [{:users/email "ann@x.io"}]
                   (q/execute! *ds* (q/select [u-email] (q/from users) (q/where (q/= u-uid ann-uid))))))
            (is (= 3 (count (q/execute! *ds* (q/select [i-amount] (q/from invoices)
                                                       (q/where (q/<= i-issued (java.time.LocalDate/now)))))))))

          (testing "enums: string values are cast, in this and in another schema"
          (let [u-status (v 'pg.db.users 'status)
                i-state  (v 'pg.db.billing.invoices 'state)
                i-id     (v 'pg.db.billing.invoices 'id)]
            (q/execute! *ds* (q/update users (q/set {u-status "blocked"}) (q/where (q/= u-id bob))))
            (is (= [{:users/email "bob@x.io"}]
                   (q/execute! *ds* (q/select [u-email] (q/from users) (q/where (q/= u-status "blocked"))))))
            (is (= 2 (count (q/execute! *ds* (q/select [u-email] (q/from users)
                                                       (q/where (q/in u-status ["active" "blocked"])))))))
            (q/execute! *ds* (q/insert-into invoices {:user_id bob :amount 2M :state "paid"}))
            (is (= 1 (count (q/execute! *ds* (q/select [i-id] (q/from invoices)
                                                       (q/where (q/= i-state "paid")))))))
            (is (thrown? clojure.lang.ExceptionInfo (q/= i-state "void")))))

        (testing "upsert"
            (q/execute! *ds* (q/insert-into users {u-email "ann@x.io" u-age 32}
                                            (q/on-conflict u-email) (q/do-update-set u-age)))
            (is (= {:users/age 32}
                   (q/execute-one! *ds* (q/select [u-age] (q/from users) (q/where (q/= u-id ann))))))
            (testing "with an expression over the existing row and EXCLUDED, and a WHERE"
              (q/execute! *ds* (q/insert-into users {u-email "ann@x.io" u-age 10}
                                              (q/on-conflict u-email)
                                              {:do-update-set {u-age [:+ u-age :excluded.age]}}))
              (q/execute! *ds* (q/insert-into users {u-email "ann@x.io" u-age 99}
                                              (q/on-conflict u-email)
                                              {:do-update-set {:fields [u-age] :where (q/= u-age -1)}}))
              (is (= {:users/age 42}
                     (q/execute-one! *ds* (q/select [u-age] (q/from users) (q/where (q/= u-id ann))))))))

          (testing "validation catches what PostgreSQL would reject"
            (is (thrown? clojure.lang.ExceptionInfo (q/= u-uid (str ann-uid))))
            (is (thrown? clojure.lang.ExceptionInfo
                         (q/format (q/select [u-email] (q/from invoices))))))))))
