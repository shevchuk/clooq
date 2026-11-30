(ns clooq.malli
  "Malli schemas derived from clooq tables and columns.

    (cm/column users/email)  ;; [:string {:max 255}]
    (cm/row users/table)     ;; what SELECT returns (qualified keys)
    (cm/insert users/table)  ;; INSERT payload (required = NOT NULL, no default)
    (cm/patch users/table)   ;; UPDATE payload (everything optional)

  Requires metosin/malli on the classpath (not a dependency of clooq.core).
  Schemas are returned as malli Schema instances bound to `registry`, which
  adds the java.time schemas (:time/instant, :time/local-date, ...) and
  :clooq/decimal. For generators require `clooq.malli.generator`.

  Value representation (what the schemas accept):
    integer types    -> :int, with the column type's range
    numeric(p,s)     -> [:clooq/decimal {:precision p :scale s}]
    real/double      -> :double
    varchar(n)/char  -> [:string {:max n}];  text -> :string
    boolean, uuid    -> :boolean, :uuid
    date / time      -> :time/local-date, :time/local-time, :time/offset-time
    timestamp        -> :time/local-date-time;  timestamptz -> :time/instant
    enum             -> [:enum label ...]
    array            -> [:vector [:maybe <element schema>]]
    json/jsonb, other -> :any (override per column with :overrides)
  Nullable columns are wrapped in [:maybe ...]."
  (:require [malli.core :as m]
            [malli.experimental.time :as met]
            [malli.json-schema :as json-schema]
            [malli.registry :as mr]
            [clooq.schema :as s])
  (:import (java.math BigDecimal RoundingMode)))

;; ---------------------------------------------------------------------------
;; :clooq/decimal

(defn decimal-fits?
  "Does number `x` fit numeric(precision, scale)? PostgreSQL rounds extra
  fractional digits, but rejects values with too many integer digits.
  nil precision = unconstrained."
  [precision scale x]
  (and (number? x)
       (not (ratio? x))
       (not (and (or (double? x) (float? x))
                 (or (Double/isNaN (double x)) (Double/isInfinite (double x)))))
       (or (nil? precision)
           (let [bd (.setScale (bigdec x) (int (or scale 0)) RoundingMode/HALF_UP)]
             (<= (.precision ^BigDecimal bd) (long precision))))))

(defn- decimal-message [{:keys [precision scale]}]
  (if precision
    (str "should be a number fitting numeric(" precision "," (or scale 0) "): at most "
         (- precision (or scale 0)) " integer digits")
    "should be a number"))

(def decimal-schema
  (m/-simple-schema
   {:type :clooq/decimal
    :compile (fn [{:keys [precision scale] :as props} _ _]
               {:pred (partial decimal-fits? precision scale)
                :type-properties {:error/message (decimal-message props)}})}))

(defmethod json-schema/accept :clooq/decimal [_ schema _ _]
  (let [{:keys [precision scale]} (m/properties schema)]
    (cond-> {:type "number"}
      precision (assoc :maximum (- (Math/pow 10 (- precision (or scale 0)))
                                   (Math/pow 10 (- (or scale 0))))
                       :minimum (- (- (Math/pow 10 (- precision (or scale 0)))
                                      (Math/pow 10 (- (or scale 0))))))
      scale (assoc :multipleOf (Math/pow 10 (- scale))))))

(def registry
  "Registry clooq schemas are created with: malli defaults + java.time
  schemas + :clooq/decimal."
  (mr/composite-registry
   (m/default-schemas)
   (met/schemas)
   {:clooq/decimal decimal-schema}))

;; ---------------------------------------------------------------------------
;; Column -> schema

(def ^:private int-ranges
  {:tinyint  [-128 127]
   :smallint [-32768 32767]
   :integer  [Integer/MIN_VALUE Integer/MAX_VALUE]})

(defn- base-type-form
  "Malli form for a value of normalized `type` (no nullability)."
  [type {:keys [size precision scale enum-values]}]
  (case type
    (:tinyint :smallint :integer) (let [[lo hi] (int-ranges type)] [:int {:min lo :max hi}])
    :bigint      :int
    :decimal     (if precision
                   [:clooq/decimal {:precision precision :scale (or scale 0)}]
                   :clooq/decimal)
    (:real :double) :double
    (:varchar :char) (if size [:string {:max size}] :string)
    (:text :clob) :string
    :boolean     :boolean
    :uuid        :uuid
    :date        :time/local-date
    :time        :time/local-time
    :timetz      :time/offset-time
    :timestamp   :time/local-date-time
    :timestamptz :time/instant
    :bytes       'bytes?
    :enum        (if (seq enum-values) (into [:enum] enum-values) :string)
    :any))

(defn- column-key [col]
  [(:schema col) (:table col) (:name col)])

(defn- override-key [k]
  (cond
    (s/column? k) (column-key k)
    (vector? k) k
    :else (throw (ex-info "Override keys must be columns or [schema table column]" {:key k}))))

(defn- overrides-index [overrides]
  (into {} (map (fn [[k v]] [(override-key k) v])) overrides))

(defn column-form
  "Malli form (data) for `col`. Options: :nullable? (default: the column's),
  :overrides {column schema}."
  ([col] (column-form col nil))
  ([col {:keys [overrides] :as opts}]
   (let [override  (get (overrides-index overrides) (column-key col))
         base      (or override
                       (if (= :array (:type col))
                         ;; PostgreSQL array elements can always be NULL
                         [:vector [:maybe (base-type-form (:element-type col) col)]]
                         (base-type-form (:type col) col)))
         nullable? (if (contains? opts :nullable?) (:nullable? opts) (:nullable? col))]
     (if nullable? [:maybe base] base))))

(defn- schema [form opts]
  (m/schema form {:registry (if-let [extra (:registry opts)]
                              (mr/composite-registry registry extra)
                              registry)}))

(defn column
  "Malli schema for the values of `col`. See `column-form` for options."
  ([col] (column col nil))
  ([col opts] (schema (column-form col opts) opts)))

;; ---------------------------------------------------------------------------
;; Table -> map schemas

(defn key-fn
  "Map-key function for a :keys option (:qualified, :unqualified or a fn)."
  [keys-opt]
  (cond
    (fn? keys-opt) keys-opt
    (= :qualified keys-opt) (fn [col] (keyword (:table col) (:name col)))
    (= :unqualified keys-opt) (fn [col] (keyword (:name col)))
    :else (throw (ex-info (str "Unknown :keys option " (pr-str keys-opt)
                               "; use :qualified, :unqualified or a function of the column")
                          {:keys keys-opt}))))

(defn- col-name [x]
  (if (s/column? x) (:name x) (name x)))

(defn selected-columns
  "Columns of `table` after the :only / :exclude options."
  [table {:keys [only exclude]}]
  (let [only    (some->> only (map col-name) set)
        exclude (into #{} (map col-name) exclude)]
    (doseq [n (concat only exclude)]
      (s/col table n)) ; throws on unknown column names
    (filter (fn [c] (and (or (nil? only) (only (:name c)))
                         (not (exclude (:name c)))))
            (s/columns table))))

(defn required-on-insert?
  "NOT NULL without default and not generated: must be given on INSERT."
  [col]
  (not (or (:nullable? col) (:has-default? col) (:auto-increment? col))))

(defn- map-form [table opts default-keys default-closed? entry-fn]
  (let [k       (key-fn (get opts :keys default-keys))
        closed? (get opts :closed? default-closed?)]
    (into [:map (if closed? {:closed true} {})]
          (map (fn [col] (entry-fn (k col) col)))
          (selected-columns table opts))))

(defn row-form
  "Map form for a full table row as SELECT returns it: every column present,
  nullable columns [:maybe ...]. Default keys :qualified (:users/email, as
  next.jdbc returns them), not closed."
  ([table] (row-form table nil))
  ([table opts]
   (map-form table opts :qualified false
             (fn [k col] [k (column-form col opts)]))))

(defn insert-form
  "Map form for an INSERT payload. Required: NOT NULL columns without a
  default that aren't generated; everything else optional. Explicit nil is
  allowed only for nullable columns. Default keys :unqualified, closed."
  ([table] (insert-form table nil))
  ([table opts]
   (map-form table opts :unqualified true
             (fn [k col]
               (if (required-on-insert? col)
                 [k (column-form col opts)]
                 [k {:optional true} (column-form col opts)])))))

(defn patch-form
  "Map form for an UPDATE payload: every key optional, NOT NULL columns
  can't be set to nil. Default keys :unqualified, closed."
  ([table] (patch-form table nil))
  ([table opts]
   (map-form table opts :unqualified true
             (fn [k col] [k {:optional true} (column-form col opts)]))))

(defn row
  "Malli schema of a table row (see `row-form`). Options:
    :keys      :qualified | :unqualified | (fn [column] key)
    :closed?   closed map
    :only      columns (or names) to include
    :exclude   columns (or names) to leave out
    :overrides {column malli-schema}, e.g. for jsonb columns
    :registry  extra malli registry"
  ([table] (row table nil))
  ([table opts] (schema (row-form table opts) opts)))

(defn insert
  "Malli schema of an INSERT payload (see `insert-form`); options as `row`."
  ([table] (insert table nil))
  ([table opts] (schema (insert-form table opts) opts)))

(defn patch
  "Malli schema of an UPDATE payload (see `patch-form`); options as `row`."
  ([table] (patch table nil))
  ([table opts] (schema (patch-form table opts) opts)))
