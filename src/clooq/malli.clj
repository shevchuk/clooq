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
  (:require [camel-snake-kebab.core :as csk]
            [clojure.string :as str]
            [malli.core :as m]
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

(def ^:private key-styles
  "Keyword transformations of a qualified key (:table/label), matching the
  next.jdbc builders: as-maps, as-unqualified-maps, as-kebab-maps,
  as-unqualified-kebab-maps (next.jdbc kebabs with camel-snake-kebab)."
  {:qualified         identity
   :unqualified       #(keyword (name %))
   :kebab             #(keyword (some-> (namespace %) csk/->kebab-case) (csk/->kebab-case (name %)))
   :unqualified-kebab #(keyword (csk/->kebab-case (name %)))})

(defn- unknown-keys-option [keys-opt what]
  (ex-info (str "Unknown :keys option " (pr-str keys-opt)
                "; use :qualified, :unqualified, :kebab, :unqualified-kebab or a function of " what)
           {:keys keys-opt}))

(defn key-fn
  "Map-key function of a column for a :keys option: :qualified,
  :unqualified, :kebab, :unqualified-kebab (as the next.jdbc builders of
  those names) or a function of the column."
  [keys-opt]
  (cond
    (fn? keys-opt) keys-opt
    (key-styles keys-opt) (comp (key-styles keys-opt) (fn [col] (keyword (:table col) (:name col))))
    :else (throw (unknown-keys-option keys-opt "the column"))))

(defn- result-key-fn
  "Like `key-fn`, for result rows: a function of the qualified key."
  [keys-opt]
  (cond
    (nil? keys-opt) identity
    (fn? keys-opt) keys-opt
    (key-styles keys-opt) (key-styles keys-opt)
    :else (throw (unknown-keys-option keys-opt "the qualified key"))))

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
    :keys      :qualified | :unqualified | :kebab | :unqualified-kebab | (fn [column] key)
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

(declare expr-info)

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

(defn- subquery-info
  "A scalar subquery: its single column, nilable, named like that column."
  [q optional]
  (let [entries (-> (expr-info q optional) :entries)]
    (if (= 1 (count entries))
      (let [[k info] (first entries)] (assoc info :nullable? true :column nil :label (name k)))
      {:form :any :nullable? true})))

(defn- sql-label
  "The column label an alias gets in SQL: HoneySQL renders :row-count as
  row_count, and that is the key next.jdbc builds from."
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

(defn- expr-info
  "{:form malli-form :nullable? bool :column Column-or-nil} for a select
  expression; for a query map {:entries [[key info] ...]}."
  [x optional]
  (cond
    (s/column? x) (column-info x optional)
    (map? x) (if (or (:select x) (:select-distinct x))
               {:entries
                (let [opt (into optional (optional-qualifiers x))]
                  (for [item (or (:select x) (:select-distinct x))
                        ;; HoneySQL selection items: column, [expr alias] or [expr];
                        ;; clooq DSL expressions are marked and mean just [expr]
                        :let [[e alias] (cond
                                          (:clooq.core/expr (meta item)) [item nil]
                                          (and (vector? item) (= 1 (count item))) [(first item) nil]
                                          (and (vector? item) (= 2 (count item))
                                               (or (keyword? (second item)) (symbol? (second item))))
                                          item
                                          :else [item nil])
                              info (if (and (map? e) (not (s/column? e)) (not (s/table? e)))
                                     (subquery-info e opt)
                                     (expr-info e opt))
                              k    (cond
                                     (and (:column info) alias) (keyword (:table (:column info)) (sql-label alias))
                                     (:column info) (keyword (:table (:column info)) (:name (:column info)))
                                     alias (keyword (sql-label alias))
                                     (and (keyword? e) (re-find #"\." (name e)))
                                     (let [[t c] (str/split (name e) #"\." 2)] (keyword t c))
                                     (keyword? e) e
                                     (:label info) (keyword (:label info))
                                     (pg-column-name e) (keyword (pg-column-name e))
                                     :else (keyword "?column?"))]]
                    [k info]))}
               {:form :any :nullable? true})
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

(defn result-row-form
  "Malli map form of one row returned by `q` (a clooq/HoneySQL SELECT):
    * a column keeps its column schema, wrapped in [:maybe] if nullable or
      on the optional side of LEFT/RIGHT/FULL JOIN;
    * COUNT -> :int; SUM/AVG/MIN/MAX -> nilable (NULL over no rows);
      COALESCE is nilable only if every argument is;
    * keys follow next.jdbc: column expressions are qualified by their real
      table (also when aliased: m.email AS manager -> :users/manager),
      other expressions use their alias, unqualified.
  Options: :keys :qualified (default) | :unqualified | :kebab |
  :unqualified-kebab (the next.jdbc builders of those names) | a function
  of the qualified key; :closed? (default true), :overrides as for `column`."
  ([q] (result-row-form q nil))
  ([q opts]
   (when-not (and (map? q) (or (:select q) (:select-distinct q)))
     (throw (ex-info "result schemas need a SELECT query map" {:clooq/error :not-a-select})))
   (let [key-of  (result-key-fn (:keys opts))
         entries (:entries (expr-info q #{}))
         ov      (overrides-index (:overrides opts))]
     (into [:map (if (get opts :closed? true) {:closed true} {})]
           (map (fn [[k {:keys [form nullable? column]}]]
                  (let [form (or (when column (get ov (column-key column))) (unwrap form))]
                    [(key-of k)
                     (if (and nullable? (not (#{:nil :any} form))) [:maybe form] form)])))
           ;; like next.jdbc, a later column with the same key wins
           (let [last-index (into {} (map-indexed (fn [i [k _]] [k i])) entries)]
             (keep-indexed (fn [i [k :as entry]] (when (= i (last-index k)) entry)) entries))))))

(defn result-row
  "Malli schema of one row returned by `q`; see `result-row-form`."
  ([q] (result-row q nil))
  ([q opts] (schema (result-row-form q opts) opts)))

(defn result
  "Malli schema of the vector of rows `q` returns."
  ([q] (result q nil))
  ([q opts] (schema [:vector (result-row-form q opts)] opts)))

(defn validate-result!
  "Validate `rows` (execute!) or a single row/nil (execute-one!, `one?`)
  against the result schema of `q`. Throws ex-info :clooq/error
  :invalid-result with humanized errors."
  [q rows {:keys [one?] :as opts}]
  (let [row-schema (result-row q opts)
        schema     (if one? (m/schema [:maybe row-schema]) (m/schema [:vector row-schema]))]
    (when-not (m/validate schema rows)
      (let [explanation (m/explain schema rows)
            humanize    (requiring-resolve 'malli.error/humanize)]
        (throw (ex-info (str "Query result doesn't match its inferred schema: "
                             (pr-str (humanize explanation))
                             " (are you reading with the clooq.types builder?)")
                        {:clooq/error :invalid-result
                         :errors (humanize explanation)
                         :schema (m/form schema)}))))
    rows))
