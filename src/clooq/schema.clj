(ns clooq.schema
  "Database schema as first-class values.

  A `Table` carries its full column metadata; a `Column` knows which table
  (or table alias) it belongs to, its SQL type and nullability. Generated
  namespaces simply `def` these values, so a typo in a column name is an
  unresolved var — caught by the compiler and by clj-kondo."
  (:require [clojure.edn]
            [clojure.java.io]
            [clojure.string :as str]))

;; columns is a map name -> Column; column-order keeps declaration order.
(defrecord Table [name schema alias columns column-order primary-key unique-keys foreign-keys])

;; size        - max length of :varchar/:char columns (nil = unbounded)
;; precision   - total digits of :decimal columns (nil = unconstrained)
;; scale       - fractional digits of :decimal columns
;; enum-values - allowed labels of :enum columns (and of :array of enum)
;; element-type - normalized element type of :array columns
;; generated?  - computed by the database (GENERATED ALWAYS AS): can't be written
(defrecord Column [table schema table-alias name type db-type
                   nullable? primary-key? has-default? auto-increment?
                   size precision scale enum-values element-type generated?])

(defn table? [x] (instance? Table x))
(defn column? [x] (instance? Column x))

;; ---------------------------------------------------------------------------
;; Types

(def ^:private type-groups
  {:numeric   #{:smallint :integer :bigint :decimal :real :double :tinyint}
   :text      #{:varchar :char :text :clob}
   :boolean   #{:boolean}
   :timestamp #{:timestamp :timestamptz}
   :date      #{:date}
   :time      #{:time :timetz}
   :uuid      #{:uuid}
   :json      #{:json :jsonb}
   :bytes     #{:bytes}
   :array     #{:array}
   :enum      #{:enum}
   ;; read as text whose format depends on the server's locale; a string or number
   ;; literal next to it is cast to money, other columns can't be compared with it
   :money     #{:money}
   :bitstring #{:bitstring}})

(def ^:private type->group
  (into {} (for [[g ts] type-groups, t ts] [t g])))

(defn type-group
  "Logical comparison group of a normalized column type, or nil if unknown."
  [t]
  (type->group t))

(def ^:private type-name-aliases
  {"int2" :smallint "smallint" :smallint "smallserial" :smallint "tinyint" :tinyint
   "int4" :integer "int" :integer "integer" :integer "serial" :integer "mediumint" :integer
   "int8" :bigint "bigint" :bigint "bigserial" :bigint
   "numeric" :decimal "decimal" :decimal "decfloat" :decimal "money" :money
   "varbit" :bitstring "bit varying" :bitstring
   "float4" :real "real" :real
   "float8" :double "float" :double "double" :double "double precision" :double
   "varchar" :varchar "character varying" :varchar "varchar2" :varchar "nvarchar" :varchar
   "char" :char "bpchar" :char "character" :char "nchar" :char
   "text" :text "citext" :text "name" :text "string" :text
   "clob" :clob "character large object" :clob
   "bool" :boolean "boolean" :boolean "bit" :boolean
   "timestamp" :timestamp "timestamp without time zone" :timestamp "datetime" :timestamp
   "timestamptz" :timestamptz "timestamp with time zone" :timestamptz
   "date" :date
   "time" :time "time without time zone" :time
   "timetz" :timetz "time with time zone" :timetz
   "uuid" :uuid
   "json" :json "jsonb" :jsonb
   "bytea" :bytes "blob" :bytes "binary" :bytes "varbinary" :bytes
   "binary varying" :bytes "binary large object" :bytes})

(def ^:private jdbc-type->type
  {java.sql.Types/SMALLINT :smallint java.sql.Types/TINYINT :tinyint
   java.sql.Types/INTEGER :integer java.sql.Types/BIGINT :bigint
   java.sql.Types/NUMERIC :decimal java.sql.Types/DECIMAL :decimal
   java.sql.Types/REAL :real java.sql.Types/FLOAT :double java.sql.Types/DOUBLE :double
   java.sql.Types/VARCHAR :varchar java.sql.Types/NVARCHAR :varchar
   java.sql.Types/LONGVARCHAR :text java.sql.Types/LONGNVARCHAR :text
   java.sql.Types/CHAR :char java.sql.Types/NCHAR :char
   java.sql.Types/CLOB :clob java.sql.Types/NCLOB :clob
   java.sql.Types/BOOLEAN :boolean java.sql.Types/BIT :boolean
   java.sql.Types/TIMESTAMP :timestamp java.sql.Types/TIMESTAMP_WITH_TIMEZONE :timestamptz
   java.sql.Types/DATE :date
   java.sql.Types/TIME :time java.sql.Types/TIME_WITH_TIMEZONE :timetz
   java.sql.Types/BINARY :bytes java.sql.Types/VARBINARY :bytes
   java.sql.Types/LONGVARBINARY :bytes java.sql.Types/BLOB :bytes
   java.sql.Types/ARRAY :array})

(defn normalize-type
  "Map a database type name (and optional java.sql.Types code) to a
  normalized keyword such as :bigint, :varchar, :timestamptz. Unknown
  types (e.g. PostgreSQL enums, domains) become :other."
  ([type-name] (normalize-type type-name nil))
  ([type-name jdbc-type]
   (let [n (some-> type-name str/lower-case str/trim
                   (str/replace #"\(.*\)" "") (str/replace #"\s+unsigned$" "") str/trim)]
     (cond
       (str/blank? n) (get jdbc-type->type jdbc-type :other)
       (contains? type-name-aliases n) (type-name-aliases n)
       (or (str/starts-with? n "_") (str/ends-with? n "[]") (str/ends-with? n " array")) :array
       (str/starts-with? n "timestamp") (if (str/includes? n "with time zone") :timestamptz :timestamp)
       ;; A named but unknown type (PostgreSQL enum, domain, ...) is NOT
       ;; trusted to the JDBC code: pgjdbc reports enums as VARCHAR, yet
       ;; PostgreSQL rejects `enum_col = ?::varchar`.
       :else :other))))

(defn value-group
  "Logical group of a literal Clojure/Java value, :null for nil, or nil when
  the value's SQL type can't be inferred."
  [v]
  (cond
    (nil? v) :null
    (string? v) :text
    (boolean? v) :boolean
    (number? v) :numeric
    (uuid? v) :uuid
    (instance? java.sql.Date v) :date
    (instance? java.sql.Time v) :time
    (instance? java.time.LocalDate v) :date
    (instance? java.time.LocalTime v) :time
    (instance? java.time.OffsetTime v) :time
    (or (instance? java.time.Instant v)
        (instance? java.time.LocalDateTime v)
        (instance? java.time.OffsetDateTime v)
        (instance? java.time.ZonedDateTime v)
        (instance? java.util.Date v)) :timestamp
    (bytes? v) :bytes
    :else nil))

(defn compatible?
  "Can values of logical groups `a` and `b` be compared / assigned?
  Unknown (nil) groups are always compatible."
  [a b]
  (or (nil? a) (nil? b) (= a b)
      (= #{a b} #{:date :timestamp})
      ;; PostgreSQL enums and json accept string literals (clooq casts them)
      (= #{a b} #{:enum :text})
      (= #{a b} #{:json :text})
      (= #{a b} #{:bitstring :text})))

;; ---------------------------------------------------------------------------
;; Constructors

(defn- ->column [{:keys [name schema]} c]
  (map->Column
   {:table           name
    :schema          schema
    :table-alias     nil
    :name            (:name c)
    :type            (:type c)
    :db-type         (:db-type c)
    :nullable?       (boolean (:nullable? c))
    :primary-key?    (boolean (:primary-key? c))
    :has-default?    (boolean (:has-default? c))
    :auto-increment? (boolean (:auto-increment? c))
    :size            (:size c)
    :precision       (:precision c)
    :scale           (:scale c)
    :enum-values     (some-> (:enum-values c) vec)
    :element-type    (:element-type c)
    :generated?      (boolean (:generated? c))}))

(defn table
  "Build a Table from introspected table data:
  {:name \"users\" :schema nil :columns [{:name \"id\" :type :bigint ...}]
   :primary-key [\"id\"] :foreign-keys [...]}"
  [{:keys [name schema columns primary-key unique-keys foreign-keys] :as t}]
  (map->Table
   {:name         name
    :schema       schema
    :alias        nil
    :columns      (into {} (map (fn [c] [(:name c) (->column t c)])) columns)
    :column-order (mapv :name columns)
    :primary-key  (vec primary-key)
    ;; every unique column set, primary key included
    :unique-keys  (vec (distinct (cond->> (map vec unique-keys)
                                   (seq primary-key) (cons (vec primary-key)))))
    :foreign-keys (vec foreign-keys)}))

(defn qualifier
  "SQL qualifier for a table or a column's table: alias, schema.table or table."
  [x]
  (if (column? x)
    (or (:table-alias x) (if (:schema x) (str (:schema x) "." (:table x)) (:table x)))
    (or (:alias x) (if (:schema x) (str (:schema x) "." (:name x)) (:name x)))))

(defn col
  "Look up a column of `table` by name (string or keyword). Throws if the
  column doesn't exist. The column is bound to the table's alias, if any."
  [table col-name]
  (let [n (clojure.core/name col-name)
        c (or (get (:columns table) n)
              (throw (ex-info (str "Table " (qualifier table) " has no column " n)
                              {:clooq/error :unknown-column :table (:name table) :column n})))]
    (assoc c :table-alias (:alias table))))

(defn columns
  "All columns of `table`, in declaration order, bound to its alias."
  [table]
  (let [cols (:columns table)]
    (mapv #(assoc (get cols %) :table-alias (:alias table)) (:column-order table))))

(defn sql-type
  "Column type as written in SQL, e.g. varchar(255), numeric(10,2)."
  [c]
  (str (:db-type c)
       (cond (:size c) (str "(" (:size c) ")")
             (:precision c) (str "(" (:precision c) "," (or (:scale c) 0) ")"))))

(defn aliased
  "Return `table` under `alias` (e.g. for self joins)."
  [table alias]
  (assoc table :alias (clojure.core/name alias)))

(defn of
  "Re-bind `column` to an aliased table: (of u users/email)."
  [aliased-table column]
  (when-not (and (= (:name aliased-table) (:table column))
                 (= (:schema aliased-table) (:schema column)))
    (throw (ex-info (str "Column " (:table column) "." (:name column)
                         " does not belong to table " (:name aliased-table))
                    {:clooq/error :foreign-column})))
  (assoc column :table-alias (:alias aliased-table)))

(defn describe
  "Short human-readable description of a column."
  [c]
  (str (qualifier c) "." (:name c) " " (clojure.core/name (:type c))
       (when-not (:nullable? c) " NOT NULL")
       (when (:primary-key? c) " PK")))

;; ---------------------------------------------------------------------------
;; Schema snapshots: the schema as data, without generated code

(defn tables
  "{qualified-name Table} for introspected schema data ({:tables [...]}),
  e.g. {\"users\" #clooq.schema.Table{...} \"billing.invoices\" ...}."
  [schema-data]
  (into {} (map (fn [t] (let [tbl (table t)] [(qualifier tbl) tbl]))) (:tables schema-data)))

(def snapshot-format-version
  "Highest snapshot format version this clooq can read (see clooq.introspect/format-version)."
  1)

(defn read-snapshot
  "Read schema data from an EDN snapshot written by clooq.codegen: a file
  path, a java.io.File, a URL or a classpath resource name."
  [source]
  (let [url (cond
              (instance? java.net.URL source) source
              (instance? java.io.File source) (.toURL (.toURI ^java.io.File source))
              (.isFile (java.io.File. (str source))) (.toURL (.toURI (java.io.File. (str source))))
              :else (or (clojure.java.io/resource (str source))
                        (throw (ex-info (str "Schema snapshot not found: " source)
                                        {:clooq/error :snapshot-not-found :source source}))))
        data (with-open [r (java.io.PushbackReader. (clojure.java.io/reader url))]
               (clojure.edn/read r))
        v    (:format-version data 1)]
    (when (> v snapshot-format-version)
      (throw (ex-info (str "Schema snapshot " source " has format version " v
                           "; this clooq reads up to " snapshot-format-version ". Upgrade clooq.")
                      {:clooq/error :snapshot-version :version v})))
    data))

(defn load-snapshot
  "Tables of an EDN snapshot, by qualified name (see `tables`). Use it at
  runtime instead of generated namespaces:
    (def db (s/load-snapshot \"clooq/schema.edn\"))
    (s/col (db \"users\") :email)"
  [source]
  (tables (read-snapshot source)))
