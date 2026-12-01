(ns clooq.generator-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malli.core :as m]
            [malli.generator :as mg]
            [malli.json-schema :as json-schema]
            [clooq.malli :as cm]
            [clooq.malli.generator :as cg]
            [clooq.schema :as s]
            [clooq.fixtures :refer [users]])
  (:import (java.time Instant LocalDate LocalDateTime LocalTime OffsetTime)))

(def every-type
  (s/table
   {:name "every_type"
    :columns [{:name "id" :type :bigint :primary-key? true :auto-increment? true :has-default? true}
              {:name "i2" :type :smallint}
              {:name "i4" :type :integer}
              {:name "i8" :type :bigint}
              {:name "dec" :type :decimal :precision 6 :scale 2}
              {:name "dec_free" :type :decimal}
              {:name "big_dec" :type :decimal :precision 30 :scale 4}
              {:name "r" :type :real}
              {:name "d" :type :double}
              {:name "vc" :type :varchar :size 5}
              {:name "ch" :type :char :size 3}
              {:name "txt" :type :text}
              {:name "b" :type :boolean}
              {:name "u" :type :uuid}
              {:name "dt" :type :date}
              {:name "tm" :type :time}
              {:name "tmz" :type :timetz}
              {:name "ts" :type :timestamp}
              {:name "tsz" :type :timestamptz}
              {:name "js" :type :jsonb}
              {:name "bin" :type :bytes}
              {:name "en" :type :enum :enum-values ["a" "b"]}
              {:name "arr" :type :array :element-type :integer}
              {:name "earr" :type :array :element-type :enum :enum-values ["x" "y"]}
              {:name "opt" :type :integer :nullable? true}
              {:name "geo" :type :other :nullable? true}
              {:name "dflt" :type :text :has-default? true}]
    :primary-key ["id"]}))

(def samples (gen/sample (cg/insert-generator every-type {:optional :all :keys :unqualified}) 300))

(defn- values [k] (keep k samples))

(deftest generated-rows-validate-against-insert-schema
  (let [schema (cm/insert every-type {:keys :unqualified})]
    (doseq [row samples]
      (is (m/validate schema row) (pr-str row)))))

(deftest storable-values
  (testing "numeric(6,2): at most 6 digits, exactly 2 decimals"
    (is (every? #(and (decimal? %) (= 2 (.scale ^BigDecimal %)) (<= (.precision ^BigDecimal %) 6))
                (values :dec)))
    (is (every? #(cm/decimal-fits? 30 4 %) (values :big_dec))))
  (testing "time values are within 1900..2100 and have microsecond precision"
    (is (every? #(<= 1900 (.getYear ^LocalDate %) 2100) (values :dt)))
    (is (every? #(<= 1900 (.getYear ^LocalDateTime %) 2100) (values :ts)))
    (is (every? #(zero? (mod (.getNano ^Instant %) 1000)) (values :tsz)))
    (is (every? #(zero? (mod (.getNano ^LocalTime %) 1000)) (values :tm)))
    (is (every? #(zero? (mod (.getTotalSeconds (.getOffset ^OffsetTime %)) 60)) (values :tmz)))
    (is (every? #(<= (Math/abs (.getTotalSeconds (.getOffset ^OffsetTime %))) (* 14 3600)) (values :tmz))))
  (testing "strings"
    (is (every? #(<= (count %) 5) (values :vc)))
    (is (every? #(= 3 (count %)) (values :ch)) "char(n) gets exactly n characters")
    (is (not-any? #(.contains ^String % "\u0000") (concat (values :vc) (values :txt))) "no NUL"))
  (testing "real values survive float4"
    (is (every? #(= % (Double/parseDouble (str (float %)))) (values :r))))
  (testing "doubles are finite"
    (is (not-any? #(or (Double/isNaN %) (Double/isInfinite %)) (values :d))))
  (testing "json is JSON-shaped"
    (letfn [(json? [x] (or (nil? x) (string? x) (int? x) (boolean? x)
                           (and (vector? x) (every? json? x))
                           (and (map? x) (every? simple-keyword? (keys x)) (every? json? (vals x)))))]
      (is (every? #(and (or (map? %) (vector? %)) (json? %)) (values :js)))))
  (testing "arrays: vectors with some NULL elements"
    (is (every? vector? (values :arr)))
    (is (some #(some nil? %) (values :arr)))
    (is (every? #(every? (fn [e] (contains? #{"x" "y" nil} e)) %) (values :earr))))
  (testing "bytes"
    (is (every? bytes? (values :bin))))
  (testing "nullable columns produce some NULLs"
    (is (some nil? (map :opt samples)))
    (is (every? nil? (map :geo samples)) "nullable :other without override is always NULL")))

(deftest optional-columns-and-generated-columns
  (testing ":optional :none — only required columns"
    (let [rows (gen/sample (cg/insert-generator users {:optional :none :keys :unqualified}) 20)]
      (is (every? #(= #{:email} (set (keys %))) rows))))
  (testing ":optional :all — every non-generated column"
    (let [rows (gen/sample (cg/insert-generator users {:optional :all :keys :unqualified}) 20)]
      (is (every? #(= #{:email :age :status :manager_id :created_at} (set (keys %))) rows))))
  (testing ":optional :random — a mix"
    (let [key-sets (set (map (comp set keys) (gen/sample (cg/insert-generator users {:keys :unqualified}) 100)))]
      (is (< 1 (count key-sets)))
      (is (every? :email key-sets))))
  (testing "identity columns are left out unless asked for"
    (is (not-any? :id (gen/sample (cg/insert-generator users {:optional :all :keys :unqualified}) 20)))
    (is (every? :id (gen/sample (cg/insert-generator users {:optional :all :include-generated? true :keys :unqualified}) 20))))
  (testing "key options"
    (is (every? :users/email (gen/sample (cg/insert-generator users) 10)))
    (is (every? #(= #{:email} (set (keys %)))
                (gen/sample (cg/insert-generator users {:only [:email] :optional :all :keys :unqualified}) 10)))))

(deftest overrides
  (let [t   (s/table {:name "o" :columns [{:name "user_id" :type :bigint}
                                          {:name "g" :type :other}]})
        uid (s/col t "user_id")
        geo (s/col t "g")]
    (testing "NOT NULL column without a generator asks for an override"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"pass an :overrides schema"
                            (cg/insert-generator t))))
    (let [rows (gen/sample (cg/insert-generator t {:keys :unqualified :overrides {uid [:enum 1 2 3]
                                                               geo [:= "POINT(0 0)"]}}) 50)]
      (is (every? #(contains? #{1 2 3} (:user_id %)) rows) "FK pinned to existing ids")
      (is (every? #(= "POINT(0 0)" (:g %)) rows)))))

(deftest unique-keys
  (let [t (s/table {:name "u"
                    :columns [{:name "id" :type :smallint}
                              {:name "code" :type :varchar :size 4}
                              {:name "kind" :type :enum :enum-values ["a" "b"]}
                              {:name "ext" :type :uuid :nullable? true}
                              {:name "x" :type :integer}
                              {:name "y" :type :integer}]
                    :primary-key ["id"]
                    :unique-keys [["code"] ["kind"] ["ext"] ["x" "y"]]})]
    (testing "duplicates are repaired, within the column's limits"
      (let [out (cg/make-unique t {:keys :unqualified} [{:id 1 :code "abcd" :x 1 :y 1}
                                       {:id 1 :code "abcd" :x 1 :y 1}
                                       {:id 1 :code "abcd" :x 2 :y 1}])]
        (is (= 3 (count out)) "all rows could be repaired")
        (is (= {:id 1 :code "abcd" :x 1 :y 1} (first out)) "the first row is untouched")
        (doseq [cols [[:id] [:code] [:x :y]]]
          (is (apply distinct? (map (apply juxt cols) out)) (str cols)))
        (is (every? #(<= (count (:code %)) 4) out) "varchar(4) limit respected")
        (is (every? #(re-matches #"ab~\d+" (:code %)) (rest out)) "suffix replaces the tail")))
    (testing "values that can't be varied (enums) drop the row"
      (is (= [{:id 1 :kind "a"} {:id 2 :kind "b"}]
             (cg/make-unique t {:keys :unqualified} [{:id 1 :kind "a"} {:id 2 :kind "b"} {:id 3 :kind "a"}]))))
    (testing "NULLs never collide"
      (is (= 3 (count (cg/make-unique t {:keys :unqualified} [{:id 1 :ext nil} {:id 2 :ext nil} {:id 3}])))))
    (testing "composite keys collide only on the full tuple"
      (is (= 3 (count (cg/make-unique t {:keys :unqualified} [{:id 1 :x 1 :y 1} {:id 2 :x 1 :y 2} {:id 3 :x 2 :y 1}])))))
    (testing "generated batches never collide on any unique key"
      (let [rows (cg/sample-rows t 200 {:keys :unqualified :optional :all
                                        :overrides {(s/col t "kind") [:enum "a" "b"]}})]
        (is (<= 2 (count rows) 200))
        (doseq [cols [[:id] [:code] [:kind] [:x :y]]]
          (let [tuples (map (apply juxt cols) rows)]
            (is (= (count tuples) (count (distinct tuples))) (str cols))))))))

(deftest unique-keys-of-case-insensitive-text
  (let [t (s/table {:name "accounts"
                    :columns [{:name "email" :type :text :db-type "citext"}
                              {:name "nick" :type :text :db-type "text"}]
                    :unique-keys [["email"] ["nick"]]})
        rows (cg/make-unique t {:keys :unqualified} [{:email "Ann@x.io" :nick "a"}
                                    {:email "ann@X.IO" :nick "A"}])]
    (is (= 2 (count rows)))
    (is (= 2 (count (distinct (map (comp str/lower-case :email) rows))))
        "citext values that differ only in case collide in PostgreSQL")
    (is (= ["a" "A"] (map :nick rows)) "plain text stays case-sensitive")))

(deftest unique-repair-property
  (testing "make-unique always yields rows unique on every key"
    (let [t (s/table {:name "p" :columns [{:name "a" :type :smallint} {:name "b" :type :varchar :size 3}]
                      :unique-keys [["a"] ["b"]]})
          result (tc/quick-check
                  100
                  (prop/for-all [rows (gen/vector (gen/hash-map :a (gen/choose -3 3)
                                                                :b (gen/elements ["x" "y" "zz" "abc"]))
                                                  0 30)]
                    (let [out (cg/make-unique t {:keys :unqualified} rows)]
                      (and (= (count out) (count (distinct (map :a out))))
                           (= (count out) (count (distinct (map :b out))))
                           (every? #(<= (count (:b %)) 3) out)))))]
      (is (:pass? result) (pr-str (:shrunk result))))))

(deftest determinism-and-plain-malli
  (is (= (cg/generate-insert users {:seed 42}) (cg/generate-insert users {:seed 42})))
  (is (= (cg/sample-rows users 5 {:seed 7}) (cg/sample-rows users 5 {:seed 7})))
  (testing "plain malli.generator works on clooq schemas (decimal generator registered)"
    (let [sch (cm/column (s/col every-type "dec"))]
      (is (every? #(m/validate sch %) (mg/sample sch {:size 50}))))))

(def bits-and-money
  (s/table
   {:name "bm"
    :columns [{:name "id" :type :integer :primary-key? true}
              {:name "b4" :type :bitstring :db-type "bit" :size 4}
              {:name "vb" :type :bitstring :db-type "varbit" :size 6}
              {:name "vb_free" :type :bitstring :db-type "varbit"}
              {:name "price" :type :money :db-type "money"}
              {:name "opt_price" :type :money :db-type "money" :nullable? true}]
    :primary-key ["id"]}))

(deftest bit-strings-and-money
  (let [rows (cg/sample-rows bits-and-money 100 {:keys :unqualified :seed 7})
        schema (cm/insert bits-and-money {:keys :unqualified})]
    (is (= 100 (count rows)))
    (is (every? #(m/validate schema %) rows))
    (is (every? #(re-matches #"[01]{4}" (:b4 %)) rows) "bit(n): exactly n bits")
    (is (every? #(re-matches #"[01]{0,6}" (:vb %)) rows) "varbit(n): up to n")
    (is (every? #(or (nil? (:opt_price %)) (decimal? (:opt_price %))) rows)))
  (testing "plain malli.generator works on the schema too"
    (is (seq (mg/sample (cm/insert bits-and-money {:keys :unqualified}) {:size 5 :seed 1}))))
  (testing "JSON schema patterns are strings"
    (let [js (json-schema/transform (cm/insert bits-and-money {:keys :unqualified}))]
      (is (= {:type "string" :pattern "^[01]*$"} (get-in js [:definitions "clooq.bitstring"])))
      (is (every? #(not (instance? java.util.regex.Pattern %)) (tree-seq coll? seq js))))))
