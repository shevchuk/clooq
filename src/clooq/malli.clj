(ns clooq.malli
  "Malli schemas derived from clooq tables, columns and queries, and the
  transformer that moves values across the database boundary.

    (cm/column users/email)       ;; [:string {:max 255}]
    (cm/row users/table)          ;; what SELECT returns
    (cm/insert users/table)       ;; INSERT payload (required = NOT NULL, no default)
    (cm/patch users/table)        ;; UPDATE payload (everything optional)
    (cm/result query)             ;; what a query returns, NULLs of outer joins included
    (cm/registry-for tables opts) ;; the same schemas, named, for an app registry

  Schemas are open maps by default (unknown keys pass; strip them at the
  boundary with malli's strip-extra-keys transformer). Keys follow one
  strategy (see clooq.keys), :default = :users/email.

  Value representation:
    integer types    -> :int, with the column type's range
    numeric(p,s)     -> [:clooq/decimal {:precision p :scale s}]
    real/double      -> :double
    varchar(n)/char  -> [:string {:max n}];  text -> :string
    boolean, uuid    -> :boolean, :uuid
    date / time      -> :time/local-date, :time/local-time, :time/offset-time
    timestamp        -> :time/local-date-time;  timestamptz -> :time/instant
    enum             -> [:enum label ...]
    array            -> [:vector [:maybe <element schema>]]
    json/jsonb       -> [:any {:clooq/json true}] (or an override schema)
    other            -> :any
  Nullable columns are wrapped in [:maybe ...].

  `db-transformer` decodes what JDBC returns into these values and encodes
  them for JDBC: java.sql time types -> java.time, json text -> data,
  float4 -> double, Instant -> OffsetDateTime, data -> json text."
  (:require [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [malli.experimental.time :as met]
            [malli.json-schema :as json-schema]
            [malli.registry :as mr]
            [malli.transform :as mt]
            [clooq.json :as json]
            [clooq.keys :as keys]
            [clooq.relations :as rel]
            [clooq.schema :as s])
  (:import (java.math BigDecimal RoundingMode)
           (java.time Instant OffsetDateTime ZoneOffset)
           (java.util.concurrent ConcurrentHashMap)))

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
;; Caches: compile once, run many

(def ^:private cache-limit 2048)

(defn cached
  "Memoize (f) under `k` in `cache` (a ConcurrentHashMap), dropping all
  entries when it grows past a limit (queries built at runtime can be
  unbounded)."
  [^ConcurrentHashMap cache k f]
  (or (.get cache k)
      (let [v (f)]
        (when (> (.size cache) cache-limit) (.clear cache))
        (.putIfAbsent cache k v)
        v)))

(defonce ^:private schema-cache (ConcurrentHashMap.))

;; ---------------------------------------------------------------------------
;; Column -> schema

(def ^:private int-ranges
  {:tinyint  [-128 127]
   :smallint [-32768 32767]
   :integer  [Integer/MIN_VALUE Integer/MAX_VALUE]})

(def json-props {:clooq/json true})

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
    (:json :jsonb) [:any json-props]
    :any))

(defn- column-id [col]
  [(:schema col) (:table col) (:name col)])

(defn- override-key [k]
  (cond
    (s/column? k) (column-id k)
    (vector? k) k
    :else (throw (ex-info "Override keys must be columns or [schema table column]"
                          {:clooq/error :invalid-override :key k}))))

(defn- overrides-index [overrides]
  (into {} (map (fn [[k v]] [(override-key k) v])) overrides))

(defn- with-props
  "Add properties to a malli form (keyword, [type children...] or
  [type props children...])."
  [form props]
  (cond
    (and (vector? form) (map? (second form))) (update form 1 merge props)
    (vector? form) (into [(first form) props] (rest form))
    :else [form props]))

(defn json-column? [col] (contains? #{:json :jsonb} (:type col)))

(defn column-form
  "Malli form (data) for `col`. Options: :nullable? (default: the column's),
  :overrides {column schema} (an override for a json column keeps the json
  marker, so it is still parsed/serialized at the boundary)."
  ([col] (column-form col nil))
  ([col {:keys [overrides] :as opts}]
   (let [override  (get (overrides-index overrides) (column-id col))
         base      (cond
                     (and override (json-column? col)) (with-props override json-props)
                     override override
                     (= :array (:type col))
                     ;; PostgreSQL array elements can always be NULL
                     [:vector [:maybe (base-type-form (:element-type col) col)]]
                     :else (base-type-form (:type col) col))
         nullable? (if (contains? opts :nullable?) (:nullable? opts) (:nullable? col))]
     (if nullable? [:maybe base] base))))

(defn schema
  "Compile a form with the clooq registry (plus an optional :registry)."
  ([form] (schema form nil))
  ([form opts]
   (m/schema form {:registry (if-let [extra (:registry opts)]
                               (mr/composite-registry registry extra)
                               registry)})))

(defn column
  "Malli schema for the values of `col`. See `column-form` for options."
  ([col] (column col nil))
  ([col opts] (schema (column-form col opts) opts)))

;; ---------------------------------------------------------------------------
;; The database boundary

(defn- pg-object? [x]
  (= "org.postgresql.util.PGobject" (.getName (class x))))

(defn- decode-json [x]
  (cond
    (string? x) (json/read-json x)
    (bytes? x) (json/read-json (String. ^bytes x "UTF-8"))
    (and (some? x) (pg-object? x)) (json/read-json (str x))
    :else x))

(defn- encode-json [x]
  (if (or (map? x) (sequential? x) (string? x) (number? x) (boolean? x))
    (json/write-json x)
    x))

(defn- json-compiler [f]
  {:compile (fn [schema _] (when (:clooq/json (m/properties schema)) f))})

(def db-transformer
  "Values across the JDBC boundary. Decoding: java.sql.Timestamp/Date/Time
  and OffsetDateTime -> the java.time type of the schema, json text/PGobject
  -> data, Float -> Double. Encoding: Instant -> OffsetDateTime (UTC),
  data -> json text for json columns."
  (mt/transformer
   {:name :clooq/db
    :decoders {:time/instant (fn [x] (cond
                                       (instance? java.sql.Timestamp x) (.toInstant ^java.sql.Timestamp x)
                                       (instance? OffsetDateTime x) (.toInstant ^OffsetDateTime x)
                                       (instance? java.util.Date x) (.toInstant ^java.util.Date x)
                                       :else x))
               :time/local-date-time (fn [x] (cond
                                               (instance? java.sql.Timestamp x) (.toLocalDateTime ^java.sql.Timestamp x)
                                               :else x))
               :time/local-date (fn [x] (if (instance? java.sql.Date x) (.toLocalDate ^java.sql.Date x) x))
               :time/local-time (fn [x] (if (instance? java.sql.Time x) (.toLocalTime ^java.sql.Time x) x))
               :double (fn [x] (if (instance? Float x) (Double/parseDouble (str x)) x))}
    :encoders {:time/instant (fn [x] (if (instance? Instant x) (OffsetDateTime/ofInstant x ZoneOffset/UTC) x))}
    :default-decoder (json-compiler decode-json)
    :default-encoder (json-compiler encode-json)}))

(defn column-encoder
  "Compiled fn turning an application value for `col` into what JDBC
  should bind (cached per column)."
  [col]
  (cached schema-cache [:encoder (column-id col) (:nullable? col)]
          #(m/encoder (column col) db-transformer)))

(defn column-validator
  "Compiled validator of the values `col` accepts (cached per column)."
  [col]
  (cached schema-cache [:validator (column-id col) (:nullable? col)]
          #(m/validator (column col))))

(defn column-explainer [col]
  (cached schema-cache [:explainer (column-id col) (:nullable? col)]
          #(m/explainer (column col))))

;; ---------------------------------------------------------------------------
;; Table -> map schemas

(defn key-fn
  "(fn [column] key) for a :keys strategy (see clooq.keys)."
  [keys-opt]
  (let [k (keys/strategy keys-opt)]
    (fn [col] (keys/column-key k col))))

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

(defn- map-form [table opts entry-fn]
  (let [k (key-fn (:keys opts))]
    (into [:map (if (:closed? opts) {:closed true} {})]
          (map (fn [col] (entry-fn (k col) col)))
          (selected-columns table opts))))

(defn row-form
  "Map form for a full table row as SELECT returns it: every column present,
  nullable columns [:maybe ...]."
  ([table] (row-form table nil))
  ([table opts]
   (map-form table opts (fn [k col] [k (column-form col opts)]))))

(defn insert-form
  "Map form for an INSERT payload. Required: NOT NULL columns without a
  default that aren't generated; everything else optional. Explicit nil is
  allowed only for nullable columns."
  ([table] (insert-form table nil))
  ([table opts]
   (map-form table opts
             (fn [k col]
               (if (required-on-insert? col)
                 [k (column-form col opts)]
                 [k {:optional true} (column-form col opts)])))))

(defn patch-form
  "Map form for an UPDATE payload: every key optional, NOT NULL columns
  can't be set to nil."
  ([table] (patch-form table nil))
  ([table opts]
   (map-form table opts (fn [k col] [k {:optional true} (column-form col opts)]))))

(defn row
  "Malli schema of a table row (see `row-form`). Options:
    :keys      key strategy (clooq.keys): :default, :unqualified, :kebab, ...
    :closed?   closed map (default false: maps are open)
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

(defn registry-for
  "Named schema forms for `tables` (Tables, or a map whose values are
  Tables), to merge into an application registry:

    (mr/composite-registry cm/registry (cm/registry-for tables {:prefix \"myapp.db\"}))
    ;; :myapp.db.users/row  :myapp.db.users/insert  :myapp.db.users/patch
    ;; :myapp.db.users/email (one per column)

  Options: :prefix (default \"db\"), plus the options of `row`."
  [tables {:keys [prefix] :or {prefix "db"} :as opts}]
  (into {}
        (mapcat (fn [table]
                  (let [nspace (str prefix "." (when (:schema table) (str (keys/kebab (:schema table)) "."))
                                    (keys/kebab (:name table)))]
                    (concat
                     [[(keyword nspace "row") (row-form table opts)]
                      [(keyword nspace "insert") (insert-form table opts)]
                      [(keyword nspace "patch") (patch-form table opts)]]
                     (for [col (s/columns table)]
                       [(keyword nspace (keys/kebab (:name col))) (column-form col opts)])))))
        (if (map? tables) (vals tables) tables)))

;; ---------------------------------------------------------------------------
;; Query results

(def ^:private join-order
  "HoneySQL renders join clauses in this fixed order."
  [:join :inner-join :left-join :right-join :outer-join :full-join :cross-join])

(defn- ref-qualifiers [r]
  (cond
    (s/table? r) [(s/qualifier r)]
    (keyword? r) [(name r)]
    (and (vector? r) (seq r))
    (let [[t a] r]
      (if (or (keyword? a) (symbol? a) (string? a)) [(name a)] (ref-qualifiers t)))
    :else nil))

(defn- as-refs [v]
  (cond (nil? v) nil
        (s/table? v) [v]
        (sequential? v) v
        :else [v]))

(defn optional-qualifiers
  "Qualifiers (tables/aliases) whose columns may be NULL in the result
  because they're on the optional side of an outer join."
  [q]
  (:optional
   (reduce (fn [{:keys [seen] :as acc} clause]
             (let [tables (case clause
                            :cross-join (as-refs (get q clause))
                            (take-nth 2 (get q clause)))
                   quals  (set (mapcat ref-qualifiers tables))]
               (-> (case clause
                     :left-join  (update acc :optional into quals)
                     :right-join (update acc :optional into seen)
                     (:outer-join :full-join) (update acc :optional into (concat seen quals))
                     acc)
                   (update :seen into quals))))
           {:seen (set (mapcat ref-qualifiers (as-refs (:from q)))) :optional #{}}
           (filter #(contains? q %) join-order))))

(declare expr-info select-columns)

(defn- column-info [col optional]
  (let [nullable? (or (:nullable? col) (contains? optional (s/qualifier col)))]
    {:form      (column-form col {:nullable? false})
     :nullable? nullable?
     :column    col}))

(defn- unwrap [form] (if (and (vector? form) (= :maybe (first form))) (second form) form))

(defn- numeric-result-form
  "Result type of SUM/AVG over `info` (PostgreSQL rules)."
  [op info]
  (let [t (some-> info :column :type)]
    (case [op t]
      ([:sum :smallint] [:sum :integer] [:sum :tinyint]) :int
      ([:sum :bigint] [:sum :decimal]
       [:avg :smallint] [:avg :integer] [:avg :tinyint] [:avg :bigint] [:avg :decimal]) :clooq/decimal
      ([:sum :real] [:sum :double] [:avg :real] [:avg :double]) :double
      :any)))

(defn- sql-label
  "The column label an alias gets in SQL: HoneySQL renders :row-count as
  row_count, and that is the name the database reports."
  [alias]
  (str/replace (name alias) "-" "_"))

(def ^:private keyword-operators
  "HoneySQL expression heads that are not function calls."
  #{:and :or :not :like :ilike :not-like :not-ilike :in :not-in :between :not-between
    :is :is-not :raw :lift :inline :param :distinct :similar-to :not-similar-to
    :regexp :at-time-zone :escape :filter :within-group :over :nest :dot :entity :alias})

(defn- pg-column-name
  "The name PostgreSQL gives an unaliased expression column: a function call
  (also COUNT, COALESCE, EXISTS, CASE, ARRAY) is named after the function, a
  cast of a column after the column; nil for ?column?."
  [e]
  (when (and (vector? e) (keyword? (first e)))
    (let [op (first e)]
      (cond
        (= :cast op) (when (s/column? (second e)) (:name (second e)))
        (keyword-operators op) nil
        (re-matches #"[A-Za-z_][A-Za-z0-9_-]*" (name op)) (str/lower-case (sql-label op))))))

(defn- subquery-info
  "A scalar subquery: its single column, nilable, named like that column."
  [q optional]
  (let [cols (select-columns q optional)]
    (if (= 1 (count cols))
      (let [{:keys [label] :as c} (first cols)]
        (assoc (:info c) :nullable? true :column nil :label label))
      {:form :any :nullable? true})))

(defn selection-item
  "[expr alias-or-nil] of a HoneySQL selection item: a bare column/keyword,
  [expr] or [expr alias]."
  [item]
  (cond
    (and (vector? item) (= :clooq/as (first item))) [(nth item 1) (nth item 2)]
    (and (vector? item) (= 1 (count item))) [(first item) nil]
    (and (vector? item) (= 2 (count item))
         (or (keyword? (second item)) (symbol? (second item))))
    item
    :else [item nil]))

(defn- selection-of [q]
  (or (:select q) (:select-distinct q) (:returning q)))

(defn- select-columns
  "Result columns of a query at the database level, in order:
  [{:table real-table-or-nil :label db-label :info {...}} ...]."
  [q optional]
  (let [opt (into optional (optional-qualifiers q))]
    (vec
     (for [item (selection-of q)
           :let [[e alias] (selection-item item)
                 info (if (and (map? e) (not (s/column? e)) (not (s/table? e)))
                        (subquery-info e opt)
                        (expr-info e opt))
                 col  (:column info)
                 [t l] (cond
                         (and col alias) [(:table col) (sql-label alias)]
                         col [(:table col) (:name col)]
                         alias [nil (sql-label alias)]
                         (and (keyword? e) (re-find #"\." (name e)))
                         (str/split (name e) #"\." 2)
                         (keyword? e) [nil (name e)]
                         (:label info) [nil (:label info)]
                         (pg-column-name e) [nil (pg-column-name e)]
                         :else [nil "?column?"])]]
       {:table t :label l :info info :star? (and (keyword? e) (str/ends-with? (name e) "*"))}))))

(defn- expr-info
  "{:form malli-form :nullable? bool :column Column-or-nil} of an expression."
  [x optional]
  (cond
    (s/column? x) (column-info x optional)
    (map? x) {:form :any :nullable? true}
    (vector? x)
    (let [[op a & more] x]
      (case op
        :count {:form :int :nullable? false}
        (:sum :avg) {:form (numeric-result-form op (when (s/column? a) (expr-info a optional)))
                     :nullable? true}
        (:min :max) (let [i (expr-info a optional)] (assoc i :nullable? true :column nil))
        :coalesce (let [infos (map #(expr-info % optional) (cons a more))]
                    {:form (or (some #(when (not= :any (:form %)) (:form %)) infos) :any)
                     :nullable? (every? :nullable? infos)})
        :exists {:form :boolean :nullable? false}
        (:= :<> :!= :< :> :<= :>= :and :or :not :like :ilike :in :not-in :between :is :is-not)
        {:form :boolean :nullable? true}
        {:form :any :nullable? true}))
    (string? x) {:form :string :nullable? false}
    (boolean? x) {:form :boolean :nullable? false}
    (int? x) {:form :int :nullable? false}
    (number? x) {:form :clooq/decimal :nullable? false}
    (nil? x) {:form :nil :nullable? false}
    :else {:form :any :nullable? true}))

(defn returns-rows?
  "Does `q` return rows clooq can describe (SELECT or RETURNING)?"
  [q]
  (and (map? q) (some? (selection-of q))))

(defn- with-returning-scope
  "RETURNING sees the INSERT/UPDATE/DELETE target like a FROM."
  [q]
  (if (and (:returning q) (not (:from q)))
    (assoc q :from (as-refs (or (:insert-into q) (:update q) (:delete-from q))))
    q))

(defn result-columns
  "The columns `q` returns, in order, with their keys under the :keys
  strategy: [{:key :users/email :table \"users\" :label \"email\" :form ..}].
  Rules:
    * a column keeps its column schema, nilable if the column is nullable or
      on the optional side of LEFT/RIGHT/FULL JOIN;
    * COUNT -> :int; SUM/AVG/MIN/MAX nilable (NULL over no rows); COALESCE
      nilable only if every argument is; EXISTS -> :boolean;
    * a column (also aliased: m.email AS manager) belongs to its real table,
      a computed expression to no table; its label is its alias (dashes as
      underscores, as rendered), else the name PostgreSQL gives it.
  Options: :keys, :overrides."
  ([q] (result-columns q nil))
  ([q opts]
   (when-not (returns-rows? q)
     (throw (ex-info "result schemas need a SELECT or RETURNING query map"
                     {:clooq/error :not-a-select})))
   (let [k  (keys/strategy (:keys opts))
         ov (overrides-index (:overrides opts))]
     (mapv (fn [{:keys [table label info star?]}]
             (let [{:keys [form nullable? column]} info
                   form (or (when column
                              (when-let [o (get ov (column-id column))]
                                (if (json-column? column) (with-props o json-props) o)))
                            (unwrap form))]
               {:key   (k table label)
                :table table
                :label label
                :star? star?
                :form  (if (and nullable? (not (#{:nil :any} form))) [:maybe form] form)}))
           (select-columns (with-returning-scope q) #{})))))

(declare result-row-form)

(defn- relation-entries
  "Entries for q/with relations: has-many -> [:vector row], belongs-to ->
  [:maybe row], the related row inferred from its own query (recursively)."
  [q opts]
  (let [parent (rel/parent-table q)
        k      (keys/strategy (:keys opts))]
    (for [spec (:clooq/with q)
          :let [{:keys [relation problem]} (rel/resolve-relation parent spec)]]
      (if problem
        (throw (ex-info (:message problem) problem))
        (let [child-form (result-row-form (rel/child-query relation) opts)]
          [(rel/result-key parent relation k)
           (if (= :many (:kind relation)) [:vector child-form] [:maybe child-form])])))))

(defn result-row-form
  "Malli map form of one row returned by `q` (see `result-columns`), with
  the rows of its q/with relations nested. When two columns get the same
  key the later one wins, as in the row.
  Options: :keys, :overrides, :closed? (default false)."
  ([q] (result-row-form q nil))
  ([q opts]
   (let [cols       (remove :star? (result-columns q opts))
         last-index (into {} (map-indexed (fn [i c] [(:key c) i])) cols)]
     (-> [:map (if (:closed? opts) {:closed true} {})]
         (into (keep-indexed (fn [i {:keys [key form]}] (when (= i (last-index key)) [key form])))
               cols)
         (into (relation-entries q opts))))))

(defn result-row
  "Malli schema of one row returned by `q`; see `result-row-form`."
  ([q] (result-row q nil))
  ([q opts] (schema (result-row-form q opts) opts)))

(defn result
  "Malli schema of the vector of rows `q` returns."
  ([q] (result q nil))
  ([q opts] (schema [:vector (result-row-form q opts)] opts)))

(defn row-decoder
  "Compiled decoder of one result row of `q` (db -> application values)."
  [q opts]
  (cached schema-cache [:row-decoder q (:keys opts) (:overrides opts)]
          #(m/decoder (result-row q opts) db-transformer)))

(defn row-explainer
  "Compiled explainer of one result row of `q`."
  [q opts]
  (cached schema-cache [:row-explainer q (:keys opts) (:overrides opts) (:closed? opts)]
          #(m/explainer (result-row q opts))))

(defn explain-result
  "Problems of `rows` (a vector, or one row/nil with `one?`) against the
  result schema of `q`, as data: nil when valid, else
  {:clooq/error :invalid-result :errors humanized :rows [index ...]}."
  [q rows {:keys [one?] :as opts}]
  (let [explain (row-explainer q opts)
        rows'   (if one? (if (nil? rows) [] [rows]) rows)
        bad     (keep-indexed (fn [i row] (when-let [e (explain row)] [i e])) rows')]
    (when (seq bad)
      {:clooq/error :invalid-result
       :message     (str "Query result doesn't match its inferred schema: "
                         (pr-str (me/humanize (second (first bad)))))
       :errors      (me/humanize (second (first bad)))
       :rows        (mapv first bad)})))

(defn validate-result!
  "Throw ex-info (:clooq/error :invalid-result) if `rows` don't match the
  result schema of `q`; else return them."
  [q rows opts]
  (when-let [problem (explain-result q rows opts)]
    (throw (ex-info (:message problem) problem)))
  rows)
