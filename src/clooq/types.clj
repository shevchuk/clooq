(ns clooq.types
  "Opt-in JDBC type mapping, so values coming out of the database match the
  clooq.malli schemas and values going in need no manual conversion.

  Reading (a next.jdbc builder; nothing is extended globally):
    timestamptz -> java.time.Instant      timestamp -> LocalDateTime
    date        -> LocalDate              time/timetz -> LocalTime/OffsetTime
    json/jsonb  -> Clojure data (keyword keys)
    real        -> Double                 arrays -> vectors (elements converted)
    enums       -> String (pgjdbc default)

    (q/execute! ds query {:builder-fn ct/as-maps})
    (def db (ct/with-types ds))           ; next.jdbc/with-options wrapper

  Writing: clooq.core renders json literals as CAST(? AS jsonb) with a
  `clooq.core/JsonParam` parameter; loading this namespace teaches JDBC to
  serialize it. java.time.Instant parameters are sent as OffsetDateTime (UTC).

  JSON codec: jsonista, clojure.data.json or cheshire — whichever is on the
  classpath (in that order) — or set one with `set-json-codec!`."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.prepare :as prepare]
            [next.jdbc.result-set :as rs]
            ;; loads the JsonParam class
            [clooq.core])
  (:import (clooq.core JsonParam)
           (java.sql Array PreparedStatement ResultSet ResultSetMetaData Timestamp)
           (java.time Instant LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZoneOffset)))

;; ---------------------------------------------------------------------------
;; JSON codec

(defonce ^:private codec (atom nil))

(defn set-json-codec!
  "Use {:read (fn [string] data) :write (fn [data] string)} for json/jsonb."
  [{:keys [read write] :as c}]
  (when-not (and (ifn? read) (ifn? write))
    (throw (ex-info "JSON codec needs :read and :write functions" {})))
  (reset! codec c))

(defn- try-resolve [sym]
  (try (requiring-resolve sym) (catch Exception _ nil)))

(defn- detect-codec []
  (or (when-let [read-value (try-resolve 'jsonista.core/read-value)]
        (let [mapper ((try-resolve 'jsonista.core/object-mapper) {:decode-key-fn true})
              write  (try-resolve 'jsonista.core/write-value-as-string)]
          {:read #(read-value % mapper) :write #(write %)}))
      (when-let [read-str (try-resolve 'clojure.data.json/read-str)]
        (let [write-str (try-resolve 'clojure.data.json/write-str)]
          {:read #(read-str % :key-fn keyword) :write #(write-str %)}))
      (when-let [parse (try-resolve 'cheshire.core/parse-string)]
        (let [generate (try-resolve 'cheshire.core/generate-string)]
          {:read #(parse % true) :write #(generate %)}))))

(defn json-codec []
  (or @codec
      (reset! codec
              (or (detect-codec)
                  (throw (ex-info (str "No JSON library found for json/jsonb columns: add jsonista, "
                                       "clojure.data.json or cheshire, or call clooq.types/set-json-codec!")
                                  {:clooq/error :no-json-codec}))))))

(defn read-json [s] (when s ((:read (json-codec)) s)))
(defn write-json [v] ((:write (json-codec)) v))

;; ---------------------------------------------------------------------------
;; Reading

(defn column-kind
  "Classify a driver column type name for conversion, or nil for default."
  [type-name]
  (let [t (str/lower-case (str type-name))]
    (cond
      (#{"timestamptz" "timestamp with time zone"} t) :timestamptz
      (#{"timestamp" "timestamp without time zone"} t) :timestamp
      (= "date" t) :date
      (#{"time" "time without time zone"} t) :time
      (#{"timetz" "time with time zone"} t) :timetz
      (#{"json" "jsonb"} t) :json
      (#{"float4" "real"} t) :real
      ;; extension type clooq treats as text; pgjdbc returns a PGobject for it
      (= "citext" t) :string
      (or (str/starts-with? t "_") (str/includes? t ".\"_")
          (str/ends-with? t " array") (str/ends-with? t "[]")) :array
      :else nil)))

(defn- float->double [x]
  (if (instance? Float x) (Double/parseDouble (str x)) x))

(defn convert-element
  "Convert a value from a JDBC array; `tz?` says whether timestamps carry a
  time zone (from the array's base type)."
  [x tz?]
  (cond
    (nil? x) nil
    (instance? Timestamp x) (if tz? (.toInstant ^Timestamp x) (.toLocalDateTime ^Timestamp x))
    (instance? java.sql.Date x) (.toLocalDate ^java.sql.Date x)
    (instance? java.sql.Time x) (.toLocalTime ^java.sql.Time x)
    (instance? Float x) (float->double x)
    (instance? OffsetDateTime x) (.toInstant ^OffsetDateTime x)
    (.isArray (class x)) (mapv #(convert-element % tz?) x)
    (= "org.postgresql.util.PGobject" (.getName (class x))) (read-json (str x))
    :else x))

(defn- array->vector [^Array a]
  (try
    (let [tz? (= :timestamptz (column-kind (.getBaseTypeName a)))]
      (mapv #(convert-element % tz?) (.getArray a)))
    (finally (try (.free a) (catch Exception _ nil)))))

(defn read-column
  "next.jdbc column reader (see next.jdbc.result-set/as-maps-adapter)."
  [^ResultSet rs ^ResultSetMetaData md ^Integer i]
  (case (column-kind (.getColumnTypeName md i))
    :timestamptz (some-> ^OffsetDateTime (.getObject rs i OffsetDateTime) .toInstant)
    :timestamp   (.getObject rs i LocalDateTime)
    :date        (.getObject rs i LocalDate)
    :time        (.getObject rs i LocalTime)
    :timetz      (.getObject rs i OffsetTime)
    :json        (read-json (.getString rs i))
    :real        (float->double (.getObject rs i))
    :string      (.getString rs i)
    :array       (some-> (.getArray rs i) array->vector)
    (.getObject rs i)))

(def as-maps
  "Builder: qualified keys (:users/email), clooq type mapping."
  (rs/as-maps-adapter rs/as-maps read-column))

(def as-unqualified-maps
  "Builder: unqualified keys (:email), clooq type mapping."
  (rs/as-maps-adapter rs/as-unqualified-maps read-column))

(defn builder
  "Wrap any next.jdbc map builder with clooq type mapping."
  [builder-fn]
  (rs/as-maps-adapter builder-fn read-column))

(defn with-types
  "Wrap a connectable so execute!/execute-one! use clooq type mapping by
  default (next.jdbc/with-options; note that options don't survive
  next.jdbc/with-transaction — pass the builder there explicitly)."
  ([connectable] (with-types connectable {}))
  ([connectable opts]
   (jdbc/with-options connectable (merge {:builder-fn as-maps} opts))))

;; ---------------------------------------------------------------------------
;; Writing

(extend-protocol prepare/SettableParameter
  JsonParam
  (set-parameter [^JsonParam v ^PreparedStatement ps ^long i]
    (.setString ps i (write-json (.-value v))))

  Instant
  (set-parameter [^Instant v ^PreparedStatement ps ^long i]
    (.setObject ps i (OffsetDateTime/ofInstant v ZoneOffset/UTC))))
