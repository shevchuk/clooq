(ns clooq.schema-test
  (:require [clojure.string]
            [clojure.test :refer [deftest is testing are]]
            [clooq.schema :as s]))

(deftest normalize-type-names
  (are [type-name expected] (= expected (s/normalize-type type-name))
    ;; PostgreSQL
    "int2" :smallint, "int4" :integer, "int8" :bigint, "serial" :integer, "bigserial" :bigint
    "numeric" :decimal, "float4" :real, "float8" :double, "money" :decimal
    "varchar" :varchar, "bpchar" :char, "text" :text, "citext" :text, "name" :text
    "bool" :boolean, "timestamp" :timestamp, "timestamptz" :timestamptz
    "date" :date, "time" :time, "timetz" :timetz, "uuid" :uuid
    "json" :json, "jsonb" :jsonb, "bytea" :bytes
    "_int4" :array, "_text" :array, "_mood" :array
    ;; H2 / standard SQL
    "CHARACTER VARYING" :varchar, "CHARACTER" :char, "CHARACTER LARGE OBJECT" :clob
    "INTEGER" :integer, "BIGINT" :bigint, "DOUBLE PRECISION" :double, "DECFLOAT" :decimal
    "BOOLEAN" :boolean, "TIMESTAMP WITH TIME ZONE" :timestamptz, "BINARY VARYING" :bytes
    "INTEGER ARRAY" :array, "timestamp without time zone" :timestamp
    ;; MySQL-ish
    "INT UNSIGNED" :integer, "datetime" :timestamp, "tinyint" :tinyint
    ;; modifiers are stripped
    "varchar(255)" :varchar, "numeric(10,2)" :decimal, "int[]" :array
    ;; case and whitespace
    "  VarChar " :varchar))

(deftest unknown-named-types-are-other
  (testing "named but unknown types (enums, domains) are not trusted to the JDBC code"
    (is (= :other (s/normalize-type "mood" java.sql.Types/VARCHAR)))
    (is (= :other (s/normalize-type "\"billing\".\"state\"" java.sql.Types/VARCHAR)))
    (is (= :other (s/normalize-type "geometry" java.sql.Types/OTHER))))
  (testing "without a type name the JDBC code decides"
    (is (= :bigint (s/normalize-type nil java.sql.Types/BIGINT)))
    (is (= :varchar (s/normalize-type "" java.sql.Types/VARCHAR)))
    (is (= :other (s/normalize-type nil java.sql.Types/STRUCT)))))

(deftest value-groups
  (are [v g] (= g (s/value-group v))
    nil :null, "x" :text, true :boolean, false :boolean
    1 :numeric, 1.5 :numeric, 1M :numeric, 1N :numeric, (int 1) :numeric
    (random-uuid) :uuid
    (java.time.LocalDate/now) :date
    (java.time.LocalTime/now) :time
    (java.time.Instant/now) :timestamp
    (java.time.LocalDateTime/now) :timestamp
    (java.time.OffsetDateTime/now) :timestamp
    (java.util.Date.) :timestamp
    (java.sql.Timestamp. 0) :timestamp
    (java.sql.Date. 0) :date
    (java.sql.Time. 0) :time
    (byte-array 1) :bytes
    :keyword nil, {:a 1} nil, [1 2] nil))

(deftest compatibility
  (is (s/compatible? :numeric :numeric))
  (is (s/compatible? nil :text))
  (is (s/compatible? :text nil))
  (is (s/compatible? :date :timestamp))
  (is (s/compatible? :timestamp :date))
  (is (s/compatible? :enum :text))
  (is (s/compatible? :text :enum))
  (is (not (s/compatible? :numeric :text)))
  (is (not (s/compatible? :uuid :text)))
  (is (not (s/compatible? :boolean :numeric)))
  (is (not (s/compatible? :enum :numeric)))
  (is (not (s/compatible? :time :timestamp))))

(deftest type-groups
  (are [t g] (= g (s/type-group t))
    :bigint :numeric, :decimal :numeric, :varchar :text, :clob :text
    :timestamptz :timestamp, :jsonb :json, :enum :enum, :array :array, :other nil))

(def wide-table
  (s/table {:name "wide"
            :columns (for [i (range 20)] {:name (str "c" i) :type :integer})}))

(deftest column-order-is-preserved
  (testing "more than 8 columns (array-map would silently become a hash-map)"
    (is (= (map #(str "c" %) (range 20)) (map :name (s/columns wide-table))))))

(def users
  (s/table {:name "users" :schema "app"
            :columns [{:name "id" :type :bigint :db-type "int8" :primary-key? true}
                      {:name "email" :type :varchar :db-type "varchar" :size 255}
                      {:name "price" :type :decimal :db-type "numeric" :precision 10 :scale 2}
                      {:name "mood" :type :enum :db-type "mood" :enum-values ["happy" "sad"]
                       :nullable? true}]}))

(deftest columns-and-lookup
  (let [email (s/col users "email")]
    (is (= "email" (:name email)))
    (is (= "users" (:table email)))
    (is (= "app" (:schema email)))
    (is (= 255 (:size email)))
    (is (= email (s/col users :email)) "keyword lookup")
    (is (= ["happy" "sad"] (:enum-values (s/col users "mood"))))
    (is (= {:precision 10 :scale 2} (select-keys (s/col users "price") [:precision :scale]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Table app.users has no column nope"
                        (s/col users "nope")))
  (is (= :unknown-column (:clooq/error (ex-data (try (s/col users :nope) (catch Exception e e)))))))

(deftest qualifiers-and-aliases
  (is (= "app.users" (s/qualifier users)))
  (is (= "app.users" (s/qualifier (s/col users :id))))
  (let [u (s/aliased users :u)]
    (is (= "u" (s/qualifier u)))
    (is (= "u" (s/qualifier (s/col u :id))) "col on an aliased table is bound to the alias")
    (is (every? #(= "u" (:table-alias %)) (s/columns u)))
    (is (= "u" (s/qualifier (s/of u (s/col users :email))))))
  (is (thrown? clojure.lang.ExceptionInfo
               (s/of (s/aliased users :u)
                     (s/col (s/table {:name "other" :columns [{:name "x" :type :text}]}) :x)))))

(deftest sql-types
  (is (= "varchar(255)" (s/sql-type (s/col users :email))))
  (is (= "numeric(10,2)" (s/sql-type (s/col users :price))))
  (is (= "numeric(5,0)" (s/sql-type {:db-type "numeric" :precision 5})))
  (is (= "int8" (s/sql-type (s/col users :id)))))

(deftest plain-data
  (testing "tables and columns print as the data they are, and read back equal"
    (let [col (s/col users :email)]
      (is (clojure.string/starts-with? (pr-str col) "#clooq.schema.Column{"))
      (is (= col (read-string (pr-str col))))
      (is (= users (read-string (pr-str users))))
      (is (= (s/aliased users :u) (read-string (pr-str (s/aliased users :u))))))))

(deftest snapshots
  (let [data {:tables [{:name "users" :schema nil :columns [{:name "id" :type :bigint}]}
                       {:name "invoices" :schema "billing" :columns [{:name "id" :type :integer}]}]}
        f    (java.io.File/createTempFile "schema" ".edn")]
    (spit f (pr-str data))
    (testing "tables by qualified name"
      (is (= #{"users" "billing.invoices"} (set (keys (s/tables data)))))
      (is (= :bigint (:type (s/col ((s/tables data) "users") :id)))))
    (testing "load-snapshot reads a file path, a File or a classpath resource"
      (is (= (s/tables data) (s/load-snapshot (str f))))
      (is (= (s/tables data) (s/load-snapshot f)))
      (is (thrown? clojure.lang.ExceptionInfo (s/load-snapshot "no/such/schema.edn"))))))
