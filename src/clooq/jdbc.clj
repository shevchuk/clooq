(ns clooq.jdbc
  "Reading rows: a next.jdbc builder that decides everything once per result
  set — one lossless reader per column (by its SQL type) and the key of each
  column — so the per-row work is just reading and assoc'ing.

  Keys come from the query when clooq knows its result columns (so they
  match the inferred schema on every database), otherwise from the driver's
  metadata through the key strategy.

  Values are read without losing information (time/timetz to java.time, so
  no millisecond truncation or dropped offset; arrays to vectors; citext
  and json as text); turning them into application values is the job of
  `clooq.malli/db-transformer`."
  (:require [clojure.string :as str]
            [next.jdbc.result-set :as rs]
            [clooq.json :as json])
  (:import (java.math BigDecimal)
           (java.sql Array ResultSet ResultSetMetaData)
           (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime)))

(defn column-kind
  "Classify a driver column type name for reading, or nil for getObject."
  [type-name]
  (let [t (str/lower-case (str type-name))]
    (cond
      (#{"timestamptz" "timestamp with time zone"} t) :timestamptz
      (#{"timestamp" "timestamp without time zone"} t) :timestamp
      (= "date" t) :date
      (#{"time" "time without time zone"} t) :time
      (#{"timetz" "time with time zone"} t) :timetz
      ;; text-like types pgjdbc returns as PGobject
      (#{"json" "jsonb" "citext" "money" "varbit" "bit varying"} t) :string
      ;; bit strings as 0/1 text (the driver reads bit(1) as a boolean)
      (= "bit" t) :bit
      (or (str/starts-with? t "_") (str/includes? t ".\"_")
          (str/ends-with? t " array") (str/ends-with? t "[]")) :array
      :else nil)))

(declare reader)

(defn- element-reader
  "Reader for the elements of an array whose base type is `base`: the same
  lossless readers as for columns, bytea as bytes."
  [base]
  (if (#{"bytea" "binary" "varbinary"} (str/lower-case (str base)))
    (fn [^ResultSet rs ^long i] (.getBytes rs i))
    (reader base)))

(defn- parse-array-text
  "Nested vectors of the element strings of a PostgreSQL array literal
  ({{1,2},{3,NULL}}, elements possibly quoted); NULL becomes nil."
  [^String text]
  (let [n   (count text)
        ;; an optional dimension decoration: [0:1]={...}
        i0  (if (str/starts-with? text "[") (inc (.indexOf text "=")) 0)]
    (letfn [(token [i]
              ;; [string next-index quoted?]
              (if (= \" (.charAt text i))
                (loop [j (inc i) sb (StringBuilder.)]
                  (let [c (.charAt text j)]
                    (cond (= c \\) (recur (+ j 2) (.append sb (.charAt text (inc j))))
                          (= c \") [(str sb) (inc j) true]
                          :else (recur (inc j) (.append sb c)))))
                (let [j (loop [j i] (if (#{\, \}} (.charAt text j)) j (recur (inc j))))]
                  [(subs text i j) j false])))
            (level [i]
              ;; i is just after a {; [vector next-index]
              (loop [i i acc []]
                (let [c (.charAt text i)]
                  (cond
                    (= c \}) [acc (inc i)]
                    (= c \,) (recur (inc i) acc)
                    (= c \{) (let [[v j] (level (inc i))] (recur j (conj acc v)))
                    :else (let [[tok j quoted?] (token i)]
                            (recur j (conj acc (if (and (not quoted?) (.equalsIgnoreCase "NULL" tok)) nil tok))))))))]
      (when (< i0 n) (first (level (inc i0)))))))

(defn- offset-text
  "A PostgreSQL offset such as +02 or -05:30 in the form java.time parses."
  [^String s]
  (str/replace s #"([+-]\d\d)$" "$1:00"))

(defn- parse-element
  "A value read from array text, as the element reader of its base type would
  read it from a result set."
  [base ^String text]
  (case (str/lower-case (str base))
    ("int2" "smallint") (Short/parseShort text)
    ("int4" "integer" "int") (Integer/parseInt text)
    ("int8" "bigint" "oid") (Long/parseLong text)
    ("float4" "real") (Float/parseFloat text)
    ("float8" "double precision") (Double/parseDouble text)
    ("numeric" "decimal") (BigDecimal. text)
    ("bool" "boolean") (= "t" text)
    "uuid" (java.util.UUID/fromString text)
    "date" (LocalDate/parse text)
    ("time" "time without time zone") (LocalTime/parse text)
    ("timetz" "time with time zone") (OffsetTime/parse (offset-text text))
    ("timestamp" "timestamp without time zone") (LocalDateTime/parse (str/replace text " " "T"))
    ("timestamptz" "timestamp with time zone")
    (.toInstant (OffsetDateTime/parse (offset-text (str/replace text " " "T"))))
    "bytea" (let [hex (subs text 2)]
              (byte-array (map #(unchecked-byte (Integer/parseInt (subs hex (* 2 %) (+ 2 (* 2 %))) 16))
                               (range (quot (count hex) 2)))))
    text))

(defn- array->vector-from-text
  "Read an array from its text form. Slower than the result set, and the
  same values; used where the driver's result set can't read the array."
  [^Array a base]
  (letfn [(convert [x] (cond (nil? x) nil
                             (vector? x) (mapv convert x)
                             :else (parse-element base x)))]
    (convert (parse-array-text (.toString a)))))

(defn- array->vector
  "Elements of a SQL array, read one by one through the array's result set
  (so time keeps its microseconds, timestamp isn't shifted by the JVM time
  zone, timetz keeps its offset, bytea stays bytes); nested arrays become
  nested vectors. pgjdbc's result set can't read arrays of three or more
  dimensions once it has switched to binary transfer (after a few
  executions of a statement): those are read from the array's text."
  [^Array a]
  (try
    (let [base (.getBaseTypeName a)
          read (element-reader base)]
      (try
        (with-open [ers (.getResultSet a)]
          (loop [acc []]
            (if (.next ers)
              ;; getObject only tells nil and nested arrays from values: a value the driver
              ;; can't make an object of (money with a thousands separator) is read as its type's reader does
              (let [v (try (.getObject ers 2) (catch java.sql.SQLException _ ::unreadable))]
                (recur (conj acc (cond
                                   (nil? v) nil
                                   (instance? Array v) (array->vector v)
                                   :else (read ers 2)))))
              acc)))
        (catch RuntimeException e
          (try (array->vector-from-text a base)
               (catch Exception e2 (.addSuppressed e e2) (throw e))))))
    (finally (try (.free a) (catch Exception _ nil)))))

(defn- reader-for [kind]
  (case kind
    :timestamptz (fn [^ResultSet rs ^long i] (some-> ^OffsetDateTime (.getObject rs i OffsetDateTime) .toInstant))
    :timestamp   (fn [^ResultSet rs ^long i] (.getObject rs i LocalDateTime))
    :date        (fn [^ResultSet rs ^long i] (.getObject rs i LocalDate))
    :time        (fn [^ResultSet rs ^long i] (.getObject rs i LocalTime))
    :timetz      (fn [^ResultSet rs ^long i] (.getObject rs i OffsetTime))
    :string      (fn [^ResultSet rs ^long i] (.getString rs i))
    :json-data   (fn [^ResultSet rs ^long i] (some-> (.getString rs i) json/read-json))
    :bit         (fn [^ResultSet rs ^long i] (let [v (.getObject rs i)]
                                                   (cond (nil? v) nil
                                                         (boolean? v) (if v "1" "0")
                                                         :else (.getString rs i))))
    :array       (fn [^ResultSet rs ^long i] (some-> (.getArray rs i) array->vector))
    (fn [^ResultSet rs ^long i] (.getObject rs i))))

(defn reader
  "(fn [ResultSet index] value) for a column of SQL type `type-name`."
  [type-name]
  (reader-for (column-kind type-name)))

(defrecord RowsBuilder [^ResultSet rs readers cols]
  rs/RowBuilder
  (->row [_] (transient {}))
  (column-count [_] (count cols))
  (with-column [this row i]
    (rs/with-column-value this row (nth cols (dec i)) ((nth readers (dec i)) rs i)))
  (with-column-value [_ row col v] (assoc! row col v))
  (row! [_ row] (persistent! row))
  rs/ResultSetBuilder
  (->rs [_] (transient []))
  (with-row [_ acc row] (conj! acc row))
  (rs! [_ acc] (persistent! acc)))

(defn- json-type? [type-name]
  (contains? #{"json" "jsonb"} (str/lower-case (str type-name))))

(def ^:private pg-metadata-class
  (try (Class/forName "org.postgresql.PGResultSetMetaData") (catch Throwable _ nil)))

(def ^:private pg-base-schema-name
  (when pg-metadata-class
    (try (.getMethod ^Class pg-metadata-class "getBaseSchemaName" (into-array Class [Integer/TYPE]))
         (catch Throwable _ nil))))

(defn- source-table
  "The table name a result column comes from as clooq keys name it: \"users\",
  or \"audit.users\" for a table outside the default schema (public). Only
  the PostgreSQL driver reports the schema."
  [^ResultSetMetaData md i]
  (when-let [t (not-empty (.getTableName md (int i)))]
    (let [pg  (when pg-base-schema-name
                (cond
                  (.isInstance ^Class pg-metadata-class md) md
                  ;; a pool may wrap the metadata (and another driver's may not support unwrapping)
                  :else (try (when (.isWrapperFor ^java.sql.Wrapper md ^Class pg-metadata-class)
                               (.unwrap ^java.sql.Wrapper md ^Class pg-metadata-class))
                             (catch Throwable _ nil))))
          sch (when pg
                (try (not-empty (.invoke ^java.lang.reflect.Method pg-base-schema-name pg (object-array [(int i)])))
                     (catch Throwable _ nil)))]
      (if (and sch (not= "public" sch)) (str sch "." t) t))))

(defn builder-fn
  "next.jdbc :builder-fn producing maps. `key-fn` is a key strategy
  (fn [table label]) used with the driver's metadata; `result-keys` (a
  vector, one per column) wins when its length matches the result set.
  `json-keys`: keys whose inferred schema already decodes json text; any
  other json/jsonb column (jsonb_build_object(...), a subquery) is decoded
  here, so it doesn't come back as text, unless `decode-json?` is false."
  ([key-fn result-keys] (builder-fn key-fn result-keys nil))
  ([key-fn result-keys json-keys] (builder-fn key-fn result-keys json-keys true))
  ([key-fn result-keys json-keys decode-json?]
   (fn [^ResultSet rs _opts]
     (let [^ResultSetMetaData md (.getMetaData rs)
           n       (.getColumnCount md)
           known?  (and result-keys (= n (count result-keys)))
           cols    (if known?
                     result-keys
                     (mapv (fn [i] (key-fn (source-table md i) (.getColumnLabel md (int i))))
                           (range 1 (inc n))))
           readers (mapv (fn [i]
                           (let [t (.getColumnTypeName md (int i))]
                             (if (and decode-json? known? (json-type? t) (not (contains? json-keys (nth cols (dec i)))))
                               (reader-for :json-data)
                               (reader t))))
                         (range 1 (inc n)))]
       (->RowsBuilder rs readers cols)))))
