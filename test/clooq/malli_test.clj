(ns clooq.malli-test
  (:require [clojure.test :refer [deftest is testing are]]
            [malli.core :as m]
            [malli.error :as me]
            [malli.json-schema :as json-schema]
            [malli.transform :as mt]
            [malli.experimental.time.transform :as mett]
            [clooq.malli :as cm]
            [clooq.schema :as s]
            [clooq.fixtures :refer [users tickets u-email u-age u-id t-mood t-state]]))

(def every-type
  (s/table
   {:name "every_type"
    :columns [{:name "i2" :type :smallint}
              {:name "i4" :type :integer}
              {:name "i8" :type :bigint}
              {:name "ti" :type :tinyint}
              {:name "dec" :type :decimal :precision 10 :scale 2}
              {:name "dec_free" :type :decimal}
              {:name "r" :type :real}
              {:name "d" :type :double}
              {:name "vc" :type :varchar :size 5}
              {:name "vc_free" :type :varchar}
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
              {:name "geo" :type :other}
              {:name "opt" :type :integer :nullable? true}]}))

(defn- c [n] (s/col every-type n))
(defn- form [n] (m/form (cm/column (c n))))
(defn- valid? [n v] (m/validate (cm/column (c n)) v))

(deftest column-forms
  (are [n f] (= f (form n))
    "i2"       [:int {:min -32768 :max 32767}]
    "i4"       [:int {:min Integer/MIN_VALUE :max Integer/MAX_VALUE}]
    "i8"       :int
    "ti"       [:int {:min -128 :max 127}]
    "dec"      [:clooq/decimal {:precision 10 :scale 2}]
    "dec_free" :clooq/decimal
    "r"        :double
    "d"        :double
    "vc"       [:string {:max 5}]
    "vc_free"  :string
    "ch"       [:string {:max 3}]
    "txt"      :string
    "b"        :boolean
    "u"        :uuid
    "dt"       :time/local-date
    "tm"       :time/local-time
    "tmz"      :time/offset-time
    "ts"       :time/local-date-time
    "tsz"      :time/instant
    "js"       :any
    "bin"      'bytes?
    "en"       [:enum "a" "b"]
    "arr"      [:vector [:maybe [:int {:min Integer/MIN_VALUE :max Integer/MAX_VALUE}]]]
    "earr"     [:vector [:maybe [:enum "x" "y"]]]
    "geo"      :any
    "opt"      [:maybe [:int {:min Integer/MIN_VALUE :max Integer/MAX_VALUE}]]))

(deftest column-validation
  (testing "integer ranges"
    (is (valid? "i2" 32767))
    (is (not (valid? "i2" 32768)))
    (is (not (valid? "i2" -32769)))
    (is (valid? "i4" Integer/MAX_VALUE))
    (is (not (valid? "i4" (inc (long Integer/MAX_VALUE)))))
    (is (valid? "i8" Long/MAX_VALUE))
    (is (not (valid? "i8" 1.5)))
    (is (not (valid? "i8" "1"))))
  (testing "strings"
    (is (valid? "vc" "12345"))
    (is (not (valid? "vc" "123456")))
    (is (valid? "vc_free" (apply str (repeat 10000 "x"))))
    (is (not (valid? "txt" 1))))
  (testing "enums"
    (is (valid? "en" "a"))
    (is (not (valid? "en" "c")))
    (is (not (valid? "en" :a)) "labels are strings"))
  (testing "time types"
    (is (valid? "dt" (java.time.LocalDate/now)))
    (is (not (valid? "dt" (java.time.Instant/now))))
    (is (valid? "tsz" (java.time.Instant/now)))
    (is (not (valid? "tsz" (java.util.Date.))))
    (is (valid? "ts" (java.time.LocalDateTime/now)))
    (is (valid? "tm" (java.time.LocalTime/now))))
  (testing "others"
    (is (valid? "u" (random-uuid)))
    (is (not (valid? "u" (str (random-uuid)))))
    (is (valid? "bin" (byte-array 2)))
    (is (valid? "arr" [1 2 3]))
    (is (valid? "arr" [1 nil 3]) "array elements can be NULL")
    (is (not (valid? "arr" ["1"])))
    (is (valid? "earr" ["x" "y"]))
    (is (not (valid? "earr" ["z"])))
    (is (valid? "js" {:any "thing"}))
    (is (valid? "geo" 'whatever)))
  (testing "nullability"
    (is (valid? "opt" nil))
    (is (not (valid? "i4" nil)))))

(deftest decimals
  (testing "numeric(10,2): at most 8 integer digits, extra fraction digits are rounded by PG"
    (are [v ok?] (= ok? (valid? "dec" v))
      0M true, 1M true, -1M true, 99999999.99M true, -99999999.99M true
      100000000M false, 99999999.999M false ; rounds up to 100000000.00
      0.001M true, 12.345M true, 5 true, 5.5 true
      1/3 false, ##NaN false, ##Inf false, "1" false, nil false))
  (testing "numeric(2,2): only values below 1"
    (let [sch (cm/column (s/col (s/table {:name "t" :columns [{:name "x" :type :decimal :precision 2 :scale 2}]}) "x"))]
      (is (m/validate sch 0.99M))
      (is (not (m/validate sch 1M)))))
  (testing "unconstrained numeric accepts any finite number"
    (is (valid? "dec_free" 123456789012345678901234567890M))
    (is (not (valid? "dec_free" ##NaN))))
  (testing "error message names the precision"
    (is (= ["should be a number fitting numeric(10,2): at most 8 integer digits"]
           (me/humanize (m/explain (cm/column (c "dec")) 1e9))))))

(deftest nullable-option
  (is (= [:maybe :string] (m/form (cm/column u-email {:nullable? true}))))
  (is (= [:int {:min Integer/MIN_VALUE :max Integer/MAX_VALUE}]
         (m/form (cm/column u-age {:nullable? false})))))

(deftest row-schemas
  (let [row (cm/row users)]
    (is (= [:map
            [:users/id :int]
            [:users/email :string]
            [:users/age [:maybe [:int {:min Integer/MIN_VALUE :max Integer/MAX_VALUE}]]]
            [:users/status :string]
            [:users/manager_id [:maybe :int]]
            [:users/created_at :time/instant]]
           (m/form row)))
    (is (m/validate row {:users/id 1 :users/email "a" :users/age nil :users/status "x"
                         :users/manager_id nil :users/created_at (java.time.Instant/now)}))
    (testing "every column is present in a row, even nullable ones"
      (is (not (m/validate row {:users/id 1 :users/email "a" :users/status "x"
                                :users/manager_id nil :users/created_at (java.time.Instant/now)}))))
    (testing "rows are open by default (joins add keys)"
      (is (m/validate row {:users/id 1 :users/email "a" :users/age nil :users/status "x"
                           :users/manager_id nil :users/created_at (java.time.Instant/now)
                           :orders/total 1M})))))

(deftest insert-schemas
  (let [ins (cm/insert users)]
    (is (= [:map {:closed true}
            [:id {:optional true} :int]
            [:email :string]
            [:age {:optional true} [:maybe [:int {:min Integer/MIN_VALUE :max Integer/MAX_VALUE}]]]
            [:status {:optional true} :string]
            [:manager_id {:optional true} [:maybe :int]]
            [:created_at {:optional true} :time/instant]]
           (m/form ins)))
    (is (m/validate ins {:email "a@b.c"}))
    (is (m/validate ins {:email "a@b.c" :age nil}) "nullable column accepts explicit nil")
    (is (not (m/validate ins {})) "email is required")
    (is (not (m/validate ins {:email "a@b.c" :status nil}))
        "NOT NULL with default: may be omitted, but not set to nil")
    (is (not (m/validate ins {:email "a@b.c" :nickname "x"})) "closed")
    (is (= {:email ["missing required key"]} (me/humanize (m/explain ins {}))))
    (is (= {:nickname ["disallowed key"]} (me/humanize (m/explain ins {:email "x" :nickname "y"}))))))

(deftest patch-schemas
  (let [p (cm/patch users)]
    (is (m/validate p {}))
    (is (m/validate p {:age nil}))
    (is (m/validate p {:email "x"}))
    (is (not (m/validate p {:email nil})) "NOT NULL column can't be nulled")
    (is (not (m/validate p {:email "x" :extra 1})))
    (is (every? (fn [[_ props _]] (:optional props)) (m/children p)))))

(deftest key-and-selection-options
  (is (= [:users/id :users/email] (map first (m/children (cm/row users {:only [u-id u-email]})))))
  (is (= [:id :email] (map first (m/children (cm/row users {:keys :unqualified :only ["id" "email"]})))))
  (is (= [:email] (map first (m/children (cm/insert users {:only [:email]})))))
  (is (= [:users/email :users/age]
         (map first (m/children (cm/insert users {:keys :qualified :only [u-email u-age]})))))
  (is (= ["email" "age"]
         (map first (m/children (cm/patch users {:keys (comp str :name) :only [u-email u-age]})))))
  (is (not-any? #{:id :created_at}
                (map first (m/children (cm/insert users {:exclude [u-id "created_at"]})))))
  (is (= {:closed true} (m/properties (cm/row users {:closed? true}))))
  (is (nil? (m/properties (cm/insert users {:closed? false}))))
  (is (thrown? clojure.lang.ExceptionInfo (cm/row users {:only [:nope]})) "unknown column")
  (is (thrown? clojure.lang.ExceptionInfo (cm/row users {:keys :camel}))))

(deftest overrides
  (let [profile [:map [:theme :string]]
        tbl (s/table {:name "p" :columns [{:name "id" :type :bigint}
                                          {:name "profile" :type :jsonb :nullable? true}]})
        col (s/col tbl "profile")]
    (is (= [:maybe [:map [:theme :string]]] (m/form (cm/column col {:overrides {col profile}}))))
    (is (= [:maybe [:map [:theme :string]]]
           (m/form (cm/column col {:overrides {[nil "p" "profile"] profile}}))))
    (is (m/validate (cm/insert tbl {:overrides {col profile}}) {:id 1 :profile {:theme "dark"}}))
    (is (not (m/validate (cm/insert tbl {:overrides {col profile}}) {:id 1 :profile {:theme 1}})))))

(deftest enums-from-introspection
  (is (= [:enum "happy" "sad"] (m/form (cm/column t-mood))))
  (is (= [:maybe [:enum "open" "paid"]] (m/form (cm/column t-state))))
  (is (= ["should be either \"happy\" or \"sad\""]
         (me/humanize (m/explain (cm/column t-mood) "angry")))))

(deftest json-decoding-for-api-input
  (let [tbl (s/table {:name "ev" :columns [{:name "id" :type :uuid}
                                           {:name "at" :type :timestamptz}
                                           {:name "on" :type :date}
                                           {:name "n" :type :integer}]})
        decode #(m/decode (cm/insert tbl) % (mt/transformer mett/time-transformer mt/json-transformer))
        out (decode {:id "6f1d2b3a-4c5d-4e6f-8a9b-0c1d2e3f4a5b" :at "2026-01-02T03:04:05Z" :on "2026-01-02" :n 5})]
    (is (uuid? (:id out)))
    (is (= (java.time.Instant/parse "2026-01-02T03:04:05Z") (:at out)))
    (is (= (java.time.LocalDate/of 2026 1 2) (:on out)))
    (is (m/validate (cm/insert tbl) out))))

(deftest json-schema-output
  (is (= {:type "number" :maximum 9.99 :minimum -9.99 :multipleOf 0.01}
         (json-schema/transform (cm/column (s/col (s/table {:name "t" :columns [{:name "x" :type :decimal :precision 3 :scale 2}]}) "x")))))
  (let [js (json-schema/transform (cm/insert users))]
    (is (= "object" (:type js)))
    (is (= [:email] (:required js)))
    (is (= {:type "string" :maxLength 8}
           (get-in (json-schema/transform (cm/insert tickets)) [:properties :code])))))

(deftest custom-registry
  (let [reg {::email [:re #".+@.+"]}
        tbl (s/table {:name "t" :columns [{:name "e" :type :text}]})
        sch (cm/insert tbl {:registry reg :overrides {(s/col tbl "e") ::email}})]
    (is (m/validate sch {:e "a@b"}))
    (is (not (m/validate sch {:e "nope"})))))
