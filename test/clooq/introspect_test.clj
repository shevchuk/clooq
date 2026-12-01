(ns clooq.introspect-test
  "Unit tests for the pure parts of introspection (driver quirks are covered
  by the H2 and PostgreSQL integration tests)."
  (:require [clojure.test :refer [deftest is are testing]]
            [clooq.introspect :as i]))

(deftest parse-type-names
  (are [n expected] (= expected (i/parse-type-name n))
    "mood"                {:schema nil :name "mood" :array? false}
    "_mood"               {:schema nil :name "mood" :array? true}
    "\"billing\".\"state\""  {:schema "billing" :name "state" :array? false}
    "\"billing\".\"_state\"" {:schema "billing" :name "state" :array? true}
    "_int4"               {:schema nil :name "int4" :array? true}))

(def enums {["public" "mood"] ["happy" "sad"]
            ["billing" "state"] ["open" "paid"]})

(defn- details [m] (i/column-details m #(#'i/find-enum enums % "public")))

(deftest size-precision-scale
  (testing "bounded varchar/char get a size"
    (is (= {:size 20} (details {:type :varchar :type-name "varchar" :column-size 20})))
    (is (= {:size 3} (details {:type :char :type-name "bpchar" :column-size 3}))))
  (testing "unbounded varchar (PG reports Integer/MAX_VALUE) has no size"
    (is (nil? (details {:type :varchar :type-name "varchar" :column-size Integer/MAX_VALUE})))
    (is (nil? (details {:type :varchar :type-name "varchar" :column-size nil}))))
  (testing "text never gets a size"
    (is (nil? (details {:type :text :type-name "text" :column-size Integer/MAX_VALUE}))))
  (testing "numeric(p,s)"
    (is (= {:precision 10 :scale 2}
           (details {:type :decimal :type-name "numeric" :column-size 10 :decimal-digits 2})))
    (is (= {:precision 5 :scale 0}
           (details {:type :decimal :type-name "numeric" :column-size 5 :decimal-digits nil}))))
  (testing "unconstrained numeric (PG reports size 0) has no precision"
    (is (nil? (details {:type :decimal :type-name "numeric" :column-size 0}))))
  (testing "other types carry no details"
    (is (nil? (details {:type :integer :type-name "int4" :column-size 10 :decimal-digits 0})))
    (is (nil? (details {:type :timestamptz :type-name "timestamptz" :column-size 35})))))

(deftest enums-and-arrays
  (testing "enum in search path"
    (is (= {:type :enum :enum-values ["happy" "sad"]}
           (details {:type :other :type-name "mood"}))))
  (testing "schema-qualified enum"
    (is (= {:type :enum :enum-values ["open" "paid"]}
           (details {:type :other :type-name "\"billing\".\"state\""}))))
  (testing "unknown named type stays :other"
    (is (nil? (details {:type :other :type-name "geometry"}))))
  (testing "array element types"
    (is (= {:element-type :integer} (details {:type :array :type-name "_int4"})))
    (is (= {:element-type :text} (details {:type :array :type-name "_text"})))
    (is (= {:element-type :integer} (details {:type :array :type-name "INTEGER ARRAY"})))
    (is (= {:element-type :enum :enum-values ["happy" "sad"]}
           (details {:type :array :type-name "_mood"})))
    (is (= {:element-type :other} (details {:type :array :type-name "_geometry"})))))

;; Only a fallback now: on PostgreSQL the labels come from each column's type OID
;; (see postgres-introspection-edge-cases); this rule is used when no OIDs are available.
(deftest ambiguous-enum-names
  (let [enums {["public" "status"] ["a"] ["billing" "status"] ["b"]}
        find  #'i/find-enum]
    (is (= ["b"] (find enums "status" "billing")) "prefers the table's own schema")
    (is (= ["a"] (find enums "status" "other")) "falls back to public")
    (is (= ["b"] (find enums "\"billing\".\"status\"" "public")) "explicit schema wins")
    (is (nil? (find {} "status" "public")))))
