(ns clooq.types-test
  (:require [clojure.test :refer [deftest is are testing]]
            [next.jdbc :as jdbc]
            [clooq.core :as q]
            [clooq.types :as ct])
  (:import (java.time Instant LocalDate LocalDateTime LocalTime)))

(deftest column-kinds
  (are [type-name kind] (= kind (ct/column-kind type-name))
    "timestamptz" :timestamptz
    "TIMESTAMP WITH TIME ZONE" :timestamptz
    "timestamp" :timestamp
    "TIMESTAMP" :timestamp
    "date" :date
    "DATE" :date
    "time" :time
    "timetz" :timetz
    "TIME WITH TIME ZONE" :timetz
    "jsonb" :json
    "json" :json
    "JSON" :json
    "float4" :real
    "REAL" :real
    "_int4" :array
    "_mood" :array
    "\"billing\".\"_state\"" :array
    "INTEGER ARRAY" :array
    "citext" :string
    "int4" nil
    "varchar" nil
    "numeric" nil
    "mood" nil
    "\"billing\".\"state\"" nil
    nil nil))

(deftest element-conversion
  (let [inst (Instant/parse "2026-01-02T03:04:05.123456Z")
        ts   (java.sql.Timestamp/from inst)]
    (is (= inst (ct/convert-element ts true)) "timestamptz elements become Instants")
    (is (= (.toLocalDateTime ts) (ct/convert-element ts false)) "timestamp elements become LocalDateTimes"))
  (is (= (LocalDate/of 2026 1 2) (ct/convert-element (java.sql.Date/valueOf "2026-01-02") false)))
  (is (= (LocalTime/of 3 4 5) (ct/convert-element (java.sql.Time/valueOf "03:04:05") false)))
  (is (= 0.1 (ct/convert-element (float 0.1) false)) "float4 is widened without binary noise")
  (is (instance? Double (ct/convert-element (float 0.1) false)))
  (is (= [[1 2] [3 4]] (ct/convert-element (to-array [(to-array [1 2]) (to-array [3 4])]) false))
      "multi-dimensional arrays become nested vectors")
  (is (nil? (ct/convert-element nil true)))
  (is (= "x" (ct/convert-element "x" false)))
  (is (= 42 (ct/convert-element 42 false))))

(deftest json-codec
  (testing "clojure.data.json is detected on the test classpath, keys are keywordized"
    (is (= {:a 1 :b [1 "x"] :c {:d nil}} (ct/read-json "{\"a\":1,\"b\":[1,\"x\"],\"c\":{\"d\":null}}")))
    (is (= {:a [1 2]} (ct/read-json (ct/write-json {:a [1 2]}))))
    (is (nil? (ct/read-json nil))))
  (testing "a custom codec can be installed"
    (let [old (ct/json-codec)]
      (try
        (ct/set-json-codec! {:read (fn [s] [:parsed s]) :write (fn [v] (str "W" v))})
        (is (= [:parsed "x"] (ct/read-json "x")))
        (is (= "W1" (ct/write-json 1)))
        (finally (ct/set-json-codec! old))))
    (is (thrown? clojure.lang.ExceptionInfo (ct/set-json-codec! {:read identity})))))

(deftest json-param-value-semantics
  (is (= (q/->JsonParam {:a 1}) (q/->JsonParam {:a 1})))
  (is (not= (q/->JsonParam {:a 1}) (q/->JsonParam {:a 2})))
  (is (= (hash (q/->JsonParam [1])) (hash (q/->JsonParam [1]))))
  (is (= "#clooq/json {:a 1}" (pr-str (q/->JsonParam {:a 1})))))

(deftest h2-reading
  (let [ds (jdbc/get-datasource {:jdbcUrl "jdbc:h2:mem:types;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"})]
    (with-open [conn (jdbc/get-connection ds)]
      (jdbc/execute! conn ["CREATE TABLE t (tsz TIMESTAMP WITH TIME ZONE, ts TIMESTAMP, d DATE,
                                            tm TIME, r REAL, ia INTEGER ARRAY)"])
      (jdbc/execute! conn ["INSERT INTO t VALUES (TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05+00',
                            TIMESTAMP '2026-01-02 03:04:05', DATE '2026-01-02', TIME '03:04:05',
                            0.5, ARRAY[1, 2])"])
      (is (= {:t/tsz (Instant/parse "2026-01-02T03:04:05Z")
              :t/ts  (LocalDateTime/of 2026 1 2 3 4 5)
              :t/d   (LocalDate/of 2026 1 2)
              :t/tm  (LocalTime/of 3 4 5)
              :t/r   0.5
              :t/ia  [1 2]}
             (jdbc/execute-one! conn ["SELECT * FROM t"] {:builder-fn ct/as-maps})))
      (is (= {:tsz (Instant/parse "2026-01-02T03:04:05Z")}
             (jdbc/execute-one! conn ["SELECT tsz FROM t"] {:builder-fn ct/as-unqualified-maps})))
      (testing "with-types wrapper"
        (is (= {:t/d (LocalDate/of 2026 1 2)}
               (jdbc/execute-one! (ct/with-types conn) ["SELECT d FROM t"])))))))
