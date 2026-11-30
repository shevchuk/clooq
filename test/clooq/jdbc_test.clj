(ns clooq.jdbc-test
  "Reading rows (clooq.jdbc), the JSON codec and decoding at the boundary."
  (:require [clojure.test :refer [deftest is are testing]]
            [malli.core :as m]
            [next.jdbc :as jdbc]
            [clooq.core :as q]
            [clooq.jdbc :as cj]
            [clooq.json :as json]
            [clooq.keys :as keys]
            [clooq.malli :as cm]
            [clooq.schema :as s])
  (:import (java.time Instant LocalDate LocalDateTime LocalTime OffsetDateTime ZoneOffset)))

(deftest column-kinds
  (are [type-name kind] (= kind (cj/column-kind type-name))
    "timestamptz" :timestamptz
    "TIMESTAMP WITH TIME ZONE" :timestamptz
    "timestamp" :timestamp
    "TIMESTAMP" :timestamp
    "date" :date
    "time" :time
    "timetz" :timetz
    "TIME WITH TIME ZONE" :timetz
    "jsonb" :string
    "JSON" :string
    "citext" :string
    "_int4" :array
    "_mood" :array
    "\"billing\".\"_state\"" :array
    "INTEGER ARRAY" :array
    "int4" nil
    "float4" nil
    "mood" nil
    "\"billing\".\"state\"" nil
    nil nil))

(deftest json-codec
  (testing "clojure.data.json is detected on the test classpath; keys are keywordized"
    (is (= {:a 1 :b [1 "x"] :c {:d nil}} (json/read-json "{\"a\":1,\"b\":[1,\"x\"],\"c\":{\"d\":null}}")))
    (is (= {:a [1 2]} (json/read-json (json/write-json {:a [1 2]}))))
    (is (nil? (json/read-json nil))))
  (testing "a custom codec can be installed"
    (let [old (json/current-codec)]
      (try
        (json/set-codec! {:read (fn [s] [:parsed s]) :write (fn [v] (str "W" v))})
        (is (= [:parsed "x"] (json/read-json "x")))
        (is (= "W1" (json/write-json 1)))
        (finally (json/set-codec! old))))
    (is (thrown? clojure.lang.ExceptionInfo (json/set-codec! {:read identity})))))

(deftest db-transformer
  (let [inst (Instant/parse "2026-01-02T03:04:05.123456Z")
        dec  #(m/decode (cm/schema %1) %2 cm/db-transformer)
        enc  #(m/encode (cm/schema %1) %2 cm/db-transformer)]
    (testing "decoding driver values into the schema's java.time types"
      (is (= inst (dec :time/instant (java.sql.Timestamp/from inst))))
      (is (= inst (dec :time/instant (OffsetDateTime/ofInstant inst ZoneOffset/UTC))))
      (is (= (LocalDateTime/of 2026 1 2 3 4 5) (dec :time/local-date-time (java.sql.Timestamp/valueOf "2026-01-02 03:04:05"))))
      (is (= (LocalDate/of 2026 1 2) (dec :time/local-date (java.sql.Date/valueOf "2026-01-02"))))
      (is (= (LocalTime/of 3 4 5) (dec :time/local-time (java.sql.Time/valueOf "03:04:05")))))
    (testing "array elements are decoded by the element schema"
      (is (= [inst nil] (dec [:vector [:maybe :time/instant]] [(java.sql.Timestamp/from inst) nil]))))
    (testing "float4 is widened without binary noise"
      (is (= 0.1 (dec :double (float 0.1))))
      (is (instance? Double (dec :double (float 0.1)))))
    (testing "json columns are parsed from text or bytes, and written as text"
      (is (= {:a 1} (dec [:any cm/json-props] "{\"a\":1}")))
      (is (= {:a 1} (dec [:any cm/json-props] (.getBytes "{\"a\":1}" "UTF-8"))))
      (is (= "{\"a\":1}" (enc [:any cm/json-props] {:a 1})))
      (is (= "\"text\"" (enc [:any cm/json-props] "text")) "a string is a JSON string value")
      (is (= {:theme "dark"} (dec [:map (assoc cm/json-props :closed false) [:theme :string]] "{\"theme\":\"dark\"}"))
          "an override schema keeps the json marker"))
    (testing "Instant is written as OffsetDateTime (UTC)"
      (is (= (OffsetDateTime/ofInstant inst ZoneOffset/UTC) (enc :time/instant inst))))
    (testing "values that are already right pass through"
      (is (= inst (dec :time/instant inst)))
      (is (= "x" (dec :string "x"))))))

(def h2-ddl
  ["CREATE TABLE t (id INT PRIMARY KEY, tsz TIMESTAMP WITH TIME ZONE, ts TIMESTAMP, d DATE,
                    tm TIME(6), r REAL, ia INTEGER ARRAY, js JSON, created_at TIMESTAMP)"
   "INSERT INTO t VALUES (1, TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05.123456+00',
                          TIMESTAMP '2026-01-02 03:04:05', DATE '2026-01-02', TIME '03:04:05.123456',
                          0.5, ARRAY[1, NULL], JSON '{\"a\":[1,2]}', NULL)"])

(def t
  (s/table {:name "t"
            :columns [{:name "id" :type :integer :db-type "INTEGER" :primary-key? true}
                      {:name "tsz" :type :timestamptz :db-type "TIMESTAMP WITH TIME ZONE" :nullable? true}
                      {:name "ts" :type :timestamp :db-type "TIMESTAMP" :nullable? true}
                      {:name "d" :type :date :db-type "DATE" :nullable? true}
                      {:name "tm" :type :time :db-type "TIME" :nullable? true}
                      {:name "r" :type :real :db-type "REAL" :nullable? true}
                      {:name "ia" :type :array :db-type "INTEGER ARRAY" :element-type :integer :nullable? true}
                      {:name "js" :type :json :db-type "JSON" :nullable? true}
                      {:name "created_at" :type :timestamp :db-type "TIMESTAMP" :nullable? true}]}))

(defn- with-h2 [f]
  (with-open [conn (jdbc/get-connection
                    (jdbc/get-datasource {:jdbcUrl (str "jdbc:h2:mem:j" (System/nanoTime)
                                                        ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")}))]
    (doseq [stmt h2-ddl] (jdbc/execute! conn [stmt]))
    (f conn)))

(deftest reading-and-decoding-on-h2
  (with-h2
    (fn [conn]
      (testing "execute! reads losslessly and decodes with the inferred schema"
        (is (= {:t/id 1
                :t/tsz (Instant/parse "2026-01-02T03:04:05.123456Z")
                :t/ts (LocalDateTime/of 2026 1 2 3 4 5)
                :t/d (LocalDate/of 2026 1 2)
                :t/tm (LocalTime/of 3 4 5 123456000)
                :t/r 0.5
                :t/ia [1 nil]
                :t/js {:a [1 2]}
                :t/created_at nil}
               (q/execute-one! conn (q/select t (q/from t)) {:validate? true}))))
      (testing ":decode? false returns the values as read"
        (is (= "{\"a\":[1,2]}" (:t/js (q/execute-one! conn (q/select [(s/col t :js)] (q/from t))
                                                       {:decode? false})))))
      (testing "key strategies apply to the rows"
        (is (= {:created-at nil} (q/execute-one! conn (q/select [(s/col t :created_at)] (q/from t))
                                                 {:keys :unqualified-kebab})))
        (is (= {:myapp.t/created_at nil}
               (q/execute-one! conn (q/select [(s/col t :created_at)] (q/from t))
                               {:keys (keys/prefixed "myapp")})))
        (is (= {:t/n 1} (q/execute-one! conn (q/select [(q/as (s/col t :id) :n)] (q/from t))))
            "keys come from the query, not the driver: an aliased column keeps its table on H2 too"))
      (testing "* selections fall back to driver metadata, through the strategy"
        (let [row (q/execute-one! conn {:select [:*] :from [:t]} {:keys :kebab})]
          (is (= 9 (count row)))
          (is (contains? row :t/created-at))
          (is (= [1 nil] (:t/ia row))))))))

(deftest builder-on-its-own
  (with-h2
    (fn [conn]
      (testing "driver metadata + strategy, one reader per column"
        (let [row (jdbc/execute-one! conn ["SELECT id, tm, ia FROM t"]
                                     {:builder-fn (cj/builder-fn keys/kebab-case nil)})]
          (is (= {:t/id 1 :t/tm (LocalTime/of 3 4 5 123456000) :t/ia [1 nil]} row))))
      (testing "positional keys win when they match the column count"
        (is (= {:x 1 :y [1 nil]}
               (jdbc/execute-one! conn ["SELECT id, ia FROM t"]
                                  {:builder-fn (cj/builder-fn keys/default [:x :y])})))
        (is (= #{:t/id :t/ia}
               (set (keys (jdbc/execute-one! conn ["SELECT id, ia FROM t"]
                                             {:builder-fn (cj/builder-fn keys/default [:only-one])}))))
            "a mismatching key vector is ignored"))
      (testing "execute! (plural) builds vectors of rows"
        (is (= [{:t/id 1}] (jdbc/execute! conn ["SELECT id FROM t"]
                                          {:builder-fn (cj/builder-fn keys/default nil)})))))))
