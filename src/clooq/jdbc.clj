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
            [next.jdbc.result-set :as rs])
  (:import (java.sql Array ResultSet ResultSetMetaData)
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
      (#{"json" "jsonb" "citext"} t) :string
      (or (str/starts-with? t "_") (str/includes? t ".\"_")
          (str/ends-with? t " array") (str/ends-with? t "[]")) :array
      :else nil)))

(defn- array->vector [^Array a]
  (try
    (letfn [(conv [x] (if (and (some? x) (.isArray (class x))) (mapv conv x) x))]
      (mapv conv (.getArray a)))
    (finally (try (.free a) (catch Exception _ nil)))))

(defn reader
  "(fn [ResultSet index] value) for a column of SQL type `type-name`."
  [type-name]
  (case (column-kind type-name)
    :timestamptz (fn [^ResultSet rs ^long i] (some-> ^OffsetDateTime (.getObject rs i OffsetDateTime) .toInstant))
    :timestamp   (fn [^ResultSet rs ^long i] (.getObject rs i LocalDateTime))
    :date        (fn [^ResultSet rs ^long i] (.getObject rs i LocalDate))
    :time        (fn [^ResultSet rs ^long i] (.getObject rs i LocalTime))
    :timetz      (fn [^ResultSet rs ^long i] (.getObject rs i OffsetTime))
    :string      (fn [^ResultSet rs ^long i] (.getString rs i))
    :array       (fn [^ResultSet rs ^long i] (some-> (.getArray rs i) array->vector))
    (fn [^ResultSet rs ^long i] (.getObject rs i))))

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

(defn builder-fn
  "next.jdbc :builder-fn producing maps. `key-fn` is a key strategy
  (fn [table label]) used with the driver's metadata; `result-keys` (a
  vector, one per column) wins when its length matches the result set."
  [key-fn result-keys]
  (fn [^ResultSet rs _opts]
    (let [^ResultSetMetaData md (.getMetaData rs)
          n       (.getColumnCount md)
          readers (mapv #(reader (.getColumnTypeName md (int %))) (range 1 (inc n)))
          cols    (if (and result-keys (= n (count result-keys)))
                    result-keys
                    (mapv (fn [i] (key-fn (not-empty (.getTableName md (int i)))
                                          (.getColumnLabel md (int i))))
                          (range 1 (inc n))))]
      (->RowsBuilder rs readers cols))))
