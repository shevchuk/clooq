(ns clooq.malli.generator
  "Test data for clooq tables that PostgreSQL actually accepts.

    (cg/generate-insert users/table)          ;; one INSERT payload
    (cg/sample-rows users/table 100)          ;; up to 100 rows, unique keys respected
    (cg/insert-generator users/table opts)    ;; test.check generator (property tests)

  Plain `malli.generator` on clooq.malli schemas works too (this namespace
  registers a generator for :clooq/decimal), but its values aren't always
  storable: years like -21364, nanosecond timestamps, arbitrary data for
  json columns, duplicate values in UNIQUE columns. The generators here
  are built from the columns instead:

    numeric(p,s)  values with at most p digits and exactly s decimals
    real          values that survive the float4 round-trip
    char(n)       exactly n characters (no blank padding on read)
    text/varchar  any characters except NUL, within the size limit
    time types    years 1900..2100, microsecond precision, whole-minute offsets
    json/jsonb    JSON-compatible data (maps with keyword keys, vectors, ...)
    bit(n)        exactly n bits as a string of 0s and 1s (varbit: up to n)
    money         decimals with 2 digits
    bytea         byte arrays
    arrays        vectors, some elements NULL
    other         nil when nullable; otherwise give an :overrides schema

  Generated (identity/serial) columns are left out unless
  :include-generated? is true. Foreign keys aren't followed yet: pin FK
  columns with :overrides, e.g. {orders/user-id [:enum 1 2 3]}.

  Requires org.clojure/test.check."
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [malli.core :as m]
            [malli.generator :as mg]
            [clooq.malli :as cm]
            [clooq.schema :as s])
  (:import (java.math BigDecimal)
           (java.time Instant LocalDate LocalDateTime LocalTime OffsetTime ZoneOffset)))

;; ---------------------------------------------------------------------------
;; Value generators

(def ^:private max-gen-digits 18)

(defn decimal-gen
  "BigDecimals that fit numeric(precision, scale) (nil = unconstrained)."
  [precision scale]
  (let [p     (min (or precision 12) max-gen-digits)
        sc    (min (or scale (if precision 0 2)) p)
        bound (dec (long (Math/pow 10 p)))]
    (gen/fmap #(BigDecimal/valueOf (long %) (int sc))
              (gen/large-integer* {:min (- bound) :max bound}))))

(defmethod mg/-schema-generator :clooq/decimal [schema _]
  (let [{:keys [precision scale]} (m/properties schema)]
    (decimal-gen precision scale)))

(defn bitstring-gen
  "Strings of 0s and 1s: exactly `size` for bit(n), up to it for bit varying."
  [fixed? size]
  (let [bit (gen/elements [\0 \1])]
    (gen/fmap str/join (if fixed?
                         (gen/vector bit (or size 1))
                         (gen/vector bit 0 (or size 8))))))

(defmethod mg/-schema-generator :clooq/bitstring [_ _]
  (bitstring-gen false nil))

(def ^:private min-epoch-second (.getEpochSecond (Instant/parse "1900-01-01T00:00:00Z")))
(def ^:private max-epoch-second (.getEpochSecond (Instant/parse "2100-01-01T00:00:00Z")))

(def instant-gen
  "Instants in 1900..2100 with microsecond precision."
  (gen/fmap (fn [[sec micros]] (Instant/ofEpochSecond sec (* 1000 micros)))
            (gen/tuple (gen/choose min-epoch-second max-epoch-second)
                       (gen/choose 0 999999))))

(def local-date-time-gen
  (gen/fmap #(LocalDateTime/ofInstant % ZoneOffset/UTC) instant-gen))

(def local-date-gen
  (gen/fmap #(LocalDate/ofEpochDay %)
            (gen/choose (.toEpochDay (LocalDate/of 1900 1 1)) (.toEpochDay (LocalDate/of 2100 1 1)))))

(def local-time-gen
  (gen/fmap #(LocalTime/ofNanoOfDay (* 1000 (long %))) (gen/choose 0 (dec (* 86400 1000000)))))

(def offset-time-gen
  (gen/fmap (fn [[t minutes]] (OffsetTime/of t (ZoneOffset/ofTotalSeconds (* 60 minutes))))
            (gen/tuple local-time-gen (gen/choose (* -14 60) (* 14 60)))))

(def text-gen-chars
  "Characters PostgreSQL text accepts: anything but NUL."
  (gen/such-that #(not= % \u0000) gen/char))

(defn string-gen
  "Strings of 0..max characters (default up to 32), no NUL."
  ([] (string-gen nil))
  ([max-len] (gen/fmap str/join (gen/vector text-gen-chars 0 (or max-len 32)))))

(defn char-gen
  "Exactly n characters, so char(n) reads back unpadded."
  [n]
  (gen/fmap str/join (gen/vector gen/char-alphanumeric n)))

(def real-gen
  "Doubles that survive the float4 round-trip unchanged."
  (gen/fmap #(Double/parseDouble (str (float %)))
            (gen/double* {:infinite? false :NaN? false :min -1e6 :max 1e6})))

(def double-gen (gen/double* {:infinite? false :NaN? false}))

(def bytes-gen (gen/fmap byte-array (gen/vector (gen/choose -128 127) 0 16)))

(def ^:private json-scalar
  (gen/one-of [(string-gen 16) gen/large-integer gen/boolean (gen/return nil)]))

(def ^:private json-key (gen/fmap keyword (gen/not-empty gen/string-alphanumeric)))

(def json-gen
  "JSON documents (top level map or vector) as Clojure data with keyword keys."
  (let [value (gen/recursive-gen
               (fn [inner] (gen/one-of [(gen/vector inner 0 4)
                                        (gen/map json-key inner {:max-elements 4})]))
               json-scalar)]
    (gen/one-of [(gen/vector value 0 4) (gen/map json-key value {:max-elements 4})])))

(def ^:private int-ranges
  {:tinyint  [-128 127]
   :smallint [-32768 32767]
   :integer  [Integer/MIN_VALUE Integer/MAX_VALUE]
   :bigint   [Long/MIN_VALUE Long/MAX_VALUE]})

(defn- type-gen
  "Generator for a non-null value of `type`, or nil if there is none."
  [type {:keys [size precision scale enum-values db-type]}]
  (case type
    (:tinyint :smallint :integer :bigint)
    (let [[lo hi] (int-ranges type)] (gen/large-integer* {:min lo :max hi}))
    :decimal     (decimal-gen precision scale)
    :real        real-gen
    :double      double-gen
    :char        (if size (char-gen size) (string-gen 1))
    (:varchar :text :clob) (string-gen size)
    ;; bit(n) takes exactly n bits; a bit(n)[] column has no length to follow
    :bitstring   (bitstring-gen (= "bit" (str/lower-case (str db-type))) size)
    ;; up to 12 digits and 2 decimals, as the money type stores them
    :money       (decimal-gen 12 2)
    :boolean     gen/boolean
    :uuid        gen/uuid
    :date        local-date-gen
    :time        local-time-gen
    :timetz      offset-time-gen
    :timestamp   local-date-time-gen
    :timestamptz instant-gen
    (:json :jsonb) json-gen
    :bytes       bytes-gen
    :enum        (when (seq enum-values) (gen/elements enum-values))
    nil))

(defn- nullable [g]
  (gen/frequency [[1 (gen/return nil)] [4 g]]))

(defn- override? [col opts]
  (some (fn [k] (if (s/column? k)
                  (= [(:schema k) (:table k) (:name k)] [(:schema col) (:table col) (:name col)])
                  (= k [(:schema col) (:table col) (:name col)])))
        (keys (:overrides opts))))

(defn column-generator
  "test.check generator for values of `col`, PostgreSQL-safe. Respects
  :overrides (generated with malli) and the column's nullability."
  ([col] (column-generator col nil))
  ([col opts]
   (if (override? col opts)
     (mg/generator (cm/column col opts))
     (let [base (if (= :array (:type col))
                  (when-let [el (when-not (= :bitstring (:element-type col))
                                  (type-gen (:element-type col) col))]
                    (gen/vector (nullable el) 0 5))
                  (type-gen (:type col) col))]
       (cond
         (and base (:nullable? col)) (nullable base)
         base base
         (:nullable? col) (gen/return nil)
         :else (throw (ex-info (str "Don't know how to generate values for " (s/describe col)
                                    " (" (:db-type col) "); pass an :overrides schema for it")
                               {:clooq/error :no-generator :column (:name col)})))))))

;; ---------------------------------------------------------------------------
;; Rows

(defn- generated-columns [table opts]
  (cond->> (cm/selected-columns table opts)
    true                             (remove :generated?)
    (not (:include-generated? opts)) (remove :auto-increment?)))

(defn insert-generator
  "test.check generator of INSERT payloads for `table`, valid against
  (clooq.malli/insert table opts). Options as clooq.malli/insert, plus:
    :optional            :random (default) | :all | :none — optional columns
    :include-generated?  also generate identity/serial columns"
  ([table] (insert-generator table nil))
  ([table opts]
   (let [k        (cm/key-fn (:keys opts))
         cols     (generated-columns table opts)
         required (filterv cm/required-on-insert? cols)
         optional (filterv (complement cm/required-on-insert?) cols)
         mode     (get opts :optional :random)
         flags    (case mode
                    :random (gen/vector gen/boolean (count optional))
                    :all    (gen/return (vec (repeat (count optional) true)))
                    :none   (gen/return (vec (repeat (count optional) false))))]
     (gen/fmap (fn [[req-vals opt-vals include?]]
                 (into (zipmap (map k required) req-vals)
                       (keep (fn [[col v inc?]] (when inc? [(k col) v])))
                       (map vector optional opt-vals include?)))
               (gen/tuple (apply gen/tuple (map #(column-generator % opts) required))
                          (apply gen/tuple (map #(column-generator % opts) optional))
                          flags)))))

;; Unique keys ----------------------------------------------------------------

(defn- fresh-value
  "A variation of `v` (for column `col`) based on attempt `i`, or nil."
  [col v i]
  (let [t (:type col)]
    (case t
      (:tinyint :smallint :integer :bigint)
      (let [[lo hi] (int-ranges t)
            up (try (Math/addExact (long v) (long i)) (catch ArithmeticException _ nil))
            dn (try (Math/subtractExact (long v) (long i)) (catch ArithmeticException _ nil))]
        (cond (and up (<= up hi)) up
              (and dn (>= dn lo)) dn))
      :decimal
      (let [v' (.add ^BigDecimal v (BigDecimal/valueOf (long i)))]
        (when (cm/decimal-fits? (:precision col) (:scale col) v') v'))
      (:varchar :char :text :clob)
      (let [suffix (str "~" i)
            size   (or (:size col) Long/MAX_VALUE)
            keep   (min (count v) (- size (count suffix)))]
        (when (>= keep 0) (str (subs v 0 keep) suffix)))
      :uuid        (random-uuid)
      :date        (.plusDays ^LocalDate v (long i))
      :timestamp   (.plusNanos ^LocalDateTime v (* 1000 (long i)))
      :timestamptz (.plusNanos ^Instant v (* 1000 (long i)))
      nil)))

(def ^:private max-attempts 100)

(defn make-unique
  "Adjust `rows` so no two of them collide on any unique key of `table`
  (rows that can't be fixed are dropped). NULLs never collide."
  [table opts rows]
  (let [k     (cm/key-fn (:keys opts))
        ;; only unique keys made of plain columns (not lower(email) etc.)
        ukeys (into [] (comp (filter (fn [names] (every? #(contains? (:columns table) %) names)))
                             (map (fn [names] (mapv #(s/col table %) names))))
                    (:unique-keys table))
        ;; what the database compares: citext ignores case
        dbval (fn [col v]
                (if (and (string? v) (= "citext" (some-> (:db-type col) str/lower-case)))
                  (str/lower-case v)
                  v))
        tuple (fn [row cols] (mapv #(dbval % (get row (k %))) cols))]
    (loop [[row & more] rows seen {} out []]
      (if (nil? row)
        out
        (let [fixed (loop [row row attempt 1]
                      (let [clash (some (fn [cols]
                                          (let [tp (tuple row cols)]
                                            (when (and (not-any? nil? tp) (contains? (seen cols #{}) tp))
                                              cols)))
                                        ukeys)]
                        (cond
                          (nil? clash) row
                          (> attempt max-attempts) nil
                          :else
                          (let [col (first clash)
                                v'  (fresh-value col (get row (k col)) attempt)]
                            (if (nil? v') nil (recur (assoc row (k col) v') (inc attempt)))))))]
          (if fixed
            (recur more
                   (reduce (fn [acc cols]
                             (let [tp (tuple fixed cols)]
                               (if (not-any? nil? tp) (update acc cols (fnil conj #{}) tp) acc)))
                           seen ukeys)
                   (conj out fixed))
            (recur more seen out)))))))

(defn rows-generator
  "Generator of a vector of up to `:num` (default 10) INSERT payloads whose
  unique keys don't collide. Options as `insert-generator`."
  ([table] (rows-generator table nil))
  ([table opts]
   (gen/fmap #(make-unique table opts %)
             (gen/vector (insert-generator table opts) (get opts :num 10)))))

;; ---------------------------------------------------------------------------
;; Convenience

(defn generate-insert
  "One INSERT payload. Options as `insert-generator`, plus :size and :seed."
  ([table] (generate-insert table nil))
  ([table {:keys [size seed] :or {size 30} :as opts}]
   (if seed
     (gen/generate (insert-generator table opts) size seed)
     (gen/generate (insert-generator table opts) size))))

(defn sample-rows
  "Up to `n` INSERT payloads with non-colliding unique keys, e.g. for
  seeding: (q/execute! ds (q/insert-into t (cg/sample-rows t 100)))."
  ([table n] (sample-rows table n nil))
  ([table n {:keys [size seed] :or {size 30} :as opts}]
   (let [g (rows-generator table (assoc opts :num n))]
     (if seed (gen/generate g size seed) (gen/generate g size)))))
