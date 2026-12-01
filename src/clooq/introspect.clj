(ns clooq.introspect
  "Read database structure via JDBC DatabaseMetaData into plain EDN:

  {:tables [{:name \"users\" :schema nil :type :table   ; or :view, :materialized-view, :foreign-table
             :columns [{:name \"id\" :type :bigint :db-type \"int8\"
                        :nullable? false :primary-key? true
                        :has-default? true :auto-increment? true}]
             :primary-key [\"id\"]
             :foreign-keys [{:name \"orders_user_id_fkey\" :columns [\"user_id\"]
                             :references {:schema nil :table \"users\" :columns [\"id\"]}}]}]}

  The result also carries :format-version (see `format-version`).

  Schemas listed in :default-schemas (public by default) are normalized to
  nil so generated SQL doesn't qualify them."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [clooq.schema :as s])
  (:import (java.sql DatabaseMetaData ResultSet)))

(def ^:private system-schemas
  #{"information_schema" "pg_catalog" "pg_toast" "sys" "mysql" "performance_schema"})

(def default-schemas
  "Schemas rendered unqualified. Only PostgreSQL's default: a schema named
  main or dbo is an ordinary schema there."
  #{"public"})

(def default-table-types
  "JDBC table types read unless :table-types says otherwise."
  ["TABLE" "PARTITIONED TABLE" "VIEW"])

(def format-version
  "Version of the snapshot format written by `introspect`; bumped when the
  meaning of stored data changes."
  1)

(defn- rs->maps [^ResultSet r]
  (with-open [r r]
    (let [md (.getMetaData r)
          n  (.getColumnCount md)
          ks (mapv #(keyword (str/lower-case (.getColumnLabel md (int %)))) (range 1 (inc n)))]
      (loop [acc []]
        (if (.next r)
          (recur (conj acc (zipmap ks (map #(.getObject r (int %)) (range 1 (inc n))))))
          acc)))))

(defn- ->pattern [x]
  (cond (nil? x) nil
        (instance? java.util.regex.Pattern x) x
        ;; an empty option (:include "" from a command line) is no filter
        (str/blank? (str x)) nil
        :else (re-pattern (str x))))

(defn table-matcher
  "(fn [table-name]) for the :include / :exclude options."
  [{:keys [include exclude]}]
  (let [inc-p (->pattern include)
        exc-p (->pattern exclude)]
    (fn [name]
      (and (or (nil? inc-p) (re-matches inc-p name))
           (not (and exc-p (re-matches exc-p name)))))))

(defn- yes? [v] (= "YES" (some-> v str str/upper-case)))

(defn- query-maps
  "Rows of `sql` on `conn` as maps; the statement is closed."
  [^java.sql.Connection conn ^String sql]
  (with-open [st (.createStatement conn)]
    (rs->maps (.executeQuery st sql))))

;; ---------------------------------------------------------------------------
;; PostgreSQL: types by OID

(defn- postgres? [^DatabaseMetaData md]
  (= "PostgreSQL" (.getDatabaseProductName md)))

(defn- pg-enums
  "{[schema type-name] [label ...]} for all enum types, labels in sort order."
  [conn]
  (->> (query-maps
        conn
        "SELECT n.nspname AS type_schema, t.typname AS type_name, e.enumlabel AS label
            FROM pg_type t
            JOIN pg_enum e ON e.enumtypid = t.oid
            JOIN pg_namespace n ON n.oid = t.typnamespace
           ORDER BY n.nspname, t.typname, e.enumsortorder")
       (reduce (fn [acc {:keys [type_schema type_name label]}]
                 (update acc [type_schema type_name] (fnil conj []) label))
               {})))

(defn- pg-column-types
  "{[schema table column] info} for every column, read through the column's
  type OID, so it doesn't depend on the connection's search_path:
  {:type-schema :type-name :elem-schema :elem-name (arrays) :generated? bool}."
  [conn major-version]
  (->> (query-maps
        conn
        ;; generated columns exist from PostgreSQL 12
        (str "SELECT n.nspname AS table_schema, c.relname AS table_name, a.attname AS column_name,
                 tn.nspname AS type_schema, t.typname AS type_name,
                 en.nspname AS elem_schema, et.typname AS elem_name,
                 bn.nspname AS base_schema, bt.typname AS base_name,
                 " (if (<= 12 major-version) "a.attgenerated::text" "NULL::text") " AS generated,
                 " (if (<= 10 major-version) "a.attidentity::text" "NULL::text") " AS identity
            FROM pg_attribute a
            JOIN pg_class c ON c.oid = a.attrelid
            JOIN pg_namespace n ON n.oid = c.relnamespace
            JOIN pg_type t ON t.oid = a.atttypid
            JOIN pg_namespace tn ON tn.oid = t.typnamespace
            LEFT JOIN pg_type et ON et.oid = t.typelem AND t.typcategory = 'A'
            LEFT JOIN pg_namespace en ON en.oid = et.typnamespace
            LEFT JOIN pg_type bt ON bt.oid = t.typbasetype AND t.typtype = 'd'
            LEFT JOIN pg_namespace bn ON bn.oid = bt.typnamespace
           WHERE a.attnum > 0 AND NOT a.attisdropped
             AND c.relkind IN ('r', 'v', 'p', 'm', 'f')"))
       (into {} (map (fn [r]
                       [[(:table_schema r) (:table_name r) (:column_name r)]
                        {:type-schema (:type_schema r) :type-name (:type_name r)
                         :elem-schema (:elem_schema r) :elem-name (:elem_name r)
                         :base-schema (:base_schema r) :base-name (:base_name r)
                         ;; GENERATED ALWAYS AS (expr) and GENERATED ALWAYS AS IDENTITY can't be written
                         :generated?  (boolean (or (contains? #{"s" "v"} (:generated r))
                                                   (= "a" (:identity r))))}])))))

(defn- pg-partitions
  "#{[schema table]} of tables that are partitions of another table."
  [conn]
  (->> (query-maps
        conn
        "SELECT n.nspname AS table_schema, c.relname AS table_name
            FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
           WHERE c.relispartition")
       (into #{} (map (juxt :table_schema :table_name)))))

(defn- quote-part [s] (str "\"" (str/replace s "\"" "\"\"") "\""))

(defn canonical-type-name
  "The :db-type stored for a PostgreSQL type: the bare name for types in
  pg_catalog and public (`int4`, `mood`, `Mood`), otherwise quoted and
  schema-qualified (`\"billing\".\"state\"`). Independent of the
  introspecting connection's search_path."
  [type-schema type-name]
  (if (and (contains? #{"pg_catalog" "public"} type-schema)
           ;; a bare name that contains quotes would be read back as quoted parts
           (not (str/includes? type-name "\"")))
    type-name
    (str (quote-part type-schema) "." (quote-part type-name))))

(defn parse-type-name
  "Split a driver type name such as `mood`, `_mood` or `\"billing\".\"_state\"`
  into {:schema s :name n :array? bool} (array marker removed)."
  [type-name]
  (let [parts   (str/split (str/replace (str type-name) "\"" "") #"\." 2)
        [sch n] (if (= 2 (count parts)) parts [nil (first parts)])
        array?  (str/starts-with? n "_")]
    {:schema sch :name (if array? (subs n 1) n) :array? array?}))

(defn- find-enum
  "Labels of the enum named by `type-name`, or nil."
  [enums type-name table-schema]
  (when (seq enums)
    (let [{:keys [schema name]} (parse-type-name type-name)]
      (if schema
        (get enums [schema name])
        (let [candidates (filter (fn [[[_ n] _]] (= n name)) enums)]
          (case (count candidates)
            0 nil
            1 (val (first candidates))
            (or (get enums [table-schema name]) (get enums ["public" name]))))))))

;; ---------------------------------------------------------------------------
;; Columns

(def ^:private unbounded-size Integer/MAX_VALUE)

(defn column-details
  "Size / precision / scale / enum / array details for an introspected column."
  [{:keys [type type-name column-size decimal-digits pg]} enum-labels-of]
  (let [size (some-> column-size long)]
    (case type
      (:varchar :char :bitstring)
      (when (and size (< 0 size unbounded-size)) {:size size})

      :decimal
      (when (and size (< 0 size 1001))
        {:precision size :scale (or (some-> decimal-digits long) 0)})

      :other
      (when-let [labels (enum-labels-of type-name)]
        {:type :enum :enum-values labels})

      :array
      (let [el-name (let [{:keys [name]} (parse-type-name type-name)]
                      (if (str/ends-with? (str/lower-case (str type-name)) " array")
                        (str/trim (subs (str type-name) 0 (- (count type-name) 6)))
                        name))
            el-type (cond
                      ;; PostgreSQL bit(n)[] holds bit strings, like bit(n)
                      (and pg (= "pg_catalog" (:elem-schema pg)) (= "bit" (str/lower-case (str el-name)))) :bitstring
                      ;; only pg_catalog types have the names normalize-type knows
                      (and pg (:elem-schema pg) (not= "pg_catalog" (:elem-schema pg)))
                      (if (= "citext" (str/lower-case (str (:elem-name pg)))) :text :other)
                      :else (s/normalize-type el-name))]
        (if-let [labels (and (= :other el-type) (enum-labels-of type-name))]
          {:element-type :enum :enum-values labels}
          {:element-type el-type}))

      nil)))

(defn- like-escape
  "`s` as a JDBC metadata pattern matching only itself (_ and % are wildcards)."
  [^DatabaseMetaData md s]
  (when s
    (let [e (.getSearchStringEscape md)]
      (if (str/blank? e)
        s
        (str/replace s #"[_%]|\\" #(str e %))))))

(defn- read-columns [^DatabaseMetaData md catalog schem tname pk-cols enums pg-types]
  (->> (rs->maps (.getColumns md catalog (like-escape md schem) (like-escape md tname) "%"))
       (filter #(and (= tname (:table_name %)) (= schem (:table_schem %))))
       (sort-by #(long (:ordinal_position %)))
       (mapv (fn [c]
               (let [pg        (get pg-types [schem tname (:column_name c)])
                     ;; the name the type has in its own schema, for normalizing
                     bare-name (or (:type-name pg) (:type_name c))
                     db-type   (cond
                                 ;; the array type's name is the element's, cut to 63 bytes: casting
                                 ;; to the name without its `_` would name another type
                                 (and pg (:elem-name pg) (<= 62 (count (:elem-name pg))))
                                 (str (canonical-type-name (:elem-schema pg) (:elem-name pg)) "[]")
                                 pg (canonical-type-name (:type-schema pg) (:type-name pg))
                                 :else (:type_name c))
                     ;; the names normalize-type knows are pg_catalog's: a type of another
                     ;; schema called `string` or `name` is the user's own (an enum, say)
                     type      (if (and pg (not= "pg_catalog" (:type-schema pg)))
                                 (cond (:elem-name pg) :array
                                       (= "citext" (str/lower-case (str bare-name))) :text
                                       :else :other)
                                 (s/normalize-type bare-name (some-> (:data_type c) int)))
                     ;; PostgreSQL bit(n) is a bit string (it doesn't take booleans,
                     ;; not even bit(1)): a string of 0s and 1s
                     type      (if (and pg (= "pg_catalog" (:type-schema pg)) (= "bit" (str/lower-case (str bare-name))))
                                 :bitstring
                                 type)
                     labels-of (if pg
                                 (fn [_] (cond
                                           (:elem-name pg) (get enums [(:elem-schema pg) (:elem-name pg)])
                                           ;; a domain over an enum has its labels
                                           (:base-name pg) (get enums [(:base-schema pg) (:base-name pg)])
                                           :else (get enums [(:type-schema pg) (:type-name pg)])))
                                 #(find-enum enums % schem))
                     generated? (or (:generated? pg) (yes? (:is_generatedcolumn c)))]
                 (merge
                  {:name            (:column_name c)
                   :type            type
                   :db-type         db-type
                   :nullable?       (not= "NO" (some-> (:is_nullable c) str str/upper-case))
                   :primary-key?    (contains? pk-cols (:column_name c))
                   :has-default?    (boolean (or (some? (:column_def c)) generated?))
                   :auto-increment? (yes? (:is_autoincrement c))}
                  (when generated? {:generated? true})
                  (column-details {:type type :type-name bare-name :pg pg
                                   :column-size (:column_size c)
                                   :decimal-digits (:decimal_digits c)}
                                  labels-of)))))))

(defn- read-foreign-keys [^DatabaseMetaData md catalog schem tname norm-schema]
  (->> (rs->maps (.getImportedKeys md catalog schem tname))
       (filter #(= tname (:fktable_name %)))
       (group-by (juxt :fk_name :pktable_schem :pktable_name))
       (map (fn [[[fk-name pk-schem pk-table] cols]]
              (let [cols (sort-by #(long (:key_seq %)) cols)]
                {:name       fk-name
                 :columns    (mapv :fkcolumn_name cols)
                 :references {:schema  (norm-schema pk-schem)
                              :table   pk-table
                              :columns (mapv :pkcolumn_name cols)}})))
       (sort-by :name)
       vec))

(defn- pg-index-key-counts
  "{[schema table index] number-of-key-columns}: the metadata lists the
  columns an index only INCLUDEs too, but those don't make a set unique."
  [conn major-version]
  (->> (query-maps
        conn
        (str "SELECT n.nspname AS table_schema, c.relname AS table_name, ic.relname AS index_name, "
             (if (<= 11 major-version) "i.indnkeyatts" "i.indnatts") " AS key_count
                FROM pg_index i
                JOIN pg_class c ON c.oid = i.indrelid
                JOIN pg_class ic ON ic.oid = i.indexrelid
                JOIN pg_namespace n ON n.oid = c.relnamespace"))
       (into {} (map (fn [r] [[(:table_schema r) (:table_name r) (:index_name r)] (long (:key_count r))])))))

(defn- read-unique-keys
  "Column vectors of unique indexes (including the primary key). Indexes on
  expressions (lower(email)) and partial indexes (WHERE ...) are left out:
  they don't make a column set unique. `key-counts` (PostgreSQL) limits an
  index to its key columns."
  [^DatabaseMetaData md catalog schem tname column-names key-counts]
  (->> (rs->maps (.getIndexInfo md catalog schem tname true true))
       (filter #(and (= tname (:table_name %)) (:index_name %)
                     (not (true? (:non_unique %)))))
       (group-by :index_name)
       (map (fn [[idx rows]]
              (let [n (get key-counts [schem tname idx])]
                [idx (if n
                       (take n (sort-by #(long (:ordinal_position %)) rows))
                       rows)])))
       (remove (fn [[_ rows]] (some #(or (not (contains? column-names (:column_name %)))
                                         (not (str/blank? (some-> (:filter_condition %) str))))
                                    rows)))
       (map (fn [[_ cols]] (mapv :column_name (sort-by #(long (:ordinal_position %)) cols))))
       distinct
       (sort-by (juxt count #(str/join "," %)))
       vec))

(defn- introspect-connection [^java.sql.Connection conn {:keys [schemas table-types] :as opts}]
  (let [md          (.getMetaData conn)
        catalog     (.getCatalog conn)
        types       (into-array String (or (seq table-types) default-table-types))
        defaults    (into #{} (map str/lower-case) (or (:default-schemas opts) default-schemas))
        norm-schema (fn [sch] (when-not (or (nil? sch) (defaults (str/lower-case sch))) sch))
        pg?         (postgres? md)
        major       (.getDatabaseMajorVersion md)
        enums       (when pg? (pg-enums conn))
        pg-types    (when pg? (pg-column-types conn major))
        key-counts  (when pg? (pg-index-key-counts conn major))
        partitions  (if (and pg? (not (:partitions? opts))) (pg-partitions conn) #{})
        wanted?     (table-matcher opts)
        raw-tables  (if (seq schemas)
                      (mapcat (fn [sch] (filter #(= sch (:table_schem %))
                                                (rs->maps (.getTables md catalog (like-escape md sch) "%" types))))
                              schemas)
                      (rs->maps (.getTables md catalog nil "%" types)))]
    {:format-version format-version
     :tables
     (->> raw-tables
          (remove #(contains? system-schemas (some-> (:table_schem %) str/lower-case)))
          (remove #(contains? partitions [(:table_schem %) (:table_name %)]))
          (filter #(wanted? (:table_name %)))
          (map (fn [t]
                 (let [schem (:table_schem t)
                       tname (:table_name t)
                       view? (= "VIEW" (:table_type t))
                       pk    (->> (rs->maps (.getPrimaryKeys md catalog schem tname))
                                  (filter #(= tname (:table_name %)))
                                  (sort-by #(long (:key_seq %)))
                                  (mapv :column_name))
                       cols  (read-columns md catalog schem tname (set pk) enums pg-types)]
                   {:name         tname
                    :schema       (norm-schema schem)
                    :type         (case (:table_type t)
                                    "VIEW" :view
                                    "MATERIALIZED VIEW" :materialized-view
                                    "FOREIGN TABLE" :foreign-table
                                    :table)
                    :columns      cols
                    :primary-key  pk
                    :unique-keys  (if view? [] (read-unique-keys md catalog schem tname (set (map :name cols)) key-counts))
                    :foreign-keys (read-foreign-keys md catalog schem tname norm-schema)})))
          (sort-by (juxt #(or (:schema %) "") :name))
          vec)}))

(defn introspect
  "Introspect `connectable` (anything next.jdbc can get a connection from).

  Options:
    :schemas          seq of schema names to read (default: all non-system)
    :include/:exclude regexes (or strings) matched against table names
    :table-types      JDBC table types (default [\"TABLE\" \"PARTITIONED TABLE\" \"VIEW\"])
    :partitions?      also read the partitions of partitioned tables (default false:
                      the application queries the partitioned table itself)
    :default-schemas  schemas rendered unqualified (default public)"
  ([connectable] (introspect connectable {}))
  ([connectable opts]
   (let [;; (jdbc/with-options x {...}) wraps x; the options don't matter here
         connectable (loop [c connectable]
                       (if (and (record? c) (contains? c :connectable)) (recur (:connectable c)) c))]
     (if (instance? java.sql.Connection connectable)
       (introspect-connection connectable opts)
       (with-open [conn (jdbc/get-connection connectable)]
         (introspect-connection conn opts))))))
