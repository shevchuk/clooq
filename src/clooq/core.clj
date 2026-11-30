(ns clooq.core
  "Schema-aware SQL on top of HoneySQL.

  A clooq query is just a HoneySQL map in which generated schema objects
  (tables and columns from `clooq.schema`) may appear wherever HoneySQL
  accepts a table or column. Queries can be written either with the
  helpers in this namespace or as plain data — both are validated the
  same way by `validate!` / `format`:

    * column/value type compatibility in comparisons, IN, BETWEEN, LIKE;
    * `= nil` comparisons (use `is-null`);
    * columns used without their table in FROM/JOIN (scope);
    * INSERT/UPDATE assignments: types, NULL into NOT NULL columns,
      unknown columns, missing required columns.

  Operator helpers validate eagerly, so mistakes fail at the call site."
  (:refer-clojure :exclude [= not= < > <= >= and or not count min max
                            update set format group-by])
  (:require [clojure.core :as c]
            [clojure.string]
            [honey.sql :as hsql]
            [next.jdbc :as jdbc]
            [clooq.schema :as s]))

;; ---------------------------------------------------------------------------
;; Rendering schema objects to HoneySQL

(def ^:private bare-column-clauses
  "Clauses that name target columns, which SQL requires unqualified. Only the
  names themselves are bare: expressions inside these clauses (a DO UPDATE
  value or WHERE) keep their qualifiers, because there PostgreSQL sees both
  the target row and EXCLUDED and rejects a bare column as ambiguous."
  #{:on-conflict :columns :do-update-set :on-duplicate-key-update})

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

(defn- expr
  "Mark a DSL expression vector. In a SELECT list HoneySQL reads a 2-element
  vector as [expr alias], so (q/count) => [:count :*] would render as
  `count AS *`; marked expressions are wrapped as [expr] when rendered."
  [v]
  (vary-meta v assoc ::expr true))

(def ^:private selection-clauses #{:select :select-distinct :returning})

(defn- wrap-selection [items]
  (if (sequential? items)
    (mapv #(if (c/and (vector? %) (::expr (meta %))) [%] %) items)
    items))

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

(defn ->honey
  "Replace clooq schema objects in `x` with plain HoneySQL data.
  Columns used as map keys (e.g. in :set / :values rows) and the target
  columns of ON CONFLICT / DO UPDATE SET become bare column names;
  elsewhere they are qualified with their table or alias."
  [x]
  (cond
    (s/column? x) (column-kw x)
    (s/table? x) (table-ref x)
    (map? x) (into {}
                   (map (fn [[k v]]
                          (let [v  (if (contains? selection-clauses k) (wrap-selection v) v)
                                v' (if (contains? bare-column-clauses k) (bare-names v) (->honey v))]
                            [(if (s/column? k) (keyword (:name k)) k)
                             (if (c/= :values k) (fill-defaults v') v')])))
                   x)
    (vector? x) (mapv ->honey x)
    (seq? x) (doall (map ->honey x))
    :else x))

;; ---------------------------------------------------------------------------
;; Type checking

(defn- show [x]
  (cond
    (s/column? x) (str (s/qualifier x) "." (:name x))
    (s/table? x) (s/qualifier x)
    :else (pr-str (->honey x))))

(defn expr-group
  "Infer the logical type group of an expression, :null for literal nil,
  nil when unknown."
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

(defn- describe-operand [x g]
  (str (show x) " is "
       (if (s/column? x)
         (str (name (:type x)) (when g (str " (" (name g) ")")))
         (if g (name g) "of unknown type"))))

(defn- check-enum-value!
  "If `col` is an enum column and `v` a string literal, `v` must be one of
  its labels."
  [col v]
  (when (c/and (s/column? col) (c/= :enum (:type col)) (string? v)
               (seq (:enum-values col))
               (c/not (some #{v} (:enum-values col))))
    (throw (ex-info (str "Invalid value " (pr-str v) " for enum column " (show col)
                         "; allowed: " (clojure.string/join ", " (:enum-values col)))
                    {:clooq/error :invalid-enum-value
                     :column (show col) :value v :allowed (:enum-values col)}))))

(defn- check-pair! [form a b]
  (let [ga (expr-group a)
        gb (expr-group b)]
    (when (c/and (c/not= ga :null) (c/not= gb :null) (c/not (s/compatible? ga gb)))
      (throw (ex-info (str "Type mismatch in " (show form) ": "
                           (describe-operand a ga) ", but " (describe-operand b gb))
                      {:clooq/error :type-mismatch
                       :form (->honey form)
                       :left-type ga :right-type gb})))
    (check-enum-value! a b)
    (check-enum-value! b a)))

(def ^:private comparison-ops #{:= :<> :!= :< :> :<= :>=})

(defn check-expr!
  "Validate a single HoneySQL expression vector (not recursive)."
  [form]
  (when (c/and (vector? form) (keyword? (first form)))
    (let [[op a b] form]
      (cond
        (contains? comparison-ops op)
        (do (when (c/and (contains? #{:= :<> :!=} op) (c/or (nil? a) (nil? b)))
              (throw (ex-info (str "Comparison with NULL in " (show form)
                                   " is never true in SQL; use (q/is-null x) or (q/not-null x)")
                              {:clooq/error :null-comparison :form (->honey form)})))
            (check-pair! form a b))

        (contains? #{:in :not-in} op)
        (when (c/and (sequential? b) (c/not (keyword? (first b))))
          (doseq [v b]
            (when (nil? v)
              (throw (ex-info (str "NULL inside IN list in " (show form)
                                   " never matches; use (q/is-null x)")
                              {:clooq/error :null-comparison :form (->honey form)})))
            (check-pair! form a v)))

        (contains? #{:like :ilike :not-like :not-ilike} op)
        (if (c/and (s/column? a) (c/= :enum (:type a)))
          (throw (ex-info (str "LIKE is not defined for enum column " (show a)
                               "; compare with = / q/in, or cast it to text")
                          {:clooq/error :type-mismatch :form (->honey form)}))
          (check-pair! form a ""))

        (c/= :between op)
        (doseq [v (rest (rest form))] (check-pair! form a v))))))

(defn literal-seq?
  "A vector of values (not a HoneySQL expression like [:now] / [:raw ...])."
  [v]
  (c/and (vector? v)
         (c/or (empty? v) (c/not (c/or (keyword? (first v)) (symbol? (first v)))))))

(defn- literal-value?
  "Is `v` a literal (array/json data) for `col` rather than an expression?"
  [col v]
  (case (:type col)
    :array (literal-seq? v)
    (:json :jsonb) (c/or (map? v) (literal-seq? v))
    false))

(defn array-cast-type
  "SQL array type of an array column for CAST: _int4 -> int4[],
  \"billing\".\"_state\" -> \"billing\".\"state\"[], H2 INTEGER ARRAY as is."
  [col]
  (let [t (str (:db-type col))]
    (cond
      (clojure.string/starts-with? t "_") (str (subs t 1) "[]")
      (clojure.string/includes? t ".\"_") (str (clojure.string/replace t ".\"_" ".\"") "[]")
      :else t)))

(defn- check-array-elements! [col v]
  (let [eg (s/type-group (:element-type col))]
    (doseq [e v :when (some? e)]
      (let [g (expr-group e)]
        (when-not (s/compatible? eg g)
          (throw (ex-info (str "Type mismatch in array for " (show col) ": elements are "
                               (some-> (:element-type col) name) ", but " (pr-str e) " is "
                               (if g (name g) "of unknown type"))
                          {:clooq/error :type-mismatch :column (show col)})))
        (when (c/and (c/= :enum (:element-type col)) (string? e) (seq (:enum-values col))
                     (c/not (some #{e} (:enum-values col))))
          (throw (ex-info (str "Invalid value " (pr-str e) " in enum array " (show col)
                               "; allowed: " (clojure.string/join ", " (:enum-values col)))
                          {:clooq/error :invalid-enum-value :column (show col) :value e})))))))

(defn- check-assign! [col v]
  (when (c/and (c/= :array (:type col)) (literal-seq? v))
    (check-array-elements! col v))
  (if (nil? v)
    (when-not (:nullable? col)
      (throw (ex-info (str "Cannot assign NULL to NOT NULL column " (show col))
                      {:clooq/error :null-into-not-null :column (show col)})))
    (let [cg (s/type-group (:type col))
          vg (if (literal-value? col v) nil (expr-group v))]
      (when-not (s/compatible? cg vg)
        (throw (ex-info (str "Type mismatch assigning to " (show col) ": "
                             (describe-operand col cg) ", but value " (describe-operand v vg))
                        {:clooq/error :type-mismatch :column (show col)
                         :left-type cg :right-type vg})))
      (check-enum-value! col v)
      (when (c/and (string? v) (:size col) (c/> (c/count v) (:size col)))
        (throw (ex-info (str "Value too long for " (show col) " " (s/sql-type col)
                             ": " (c/count v) " characters")
                        {:clooq/error :value-too-long :column (show col)
                         :size (:size col) :length (c/count v)}))))))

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
   (mapcat #(take-nth 2 (get q %)) join-clauses)))

(defn- target-table
  "The Table record targeted by INSERT/UPDATE, if any."
  [q]
  (let [t (c/or (:insert-into q) (:update q))
        t (if (vector? t) (first t) t)]
    (when (s/table? t) t)))

(defn- resolve-target-column [table k]
  (cond
    (nil? table) (when (s/column? k) k)
    (s/column? k)
    (if (c/and (c/= (:table k) (:name table)) (c/= (:schema k) (:schema table)))
      k
      (throw (ex-info (str "Column " (show k) " does not belong to table " (s/qualifier table))
                      {:clooq/error :foreign-column :column (show k)})))
    :else (s/col table k)))

(defn- check-required-columns! [table row]
  (let [given (into #{} (map #(if (s/column? %) (:name %) (name %))) (keys row))
        missing (for [col (s/columns table)
                      :when (c/and (c/not (:nullable? col))
                                   (c/not (:has-default? col))
                                   (c/not (:auto-increment? col))
                                   (c/not (contains? given (:name col))))]
                  (:name col))]
    (when (seq missing)
      (throw (ex-info (str "INSERT into " (s/qualifier table)
                           " is missing required (NOT NULL, no default) columns: "
                           (clojure.string/join ", " missing))
                      {:clooq/error :missing-required-columns
                       :table (s/qualifier table) :columns (vec missing)})))))

(declare validate-query!)

(defn- walk-expr! [x scope]
  (cond
    (s/column? x)
    (when (c/and (seq scope) (c/not (contains? scope (s/qualifier x))))
      (throw (ex-info (str "Column " (show x) " is used, but " (s/qualifier x)
                           " is not in FROM/JOIN (in scope: "
                           (clojure.string/join ", " (sort scope)) ")")
                      {:clooq/error :column-not-in-scope
                       :column (show x) :scope scope})))
    (s/table? x) nil
    (map? x) (validate-query! x scope)
    (vector? x) (do (check-expr! x) (run! #(walk-expr! % scope) x))
    (seq? x) (run! #(walk-expr! % scope) x)
    :else nil))

(defn- validate-query! [q outer-scope]
  (let [scope  (into outer-scope (mapcat ref-qualifiers) (query-refs q))
        target (target-table q)]
    (doseq [[k v] q]
      (case k
        :set
        (doseq [[ck cv] v]
          (let [col (resolve-target-column target ck)]
            (when col
              (walk-expr! col scope)
              (check-assign! col cv))
            (when-not (literal-value? col cv) (walk-expr! cv scope))))

        :values
        (doseq [row (as-seq v)]
          (if (map? row)
            (do (when (c/and target (:insert-into q)) (check-required-columns! target row))
                (doseq [[ck cv] row]
                  (let [col (resolve-target-column target ck)]
                    (when col (check-assign! col cv))
                    (when-not (literal-value? col cv) (walk-expr! cv scope)))))
            (walk-expr! row scope)))

        (:on-conflict :columns :do-update-set :on-duplicate-key-update)
        nil

        (walk-expr! v scope)))))

(defn validate!
  "Validate a clooq/HoneySQL query map (see ns docstring). Returns the
  query unchanged or throws ex-info with a :clooq/error key."
  [q]
  (if (map? q)
    (validate-query! q #{})
    (walk-expr! q #{}))
  q)

;; ---------------------------------------------------------------------------
;; Literal coercion by column type
;;
;; Where a literal meets a column of a known type, render it so the
;; database accepts it regardless of how the driver types the parameter:
;;   enum  + string        -> CAST(? AS mood)          (pgjdbc sends varchar)
;;   array + vector        -> CAST(ARRAY[?, ?] AS int4[])
;;   json  + map/vector/str -> CAST(? AS jsonb)         (needs clooq.types to
;;                                                      serialize maps/vectors)

(deftype JsonParam [value]
  Object
  (equals [_ other] (c/and (instance? JsonParam other) (c/= value (.-value ^JsonParam other))))
  (hashCode [_] (hash value))
  (toString [_] (str "#clooq/json " (pr-str value))))

(defmethod print-method JsonParam [p ^java.io.Writer w]
  (.write w (str p)))

(defn- coerce-value [col v]
  (let [t (:type col)]
    (cond
      (c/not (c/and (s/column? col) (:db-type col))) v
      (c/and (c/= :enum t) (string? v))
      [:cast v [:raw (:db-type col)]]
      (c/and (c/= :array t) (literal-seq? v))
      [:cast [:array v] [:raw (array-cast-type col)]]
      (c/and (contains? #{:json :jsonb} t) (string? v))
      [:cast v [:raw (:db-type col)]]
      (c/and (contains? #{:json :jsonb} t) (c/or (map? v) (literal-seq? v)))
      [:cast [:lift (->JsonParam v)] [:raw (:db-type col)]]
      :else v)))

(declare coerce-literals)

(defn- coerce-compare [form]
  (if (c/and (vector? form) (keyword? (first form)))
    (let [[op a b] form]
      (cond
        (contains? comparison-ops op)
        (c/assoc form 1 (coerce-value b a) 2 (coerce-value a b))
        (c/and (contains? #{:in :not-in} op) (literal-seq? b))
        (c/assoc form 2 (mapv #(coerce-value a %) b))
        (c/= :between op)
        (into [op a] (map #(coerce-value a %)) (drop 2 form))
        :else form))
    form))

(defn- coerce-assignments [m target]
  (into {} (map (fn [[k v]]
                  (let [col (try (resolve-target-column target k) (catch Exception _ nil))
                        v'  (if col (coerce-value col v) v)]
                    [k (if (identical? v v') (coerce-literals v target) v')])))
        m))

(defn- coerce-literals [x target]
  (cond
    (c/or (s/column? x) (s/table? x)) x
    (map? x)
    (let [t (c/or (target-table x) target)]
      (into {} (map (fn [[k v]]
                      [k (case k
                           :set (coerce-assignments v t)
                           :values (if (c/and (sequential? v) (every? map? v))
                                     (mapv #(coerce-assignments % t) v)
                                     (coerce-literals v t))
                           (coerce-literals v t))]))
            x))
    (vector? x) (with-meta (coerce-compare (mapv #(coerce-literals % target) x)) (meta x))
    (seq? x) (doall (map #(coerce-literals % target) x))
    :else x))

(defn format
  "Validate `q` and render it to [sql & params] via `honey.sql/format`.
  `opts` are passed to HoneySQL (e.g. {:dialect :ansi :quoted true})."
  ([q] (format q nil))
  ([q opts]
   (validate! q)
   (hsql/format (->honey (coerce-literals q nil)) opts)))

;; ---------------------------------------------------------------------------
;; Query composition

(def ^:private concat-clauses
  #{:select :select-distinct :from :join :left-join :right-join :inner-join :full-join
    :cross-join :group-by :order-by :returning :with :values})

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

(defn- expand-selection [cols]
  (into [] (mapcat #(if (s/table? %) (s/columns %) [%]))
        (if (c/or (vector? cols) (seq? cols)) cols [cols])))

(defn select
  "SELECT `cols` (a vector of columns/expressions; a Table expands to all
  of its columns) merged with the given clause fragments."
  [cols & clauses]
  (apply query {:select (expand-selection cols)} clauses))

(defn select-distinct [cols & clauses]
  (apply query {:select-distinct (expand-selection cols)} clauses))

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

(defn order-by
  "(order-by users/created-at :desc users/id) — a direction keyword
  applies to the preceding expression."
  [& args]
  {:order-by (loop [xs args acc []]
               (if (empty? xs)
                 acc
                 (let [[x y] xs]
                   (if (contains? #{:asc :desc} y)
                     (recur (drop 2 xs) (conj acc [x y]))
                     (recur (rest xs) (conj acc x))))))})

(defn limit [n] {:limit n})
(defn offset [n] {:offset n})
(defn returning [& cols] {:returning (expand-selection (vec cols))})

(defn with-cte
  "WITH name AS (query) fragment."
  [cte-name q]
  {:with [[(keyword (name cte-name)) q]]})

;; DML

(defn insert-into
  "INSERT INTO `table` the given row map (or seq of row maps). Keys may be
  columns of `table` or keywords. Validated eagerly."
  [table rows & clauses]
  (let [rows (if (map? rows) [rows] (vec rows))]
    (validate! (apply query {:insert-into table :values rows} clauses))))

(defn set
  "SET fragment for `update`: {users/email \"x\" users/age 30}."
  [m]
  (doseq [[k v] m] (when (s/column? k) (check-assign! k v)))
  {:set m})

(defn update [table & clauses]
  (validate! (apply query {:update table} clauses)))

(defn delete-from [table & clauses]
  (validate! (apply query {:delete-from table} clauses)))

(defn on-conflict [& cols] {:on-conflict (vec cols)})
(defn do-nothing [] {:do-nothing true})
(defn do-update-set [& cols] {:do-update-set (vec cols)})

;; ---------------------------------------------------------------------------
;; Expressions (validated eagerly)

(defn- checked [form] (check-expr! form) (expr form))

(defn =    [a b] (checked [:= a b]))
(defn not= [a b] (checked [:<> a b]))
(defn <    [a b] (checked [:< a b]))
(defn >    [a b] (checked [:> a b]))
(defn <=   [a b] (checked [:<= a b]))
(defn >=   [a b] (checked [:>= a b]))

(defn and [& xs] (let [xs (remove nil? xs)]
                   (case (c/count xs) 0 nil 1 (first xs) (expr (into [:and] xs)))))
(defn or  [& xs] (let [xs (remove nil? xs)]
                   (case (c/count xs) 0 nil 1 (first xs) (expr (into [:or] xs)))))
(defn not [x] (expr [:not x]))

(defn is-null  [x] (expr [:is x nil]))
(defn not-null [x] (expr [:is-not x nil]))

(defn in
  "x IN (values...) or x IN (subquery map)."
  [x coll] (checked [:in x (if (map? coll) coll (vec coll))]))
(defn not-in [x coll] (checked [:not-in x (if (map? coll) coll (vec coll))]))
(defn like   [x pattern] (checked [:like x pattern]))
(defn ilike  [x pattern] (checked [:ilike x pattern]))
(defn between [x lo hi] (checked [:between x lo hi]))
(defn exists [subquery] (expr [:exists subquery]))

(defn count
  ([] (expr [:count :*]))
  ([x] (expr [:count x])))
(defn count-distinct [x] (expr [:count [:distinct x]]))
(defn sum [x] (expr [:sum x]))
(defn avg [x] (expr [:avg x]))
(defn min [x] (expr [:min x]))
(defn max [x] (expr [:max x]))
(defn coalesce [& xs] (expr (into [:coalesce] xs)))

(defn as
  "Alias an expression in a selection: (q/as (q/count) :n)."
  [x alias] [x (keyword (name alias))])

(defn call "Arbitrary SQL function call." [f & args] (expr (into [(keyword (name f))] args)))
(defn raw "Raw SQL fragment (escape hatch, not validated)." [sql] (expr [:raw sql]))
(defn param "Named parameter, supplied via {:params {...}} format option." [k] (expr [:param k]))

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
                            ": " (clojure.string/join ", " (map (comp :name last) found))
                            " — pass the fk name")
                       {:clooq/error :ambiguous-foreign-key}))))))

;; ---------------------------------------------------------------------------
;; Execution via next.jdbc

(def ^:private clooq-opts [:format :validate? :keys])

(defn- validate-result [q result opts one?]
  (if (c/and (:validate? opts) (map? q) (c/or (:select q) (:select-distinct q)))
    ((requiring-resolve 'clooq.malli/validate-result!)
     q result (assoc (select-keys opts [:keys]) :one? one?))
    result))

(defn execute!
  "Format (with validation) and run `q` via next.jdbc. `opts` are next.jdbc
  options plus:
    :format     HoneySQL format options
    :validate?  check the rows against the query's inferred result schema
                (clooq.malli; read with the clooq.types builder)
    :keys       :qualified (default) | :unqualified — key style of the
                builder, for :validate?"
  ([connectable q] (execute! connectable q {}))
  ([connectable q opts]
   (-> (jdbc/execute! connectable (format q (:format opts)) (apply dissoc opts clooq-opts))
       (as-> rows (validate-result q rows opts false)))))

(defn execute-one!
  "Like `execute!`, returning the first row (or nil)."
  ([connectable q] (execute-one! connectable q {}))
  ([connectable q opts]
   (-> (jdbc/execute-one! connectable (format q (:format opts)) (apply dissoc opts clooq-opts))
       (as-> row (validate-result q row opts true)))))
