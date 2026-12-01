(ns clooq.postgres-test
  "End-to-end tests against a real PostgreSQL. Skipped unless CLOOQ_PG_URL
  is set (the nix dev shell sets it; start the server with `pg-up`).
  WARNING: recreates the `public` schema of that database."
  (:require [clojure.java.io :as io]
            [clojure.walk]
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
      (if (System/getenv "CLOOQ_REQUIRE_PG")
        (throw (ex-info "CLOOQ_REQUIRE_PG is set but CLOOQ_PG_URL is not: the PostgreSQL tests can't run" {}))
        (println "clooq.postgres-test: CLOOQ_PG_URL not set, skipping")))))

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

(deftest postgres-type-names-are-identifiers
  (when *ds*
    (doseq [stmt ["DROP TABLE IF EXISTS victim, odd_types"
                  "DROP TYPE IF EXISTS \"Mood\", \"text)); DROP TABLE victim; --\" CASCADE"
                  "CREATE TABLE victim (id int)"
                  "CREATE TYPE \"Mood\" AS ENUM ('happy', 'sad')"
                  "CREATE TYPE \"text)); DROP TABLE victim; --\" AS ENUM ('a', 'b')"
                  "CREATE TABLE odd_types (id INT PRIMARY KEY, mood \"Mood\", moods \"Mood\"[],
                                           st \"text)); DROP TABLE victim; --\")"
                  ;; with this cast, an INSERT whose SQL had the type name pasted in as written is
                  ;; valid SQL up to the injected DROP TABLE (without it, PostgreSQL stops at the cast)
                  "CREATE CAST (text AS \"text)); DROP TABLE victim; --\") WITH INOUT AS ASSIGNMENT"]]
      (jdbc/execute! *ds* [stmt]))
    (try
      (let [t   (->> (introspect/introspect *ds* {:include "odd_types"}) :tables first s/table)
            col #(s/col t %)]
        (testing "a mixed-case enum works in INSERT, UPDATE, WHERE and arrays"
          (q/execute! *ds* (q/insert-into t {(col "id") 1 (col "mood") "happy" (col "moods") ["sad" "happy"]}))
          (q/execute! *ds* (q/update t (q/set {(col "mood") "sad"}) (q/where (q/= (col "id") 1))))
          (is (= [{:odd_types/id 1 :odd_types/mood "sad" :odd_types/moods ["sad" "happy"]}]
                 (q/execute! *ds* (q/select [(col "id") (col "mood") (col "moods")] (q/from t)
                                            (q/where (q/= (col "mood") "sad")))))))
        (testing "a type name that looks like SQL is a name, not SQL"
          (q/execute! *ds* (q/update t (q/set {(col "st") "a"}) (q/where (q/= (col "id") 1))))
          (q/execute! *ds* (q/insert-into t {(col "id") 2 (col "st") "b"}))
          (is (= "victim" (:t (jdbc/execute-one! *ds* ["SELECT to_regclass('public.victim')::text AS t"])))
              "the table named in the type still exists")
          (is (= [{:odd_types/st "a"}]
                 (q/execute! *ds* (q/select [(col "st")] (q/from t) (q/where (q/= (col "st") "a"))))))))
      (finally
        (jdbc/execute! *ds* ["DROP TABLE IF EXISTS victim, odd_types"])
        (jdbc/execute! *ds* ["DROP TYPE IF EXISTS \"Mood\", \"text)); DROP TABLE victim; --\" CASCADE"])))))

(deftest postgres-introspection-edge-cases
  (when *ds*
    (let [drop-all ["DROP SCHEMA IF EXISTS main, a_b, axb, intro, other CASCADE"]]
      (doseq [stmt (concat drop-all
                           ["CREATE SCHEMA main" "CREATE SCHEMA a_b" "CREATE SCHEMA axb"
                            "CREATE SCHEMA intro" "CREATE SCHEMA other"
                            "CREATE TABLE main.widgets (id INT PRIMARY KEY)"
                            "CREATE TABLE a_b.t (id INT PRIMARY KEY, only_ab TEXT)"
                            "CREATE TABLE axb.t (id INT PRIMARY KEY, only_axb TEXT)"
                            "CREATE TYPE intro.status AS ENUM ('x', 'y')"
                            "CREATE TYPE other.status AS ENUM ('a', 'b')"
                            "CREATE TABLE intro.t (id INT PRIMARY KEY, s other.status, ss other.status[], own intro.status)"
                            "CREATE TABLE intro.events (id BIGINT, at TIMESTAMPTZ NOT NULL, PRIMARY KEY (id, at)) PARTITION BY RANGE (at)"
                            "CREATE TABLE intro.events_2026 PARTITION OF intro.events FOR VALUES FROM ('2026-01-01') TO ('2027-01-01')"
                            "CREATE TABLE intro.gen (id INT PRIMARY KEY, a INT NOT NULL, g INT GENERATED ALWAYS AS (a * 2) STORED,
                                                     email TEXT, tenant INT)"
                            "CREATE UNIQUE INDEX gen_lower ON intro.gen (lower(email), tenant)"
                            "CREATE UNIQUE INDEX gen_partial ON intro.gen (email) WHERE tenant IS NOT NULL"])]
        (jdbc/execute! *ds* [stmt]))
      (try
        (let [read   (fn [& schemas] (:tables (introspect/introspect *ds* {:schemas schemas})))
              tbl    (fn [tables n] (first (filter #(= n (:name %)) tables)))
              coll   (fn [t n] (first (filter #(= n (:name %)) (:columns t))))]
          (testing "a schema named main is an ordinary schema (BUG-6)"
            (is (= "main" (:schema (tbl (read "main") "widgets")))))
          (testing "_ in a schema name is not a wildcard (BUG-8)"
            (is (= [["a_b" "t"]] (map (juxt :schema :name) (read "a_b"))))
            (is (= ["id" "only_ab"] (mapv :name (:columns (tbl (read "a_b") "t"))))))
          (let [t (tbl (read "intro") "t")]
            (testing "enum labels and type names come from the column's own type (BUG-7, BUG-2c)"
              (is (= {:type :enum :enum-values ["a" "b"] :db-type "\"other\".\"status\""}
                     (select-keys (coll t "s") [:type :enum-values :db-type])))
              (is (= {:element-type :enum :enum-values ["a" "b"] :db-type "\"other\".\"_status\""}
                     (select-keys (coll t "ss") [:element-type :enum-values :db-type])))
              (is (= ["x" "y"] (:enum-values (coll t "own")))))
            (testing "the stored type name doesn't depend on the connection's search_path"
              (let [ds2 (jdbc/get-datasource {:jdbcUrl (str pg-url (if (re-find #"\?" pg-url) "&" "?")
                                                            "currentSchema=other,intro,public")})]
                (is (= (:columns t) (:columns (tbl (:tables (introspect/introspect ds2 {:schemas ["intro"]})) "t")))))))
          (testing "partitioned tables are read, their partitions are not (BUG-9)"
            (let [names (set (map :name (read "intro")))]
              (is (contains? names "events"))
              (is (not (contains? names "events_2026")))))
          (let [g (s/table (tbl (read "intro") "gen"))]
            (testing "generated columns (BUG-19)"
              (is (:generated? (s/col g "g")))
              (is (not (contains? (set (map first (rest (cm/insert-form g)))) :gen/g)) "not in the insert schema")
              (is (= :generated-column
                     (:clooq/error (first (q/validate {:insert-into g :values [{(s/col g "id") 1 (s/col g "a") 1 (s/col g "g") 2}]})))))
              (is (not-any? #(contains? (set (map name (keys %))) "g") (cg/sample-rows g 30))))
            (testing "expression and partial unique indexes are not unique keys (BUG-19)"
              (is (= [["id"]] (:unique-keys g)))
              (is (= 3 (count (cg/sample-rows g 3))))))
          (testing "a Connection works as well as a datasource (BUG-20)"
            (with-open [conn (jdbc/get-connection *ds*)]
              (is (= ["widgets"] (map :name (:tables (introspect/introspect conn {:schemas ["main"]}))))))))
        (finally (jdbc/execute! *ds* drop-all))))))

(deftest postgres-values-at-the-boundary
  (when *ds*
    (doseq [stmt ["DROP TABLE IF EXISTS vals" "DROP TYPE IF EXISTS vmood"
                  "CREATE TYPE vmood AS ENUM ('happy', 'sad')"
                  "CREATE TABLE vals (id INT PRIMARY KEY,
                     ta TIME[], tsa TIMESTAMP[], ttza TIMETZ[], ba BYTEA[], ca CITEXT[], ia2 INT4[][],
                     f FLOAT8, r REAL, i INT4, tstz TIMESTAMPTZ, ts TIMESTAMP, code VARCHAR(5), bits BIT(8), flag BIT(1),
                     m vmood, label TEXT, j JSONB, money_col MONEY)"]]
      (jdbc/execute! *ds* [stmt]))
    (try
      (let [t   (->> (introspect/introspect *ds* {:include "vals"}) :tables first s/table)
            col #(s/col t %)
            one #(q/execute-one! *ds* (q/select (mapv col %&) (q/from t) (q/where (q/= (col "id") 1)))
                                 {:keys :unqualified})
            err #(try (%) nil (catch clojure.lang.ExceptionInfo e (:clooq/error (ex-data e))))
            tz  (java.util.TimeZone/getDefault)]
        (jdbc/execute! *ds* ["INSERT INTO vals (id, ta, tsa, ttza, ba, ca, ia2)
                              VALUES (1, '{03:04:05.123456}', '{2026-03-29 02:30:00}', '{03:04:05.5+02}',
                                      ARRAY['\\x0102'::bytea, NULL], '{Abc}', '{{1,2},{3,4}}')"])
        (testing "array elements read without loss (BUG-3)"
          (java.util.TimeZone/setDefault (java.util.TimeZone/getTimeZone "Europe/Berlin"))
          (try
            (let [r (one "ta" "tsa" "ttza" "ba" "ca" "ia2")]
              (is (= [(LocalTime/of 3 4 5 123456000)] (:ta r)))
              (is (= [(LocalDateTime/of 2026 3 29 2 30)] (:tsa r)) "not shifted by the JVM's time zone")
              (is (= [(OffsetTime/of 3 4 5 500000000 (ZoneOffset/ofHours 2))] (:ttza r)))
              (is (= [[1 2] nil] (map #(some-> ^bytes % vec) (:ba r))) "bytea elements stay byte arrays")
              (is (bytes? (first (:ba r))))
              (is (= ["Abc"] (:ca r)))
              (is (= [[1 2] [3 4]] (:ia2 r))))
            (finally (java.util.TimeZone/setDefault tz))))
        (testing "a two-dimensional array as a literal and as a parameter (BUG-3)"
          (q/execute! *ds* (q/update t (q/set {(col "ia2") [[5 6] [7 8]]}) (q/where (q/= (col "id") 1))))
          (is (= [[5 6] [7 8]] (:ia2 (one "ia2"))))
          (q/execute! *ds* (q/prepare (q/update t (q/set {(col "ia2") (q/param :v)}) (q/where (q/= (col "id") 1))))
                      {:params {:v [[9 10]]}})
          (is (= [[9 10]] (:ia2 (one "ia2")))))
        (testing "values PostgreSQL accepts are accepted (BUG-14)"
          (q/execute! *ds* (q/update t (q/set {(col "f") 1 (col "r") (float 1.5) (col "i") 1N
                                               (col "tstz") (java.time.OffsetDateTime/parse "2026-01-02T03:04:05+02:00")
                                               (col "code") "😀😀😀😀😀" (col "bits") "10101010" (col "flag") "1"})
                                  (q/where (q/= (col "id") 1))))
          (is (= {:f 1.0 :r 1.5 :i 1 :tstz (Instant/parse "2026-01-02T01:04:05Z") :code "😀😀😀😀😀"
                  :bits "10101010" :flag "1"}
                 (one "f" "r" "i" "tstz" "code" "bits" "flag")))
          (q/execute! *ds* (q/update t (q/set {(col "f") 1.5M (col "tstz") (java.util.Date. 0)}) (q/where (q/= (col "id") 1))))
          (is (= {:f 1.5 :tstz Instant/EPOCH} (one "f" "tstz")))
          (is (= [:value-too-long] (mapv :clooq/error (q/validate {:update t :set {(col "code") "😀😀😀😀😀😀"}}))))
          (is (= :type-mismatch (err #(q/update t (q/set {(col "bits") "1012"}))))))
        (testing "comparisons PostgreSQL or the driver would reject are reported (BUG-13)"
          (is (= :type-mismatch (err #(q/> (col "ts") (Instant/now)))) "Instant against timestamp")
          (is (= :type-mismatch (err #(q/= (col "m") (col "label")))) "enum against text")
          (is (some? (q/> (col "tstz") (java.util.Date.))) "a Date is fine for timestamptz")
          (is (= 1 (count (q/execute! *ds* (q/select [(col "id")] (q/from t)
                                                     (q/where (q/> (col "tstz") (java.util.Date. -1000))))))))
          (is (= [] (q/execute! *ds* (q/select [(col "id")] (q/from t) (q/where (q/in (col "id") []))))))
          (is (= 1 (count (q/execute! *ds* (q/select [(col "id")] (q/from t) (q/where (q/not-in (col "id") [])))))))
          (is (= 1 (count (q/execute! *ds* (q/select [(col "id")] (q/from t) (q/where (q/> (col "i") 0N))))))))
        (testing "a parameter compared with two columns is encoded for each (BUG-20)"
          ;; one value, a JSON column and a text column: as JSON it is "x" (quoted), as text x
          (q/execute! *ds* (q/update t (q/set {(col "j") "x" (col "label") "x"}) (q/where (q/= (col "id") 1))))
          (let [p (q/prepare (q/select [(col "id")] (q/from t)
                                       (q/where (q/and (q/= (col "j") (q/param :v)) (q/= (col "label") (q/param :v))))))]
            (is (= [{:vals/id 1}] (q/execute! *ds* p {:params {:v "x"}}))))
          (is (= [{:vals/id 1}]
                 (q/execute! *ds* (q/select [(col "id")] (q/from t)
                                            (q/where (q/and (q/= (col "j") "x") (q/= (col "label") "x"))))))
              "the same with literals"))
        (testing "a parameter next to a timestamp and a number is encoded for each"
          (let [p (q/prepare (q/select [(col "id")] (q/from t)
                                       (q/where (q/or (q/> (col "tstz") (q/param :t)) (q/> (col "f") (q/param :n))
                                                      (q/= (col "i") (q/param :n))))))]
            (is (= 1 (count (q/execute! *ds* p {:params {:t (Instant/parse "2000-01-01T00:00:00Z") :n 1N}}))))))
        (testing "json (BUG-18)"
          (q/execute! *ds* (q/update t (q/set {(col "j") {:user/id 1 :order/id 2 :tags #{"a"}}}) (q/where (q/= (col "id") 1))))
          (is (= {:user/id 1 :order/id 2 :tags ["a"]} (:j (one "j"))) "namespaced keys and sets survive")
          (is (= [{:id 1}] (q/execute! *ds* (q/select [(col "id")] (q/from t) (q/where (q/= (col "j") {:user/id 1 :order/id 2 :tags ["a"]})))
                                       {:keys :unqualified}))
              "a map literal next to a json column is data")
          (is (= {:a 1} (:built (q/execute-one! *ds* (q/select [(q/as (q/call :jsonb_build_object "a" 1) :built)]
                                                               (q/from t) (q/where (q/= (col "id") 1)))
                                                {:keys :unqualified})))
              "a json expression is decoded too")
          (let [row (q/execute-one! *ds* (q/select [(q/as (q/call :jsonb_build_object "a" 1) :built) (col "j")]
                                                   (q/from t) (q/where (q/= (col "id") 1)))
                                    {:keys :unqualified :decode? false})]
            (is (= [true true] [(string? (:built row)) (string? (:j row))])
                ":decode? false: json is text, whether it is a column or an expression (R2-20)")))
        (testing "money is read as text (BUG-20)"
          (jdbc/execute! *ds* ["UPDATE vals SET money_col = 1234.56"])
          (is (string? (:money_col (one "money_col"))))))
      (finally
        (jdbc/execute! *ds* ["DROP TABLE IF EXISTS vals"])
        (jdbc/execute! *ds* ["DROP TYPE IF EXISTS vmood"])))))

(deftest postgres-value-types-second-review
  (when *ds*
    (let [long-name (apply str "t" (repeat 62 "x"))
          drops     ["DROP TABLE IF EXISTS r2vals" "DROP DOMAIN IF EXISTS dom_mood"
                     "DROP TYPE IF EXISTS \"\"\"a\"\".\"\"b\"\"\", string"
                     (str "DROP TYPE IF EXISTS " long-name)]]
      (doseq [stmt (concat drops
                           ["CREATE TYPE \"\"\"a\"\".\"\"b\"\"\" AS ENUM ('x', 'y')"
                            "CREATE TYPE string AS ENUM ('s1', 's2')"
                            (str "CREATE TYPE " long-name " AS ENUM ('l1', 'l2')")
                            "CREATE DOMAIN dom_mood AS string"
                            (str "CREATE TABLE r2vals (id INT PRIMARY KEY, price MONEY, prices MONEY[], bits4 BIT(4)[],
                                    varbits VARBIT(6)[], ts TIMESTAMP, d DATE, tm TIME, f FLOAT8,
                                    qa \"\"\"a\"\".\"\"b\"\"\", s string, ls " long-name "[], dm dom_mood)")
                            "INSERT INTO r2vals (id) VALUES (1)"])]
        (jdbc/execute! *ds* [stmt]))
      (try
        (let [t    (->> (introspect/introspect *ds* {:include "r2vals"}) :tables first s/table)
              col  #(s/col t %)
              one  #(q/execute-one! *ds* (q/select (mapv col %&) (q/from t) (q/where (q/= (col "id") 1)))
                                    {:keys :unqualified})
              err  #(try (%) nil (catch clojure.lang.ExceptionInfo e (:clooq/error (ex-data e))))
              put! #(q/execute! *ds* (q/update t (q/set %) (q/where (q/= (col "id") 1))))
              n    #(count (q/execute! *ds* (q/select [(col "id")] (q/from t) (q/where %))))]
          (testing "money can be written as text or as a number, and compared with both (R2-2)"
            (put! {(col "price") "12.34"})
            (is (re-find #"12\.34" (:price (one "price"))))
            (put! {(col "price") 56.7M})
            (is (re-find #"56\.70" (:price (one "price"))))
            (put! {(col "price") 5.5})
            (is (re-find #"5\.50" (:price (one "price"))) "a double too")
            (is (= 1 (n (q/> (col "price") 5))))
            (is (= 1 (n (q/= (col "price") 5.5M))))
            (is (= 0 (n (q/> (col "price") "10"))))
            (is (= :type-mismatch (err #(q/= (col "price") (col "f")))) "no operator between money and float8")
            (put! {(col "prices") [1.5M "2.50" 3]})
            (is (= 3 (count (:prices (one "prices")))))
            (jdbc/execute! *ds* ["ALTER TABLE r2vals ADD COLUMN n_int INT DEFAULT 7, ADD COLUMN n_num NUMERIC"])
            (let [t2 (->> (introspect/introspect *ds* {:include "r2vals"}) :tables first s/table)]
              (q/execute! *ds* (q/update t2 (q/set {(s/col t2 "price") (s/col t2 "n_int")}) (q/where (q/= (s/col t2 "id") 1))))
              (is (re-find #"7\.00" (:price (one "price"))) "money from an integer column")
              (q/execute! *ds* (q/update t2 (q/set {(s/col t2 "n_num") (s/col t2 "price")}) (q/where (q/= (s/col t2 "id") 1))))
              (is (= 7.00M (:r2vals/n_num (jdbc/execute-one! *ds* ["SELECT n_num FROM r2vals WHERE id = 1"])))
                  "numeric from a money column"))
            (put! {(col "prices") [1E+3M]})
            (is (re-find #"1,000\.00" (first (:prices (one "prices")))) "a decimal that prints with an exponent")
            (put! {(col "prices") [1234.5M "2,500.50" nil]})
            (is (= 3 (count (:prices (one "prices")))) "elements with a thousands separator")
            (is (re-find #"1,234\.50" (first (:prices (one "prices")))))
            (is (= :type-mismatch (err #(q/set {(col "price") true})))))
          (testing "bit(n)[] and varbit(n)[] hold bit strings (R2-11)"
            (put! {(col "bits4") ["0101" nil "1111"] (col "varbits") ["1" "010101"]})
            (is (= {:bits4 ["0101" nil "1111"] :varbits ["1" "010101"]} (one "bits4" "varbits")))
            (is (= :type-mismatch (err #(q/set {(col "bits4") ["012"]})))))
          (testing "java.sql date and time classes compare with their columns (R2-4)"
            (is (= 1 (n (q/>= (col "id") 0))))
            (put! {(col "ts") (java.time.LocalDateTime/of 2026 1 2 3 4 5) (col "d") (LocalDate/of 2026 1 2)
                   (col "tm") (LocalTime/of 3 4 5)})
            (is (= 1 (n (q/>= (col "ts") (java.sql.Timestamp. 0)))))
            (is (= 1 (n (q/>= (col "d") (java.sql.Date. 0)))))
            (is (= 1 (n (q/>= (col "tm") (java.sql.Time. 0)))))
            (is (= :type-mismatch (err #(q/>= (col "ts") (java.util.Date. 0)))) "a plain Date can't be bound for timestamp")
            (is (= 1 (n (q/>= (col "ts") (java.sql.Timestamp. 0)))) "...but a Timestamp can"))
          (testing "a number too big for a double is rejected, not stored as Infinity (R2-16)"
            (is (= :type-mismatch (err #(q/set {(col "f") 1e400M}))))
            (put! {(col "f") 1e300M})
            (is (= 1e300 (:f (one "f")))))
          (testing "type names are names (R2-19)"
            (is (= {:type :enum :enum-values ["x" "y"]} (select-keys (col "qa") [:type :enum-values]))
                "a type literally named \"a\".\"b\"")
            (put! {(col "qa") "y"})
            (is (= "y" (:qa (one "qa"))))
            (is (= {:type :enum :enum-values ["s1" "s2"]} (select-keys (col "s") [:type :enum-values]))
                "an enum named string is not text")
            (put! {(col "s") "s2"})
            (is (= "s2" (:s (one "s"))))
            (is (= :invalid-enum-value (err #(q/set {(col "s") "nope"}))))
            (put! {(col "ls") ["l1" nil "l2"]})
            (is (= ["l1" nil "l2"] (:ls (one "ls"))) "an array of a type with a 63-character name")
            (is (= {:type :enum :enum-values ["s1" "s2"]} (select-keys (col "dm") [:type :enum-values]))
                "a domain over an enum has its labels")
            (put! {(col "dm") "s1"})
            (is (= "s1" (:dm (one "dm"))))))
        (finally (doseq [stmt drops] (jdbc/execute! *ds* [stmt])))))))

(deftest postgres-introspection-second-review
  (when *ds*
    (doseq [stmt ["DROP TABLE IF EXISTS inc"
                  "CREATE TABLE inc (a INT NOT NULL, b INT NOT NULL, c INT, UNIQUE (a) INCLUDE (b), UNIQUE (b, c))"]]
      (jdbc/execute! *ds* [stmt]))
    (try
      (let [read (fn [c] (->> (introspect/introspect c {:include "inc"}) :tables first))]
        (testing "columns an index only includes don't make a key (R2-20)"
          (is (= [["a"] ["b" "c"]] (:unique-keys (read *ds*)))))
        (testing "a connection wrapped by next.jdbc/with-options is a connection (R2-20)"
          (is (= (read *ds*) (read (jdbc/with-options *ds* {}))))
          (with-open [conn (jdbc/get-connection *ds*)]
            (is (= (read *ds*) (read (jdbc/with-options conn {}))))))
        (testing "GENERATED ALWAYS AS IDENTITY can't be written, BY DEFAULT can (R2-20)"
          (jdbc/execute! *ds* ["DROP TABLE IF EXISTS ident"])
          (jdbc/execute! *ds* ["CREATE TABLE ident (a INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                                                    b INT GENERATED BY DEFAULT AS IDENTITY, c TEXT)"])
          (try
            (let [ident (s/table (first (:tables (introspect/introspect *ds* {:include "ident"}))))
                  a     (s/col ident "a")]
              (is (:generated? a))
              (is (not (:generated? (s/col ident "b"))))
              (is (= [:generated-column]
                     (map :clooq/error (q/validate {:insert-into ident :values [{a 1 (s/col ident "c") "x"}]}))))
              (is (= [] (q/validate {:insert-into ident :values [{(s/col ident "b") 1 (s/col ident "c") "x"}]})))
              (is (= [{:ident/a 1 :ident/b 1}]
                     (q/execute! *ds* (q/insert-into ident {(s/col ident "b") 1 (s/col ident "c") "x"}
                                                     (q/returning a (s/col ident "b"))))))) 
            (finally (jdbc/execute! *ds* ["DROP TABLE IF EXISTS ident"]))))
        (testing "introspection closes the statements it opens (R2-20)"
          (with-open [conn (jdbc/get-connection *ds*)]
            (let [opened  (atom 0)
                  closed  (atom 0)
                  proxy-of (fn [iface target handler]
                             (java.lang.reflect.Proxy/newProxyInstance
                              (.getClassLoader iface) (into-array Class [iface])
                              (reify java.lang.reflect.InvocationHandler
                                (invoke [_ _ m args] (handler m args target)))))
                  call    (fn [^java.lang.reflect.Method m args target]
                            (try (.invoke m target args)
                                 (catch java.lang.reflect.InvocationTargetException e (throw (.getCause e)))))
                  wrapped (proxy-of java.sql.Connection conn
                                    (fn [^java.lang.reflect.Method m args target]
                                      (let [r (call m args target)]
                                        (if (= "createStatement" (.getName m))
                                          (do (swap! opened inc)
                                              (proxy-of java.sql.Statement r
                                                        (fn [^java.lang.reflect.Method m args target]
                                                          (when (= "close" (.getName m)) (swap! closed inc))
                                                          (call m args target))))
                                          r))))]
              (introspect/introspect wrapped {:include "inc"})
              (is (pos? @opened) "the catalog statements ran through the wrapper")
              (is (= @opened @closed))))))
      (finally (jdbc/execute! *ds* ["DROP TABLE IF EXISTS inc"])))))

(deftest postgres-arrays-on-a-reused-connection
  ;; pgjdbc switches to binary transfer after a few executions of a statement on one
  ;; connection (a pool reuses connections): arrays must read the same before and after
  (when *ds*
    (jdbc/execute! *ds* ["DROP TABLE IF EXISTS arr3"])
    (jdbc/execute! *ds* ["CREATE TABLE arr3 (id INT PRIMARY KEY, i1 INT4[], i2 INT4[][], i3 INT4[][][], t3 TIMESTAMP[][][], tm3 TIME[][][],
                           ttz3 TIMETZ[][][], tstz3 TIMESTAMPTZ[][][], b3 BYTEA[][][], tx3 TEXT[][][], n3 NUMERIC[][][],
                           bo3 BOOL[][][], u3 UUID[][][], d3 DATE[][][], f3 FLOAT8[][][])"])
    (jdbc/execute! *ds* ["INSERT INTO arr3 VALUES (1, '{1,2}', '{{1,2},{3,4}}', '{{{1,2},{3,4}},{{5,6},{7,NULL}}}',
                          '{{{\"2026-03-29 02:30:00.123456\",NULL}}}', '{{{03:04:05.123456}}}', '{{{03:04:05.5+02}}}',
                          '{{{\"2026-01-02 03:04:05.5+00\"}}}', '{{{\"\\\\x0102\",NULL}}}',
                          '{{{\"a,b\",\"q\\\"uote\",\"back\\\\slash\",\"NULL\",NULL,\"\"}}}', '{{{1.50,-2}}}',
                          '{{{t,f,NULL}}}', '{{{6f1d2b3a-4c5d-4e6f-8a9b-0c1d2e3f4a5b}}}', '{{{2026-01-02}}}', '{{{1.5,-2}}}')"])
    (let [tz (java.util.TimeZone/getDefault)]
      (java.util.TimeZone/setDefault (java.util.TimeZone/getTimeZone "Europe/Berlin"))
      (try
        (let [t        (->> (introspect/introspect *ds* {:include "arr3"}) :tables first s/table)
              cols     (mapv #(s/col t %) ["i1" "i2" "i3" "t3" "tm3" "ttz3" "tstz3" "b3" "tx3" "n3" "bo3" "u3" "d3" "f3"])
              query    (q/select cols (q/from t) (q/where (q/= (s/col t "id") 1)))
              norm     (fn [row] (update row :arr3/b3 (fn [x] (clojure.walk/postwalk #(if (bytes? %) (vec %) %) x))))
              expected {:arr3/i1 [1 2]
                        :arr3/i2 [[1 2] [3 4]]
                        :arr3/i3 [[[1 2] [3 4]] [[5 6] [7 nil]]]
                        :arr3/t3 [[[(LocalDateTime/of 2026 3 29 2 30 0 123456000) nil]]]
                        :arr3/tm3 [[[(LocalTime/of 3 4 5 123456000)]]]
                        :arr3/ttz3 [[[(OffsetTime/of 3 4 5 500000000 (ZoneOffset/ofHours 2))]]]
                        :arr3/tstz3 [[[(Instant/parse "2026-01-02T03:04:05.5Z")]]]
                        :arr3/b3 [[[[1 2] nil]]]
                        :arr3/tx3 [[["a,b" "q\"uote" "back\\slash" "NULL" nil ""]]]
                        :arr3/n3 [[[1.50M -2M]]]
                        :arr3/bo3 [[[true false nil]]]
                        :arr3/u3 [[[(java.util.UUID/fromString "6f1d2b3a-4c5d-4e6f-8a9b-0c1d2e3f4a5b")]]]
                        :arr3/d3 [[[(LocalDate/of 2026 1 2)]]]
                        :arr3/f3 [[[1.5 -2.0]]]}]
          (with-open [conn (jdbc/get-connection *ds*)]
            (doseq [i (range 10)]
              (let [row (norm (q/execute-one! conn query))]
                (doseq [[k v] expected]
                  (is (= v (get row k)) (str k ", read " (inc i) " on one connection")))))
            (testing "also through q/with-less execute! and as a prepared query"
              (let [p (q/prepare query)]
                (dotimes [_ 3]
                  (let [row (norm (first (q/execute! conn p)))]
                    (doseq [[k v] expected]
                      (is (= v (get row k)) (str k " prepared")))))))))
        (finally
          (java.util.TimeZone/setDefault tz)
          (jdbc/execute! *ds* ["DROP TABLE IF EXISTS arr3"]))))))

(deftest postgres-select-star-on-schema-qualified-tables
  (when *ds*
    (doseq [stmt ["DROP SCHEMA IF EXISTS audit CASCADE" "CREATE SCHEMA audit"
                  "CREATE TABLE audit.users (id INT PRIMARY KEY, email TEXT NOT NULL)"
                  "CREATE TABLE audit.logins (id INT PRIMARY KEY, user_id INT NOT NULL REFERENCES audit.users(id))"
                  "INSERT INTO audit.users VALUES (1, 'audit-ann')"
                  "INSERT INTO audit.logins VALUES (10, 1), (11, 1)"]]
      (jdbc/execute! *ds* [stmt]))
    (try
      (let [tables (s/tables (introspect/introspect *ds* {:schemas ["audit"]}))
            users  (tables "audit.users")
            logins (tables "audit.logins")]
        (is (= [{:audit.users/id 1 :audit.users/email "audit-ann"}]
               (q/execute! *ds* {:select [:*] :from [users]}))
            "SELECT * has the same keys as explicit columns")
        (is (= [{:audit.users/id 1}] (q/execute! *ds* (q/select [(s/col users "id")] (q/from users)))))
        (is (= [{:audit.users/id 2 :audit.users/email "x"}]
               (q/execute! *ds* {:insert-into users :values [{:id 2 :email "x"}] :returning [:*]}))
            "RETURNING * too")
        (testing "q/with finds its link columns under SELECT *"
          (let [rows (q/execute! *ds* {:select [:*] :from [users] :where [:= (s/col users "id") 1]
                                       :clooq/with [{:table logins :query {:order-by [(s/col logins "id")]}}]})]
            (is (= [10 11] (mapv :audit.logins/id (:audit.users/logins (first rows))))
                (pr-str (keys (first rows)))))))
      (finally (jdbc/execute! *ds* ["DROP SCHEMA IF EXISTS audit CASCADE"])))))

(deftest postgres-upsert-casts-enum-literals
  (when *ds*
    (let [users (->> (introspect/introspect *ds* {:include "users"}) :tables first s/table)
          c     #(s/col users %)
          up    (fn [status]
                  (q/execute! *ds* (q/insert-into users {(c "email") "upsert@x.io" (c "status") "active"}
                                                  (q/on-conflict (c "email"))
                                                  {:do-update-set {(c "status") status}}
                                                  (q/returning (c "status")))))]
      (try
        (is (= [{:users/status "active"}] (up "blocked")) "first insert")
        (is (= [{:users/status "blocked"}] (up "blocked")) "DO UPDATE SET with an enum literal")
        (is (= [{:users/status "active"}]
               (q/execute! *ds* (q/insert-into users {(c "email") "upsert@x.io" (c "status") "blocked"}
                                               (q/on-conflict (c "email"))
                                               (q/do-update-set {(c "status") "active"})
                                               (q/returning (c "status")))))
            "through the helper, which wraps the map in a vector")
        (let [upsert (fn [age]
                       (q/insert-into users {(c "email") "upsert@x.io" (c "age") age}
                                      (q/on-conflict (c "email"))
                                      (q/do-update-set (c "age") {:where (q/= (c "status") "active")})
                                      (q/returning (c "age"))))]
          (is (= [{:users/age 41}] (q/execute! *ds* (upsert 41))) "columns, then a WHERE with a lifted enum value")
          (is (= [{:users/age 42}] (q/execute! *ds* (upsert 42))) "the cached shape")
          (is (= [{:users/age 43}] (q/execute! *ds* (q/prepare (upsert 43))))))
        (finally (jdbc/execute! *ds* ["DELETE FROM users WHERE email = 'upsert@x.io'"]))))))

(deftest postgres-set-operations-and-distinct-on
  (when *ds*
    (jdbc/execute! *ds* ["DROP TABLE IF EXISTS so"])
    (jdbc/execute! *ds* ["CREATE TABLE so (id INT PRIMARY KEY, at TIMESTAMPTZ NOT NULL, j JSONB)"])
    (jdbc/execute! *ds* ["INSERT INTO so VALUES (1, '2026-01-01T00:00:00Z', '{\"a\": 1}'), (2, '2026-01-02T00:00:00Z', NULL)"])
    (try
      (let [t  (->> (introspect/introspect *ds* {:include "so"}) :tables first s/table)
            c  #(s/col t %)
            s1 (q/select [(c "id") (c "at") (c "j")] (q/from t) (q/where (q/= (c "id") 1)))]
        (testing "UNION rows are decoded like the branches (BUG-12)"
          (is (= [{:so/id 1 :so/at (Instant/parse "2026-01-01T00:00:00Z") :so/j {:a 1}}]
                 (q/execute! *ds* {:union [s1 s1]}))))
        (testing "DISTINCT ON rows are decoded and keyed with :keys"
          (is (= [{:id 1 :at (Instant/parse "2026-01-01T00:00:00Z") :j {:a 1}}
                  {:id 2 :at (Instant/parse "2026-01-02T00:00:00Z") :j nil}]
                 (q/execute! *ds* (q/query {:select-distinct-on [[(c "id")] (c "id") (c "at") (c "j")]}
                                           (q/from t) (q/order-by (c "id")))
                             {:keys :unqualified})))))
      (finally (jdbc/execute! *ds* ["DROP TABLE IF EXISTS so"])))))

(deftest postgres-bytea-array-writes
  (when *ds*
    (jdbc/execute! *ds* ["DROP TABLE IF EXISTS bytea_arrays"])
    (jdbc/execute! *ds* ["CREATE TABLE bytea_arrays (id INT PRIMARY KEY, ba BYTEA[])"])
    (try
      (let [t   (->> (introspect/introspect *ds* {:include "bytea_arrays"}) :tables first s/table)
            col #(s/col t %)
            hex #(:h (jdbc/execute-one! *ds* ["SELECT array_to_string(ARRAY(SELECT encode(x, 'hex') FROM unnest(ba) x), ',', 'NULL') AS h FROM bytea_arrays WHERE id = ?" %]))
            value [(byte-array [1 2 3]) nil (byte-array [0 -1])]]
        (q/execute-one! *ds* (q/prepare (q/insert-into t {(col "id") 1 (col "ba") (q/param :v)}))
                        {:params {:v value}})
        (q/execute! *ds* (q/insert-into t {(col "id") 2 (col "ba") value}))
        (is (= "010203,NULL,00ff" (hex 1)) "through a named parameter")
        (is (= "010203,NULL,00ff" (hex 2)) "as a literal"))
      (finally (jdbc/execute! *ds* ["DROP TABLE IF EXISTS bytea_arrays"])))))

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
              (is (some #(nil? (:billing.invoices/amount %)) rows))))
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
                                #(mapv (juxt :billing.invoices/amount :billing.invoices/state :billing.invoices/history) (:users/invoices %)))
                          rows)))
              (is (every? #(instance? LocalDate (:billing.invoices/issued_on %)) (mapcat :users/invoices rows)))))
          (testing "belongs-to from a schema-qualified table back to public"
            (is (= #{"rel1@x.io"}
                   (set (map (comp :users/email :billing.invoices/user)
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

(deftest postgres-long-lists-and-cached-values
  (when *ds*
    (let [users (->> (introspect/introspect *ds* {:include "users"}) :tables first s/table)
          id    (s/col users "id")]
      (testing "an IN list over the driver's parameter limit once padded still runs (padding stops at 1024 values)"
        (is (= [] (q/execute! *ds* (q/select [id] (q/from users) (q/where (q/in id (range -33000 -1))))))))
      (testing "array and DO UPDATE SET values are lifted: none of them is kept in the cache"
        (q/clear-caches!)
        (let [secret (str "s3cret-" (random-uuid))]
          (try
            (q/execute! *ds* (q/insert-into users {(s/col users "email") "cache@x.io" (s/col users "tags") [secret]}
                                            (q/on-conflict (s/col users "email"))
                                            {:do-update-set {(s/col users "status") "blocked"
                                                             (s/col users "tags") [(str secret "-2")]}}))
            (is (= [{:users/id (:users/id (q/execute-one! *ds* (q/select [id] (q/from users) (q/where (q/= (s/col users "email") "cache@x.io")))))}]
                   (q/execute! *ds* (q/select [id] (q/from users) (q/where (q/= (s/col users "tags") [secret]))))))
            (is (not-any? #(re-find (re-pattern secret) (pr-str %))
                          (let [cache @#'clooq.core/prepared-cache] (concat (keys cache) (vals cache)))))
            (finally (jdbc/execute! *ds* ["DELETE FROM users WHERE email = 'cache@x.io'"]))))))))

(deftest postgres-array-literals-with-expressions-stay-sql
  (when *ds*
    (let [users (->> (introspect/introspect *ds* {:include "users"}) :tables first s/table)
          c     #(s/col users %)
          qm    {:select [(c "email")] :from [users] :where [:= (c "tags") ["x" (c "email")]]}]
      (try
        (jdbc/execute! *ds* ["INSERT INTO users (email, tags) VALUES ('arr@x.io', '{x,arr@x.io}')"])
        (is (= [{:users/email "arr@x.io"}] (q/execute! *ds* qm))
            "an array holding a column is ARRAY[?, users.email], not a lifted value")
        (is (= (q/execute! *ds* (q/prepare qm)) (q/execute! *ds* qm)))
        (finally (jdbc/execute! *ds* ["DELETE FROM users WHERE email = 'arr@x.io'"]))))))

(deftest postgres-filtered-codegen-keeps-other-table-types
  (when *ds*
    (doseq [stmt ["DROP SCHEMA IF EXISTS cgt CASCADE" "CREATE SCHEMA cgt"
                  "CREATE TABLE cgt.base (id INT PRIMARY KEY)"
                  "CREATE TABLE cgt.parted (id INT, at DATE NOT NULL) PARTITION BY RANGE (at)"
                  "CREATE VIEW cgt.v AS SELECT id FROM cgt.base"
                  "CREATE MATERIALIZED VIEW cgt.mv AS SELECT id FROM cgt.base"]]
      (jdbc/execute! *ds* [stmt]))
    (try
      (let [dir   (tmp-dir)
            snap  (str (io/file dir "schema.edn"))
            base  {:datasource *ds* :ns-prefix 'cgt.db :out-dir (str dir) :snapshot snap :schemas ["cgt"]}
            names #(set (map (juxt :name :type) (:tables (s/read-snapshot snap))))
            all   ["TABLE" "PARTITIONED TABLE" "VIEW" "MATERIALIZED VIEW"]]
        (with-out-str (codegen/generate! (assoc base :table-types all)))
        (is (= #{["base" :table] ["parted" :table] ["v" :view] ["mv" :materialized-view]} (names)))
        (testing "runs for one table type keep the tables of the other types"
          (doseq [types [["MATERIALIZED VIEW"] ["FOREIGN TABLE"] ["TABLE"] ["VIEW"]]]
            (with-out-str (codegen/generate! (assoc base :table-types types)))
            (is (= 4 (count (names))) (pr-str types))))
        (testing "a run with the default types doesn't drop the materialized view it can't see"
          (with-out-str (codegen/generate! base))
          (is (contains? (names) ["mv" :materialized-view])))
        (testing "a dropped materialized view goes when its type is read"
          (jdbc/execute! *ds* ["DROP MATERIALIZED VIEW cgt.mv"])
          (with-out-str (codegen/generate! (assoc base :table-types ["MATERIALIZED VIEW"])))
          (is (= #{["base" :table] ["parted" :table] ["v" :view]} (names)))))
      (finally (jdbc/execute! *ds* ["DROP SCHEMA IF EXISTS cgt CASCADE"])))))
