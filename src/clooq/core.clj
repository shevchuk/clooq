(ns clooq.core
  "Schema-aware SQL on top of HoneySQL.

  A clooq query is a HoneySQL map in which schema values (tables and columns
  from `clooq.schema`) may appear wherever HoneySQL accepts a table or a
  column. Build it with the helpers here or write the map by hand; either
  way it goes through the same separate steps:

    validate  query -> [problem ...]          what's wrong, as data
    coerce    query -> query                  literals encoded for their columns
    render    query -> [sql & params]         HoneySQL
    prepare   query -> Prepared               all of the above, once
    execute!  Prepared/query -> rows          bind, run, decode (and validate)

  Validation covers column/value types in comparisons, `= NULL`, columns
  outside FROM/JOIN, and INSERT/UPDATE assignments (checked against the
  column's malli schema: type, NULL, length, enum labels, unknown and
  missing columns). Operator helpers check eagerly, so mistakes fail at the
  call site."
  (:refer-clojure :exclude [= not= < > <= >= and or not count min max
                            update set format group-by])
  (:require [clojure.core :as c]
            [clojure.string :as str]
            [honey.sql :as hsql]
            [malli.error :as me]
            [next.jdbc :as jdbc]
            [clooq.jdbc :as cj]
            [clooq.keys :as keys]
            [clooq.malli :as cm]
            [clooq.relations :as rel]
            [clooq.schema :as s])
  (:import (java.time Instant LocalDate LocalDateTime LocalTime OffsetTime)
           (java.time.temporal Temporal)))

;; ---------------------------------------------------------------------------
;; Problems are data

(defn- problem [kind message & {:as data}]
  (merge {:clooq/error kind :message message} data))

(defn- throw-problems [problems]
  (when-let [[p & more] (seq problems)]
    (throw (ex-info (str (:message p) (when more (str " (and " (c/count more) " more problem(s))")))
                    (assoc (dissoc p :message) :problems (vec problems))))))

;; ---------------------------------------------------------------------------
;; Rendering schema values to HoneySQL

(def ^:private bare-column-clauses
  "Clauses that name target columns, which SQL requires unqualified. Only the
  names themselves are bare: expressions inside these clauses (a DO UPDATE
  value or WHERE) keep their qualifiers, because there PostgreSQL sees both
  the target row and EXCLUDED and rejects a bare column as ambiguous."
  #{:on-conflict :columns :do-update-set :on-duplicate-key-update})

(def ^:private selection-clauses #{:select :select-distinct :returning})

(defn- column-kw [col]
  (keyword (str (s/qualifier col) "." (:name col))))

(defn- table-ref [t]
  (let [n (keyword (if (:schema t) (str (:schema t) "." (:name t)) (:name t)))]
    (if (:alias t) [n (keyword (:alias t))] n)))

(defn- fill-defaults
  "HoneySQL fills keys missing from some :values rows with NULL, which
  silently bypasses column defaults. Use DEFAULT instead."
  [rows]
  (if (c/and (sequential? rows) (every? map? rows)
             (c/< 1 (c/count (into #{} (map (comp c/set keys)) rows))))
    (let [all-keys (into [] (c/distinct) (mapcat keys rows))]
      (mapv (fn [row] (reduce (fn [r k] (if (contains? r k) r (assoc r k [:default])))
                              row all-keys))
            rows))
    rows))

(defn- as-form?
  "A `q/as` value: [:clooq/as expr alias]."
  [x]
  (c/and (vector? x) (c/= :clooq/as (first x))))

(defn- unalias
  "[:clooq/as expr alias] -> [expr alias] (HoneySQL's alias pair)."
  [x]
  (if (as-form? x) [(nth x 1) (nth x 2)] x))

(declare ->honey)

(defn- bare-names
  "A target-column clause: its column names bare, anything else (an
  expression, a WHERE, {:on-constraint ..}) rendered as usual. Map form of
  DO UPDATE SET: {col expr ...} or {:fields [cols] :where expr}."
  [v]
  (cond
    (s/column? v) (keyword (:name v))
    (map? v) (into {} (map (fn [[k x]]
                             [(if (s/column? k) (keyword (:name k)) k)
                              (if (c/= :fields k) (bare-names x) (->honey x))]))
                   v)
    (vector? v) (mapv #(if (c/or (s/column? %) (map? %)) (bare-names %) (->honey %)) v)
    (seq? v) (doall (map bare-names v))
    :else (->honey v)))

(defn ^:no-doc ->honey
  "Internal (not part of the API). Replace clooq schema values in `x` with plain HoneySQL data. Columns used
  as map keys (:set, :values rows) and the target columns of ON CONFLICT /
  DO UPDATE SET become bare names; elsewhere they are qualified with their
  table or alias."
  [x]
  (cond
    (s/column? x) (column-kw x)
    (s/table? x) (table-ref x)
    (map? x) (into {}
                   (comp
                    ;; relations are executed by clooq, not rendered
                    (remove (fn [[k]] (c/= :clooq/with k)))
                    (map (fn [[k v]]
                          (let [v  (if (c/and (contains? selection-clauses k) (sequential? v))
                                     (mapv unalias v)
                                     v)
                                v' (if (contains? bare-column-clauses k) (bare-names v) (->honey v))]
                            [(if (s/column? k) (keyword (:name k)) k)
                             (if (c/= :values k) (fill-defaults v') v')]))))
                   x)
    (vector? x) (mapv ->honey x)
    (seq? x) (doall (map ->honey x))
    :else x))

(defn- show [x]
  (cond
    (s/column? x) (str (s/qualifier x) "." (:name x))
    (s/table? x) (s/qualifier x)
    :else (pr-str (->honey x))))

;; ---------------------------------------------------------------------------
;; Types of expressions

(defn ^:no-doc expr-group
  "Internal (not part of the API). Logical type group of an expression, :null for literal nil, nil when
  unknown."
  [x]
  (cond
    (s/column? x) (s/type-group (:type x))
    (vector? x) (case (first x)
                  (:count :sum :avg) :numeric
                  (:min :max :coalesce) (expr-group (second x))
                  (:lift :inline) (s/value-group (second x))
                  (:= :<> :!= :< :> :<= :>= :and :or :not :like :ilike :not-like
                   :in :not-in :between :is :is-not :exists) :boolean
                  nil)
    (c/or (keyword? x) (symbol? x) (map? x) (s/table? x)) nil
    :else (s/value-group x)))

(defn ^:no-doc literal-seq?
  "Internal (not part of the API). A vector of values (not a HoneySQL expression like [:now] / [:raw ...])."
  [v]
  (c/and (vector? v)
         (c/or (empty? v) (c/not (c/or (keyword? (first v)) (symbol? (first v)))))))

(defn- param-form? [x] (c/and (vector? x) (c/= :param (first x))))

(defn- literal-for?
  "Is `v` a literal value for column `col` (as opposed to an expression,
  a column, a subquery or a parameter)?"
  [col v]
  ;; columns and tables are records, so they are maps too: test them first
  (c/and (c/not (s/column? v)) (c/not (s/table? v))
         (case (:type col)
           :array (literal-seq? v)
           (:json :jsonb) (c/or (map? v) (literal-seq? v)
                                (c/not (c/or (vector? v) (keyword? v) (symbol? v))))
           (c/not (c/or (vector? v) (map? v) (keyword? v) (symbol? v))))))

;; ---------------------------------------------------------------------------
;; Expression checks (comparisons: type-compatible)

(defn- describe-operand [x g]
  (str (show x) " is "
       (if (s/column? x)
         (str (name (:type x)) (when g (str " (" (name g) ")")))
         (if g (name g) "of unknown type"))))

(defn- enum-problems [col v]
  (when (c/and (s/column? col) (c/= :enum (:type col)) (string? v)
               (seq (:enum-values col))
               (c/not (some #{v} (:enum-values col))))
    [(problem :invalid-enum-value
              (str "Invalid value " (pr-str v) " for enum column " (show col)
                   "; allowed: " (str/join ", " (:enum-values col)))
              :column (show col) :value v :allowed (:enum-values col))]))

(defn- column-pair-problem
  "Two columns PostgreSQL can't compare although their groups match: an
  enum with text (or with another enum type) has no = operator."
  [form a b]
  (when (c/and (s/column? a) (s/column? b))
    (let [ea (c/= :enum (:type a))
          eb (c/= :enum (:type b))]
      (when (c/or (c/and (c/or ea eb) (c/not (c/and ea eb (c/= (:db-type a) (:db-type b)))))
                  ;; money and bit strings are cast from a literal, but have no operator with other columns
                  (c/and (c/or (#{:money :bitstring} (:type a)) (#{:money :bitstring} (:type b)))
                         (c/not= (:type a) (:type b))))
        [(problem :type-mismatch
                  (str "Type mismatch in " (show form) ": " (show a) " is " (s/sql-type a)
                       " and " (show b) " is " (s/sql-type b) "; PostgreSQL can't compare them without a cast")
                  :form (->honey form))]))))

(defn- temporal-literal-problem
  "A date/time value of a class the column can't be compared with
  (an Instant against a timestamp without time zone, ...)."
  [form col v]
  (when (c/and (s/column? col) (c/or (instance? Temporal v) (instance? java.util.Date v)))
    (let [v'  ((cm/normalizer col) v)
          ;; classes the driver can bind and PostgreSQL then compares
          ;; (the driver binds java.sql.Timestamp / Date / Time as the SQL type of
          ;; the same name, but not a plain java.util.Date)
          sql?  (c/or (instance? java.sql.Timestamp v') (instance? java.sql.Date v'))
          ok? (case (:type col)
                :timestamptz (c/or (instance? Instant v') (instance? LocalDateTime v') (instance? LocalDate v')
                                   sql?)
                (:timestamp :date) (c/or (instance? LocalDateTime v') (instance? LocalDate v')
                                         (instance? java.time.OffsetDateTime v')
                                         sql?)
                :time (c/or (instance? LocalTime v') (instance? java.sql.Time v'))
                :timetz (c/or (instance? OffsetTime v') (instance? java.sql.Time v'))
                true)]
      (when-not ok?
        [(problem :type-mismatch
                  (str "Type mismatch in " (show form) ": " (show col) " is " (s/sql-type col)
                       ", but the value is a " (.getName (class v))
                       (when (c/= :timestamp (:type col)) " (use a LocalDateTime for a timestamp without time zone)"))
                  :form (->honey form))]))))

(defn- money-literal?
  "A string or a number next to a money column: it is cast to money."
  [col v]
  (c/and (s/column? col) (c/= :money (:type col)) (c/or (string? v) (number? v))))

(defn- pair-problems [form a b]
  (let [ga (expr-group a)
        gb (expr-group b)]
    (concat
     (column-pair-problem form a b)
     (temporal-literal-problem form a b)
     (temporal-literal-problem form b a)
     (when (c/and (c/not= ga :null) (c/not= gb :null) (c/not (s/compatible? ga gb))
                  (c/not (money-literal? a b)) (c/not (money-literal? b a)))
       [(problem :type-mismatch
                 (str "Type mismatch in " (show form) ": "
                      (describe-operand a ga) ", but " (describe-operand b gb))
                 :form (->honey form) :left-type ga :right-type gb)])
     (enum-problems a b)
     (enum-problems b a))))

(def ^:private comparison-ops #{:= :<> :!= :< :> :<= :>=})



(defn- literal-operand?
  "Is element `i` of comparison `form` a literal map/vector value for the
  column on the other side (json data, an array)? It's data, not a query or
  an expression, so it must not be walked as one."
  [form i]
  (let [[op a b] form]
    (cond
      (contains? comparison-ops op)
      (let [[v other] (case i 1 [a b] 2 [b a] [nil nil])]
        (c/and (c/or (map? v) (vector? v)) (s/column? other) (literal-for? other v)))

      (c/= :between op)
      (let [v (nth form i)]
        (c/and (c/<= 2 i) (c/or (map? v) (vector? v)) (s/column? a) (literal-for? a v)))

      :else false)))

(defn- in-list?
  "Is element `i` of `form` the list of an `x IN (v ...)` against a column?"
  [form i]
  (let [[op a b] form]
    (c/and (c/= 2 i) (contains? #{:in :not-in} op) (s/column? a) (literal-seq? b))))

(defn- in-literal?
  "Is `e`, an element of an IN list for column `col`, a literal map/vector
  value (json data, an array) rather than an expression?"
  [col e]
  (c/and (c/or (map? e) (vector? e)) (literal-for? col e)))

(defn ^:no-doc expr-problems
  "Internal (not part of the API). Problems of a single HoneySQL expression vector (not recursive)."
  [form]
  (when (c/and (vector? form) (keyword? (first form)))
    (let [[op a b] form]
      (cond
        (contains? comparison-ops op)
        (if (c/and (contains? #{:= :<> :!=} op) (c/or (nil? a) (nil? b)))
          [(problem :null-comparison
                    (str "Comparison with NULL in " (show form)
                         " is never true in SQL; use (q/is-null x) or (q/not-null x)")
                    :form (->honey form))]
          (pair-problems form a b))

        (contains? #{:in :not-in} op)
        (when (literal-seq? b)
          (mapcat (fn [v]
                    (if (nil? v)
                      [(problem :null-comparison
                                (str "NULL inside IN list in " (show form)
                                     " never matches; use (q/is-null x)")
                                :form (->honey form))]
                      (pair-problems form a v)))
                  b))

        (contains? #{:like :ilike :not-like :not-ilike} op)
        (if (c/and (s/column? a) (c/= :enum (:type a)))
          [(problem :type-mismatch
                    (str "LIKE is not defined for enum column " (show a)
                         "; compare with = / q/in, or cast it to text")
                    :form (->honey form))]
          (pair-problems form a ""))

        (c/= :between op)
        (mapcat #(pair-problems form a %) (drop 2 form))))))

;; ---------------------------------------------------------------------------
;; Assignment checks (INSERT/UPDATE values: the column's malli schema)

(defn- char-count
  "Length as PostgreSQL counts it: code points (an emoji is one character)."
  ^long [^String s]
  (.codePointCount s 0 (c/count s)))

(defn- too-long? [col v]
  (c/and (string? v) (:size col) (c/> (char-count v) (:size col))))

(defn- bad-enum-value [col v]
  (let [allowed (c/set (:enum-values col))]
    (case (:type col)
      :enum (when (c/and (string? v) (seq allowed) (c/not (allowed v))) v)
      :array (when (c/and (c/= :enum (:element-type col)) (seq allowed) (sequential? v))
               (first (filter #(c/and (string? %) (c/not (allowed %))) v)))
      nil)))

(defn- assign-problems [col v]
  (cond
    (nil? v)
    (when-not (:nullable? col)
      [(problem :null-into-not-null (str "Cannot assign NULL to NOT NULL column " (show col))
                :column (show col))])

    (literal-for? col v)
    (when-not ((cm/column-validator col) v)
      (cond
        (bad-enum-value col v)
        (let [bad (bad-enum-value col v)]
          [(problem :invalid-enum-value
                    (str "Invalid value " (pr-str bad) " for enum " (when (c/= :array (:type col)) "array ")
                         "column " (show col) "; allowed: " (str/join ", " (:enum-values col)))
                    :column (show col) :value bad :allowed (:enum-values col))])
        (too-long? col v)
        [(problem :value-too-long
                  (str "Value too long for " (show col) " " (s/sql-type col) ": " (char-count v) " characters")
                  :column (show col) :size (:size col) :length (char-count v))]
        :else
        (let [errors (me/humanize ((cm/column-explainer col) v))]
          [(problem :type-mismatch
                    (str "Invalid value " (pr-str v) " for " (show col) " " (s/sql-type col)
                         ": " (pr-str errors))
                    :column (show col) :value v :errors errors)])))

    (param-form? v) nil

    :else
    (let [cg (s/type-group (:type col))
          vg (expr-group v)]
      (when-not (c/or (s/compatible? cg vg)
                      ;; PostgreSQL assigns numeric, integer and bigint expressions to money
                      ;; (not floats or smallint), and money to numeric
                      (c/and (c/= :money cg) (c/= :numeric vg)
                             (c/not (c/and (s/column? v) (#{:real :double :smallint :tinyint} (:type v)))))
                      (c/and (c/= :decimal (:type col)) (c/= :money vg)))
        [(problem :type-mismatch
                  (str "Type mismatch assigning to " (show col) ": "
                       (describe-operand col cg) ", but value " (describe-operand v vg))
                  :column (show col) :left-type cg :right-type vg)]))))

;; ---------------------------------------------------------------------------
;; Query validation

(def ^:private table-clauses #{:from :update :delete-from :insert-into :using :cross-join})
(def ^:private join-clauses #{:join :left-join :right-join :inner-join :outer-join :full-join})

(defn- ref-qualifiers
  "Qualifiers a FROM/JOIN entry brings into scope."
  [r]
  (cond
    (s/table? r) [(s/qualifier r)]
    (keyword? r) [(name r)]
    (c/and (vector? r) (seq r))
    (let [[t a] r]
      (if (c/or (keyword? a) (symbol? a) (string? a))
        [(name a)]
        (ref-qualifiers t)))
    :else nil))

(defn- as-seq [v]
  (cond (nil? v) nil
        (s/table? v) [v]
        (sequential? v) v
        :else [v]))

(defn- query-refs [q]
  (concat
   (mapcat #(as-seq (get q %)) table-clauses)
   (mapcat #(take-nth 2 (get q %)) join-clauses)
   ;; {:join-by [:left-join [table cond] :join [table cond] ...]}
   (keep (fn [[_ spec]] (if (sequential? spec) (first spec) spec)) (partition 2 (:join-by q)))))

(defn- target-table
  "The Table targeted by INSERT/UPDATE, if any."
  [q]
  (let [t (c/or (:insert-into q) (:update q))
        t (if (vector? t) (first t) t)]
    (when (s/table? t) t)))

(defn- find-column
  "Column of `table` named by keyword/string `k`: exact name, or the same
  name in another key style (:users/created-at, :createdAt, :addr-1 for
  addr1, ...): every key a built-in strategy can produce for a column."
  [table k]
  (let [n (name k)]
    (c/or (get (:columns table) n)
          (first (filter #(contains? (keys/name-variants (:name %)) n) (s/columns table)))
          (let [nn (keys/normalize-name n)]
            (first (filter #(c/= nn (keys/normalize-name (:name %))) (s/columns table)))))))

(defn- target-column
  "[column problem] for a SET / VALUES key."
  [table k]
  (cond
    (nil? table) [(when (s/column? k) k) nil]
    (s/column? k)
    (if (c/and (c/= (:table k) (:name table)) (c/= (:schema k) (:schema table)))
      [k nil]
      [nil (problem :foreign-column
                    (str "Column " (show k) " does not belong to table " (s/qualifier table))
                    :column (show k))])
    :else
    (if-let [col (find-column table k)]
      [(assoc col :table-alias (:alias table)) nil]
      [nil (problem :unknown-column (str "Table " (s/qualifier table) " has no column " (name k))
                    :table (s/qualifier table) :column (name k))])))

(defn- missing-columns-problems [table row]
  (let [given   (into #{} (keep #(first (target-column table %))) (keys row))
        missing (for [col (s/columns table)
                      :when (c/and (cm/required-on-insert? col)
                                   (c/not (some #(c/= (:name col) (:name %)) given)))]
                  (:name col))]
    (when (seq missing)
      [(problem :missing-required-columns
                (str "INSERT into " (s/qualifier table)
                     " is missing required (NOT NULL, no default) columns: " (str/join ", " missing))
                :table (s/qualifier table) :columns (vec missing))])))

(declare query-problems)

(defn- walk-problems [x scope]
  (cond
    (s/column? x)
    (when (c/and (seq scope) (c/not (contains? scope (s/qualifier x))))
      [(problem :column-not-in-scope
                (str "Column " (show x) " is used, but " (s/qualifier x)
                     " is not in FROM/JOIN (in scope: " (str/join ", " (sort scope)) ")")
                :column (show x) :scope scope)])
    (s/table? x) nil
    (as-form? x) (walk-problems (nth x 1) scope)
    (map? x) (query-problems x scope)
    (vector? x) (concat (expr-problems x)
                        (apply concat
                               (map-indexed
                                (fn [i v]
                                  (cond
                                    (literal-operand? x i) nil
                                    (in-list? x i) (mapcat #(when-not (in-literal? (second x) %)
                                                              (walk-problems % scope))
                                                           v)
                                    :else (walk-problems v scope)))
                                x)))
    (seq? x) (mapcat #(walk-problems % scope) x)
    :else nil))

(defn- plain-map? [x]
  (c/and (map? x) (c/not (s/column? x)) (c/not (s/table? x))))

(defn- map-update-set
  "A DO UPDATE SET clause value with `f` applied to its {column value} map and
  `g` to everything else. The forms, as HoneySQL reads them: {col value},
  {:fields {col value} :where ..}, {:fields [cols] :where ..}, [cols ...],
  [cols ... {:where ..}], and a vector that starts with a map (what
  `do-update-set` builds from a map argument): that map is one of the map
  forms."
  [v f g]
  (cond
    (vector? v) (if (plain-map? (first v))
                  (into [(map-update-set (first v) f g)] (map g) (rest v))
                  ;; columns, then clauses such as {:where ..}
                  (mapv g v))
    (c/not (plain-map? v)) (g v)
    (contains? v :fields) (into {} (map (fn [[k x]] [k (if (c/and (c/= :fields k) (plain-map? x)) (f x) (g x))])) v)
    :else (f v)))

(defn- update-set-parts
  "[maps others] of a DO UPDATE SET clause value: its {column value} maps,
  and everything else (columns, WHERE expressions, clause maps)."
  [v]
  (let [maps (volatile! []) others (volatile! [])]
    (map-update-set v #(do (vswap! maps conj %) %) #(do (vswap! others conj %) %))
    [@maps @others]))

(defn- duplicate-column-problems
  "Two keys of an assignment map that name the same column (:manager-id and
  :manager_id): only one would be written."
  [target m]
  (->> (keys m)
       (keep #(:name (first (target-column target %))))
       frequencies
       (filter (fn [[_ n]] (c/< 1 n)))
       (map (fn [[n _]]
              (problem :duplicate-column
                       (str "Column " n " is assigned more than once (the keys name the same column in different styles)")
                       :column n)))))

(defn- assignment-problems [target scope m]
  (concat
   (duplicate-column-problems target m)
   (mapcat (fn [[ck cv]]
             (let [[col p] (target-column target ck)]
               (concat (when p [p])
                       (when (:generated? col)
                         [{:clooq/error :generated-column :column (show col)
                           :message (str "Column " (show col) " is generated by the database and can't be written")}])
                       (when col (concat (walk-problems col scope) (assign-problems col cv)))
                       (when-not (c/and col (literal-for? col cv)) (walk-problems cv scope)))))
           m)))

(defn- relation-problems
  "Problems of the q/with relations of `q`: each must resolve to one
  foreign key, and the related query must be valid itself."
  [q specs]
  (let [parent (rel/parent-table q)]
    (concat
     (when (c/or (:select-distinct q) (:select-distinct-on q))
       [{:clooq/error :distinct-with-relations
         :message (str "q/with can't be used on a SELECT DISTINCT query: the columns it "
                       "selects to link the rows would change which rows are distinct")}])
     (when-not (c/or (:select q) (:select-distinct q) (:select-distinct-on q))
       [{:clooq/error :with-needs-select
         :message "q/with needs a query with a :select: it adds the columns it links rows by to it"}])
     (mapcat (fn [spec]
               (let [{:keys [relation problem]} (rel/resolve-relation parent spec)]
                 (if problem
                   [problem]
                   (query-problems (rel/child-query relation) #{}))))
             specs))))

(defn- query-problems [q outer-scope]
  (let [scope  (into outer-scope (mapcat ref-qualifiers) (query-refs q))
        target (target-table q)]
    (mapcat (fn [[k v]]
              (case k
                :clooq/with (relation-problems q v)
                :set (assignment-problems target scope v)
                :values (mapcat (fn [row]
                                  (if (map? row)
                                    (concat (when (c/and target (:insert-into q))
                                              (missing-columns-problems target row))
                                            (assignment-problems target scope row))
                                    (walk-problems row scope)))
                                (as-seq v))
                ;; DO UPDATE SET {column value}: assignments like SET's
                ;; (EXCLUDED, the row proposed for insertion, is in scope there)
                :do-update-set (let [[maps others] (update-set-parts v)
                                     scope (conj scope "excluded")]
                                 (concat (mapcat #(assignment-problems target scope %) maps)
                                         (mapcat #(walk-problems % scope) others)))
                (:on-conflict :columns :on-duplicate-key-update) nil
                (walk-problems v scope)))
            q)))

(defn validate
  "All problems of query `q` (a map or an expression) as data:
  [{:clooq/error :type-mismatch :message \"...\" ...} ...]; [] when valid."
  [q]
  (vec (if (map? q) (query-problems q #{}) (walk-problems q #{}))))

(defn validate!
  "Return `q` if it is valid; otherwise throw ex-info carrying the first
  problem's data and all of them under :problems."
  [q]
  (throw-problems (validate q))
  q)

;; ---------------------------------------------------------------------------
;; Coerce: literals encoded for the columns they meet
;;
;; A literal next to a column of known type is encoded with the column's
;; schema (clooq.malli/db-transformer) and given the SQL shape the database
;; accepts regardless of how the driver types a parameter:
;;   enum  + string      -> CAST(? AS mood)               (pgjdbc sends varchar)
;;   array + vector      -> CAST(ARRAY[?, ?] AS int4[])   (as a parameter: CAST(? AS int4[]) with
;;                          a PostgreSQL array literal, which stores the same value)
;;   json  + data        -> CAST(? AS jsonb)              (json text)
;;   other               -> the encoded value (Instant -> OffsetDateTime, ...)
;; Named parameters next to such columns get the cast, and remember the
;; column so their value is encoded when bound.

;; Type names come from the database (and from the snapshot), so they are never
;; put into SQL as written: every part is rendered as an identifier, quoted
;; unless it is a plain lower-case name that is not a keyword. `Mood` becomes
;; "Mood" (unquoted, PostgreSQL would fold it to mood), and a name such as
;; `x)); DROP TABLE t; --` becomes one quoted identifier instead of SQL.

(def ^:private type-keywords
  "PostgreSQL keywords that can't be used unquoted as a type name."
  #{"all" "analyse" "analyze" "and" "any" "array" "as" "asc" "asymmetric" "authorization"
    "between" "binary" "both" "case" "cast" "check" "coalesce" "collate" "collation" "column"
    "concurrently" "constraint" "create" "cross" "current_catalog" "current_date" "current_role"
    "current_schema" "current_time" "current_timestamp" "current_user" "default" "deferrable"
    "desc" "distinct" "do" "else" "end" "except" "exists" "extract" "false" "fetch" "for"
    "foreign" "freeze" "from" "full" "grant" "greatest" "group" "grouping" "having" "ilike" "in"
    "initially" "inner" "inout" "intersect" "into" "is" "isnull" "join" "lateral" "leading"
    "least" "left" "like" "localtime" "localtimestamp" "natural" "none" "normalize" "not"
    "notnull" "null" "nullif" "offset" "on" "only" "or" "order" "out" "outer" "overlaps"
    "overlay" "placing" "position" "primary" "references" "returning" "right" "row" "select"
    "session_user" "setof" "similar" "some" "substring" "symmetric" "system_user" "table"
    "tablesample" "then" "to" "trailing" "treat" "trim" "true" "union" "unique" "user" "using"
    "values" "variadic" "verbose" "when" "where" "window" "with"})

(defn- quote-ident [s]
  (str "\"" (str/replace s "\"" "\"\"") "\""))

(defn- type-ident
  "A type name part as SQL: as is when it is a plain lower-case name, quoted otherwise."
  [s]
  (if (c/and (re-matches #"[a-z_][a-z0-9_]*" s) (c/not (type-keywords s)))
    s
    (quote-ident s)))

(defn- parse-quoted-name
  "Parts of a name written as quoted identifiers, `\"billing\".\"_state\"`
  -> [\"billing\" \"_state\"]; nil when `s` is not exactly that form."
  [s]
  (loop [i 0 parts []]
    (when (c/and (c/< i (c/count s)) (c/= \" (.charAt ^String s i)))
      (let [[part j] (loop [j (inc i) sb (StringBuilder.)]
                       (cond
                         (c/>= j (c/count s)) [nil j]
                         (c/= \" (.charAt ^String s j))
                         (if (c/and (c/< (inc j) (c/count s)) (c/= \" (.charAt ^String s (inc j))))
                           (recur (c/+ j 2) (.append sb \"))
                           [(str sb) (inc j)])
                         :else (recur (inc j) (.append sb (.charAt ^String s j)))))]
        (cond
          (nil? part) nil
          (c/= j (c/count s)) (conj parts part)
          (c/= \. (.charAt ^String s j)) (recur (inc j) (conj parts part))
          :else nil)))))

(defn ^:no-doc type-sql
  "Internal (not part of the API). SQL for the type a column's :db-type names. The driver reports a type that
  is on the search path by its bare name (`mood`, `Mood`), others as quoted
  identifiers (`\"billing\".\"state\"`); quoted parts stay quoted, a bare name
  is one identifier, quoted when needed. For an array column (`array?`) the
  name is the array type's (`_mood`) or the element's followed by `[]`
  (an array type's own name is cut at 63 bytes, so it can't be derived)."
  ([db-type] (type-sql db-type false))
  ([db-type array?]
   (let [t       (str db-type)
         suffix? (c/and array? (str/ends-with? t "[]"))
         t       (if suffix? (subs t 0 (c/- (c/count t) 2)) t)
         quoted  (parse-quoted-name t)
         parts   (c/or quoted [t])
         lst     (peek parts)
         strip?  (c/and array? (c/not suffix?) (str/starts-with? lst "_"))
         parts   (if strip? (conj (pop parts) (subs lst 1)) parts)
         render  (if quoted quote-ident type-ident)]
     (str (str/join "." (map render parts)) (when (c/or strip? suffix?) "[]")))))

(defn ^:no-doc array-cast-type
  "Internal (not part of the API). SQL array type of an array column for CAST: _int4 -> int4[],
  \"billing\".\"_state\" -> \"billing\".\"state\"[], _Mood -> \"Mood\"[],
  H2's INTEGER ARRAY as is."
  [col]
  (let [t (str (:db-type col))]
    (cond
      (re-matches #"[A-Z][A-Z0-9 ]* ARRAY" t) t
      ;; bit strings as varbit, whatever the length of the column's bit(n)
      (c/= :bitstring (:element-type col)) "varbit[]"
      :else (type-sql t true))))

(defn- cast-type [col]
  (case (:type col)
    :array (array-cast-type col)
    :enum (type-sql (:db-type col))
    ;; the type is json/jsonb whatever case the driver reports it in (H2: JSON)
    (:json :jsonb) (name (:type col))
    ;; a 0/1 string; PostgreSQL assigns varbit to bit(n)
    :bitstring "varbit"
    ;; a string, or a number (numeric -> money)
    :money "money"
    nil))

(declare pg-array-literal)

(defn- coerce-value [col v params]
  (cond
    (c/not (s/column? col)) v
    (param-form? v)
    ;; each place a parameter meets a column gets its own binding, so a
    ;; parameter used with two columns is encoded for each of them
    (let [occ (keyword "clooq.param" (str "p" (c/count @params)))
          v'  [:param occ]]
      (vswap! params assoc occ {:param (second v) :column col})
      (if-let [t (c/and (:db-type col) (cast-type col))] [:cast v' [:raw t]] v'))
    (nil? v) v
    (c/not (literal-for? col v)) v
    :else
    (let [v' ((cm/column-encoder col) v)
          t  (c/and (:db-type col) (cast-type col))]
      (cond
        (c/and t (c/= :array (:type col)) (some sequential? v')) [:cast (pg-array-literal v') [:raw t]]
        (c/and t (c/= :array (:type col))) [:cast [:array v'] [:raw t]]
        t [:cast v' [:raw t]]
        :else v'))))

(declare coerce*)

(defn- coerce-compare [form params]
  (if (c/and (vector? form) (keyword? (first form)))
    (let [[op a b] form]
      (cond
        (contains? comparison-ops op)
        (c/assoc form 1 (coerce-value b a params) 2 (coerce-value a b params))
        ;; x IN () is a syntax error in SQL; it is never true (NOT IN: always)
        (c/and (contains? #{:in :not-in} op) (literal-seq? b) (empty? b))
        (if (c/= :in op) [:raw "FALSE"] [:raw "TRUE"])
        (c/and (contains? #{:in :not-in} op) (literal-seq? b))
        (c/assoc form 2 (mapv #(coerce-value a % params) b))
        (c/= :between op)
        (into [op a] (map #(coerce-value a % params)) (drop 2 form))
        :else form))
    form))

(defn- coerce-assignments [m target params]
  (into {} (map (fn [[k v]]
                  (let [[col] (target-column target k)
                        v'    (if col (coerce-value col v params) v)]
                    ;; a key in another style (:manager-id, :managerId) is
                    ;; rendered as the real column name, quoted or not
                    [(if (c/and col (keyword? k)) col k)
                     (if (identical? v v') (coerce* v target params) v')])))
        m))

(defn- coerce* [x target params]
  (cond
    (c/or (s/column? x) (s/table? x)) x
    (map? x)
    (let [t (c/or (target-table x) target)]
      (into {} (map (fn [[k v]]
                      [k (case k
                           :clooq/with v ; coerced when the related query runs
                           :set (coerce-assignments v t params)
                           ;; DO UPDATE SET {column value}: values are encoded like SET's
                           :do-update-set (map-update-set v
                                                          #(coerce-assignments % t params)
                                                          #(coerce* % t params))
                           :values (if (c/and (sequential? v) (every? map? v))
                                     (mapv #(coerce-assignments % t params) v)
                                     (coerce* v t params))
                           (coerce* v t params))]))
            x))
    (vector? x) (coerce-compare
                 (into [] (map-indexed
                           (fn [i v]
                             (cond
                               (literal-operand? x i) v
                               (in-list? x i) (mapv #(if (in-literal? (second x) %) % (coerce* % target params)) v)
                               :else (coerce* v target params))))
                       x)
                 params)
    (seq? x) (doall (map #(coerce* % target params) x))
    :else x))

(defn ^:no-doc coerce-with-params
  "Internal (not part of the API). [coerced-query {param-name column}]: see `coerce`."
  [q]
  (let [params (volatile! {})
        q'     (coerce* q nil params)]
    [q' @params]))

(defn coerce
  "Encode the literals of `q` for the columns they meet (see above). A named
  parameter next to a column is renamed per occurrence (:clooq.param/p0, ...)
  so each can be encoded for its column; to give values to parameters, use
  `format`, `prepare` or `execute!`, which translate the names."
  [q]
  (first (coerce-with-params q)))

;; ---------------------------------------------------------------------------
;; Render

(defn render
  "Render a (validated, coerced) query to [sql & params] with HoneySQL.
  `opts` are HoneySQL format options."
  ([q] (render q nil))
  ([q opts] (hsql/format (->honey q) opts)))

(declare param-encoder)

(defn- translate-params
  "HoneySQL `:params` of the caller (keyed by the names given to q/param) for
  a coerced query, whose parameters next to columns are named per occurrence;
  the values are encoded for their columns, as `bind` does."
  [params param-cols]
  (reduce (fn [m [occ {:keys [param column]}]]
            (when-not (contains? params param)
              (throw (ex-info (str "Missing value for parameter " param)
                              {:clooq/error :missing-param :param param})))
            (let [v (get params param)]
              (assoc m occ (if (some? v) ((param-encoder column) v) v))))
          params
          param-cols))

(defn format
  "validate! + coerce + render. HoneySQL's `:params` option gives the values
  of named parameters."
  ([q] (format q nil))
  ([q opts]
   (let [[q' param-cols] (coerce-with-params (validate! q))]
     (render q' (if (seq param-cols)
                  (c/update opts :params translate-params param-cols)
                  opts)))))

;; ---------------------------------------------------------------------------
;; Prepare: compile once, run many

(defn- bytes->pg-hex
  "bytea text in PostgreSQL's hex format: \\x0102ff."
  ^String [^bytes b]
  (let [sb (StringBuilder. (c/+ 2 (c/* 2 (alength b))))]
    (.append sb "\\x")
    (doseq [x b] (.append sb (clojure.core/format "%02x" (bit-and (long x) 0xff))))
    (str sb)))

(defn ^:no-doc pg-array-literal
  "Internal (not part of the API). PostgreSQL array text for a vector of (encoded) values: {\"a\",NULL}.
  Byte arrays (bytea elements) are written in hex format."
  [v]
  (str "{"
       (str/join "," (map (fn [e]
                            (cond
                              (nil? e) "NULL"
                              (bytes? e) (str "\"" (str/replace (bytes->pg-hex e) "\\" "\\\\") "\"")
                              (sequential? e) (pg-array-literal e)
                              ;; 1E+3M prints with an exponent, which money doesn't read
                              (decimal? e) (str "\"" (.toPlainString ^java.math.BigDecimal e) "\"")
                              :else (str "\"" (-> (str e) (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")) "\"")))
                          v))
       "}"))

(defn- param-encoder [col]
  (let [encode (cm/column-encoder col)]
    (if (c/= :array (:type col))
      (fn [v] (some-> v encode pg-array-literal))
      encode)))

(deftype ^:private ParamRef [k])

(defrecord Prepared [query sql params bindings result-keys result-opts json-keys opts])

(defn- collect-param-names [x]
  (cond
    (param-form? x) [(second x)]
    (c/or (s/column? x) (s/table? x)) nil
    (map? x) (mapcat collect-param-names (concat (keys x) (vals x)))
    (sequential? x) (mapcat collect-param-names x)
    :else nil))

(defn prepare
  "Validate, coerce and render `q` once. Named parameters ((q/param :id))
  are bound per execution: (q/execute! ds prepared {:params {:id 1}}); a
  parameter next to a column is encoded (and cast) for that column.

  Options:
    :format     HoneySQL format options
    :keys       key strategy of result rows (clooq.keys), default :default
    :overrides  {column malli-schema} for result decoding/validation"
  ([q] (prepare q nil))
  ([q opts]
   (let [[q' param-cols] (coerce-with-params (validate! q))
         names     (c/distinct (collect-param-names q'))
         _         (when (c/and (:inline (:format opts)) (seq names))
                     (throw (ex-info "Named parameters can't be used with {:format {:inline true}}: their values are bound at execution"
                                     {:clooq/error :inline-with-params})))
         refs      (into {} (map (fn [k] [k (->ParamRef k)])) names)
         [sql & ps] (render q' (c/update (:format opts) :params merge refs))
         bindings  (vec (keep-indexed (fn [i p]
                                        (when (instance? ParamRef p)
                                          (let [k (.-k ^ParamRef p)]
                                            (if-let [{:keys [param column]} (get param-cols k)]
                                              [i param (param-encoder column)]
                                              [i k nil]))))
                                      ps))
         ropts     (select-keys opts [:keys :overrides])
         cols      (when (cm/returns-rows? q) (cm/result-columns q ropts))]
     (->Prepared q sql (vec ps) bindings
                 (when (c/and cols (c/not-any? :star? cols)) (mapv :key cols))
                 ropts
                 (into #{} (comp (filter #(cm/json-form? (:form %))) (map :key)) cols)
                 (select-keys opts [:keys :overrides :format])))))

(defn prepared? [x] (instance? Prepared x))

(defn bind
  "[sql & params] of `prepared` with named parameter values `params`."
  [^Prepared prepared params]
  (let [ps (reduce (fn [ps [i k encode]]
                     (when-not (contains? params k)
                       (throw (ex-info (str "Missing value for parameter " k)
                                       {:clooq/error :missing-param :param k})))
                     (let [v (get params k)]
                       (assoc ps i (if (c/and encode (some? v)) (encode v) v))))
                   (:params prepared)
                   (:bindings prepared))]
    (into [(:sql prepared)] ps)))

;; Ad hoc queries are cached by their shape, not their values: a literal that
;; meets a column (comparison, LIKE, IN, BETWEEN, SET, VALUES, DO UPDATE SET)
;; and LIMIT/OFFSET are lifted into internal named parameters before the cache
;; lookup. A new value is then a cache hit, and those values are not kept in
;; the cache. (A literal that meets no column, as in [:= [:lower col] "x"],
;; stays in the shape.) The lifted values are checked against their columns on
;; every call, as the query's own validation would, and bound with the
;; column's encoder.

(defn- literal-param [i] (keyword "clooq.literal" (str "v" i)))

(defn- plain-data?
  "No column, table, keyword or symbol anywhere in `v`: an array literal made
  of values only (ARRAY[?, users.email] has to stay SQL)."
  [v]
  (if (sequential? v)
    (every? plain-data? v)
    (c/not (c/or (s/column? v) (s/table? v) (keyword? v) (symbol? v)))))

(defn- liftable? [col v]
  (c/and (s/column? col) (some? v) (literal-for? col v)
         (c/or (c/not= :array (:type col)) (plain-data? v))))

(defn- padded-size
  "The size an IN list of `n` values is padded to: the next power of two
  (lists of 1 and 2 are left alone), so lists of every length from 1 to n make
  about log2(n) different query shapes. Long lists are not padded: they rarely
  repeat a shape, and the driver allows 65,535 parameters."
  [n]
  (if (c/or (c/< n 3) (c/< 1024 n))
    n
    (c/bit-shift-left 1 (c/- 64 (Long/numberOfLeadingZeros (c/dec n))))))

(defn- pad-to-power-of-two
  "`xs` with its last element repeated up to `padded-size`."
  [xs]
  (let [xs (vec xs)]
    (into xs (repeat (c/- (padded-size (c/count xs)) (c/count xs)) (peek xs)))))

(defn- lift-literals
  "[shape {param value} checks] for query `q`. With `with-relations?` the
  literals inside q/with relation specs are lifted too: for a shape that is
  only a cache key (the related queries are lifted when they run)."
  ([q] (lift-literals q false))
  ([q with-relations?]
  (let [state (volatile! {:vals {} :checks []})
        lift  (fn [col v check]
                (if (liftable? col v)
                  (let [k (literal-param (c/count (:vals @state)))]
                    (vswap! state #(-> % (assoc-in [:vals k] v) (c/update :checks conj (check col v))))
                    [:param k])
                  v))
        lift-plain (fn [v]
                     (if (number? v)
                       (let [k (literal-param (c/count (:vals @state)))]
                         (vswap! state assoc-in [:vals k] v)
                         [:param k])
                       v))
        ;; an IN list padded with parameters that repeat its last value
        pad-list (fn [lifted]
                   ;; only when the last element is a value lifted here, not a user's parameter
                   (if (c/and (c/<= 3 (c/count lifted)) (param-form? (peek lifted))
                              (contains? (:vals @state) (second (peek lifted))))
                     (let [last-val (get (:vals @state) (second (peek lifted)))]
                       (into lifted
                             (repeatedly (c/- (padded-size (c/count lifted)) (c/count lifted))
                                         (fn [] (let [k (literal-param (c/count (:vals @state)))]
                                                  (vswap! state assoc-in [:vals k] last-val)
                                                  [:param k])))))
                     lifted))
        cmp   (fn [op] (fn [col v] #(expr-problems [op col v])))
        assign (fn [col v] #(assign-problems col v))
        walk  (fn walk [x target]
                (letfn [(lift-assignments [m t]
                          (into {} (map (fn [[ck cv]]
                                          (let [[col] (target-column t ck)]
                                            [ck (if (liftable? col cv) (lift col cv assign) (walk cv t))])))
                                m))
                        (lift-spec [spec t]
                          (cond-> spec
                            (:query spec) (c/update :query #(walk % nil))
                            (:with spec) (c/update :with (fn [ws] (mapv #(lift-spec % t) ws)))))]
                (cond
                  (c/or (s/column? x) (s/table? x)) x
                  (map? x)
                  (let [t (c/or (target-table x) target)]
                    (into {} (map (fn [[k v]]
                                    [k (case k
                                         :clooq/with (if with-relations? (mapv #(lift-spec % t) v) v)
                                         (:limit :offset) (lift-plain v)
                                         :set (lift-assignments v t)
                                         ;; DO UPDATE SET {column value}
                                         :do-update-set (map-update-set v #(lift-assignments % t) #(walk % t))
                                         :values (if (c/and (sequential? v) (every? map? v))
                                                   (mapv (fn [row]
                                                           (into {} (map (fn [[ck cv]]
                                                                           (let [[col] (target-column t ck)]
                                                                             [ck (if (liftable? col cv) (lift col cv assign) (walk cv t))])))
                                                                 row))
                                                         v)
                                                   (walk v t))
                                         (:on-conflict :columns) v
                                         (walk v t))]))
                          x))
                  (c/and (vector? x) (#{:raw :inline :param :cast :lift} (first x))) x
                  (vector? x)
                  (let [[op a b] x
                        x' (if (keyword? op)
                             (cond
                               (c/and (contains? comparison-ops op) (c/= 3 (c/count x)))
                               (cond (s/column? a) [op a (lift a b (cmp op))]
                                     (s/column? b) [op (lift b a (cmp op)) b]
                                     :else x)
                               ;; a pattern; anything after it (:escape ..) stays
                               (c/and (contains? #{:like :ilike :not-like :not-ilike} op) (s/column? a) (string? b))
                               (c/assoc x 2 (lift a b (cmp op)))
                               (c/and (contains? #{:in :not-in} op) (s/column? a) (literal-seq? b))
                               [op a (pad-list (mapv (fn [e] (lift a e (fn [col v] #(expr-problems [op col [v]])))) b))]
                               (c/and (c/= :between op) (s/column? a))
                               (into [op a]
                                     (map (fn [e] (lift a e (fn [col v] #(c/distinct (expr-problems [:between col v v]))))))
                                     (drop 2 x))
                               :else x)
                             x)]
                    (vec (map-indexed
                          (fn [i e]
                            (cond
                              (c/and (vector? x) (literal-operand? x i)) e
                              (c/and (vector? x) (in-list? x i)) (mapv #(if (in-literal? a %) % (walk % target)) e)
                              :else (walk e target)))
                          x')))
                  (seq? x) (doall (map #(walk % target) x))
                  :else x)))
        shape (walk q nil)]
    [shape (:vals @state) (:checks @state)])))

(defonce ^:private prepared-cache (cm/lru-cache 2048))

(defn clear-caches!
  "Forget prepared queries and compiled schemas (e.g. after reloading
  regenerated table namespaces in a running REPL)."
  []
  (.clear ^java.util.Map prepared-cache)
  (cm/clear-caches!))

(defn- prepared-for
  "[Prepared params] for `q` (a query map or a Prepared) and the options'
  :params, plus the values lifted out of an ad hoc query."
  [q opts]
  (if (prepared? q)
    [q (:params opts)]
    ;; values written into the SQL text (:inline) can't be lifted into parameters
    (let [[shape vals checks] (if (:inline (:format opts)) [q {} []] (lift-literals q))
          k [shape (:format opts) (:keys opts) (:overrides opts)]]
      ;; a known shape: only the values need checking. A new one: the query as
      ;; written is validated first, so problems show its values, not parameters
      (when-not (.containsKey ^java.util.Map prepared-cache k)
        (validate! q))
      (throw-problems (mapcat #(%) checks))
      [(cm/cached prepared-cache k #(prepare shape opts))
       (merge (:params opts) vals)])))

;; ---------------------------------------------------------------------------
;; Execute

(def ^:private clooq-opts [:format :validate? :decode? :keys :overrides :params])

(defn- finish [^Prepared p result opts one?]
  (if (c/and (:result-opts p) (cm/returns-rows? (:query p))
             (c/not (c/and one? (contains? result :next.jdbc/update-count))))
    (let [q      (:query p)
          ropts  (:result-opts p)
          decode (if (c/false? (:decode? opts)) identity (cm/row-decoder q ropts))
          out    (if one? (some-> result decode) (mapv decode result))]
      (if (:validate? opts)
        (cm/validate-result! q out (assoc ropts :one? one?))
        out))
    result))

(defn- jdbc-opts [^Prepared p opts]
  (cond-> (apply dissoc opts clooq-opts)
    (c/and (c/not (:builder-fn opts)) (cm/returns-rows? (:query p)))
    (assoc :builder-fn (cj/builder-fn (keys/strategy (get-in p [:result-opts :keys]))
                                      (:result-keys p)
                                      (:json-keys p)
                                      (c/not (c/false? (:decode? opts)))))))

(defn- run-plain [connectable q opts]
  (let [[p params] (prepared-for q opts)]
    (finish p (jdbc/execute! connectable (bind p params) (jdbc-opts p opts))
            (dissoc opts :validate?) false)))

;; Relations (q/with): one query per relation, related rows attached by FK

(def ^:private link-chunk
  "Link values per related query (keeps parameter counts well below driver limits)."
  1000)

(defn- with-link-columns
  "Select `cols` again under private aliases (`<prefix>0`, `<prefix>1`, ...):
  [q' link-keys], where link-keys are the row keys of those aliases under key
  strategy `k`, in the order of `cols`. Link values are always read through
  these keys, never through the columns' own result keys, which can collide
  (unqualified keys over a join, aliased self joins, SELECT *). The caller
  removes the link keys from the rows afterwards."
  [q cols k prefix]
  (let [aliases (map-indexed (fn [i _] (str prefix i)) cols)
        items   (mapv (fn [col a] [col (keyword a)]) cols aliases)]
    [(if (:select-distinct q)
       (c/update q :select-distinct into items)
       (c/update q :select (fnil into []) items))
     ;; the key clooq infers; with SELECT * the keys come from the driver's
     ;; metadata, which may report the alias without its table
     (mapv (fn [col a] [(k (keys/table-name col) a) (k nil a)]) cols aliases)]))

(defn- pick-link-keys
  "For each [inferred-key metadata-key] pair, the one the rows actually carry."
  [rows candidates]
  (let [row (first rows)]
    (mapv (fn [[a b]]
            (cond
              (c/or (nil? row) (contains? row a)) a
              (contains? row b) b
              :else (throw (ex-info (str "q/with can't find its link column " a " in the rows; "
                                         "a custom :builder-fn must keep the columns it is given")
                                    {:clooq/error :link-column-missing :key a}))))
          candidates)))

(defn- result-key-conflict
  "Problem when relation key `rkey` is also the key of a column the query selects."
  [q rkey opts]
  (when (some #(c/= rkey (:key %)) (cm/result-columns q (select-keys opts [:keys])))
    {:clooq/error :relation-key-conflict
     :message (str "q/with would attach related rows under " rkey
                   ", which is also the key of a selected column; name the relation with :as")
     :key rkey}))

(declare run-rows)

(defn- attach-relation
  "Attach the rows of `relation` (under `rkey`) to `rows`. `pkeys` are the row
  keys under which each row carries its values of the relation's parent columns."
  [connectable rows relation rkey pkeys opts]
  (let [k          (keys/strategy (:keys opts))
        {:keys [kind child-cols child]} relation
        tuples     (into [] (comp (map (fn [row] (mapv #(get row %) pkeys)))
                                  (remove #(some nil? %))
                                  (c/distinct))
                         rows)
        child-link (mapv #(s/col child %) child-cols)
        [cq cands] (with-link-columns (rel/child-query relation) child-link k "clooqchild")
        children   (into [] (mapcat (fn [chunk]
                                      (run-rows connectable
                                                (c/update cq :where
                                                          (fn [w] (let [l (rel/link-condition child-link (pad-to-power-of-two chunk))]
                                                                    (if w [:and w l] l))))
                                                opts)))
                         (partition-all link-chunk tuples))
        ckeys      (pick-link-keys children cands)
        groups     (c/group-by (fn [row] (mapv #(get row %) ckeys)) children)]
    (mapv (fn [row]
            (let [kids (map #(apply dissoc % ckeys) (get groups (mapv #(get row %) pkeys)))]
              (assoc row rkey (if (c/= :many kind) (vec kids) (first kids)))))
          rows)))

(defn- run-rows
  "Decoded rows of query map `q`, with its q/with relations attached."
  [connectable q opts]
  (if-let [specs (seq (:clooq/with q))]
    (let [parent    (rel/parent-table q)
          relations (mapv (fn [spec]
                            (let [{:keys [relation problem]} (rel/resolve-relation parent spec)]
                              (when problem (throw-problems [problem]))
                              relation))
                          specs)
          k         (keys/strategy (:keys opts))
          plain     (dissoc q :clooq/with)
          rkeys     (mapv #(rel/result-key parent % k) relations)
          _         (throw-problems (keep #(result-key-conflict plain % opts) rkeys))
          _         (throw-problems (for [[rk n] (frequencies rkeys) :when (c/< 1 n)]
                                      {:clooq/error :relation-key-conflict
                                       :message (str "Several q/with relations would be attached under " rk
                                                     "; name them with :as")
                                       :key rk}))
          links     (vec (c/distinct (mapcat (fn [r] (map #(s/col parent %) (:parent-cols r))) relations)))
          [q' cands] (with-link-columns plain links k "clooqlink")
          rows      (run-plain connectable q' opts)
          lkeys     (pick-link-keys rows cands)
          key-of    (zipmap links lkeys)]
      (mapv #(apply dissoc % lkeys)
            (reduce (fn [rows [r rkey]]
                      (attach-relation connectable rows r rkey
                                       (mapv #(key-of (s/col parent %)) (:parent-cols r)) opts))
                    rows
                    (map vector relations rkeys))))
    (run-plain connectable q opts)))

(defn- prepared-opts
  "Options for executing `q`. A Prepared fixed :keys, :overrides and
  :format when it was made; different ones at execution are an error
  instead of being ignored."
  [q opts]
  (if (prepared? q)
    (let [fixed (:opts q)
          ;; options that mean the same compare equal: no :keys is :default, no
          ;; :format or :overrides is an empty map
          same? (fn [k] (let [norm (fn [o] (let [v (get o k)]
                                             (if (c/= :keys k) (keys/strategy v) (not-empty v))))]
                          (c/= (norm opts) (norm fixed))))]
      (doseq [k [:keys :overrides :format]
              :when (c/and (contains? opts k) (c/not (same? k)))]
        (throw (ex-info (str "Option " k " was fixed when the query was prepared ("
                             (pr-str (get fixed k)) "); pass it to q/prepare, not to execute")
                        {:clooq/error :conflicting-option :option k})))
      (merge opts fixed))
    opts))

(defn- relations-query [q]
  (let [query (if (prepared? q) (:query q) q)]
    (when (c/and (map? query) (seq (:clooq/with query))) query)))

(defn execute!
  "Run a query map or a Prepared. Rows are decoded into application values
  (java.time, json data, vectors) with the query's inferred result schema;
  relations added with `with` are fetched and attached.

  Options: next.jdbc options plus
    :params     values of named parameters
    :keys       key strategy of result rows (clooq.keys): a preset keyword,
                `(keys/prefixed ..)` or a function. Queries are cached per
                strategy: define a function once (def); a new fn at every call
                never hits the cache.
    :overrides  {column malli-schema}
    :decode?    false to skip decoding by the result schema: values as clooq's
                row reader produces them (java.time, vectors, json text,
                also for json expressions)
    :validate?  check rows against the inferred schema (throws :invalid-result)
    :format     HoneySQL format options (query maps only)"
  ([connectable q] (execute! connectable q {}))
  ([connectable q opts]
   (if-let [query (relations-query q)]
     (let [opts (prepared-opts q opts)
           rows (run-rows connectable (validate! query) opts)]
       (if (:validate? opts)
         ;; the schema is cached by the query's shape, not by its values
         (cm/validate-result! (first (lift-literals query true)) rows (select-keys opts [:keys :overrides]))
         rows))
     (let [opts (prepared-opts q opts)
           [p params] (prepared-for q opts)]
       (finish p (jdbc/execute! connectable (bind p params) (jdbc-opts p opts)) opts false)))))

(defn execute-one!
  "Like `execute!`, returning the first row (or nil)."
  ([connectable q] (execute-one! connectable q {}))
  ([connectable q opts]
   (if-let [query (relations-query q)]
     (let [opts  (prepared-opts q opts)
           ;; one parent row, so its related rows are fetched for that row only
           query (if (contains? query :limit) query (assoc query :limit 1))
           row   (first (run-rows connectable (validate! query) opts))]
       (if (:validate? opts)
         (cm/validate-result! (first (lift-literals query true)) row (assoc (select-keys opts [:keys :overrides]) :one? true))
         row))
     (let [opts (prepared-opts q opts)
           [p params] (prepared-for q opts)]
       (finish p (jdbc/execute-one! connectable (bind p params) (jdbc-opts p opts)) opts true)))))

;; ---------------------------------------------------------------------------
;; Query composition

(def ^:private concat-clauses
  #{:select :select-distinct :from :join :left-join :right-join :inner-join :full-join
    :cross-join :group-by :order-by :returning :with :values :clooq/with})

(defn- add-clause [acc [k v]]
  (cond
    (nil? v) acc
    (contains? #{:where :having} k)
    (if-let [old (get acc k)] (assoc acc k [:and old v]) (assoc acc k v))
    (c/= :set k) (c/update acc k merge v)
    (contains? concat-clauses k) (c/update acc k (fnil into []) v)
    :else (assoc acc k v)))

(defn query
  "Merge query fragments (maps; nils are ignored) into one query map.
  WHERE/HAVING are combined with AND, SELECT/JOIN/ORDER BY etc. are
  concatenated, SET is merged, other clauses are replaced. Use it to
  extend an existing query: (q/query base (q/where ...) (q/limit 10))."
  [& parts]
  (reduce (fn [acc part] (if part (reduce add-clause acc part) acc)) {} parts))

(defn- selection-item
  "A DSL selection item in HoneySQL shape: a column/keyword stays bare,
  (q/as x a) becomes [x a], any other expression or subquery becomes [x]
  (a bare 2-element vector would be read by HoneySQL as [expr alias])."
  [x]
  (cond
    (as-form? x) (unalias x)
    (vector? x) [x]
    (c/and (map? x) (c/not (s/column? x)) (c/not (s/table? x))) [x]
    :else x))

(defn- selection [cols]
  (into [] (comp (mapcat #(if (s/table? %) (s/columns %) [%]))
                 (map selection-item))
        (if (c/or (vector? cols) (seq? cols)) cols [cols])))

(defn select
  "SELECT `cols` (a vector of columns, expressions and (q/as x alias); a
  Table expands to all of its columns) merged with the clause fragments."
  [cols & clauses]
  (apply query {:select (selection cols)} clauses))

(defn select-distinct [cols & clauses]
  (apply query {:select-distinct (selection cols)} clauses))

(defn from [& tables] {:from (vec tables)})

(defn- conds->expr [conds]
  (let [cs (remove nil? conds)]
    (case (c/count cs)
      0 nil
      1 (first cs)
      (into [:and] cs))))

(defn join       [table & on] {:join [table (conds->expr on)]})
(defn left-join  [table & on] {:left-join [table (conds->expr on)]})
(defn right-join [table & on] {:right-join [table (conds->expr on)]})
(defn full-join  [table & on] {:full-join [table (conds->expr on)]})

(defn where
  "WHERE fragment; multiple conditions are AND-ed, nil conditions dropped
  (handy for optional filters). Returns nil if no conditions remain."
  [& conds]
  (when-let [e (conds->expr conds)] {:where e}))

(defn having [& conds]
  (when-let [e (conds->expr conds)] {:having e}))

(defn group-by [& cols] {:group-by (vec cols)})

(def ^:private directions #{:asc :desc})
(def ^:private null-orders #{:nulls-first :nulls-last})

(defn- order-item
  "HoneySQL ORDER BY item for expression `x`, direction and NULL ordering."
  [x dir nulls]
  (cond
    nulls (let [x (if (vector? x) [x] x)]
            [x (if dir (keyword (str (name dir) "-" (name nulls))) nulls)])
    dir   [x dir]
    (vector? x) [x]
    :else x))

(defn order-by
  "(order-by users/created-at :desc users/id): a direction (:asc, :desc) and
  then a NULL ordering (:nulls-first, :nulls-last) apply to the preceding
  expression. An item can also be a vector: [users/created-at :desc :nulls-last]."
  [& args]
  {:order-by (loop [xs args acc []]
               (if (empty? xs)
                 acc
                 (let [[x & more] xs
                       ;; [col :desc] / [col :desc :nulls-last] as one item
                       item?  (c/and (vector? x) (c/<= 2 (c/count x) 3)
                                     (every? #(contains? (c/into directions null-orders) %) (rest x)))
                       [x more] (if item? [(first x) (concat (rest x) more)] [x more])
                       [dir more] (if (contains? directions (first more)) [(first more) (rest more)] [nil more])
                       [nulls more] (if (contains? null-orders (first more)) [(first more) (rest more)] [nil more])]
                   (recur more (conj acc (order-item x dir nulls))))))})

(defn limit [n] {:limit n})
(defn offset [n] {:offset n})
(defn returning [& cols] {:returning (selection (vec cols))})

(defn with-cte
  "WITH name AS (query) fragment."
  [cte-name q]
  {:with [[(keyword (name cte-name)) q]]})

;; DML

(defn values
  "VALUES clause fragment: (values [1 \"a\"] [2 \"b\"]) -> {:values [[1 \"a\"] [2 \"b\"]]}.
  For a CTE body or a hand-written INSERT; `insert-into` takes the rows directly."
  [& rows]
  {:values (vec rows)})

(defn insert-into
  "INSERT INTO `table` the given row map (or seq of row maps). Keys may be
  columns of `table` or keywords in any key style. Validated eagerly."
  [table rows & clauses]
  (let [rows (if (map? rows) [rows] (vec rows))]
    (validate! (apply query {:insert-into table :values rows} clauses))))

(defn set
  "SET fragment for `update`: {users/email \"x\" users/age 30}."
  [m]
  (throw-problems (mapcat (fn [[k v]] (when (s/column? k) (assign-problems k v))) m))
  {:set m})

(defn update [table & clauses]
  (validate! (apply query {:update table} clauses)))

(defn delete-from [table & clauses]
  (validate! (apply query {:delete-from table} clauses)))

(defn with
  "Fetch the rows of `table` related to each result row, through a foreign
  key (no relation declarations): has-many -> a vector, belongs-to -> a
  row or nil. One extra query per relation (WHERE fk IN (...)), not per row.

    (q/select users/table (q/from users/table)
              (q/with orders/table {:query (q/query (q/where (q/> orders/total 10))
                                                    (q/order-by orders/id))
                                    :with  [(q/with order-items/table)]}))

  Options: :as (result key), :fk (foreign key name), :kind (:many / :one,
  for self-references), :query (fragment for the related rows), :with
  (nested relations, made with `with`)."
  ([table] (with table nil))
  ([table {:keys [with] :as opts}]
   {:clooq/with [(cond-> (merge {:table table} (dissoc opts :with))
                   (seq with) (assoc :with (vec (mapcat :clooq/with with))))]}))

(defn on-conflict [& cols] {:on-conflict (vec cols)})
(defn do-nothing [] {:do-nothing true})
(defn do-update-set [& cols] {:do-update-set (vec cols)})

;; ---------------------------------------------------------------------------
;; Expressions (checked eagerly)

(defn- checked [form] (throw-problems (expr-problems form)) form)

(defn =    [a b] (checked [:= a b]))
(defn not= [a b] (checked [:<> a b]))
(defn <    [a b] (checked [:< a b]))
(defn >    [a b] (checked [:> a b]))
(defn <=   [a b] (checked [:<= a b]))
(defn >=   [a b] (checked [:>= a b]))

(defn and [& xs] (let [xs (remove nil? xs)]
                   (case (c/count xs) 0 nil 1 (first xs) (into [:and] xs))))
(defn or  [& xs] (let [xs (remove nil? xs)]
                   (case (c/count xs) 0 nil 1 (first xs) (into [:or] xs))))
(defn not [x] [:not x])

(defn is-null  [x] [:is x nil])
(defn not-null [x] [:is-not x nil])

(defn in
  "x IN (values...) or x IN (subquery map)."
  [x coll] (checked [:in x (if (map? coll) coll (vec coll))]))
(defn not-in [x coll] (checked [:not-in x (if (map? coll) coll (vec coll))]))
(defn like   [x pattern] (checked [:like x pattern]))
(defn ilike  [x pattern] (checked [:ilike x pattern]))
(defn between [x lo hi] (checked [:between x lo hi]))
(defn exists [subquery] [:exists subquery])

(defn count
  ([] [:count :*])
  ([x] [:count x]))
(defn count-distinct [x] [:count [:distinct x]])
(defn sum [x] [:sum x])
(defn avg [x] [:avg x])
(defn min [x] [:min x])
(defn max [x] [:max x])
(defn coalesce [& xs] (into [:coalesce] xs))

(defn as
  "Alias an expression in a selection: (q/as (q/count) :n). Plain data:
  [:clooq/as expr alias], rendered as HoneySQL's [expr alias]."
  [x alias] [:clooq/as x (keyword (name alias))])

(defn call "Arbitrary SQL function call." [f & args] (into [(keyword (name f))] args))
(defn raw "Raw SQL fragment (escape hatch, not validated)." [sql] [:raw sql])
(defn param
  "Named parameter of a prepared query, bound with {:params {k value}}."
  [k] [:param k])

(defn on-fk
  "Join condition derived from a foreign key between tables `a` and `b`
  (either direction; for self-references `a` is the referencing side).
  Pass `fk-name` when several foreign keys connect the two tables."
  ([a b] (on-fk a b nil))
  ([a b fk-name]
   (let [refs? (fn [to fk]
                 (c/and (c/= (:name to) (get-in fk [:references :table]))
                        (c/= (:schema to) (get-in fk [:references :schema]))
                        (c/or (nil? fk-name) (c/= (name fk-name) (:name fk)))))
         found (concat (for [fk (:foreign-keys a) :when (refs? b fk)] [a b fk])
                       (when (c/not= (:name a) (:name b))
                         (for [fk (:foreign-keys b) :when (refs? a fk)] [b a fk])))]
     (case (c/count found)
       0 (throw (ex-info (str "No foreign key between " (s/qualifier a) " and " (s/qualifier b))
                         {:clooq/error :no-foreign-key}))
       1 (let [[from to fk] (first found)]
           (apply and (map (fn [fc tc] (= (s/col from fc) (s/col to tc)))
                           (:columns fk) (get-in fk [:references :columns]))))
       (throw (ex-info (str "Several foreign keys between " (s/qualifier a) " and " (s/qualifier b)
                            ": " (str/join ", " (map (comp :name last) found))
                            " — pass the fk name")
                       {:clooq/error :ambiguous-foreign-key}))))))