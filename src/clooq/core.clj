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
  (:import (java.util.concurrent ConcurrentHashMap)))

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

(defn ->honey
  "Replace clooq schema values in `x` with plain HoneySQL data. Columns used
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

(defn expr-group
  "Logical type group of an expression, :null for literal nil, nil when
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

(defn literal-seq?
  "A vector of values (not a HoneySQL expression like [:now] / [:raw ...])."
  [v]
  (c/and (vector? v)
         (c/or (empty? v) (c/not (c/or (keyword? (first v)) (symbol? (first v)))))))

(defn- param-form? [x] (c/and (vector? x) (c/= :param (first x))))

(defn- literal-for?
  "Is `v` a literal value for column `col` (as opposed to an expression,
  a column, a subquery or a parameter)?"
  [col v]
  (case (:type col)
    :array (literal-seq? v)
    (:json :jsonb) (c/or (map? v) (literal-seq? v)
                         (c/not (c/or (vector? v) (keyword? v) (symbol? v) (s/column? v))))
    (c/not (c/or (vector? v) (map? v) (keyword? v) (symbol? v) (s/column? v)))))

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

(defn- pair-problems [form a b]
  (let [ga (expr-group a)
        gb (expr-group b)]
    (concat
     (when (c/and (c/not= ga :null) (c/not= gb :null) (c/not (s/compatible? ga gb)))
       [(problem :type-mismatch
                 (str "Type mismatch in " (show form) ": "
                      (describe-operand a ga) ", but " (describe-operand b gb))
                 :form (->honey form) :left-type ga :right-type gb)])
     (enum-problems a b)
     (enum-problems b a))))

(def ^:private comparison-ops #{:= :<> :!= :< :> :<= :>=})

(defn expr-problems
  "Problems of a single HoneySQL expression vector (not recursive)."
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

(defn- too-long? [col v]
  (c/and (string? v) (:size col) (c/> (c/count v) (:size col))))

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
                  (str "Value too long for " (show col) " " (s/sql-type col) ": " (c/count v) " characters")
                  :column (show col) :size (:size col) :length (c/count v))]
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
      (when-not (s/compatible? cg vg)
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
   (mapcat #(take-nth 2 (get q %)) join-clauses)))

(defn- target-table
  "The Table targeted by INSERT/UPDATE, if any."
  [q]
  (let [t (c/or (:insert-into q) (:update q))
        t (if (vector? t) (first t) t)]
    (when (s/table? t) t)))

(defn- find-column
  "Column of `table` named by keyword/string `k`: exact name, or the same
  name in another key style (:users/created-at, :createdAt, ...)."
  [table k]
  (let [n (name k)]
    (c/or (get (:columns table) n)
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
    (vector? x) (concat (expr-problems x) (mapcat #(walk-problems % scope) x))
    (seq? x) (mapcat #(walk-problems % scope) x)
    :else nil))

(defn- assignment-problems [target scope m]
  (mapcat (fn [[ck cv]]
            (let [[col p] (target-column target ck)]
              (concat (when p [p])
                      (when col (concat (walk-problems col scope) (assign-problems col cv)))
                      (when-not (c/and col (literal-for? col cv)) (walk-problems cv scope)))))
          m))

(defn- relation-problems
  "Problems of the q/with relations of `q`: each must resolve to one
  foreign key, and the related query must be valid itself."
  [q specs]
  (let [parent (rel/parent-table q)]
    (mapcat (fn [spec]
              (let [{:keys [relation problem]} (rel/resolve-relation parent spec)]
                (if problem
                  [problem]
                  (query-problems (rel/child-query relation) #{}))))
            specs)))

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
                (:on-conflict :columns :do-update-set :on-duplicate-key-update) nil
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
;;   array + vector      -> CAST(ARRAY[?, ?] AS int4[])
;;   json  + data        -> CAST(? AS jsonb)              (json text)
;;   other               -> the encoded value (Instant -> OffsetDateTime, ...)
;; Named parameters next to such columns get the cast, and remember the
;; column so their value is encoded when bound.

(defn array-cast-type
  "SQL array type of an array column for CAST: _int4 -> int4[],
  \"billing\".\"_state\" -> \"billing\".\"state\"[], H2 INTEGER ARRAY as is."
  [col]
  (let [t (str (:db-type col))]
    (cond
      (str/starts-with? t "_") (str (subs t 1) "[]")
      (str/includes? t ".\"_") (str (str/replace t ".\"_" ".\"") "[]")
      :else t)))

(defn- cast-type [col]
  (case (:type col)
    :array (array-cast-type col)
    (:enum :json :jsonb) (:db-type col)
    nil))

(defn- coerce-value [col v params]
  (cond
    (c/not (s/column? col)) v
    (param-form? v)
    (do (vswap! params assoc (second v) col)
        (if-let [t (c/and (:db-type col) (cast-type col))] [:cast v [:raw t]] v))
    (nil? v) v
    (c/not (literal-for? col v)) v
    :else
    (let [v' ((cm/column-encoder col) v)
          t  (c/and (:db-type col) (cast-type col))]
      (cond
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
                    [k (if (identical? v v') (coerce* v target params) v')])))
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
                           :values (if (c/and (sequential? v) (every? map? v))
                                     (mapv #(coerce-assignments % t params) v)
                                     (coerce* v t params))
                           (coerce* v t params))]))
            x))
    (vector? x) (coerce-compare (mapv #(coerce* % target params) x) params)
    (seq? x) (doall (map #(coerce* % target params) x))
    :else x))

(defn coerce-with-params
  "[coerced-query {param-name column}]: see `coerce`."
  [q]
  (let [params (volatile! {})
        q'     (coerce* q nil params)]
    [q' @params]))

(defn coerce
  "Encode the literals of `q` for the columns they meet (see above)."
  [q]
  (first (coerce-with-params q)))

;; ---------------------------------------------------------------------------
;; Render

(defn render
  "Render a (validated, coerced) query to [sql & params] with HoneySQL.
  `opts` are HoneySQL format options."
  ([q] (render q nil))
  ([q opts] (hsql/format (->honey q) opts)))

(defn format
  "validate! + coerce + render."
  ([q] (format q nil))
  ([q opts] (render (coerce (validate! q)) opts)))

;; ---------------------------------------------------------------------------
;; Prepare: compile once, run many

(defn pg-array-literal
  "PostgreSQL array text for a vector of (encoded) values: {\"a\",NULL}."
  [v]
  (str "{"
       (str/join "," (map (fn [e]
                            (cond
                              (nil? e) "NULL"
                              (sequential? e) (pg-array-literal e)
                              :else (str "\"" (-> (str e) (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")) "\"")))
                          v))
       "}"))

(defn- param-encoder [col]
  (let [encode (cm/column-encoder col)]
    (if (c/= :array (:type col))
      (fn [v] (some-> v encode pg-array-literal))
      encode)))

(deftype ^:private ParamRef [k])

(defrecord Prepared [query sql params bindings result-keys result-opts])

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
         refs      (into {} (map (fn [k] [k (->ParamRef k)])) names)
         [sql & ps] (render q' (c/update (:format opts) :params merge refs))
         bindings  (vec (keep-indexed (fn [i p]
                                        (when (instance? ParamRef p)
                                          (let [k (.-k ^ParamRef p)]
                                            [i k (some-> (get param-cols k) param-encoder)])))
                                      ps))
         ropts     (select-keys opts [:keys :overrides])
         cols      (when (cm/returns-rows? q) (cm/result-columns q ropts))]
     (->Prepared q sql (vec ps) bindings
                 (when (c/and cols (c/not-any? :star? cols)) (mapv :key cols))
                 ropts))))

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

(defonce ^:private prepared-cache (ConcurrentHashMap.))

(defn- prepared-for [q opts]
  (if (prepared? q)
    q
    (cm/cached prepared-cache [q (:format opts) (:keys opts) (:overrides opts)]
               #(prepare q opts))))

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
                                      (:result-keys p)))))

(defn- run-plain [connectable q opts]
  (let [p (prepared-for q opts)]
    (finish p (jdbc/execute! connectable (bind p (:params opts)) (jdbc-opts p opts))
            (dissoc opts :validate?) false)))

;; Relations (q/with): one query per relation, related rows attached by FK

(def ^:private link-chunk
  "Link values per related query (keeps parameter counts well below driver limits)."
  1000)

(defn- with-link-columns
  "Ensure `cols` are selected by `q`; [q' keys-to-strip] — added columns are
  removed from the rows afterwards, so rows keep the shape asked for."
  [q cols k]
  (let [selected (into #{} (keep #(when (s/column? %) [(:table %) (:name %)]))
                       (c/or (:select q) (:select-distinct q)))
        missing  (remove #(contains? selected [(:table %) (:name %)]) cols)]
    [(if (seq missing)
       (if (:select-distinct q)
         (c/update q :select-distinct into missing)
         (c/update q :select (fnil into []) missing))
       q)
     (mapv #(rel/link-key k %) missing)]))

(declare run-rows)

(defn- attach-relation [connectable parent rows relation opts]
  (let [k          (keys/strategy (:keys opts))
        {:keys [kind parent-cols child-cols child]} relation
        pkeys      (mapv #(rel/link-key k (s/col parent %)) parent-cols)
        tuples     (into [] (comp (map (fn [row] (mapv #(get row %) pkeys)))
                                  (remove #(some nil? %))
                                  (c/distinct))
                         rows)
        child-link (mapv #(s/col child %) child-cols)
        ckeys      (mapv #(rel/link-key k %) child-link)
        [cq strip] (with-link-columns (rel/child-query relation) child-link k)
        children   (into [] (mapcat (fn [chunk]
                                      (run-rows connectable
                                                (c/update cq :where
                                                          (fn [w] (let [l (rel/link-condition child-link chunk)]
                                                                    (if w [:and w l] l))))
                                                opts)))
                         (partition-all link-chunk tuples))
        groups     (c/group-by (fn [row] (mapv #(get row %) ckeys)) children)
        rkey       (rel/result-key parent relation k)]
    (mapv (fn [row]
            (let [kids (map #(apply dissoc % strip) (get groups (mapv #(get row %) pkeys)))]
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
          links     (c/distinct (mapcat (fn [r] (map #(s/col parent %) (:parent-cols r))) relations))
          [q' strip] (with-link-columns (dissoc q :clooq/with) links k)
          rows      (run-plain connectable q' opts)]
      (mapv #(apply dissoc % strip)
            (reduce (fn [rows r] (attach-relation connectable parent rows r opts)) rows relations)))
    (run-plain connectable q opts)))

(defn- relations-query [q]
  (let [query (if (prepared? q) (:query q) q)]
    (when (c/and (map? query) (seq (:clooq/with query))) query)))

(defn execute!
  "Run a query map or a Prepared. Rows are decoded into application values
  (java.time, json data, vectors) with the query's inferred result schema;
  relations added with `with` are fetched and attached.

  Options: next.jdbc options plus
    :params     values of named parameters
    :keys       key strategy of result rows (clooq.keys)
    :overrides  {column malli-schema}
    :decode?    false to get the values as read from JDBC
    :validate?  check rows against the inferred schema (throws :invalid-result)
    :format     HoneySQL format options (query maps only)"
  ([connectable q] (execute! connectable q {}))
  ([connectable q opts]
   (if-let [query (relations-query q)]
     (let [rows (run-rows connectable (validate! query) opts)]
       (if (:validate? opts)
         (cm/validate-result! query rows (select-keys opts [:keys :overrides]))
         rows))
     (let [p (prepared-for q opts)]
       (finish p (jdbc/execute! connectable (bind p (:params opts)) (jdbc-opts p opts)) opts false)))))

(defn execute-one!
  "Like `execute!`, returning the first row (or nil)."
  ([connectable q] (execute-one! connectable q {}))
  ([connectable q opts]
   (if-let [query (relations-query q)]
     (let [row (first (run-rows connectable (validate! query) opts))]
       (if (:validate? opts)
         (cm/validate-result! query row (assoc (select-keys opts [:keys :overrides]) :one? true))
         row))
     (let [p (prepared-for q opts)]
       (finish p (jdbc/execute-one! connectable (bind p (:params opts)) (jdbc-opts p opts)) opts true)))))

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

(defn order-by
  "(order-by users/created-at :desc users/id) — a direction keyword
  applies to the preceding expression."
  [& args]
  {:order-by (loop [xs args acc []]
               (if (empty? xs)
                 acc
                 (let [[x y] xs]
                   (cond
                     (contains? #{:asc :desc} y) (recur (drop 2 xs) (conj acc [x y]))
                     (vector? x) (recur (rest xs) (conj acc [x]))
                     :else (recur (rest xs) (conj acc x))))))})

(defn limit [n] {:limit n})
(defn offset [n] {:offset n})
(defn returning [& cols] {:returning (selection (vec cols))})

(defn with-cte
  "WITH name AS (query) fragment."
  [cte-name q]
  {:with [[(keyword (name cte-name)) q]]})

;; DML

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
