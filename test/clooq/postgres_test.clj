(ns clooq.postgres-test
  "End-to-end tests against a real PostgreSQL. Skipped unless CLOOQ_PG_URL
  is set (the nix dev shell sets it; start the server with `pg-up`).
  WARNING: recreates the `public` schema of that database."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [clooq.codegen :as codegen]
            [clooq.core :as q]
            [clooq.introspect :as introspect]))

(def pg-url (System/getenv "CLOOQ_PG_URL"))

(def ^:dynamic *ds* nil)

(def ddl
  ["DROP SCHEMA IF EXISTS public CASCADE"
   "DROP SCHEMA IF EXISTS billing CASCADE"
   "CREATE SCHEMA public"
   "CREATE SCHEMA billing"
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
   "CREATE TABLE billing.invoices (
      id SERIAL PRIMARY KEY,
      user_id BIGINT NOT NULL REFERENCES public.users(id),
      amount NUMERIC(12,2) NOT NULL,
      issued_on DATE NOT NULL DEFAULT current_date)"])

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
      (is (= {"id" :bigint "uid" :uuid "email" :text "age" :integer "status" :other
              "tags" :array "profile" :jsonb "created_at" :timestamptz}
             types))
      (is (= "billing" (:schema (by-name "invoices"))))
      (is (= {:schema nil :table "users" :columns ["id"]}
             (-> (by-name "invoices") :foreign-keys first :references))
          "FK into the default schema is normalized to nil"))))

(deftest postgres-generate-and-query
  (when *ds*
    (let [dir (tmp-dir)
          {:keys [written]} (codegen/generate-from-schema
                             (introspect/introspect *ds* {:schemas ["public" "billing"]})
                             {:ns-prefix 'pg.db :out-dir (str dir)})]
      (is (= 2 (count written)))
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

          (testing "upsert"
            (q/execute! *ds* (q/insert-into users {u-email "ann@x.io" u-age 32}
                                            (q/on-conflict u-email) (q/do-update-set u-age)))
            (is (= {:users/age 32}
                   (q/execute-one! *ds* (q/select [u-age] (q/from users) (q/where (q/= u-id ann)))))))

          (testing "validation catches what PostgreSQL would reject"
            (is (thrown? clojure.lang.ExceptionInfo (q/= u-uid (str ann-uid))))
            (is (thrown? clojure.lang.ExceptionInfo
                         (q/format (q/select [u-email] (q/from invoices))))))))))
