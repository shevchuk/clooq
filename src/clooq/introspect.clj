(ns clooq.introspect
  "Read database structure via JDBC DatabaseMetaData into plain EDN:

  {:tables [{:name \"users\" :schema nil :type :table
             :columns [{:name \"id\" :type :bigint :db-type \"int8\"
                        :nullable? false :primary-key? true
                        :has-default? true :auto-increment? true}]
             :primary-key [\"id\"]
             :foreign-keys [{:name \"orders_user_id_fkey\" :columns [\"user_id\"]
                             :references {:schema nil :table \"users\" :columns [\"id\"]}}]}]}

  Schemas listed in :default-schemas (public, main, dbo by default) are
  normalized to nil so generated SQL doesn't qualify them."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [clooq.schema :as s])
  (:import (java.sql DatabaseMetaData ResultSet)))

(def ^:private system-schemas
  #{"information_schema" "pg_catalog" "pg_toast" "sys" "mysql" "performance_schema"})

(def default-schemas #{"public" "main" "dbo"})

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
        :else (re-pattern (str x))))

(defn- table-matcher [{:keys [include exclude]}]
  (let [inc-p (->pattern include)
        exc-p (->pattern exclude)]
    (fn [name]
      (and (or (nil? inc-p) (re-matches inc-p name))
           (not (and exc-p (re-matches exc-p name)))))))

(defn- yes? [v] (= "YES" (some-> v str str/upper-case)))

;; ---------------------------------------------------------------------------
;; PostgreSQL enums

(defn- postgres? [^DatabaseMetaData md]
  (= "PostgreSQL" (.getDatabaseProductName md)))

(defn- pg-enums
  "{[schema type-name] [label ...]} for all enum types, labels in sort order."
  [conn]
  (->> (rs->maps
        (.executeQuery
         (.createStatement ^java.sql.Connection conn)
         "SELECT n.nspname AS type_schema, t.typname AS type_name, e.enumlabel AS label
            FROM pg_type t
            JOIN pg_enum e ON e.enumtypid = t.oid
            JOIN pg_namespace n ON n.oid = t.typnamespace
           ORDER BY n.nspname, t.typname, e.enumsortorder"))
       (reduce (fn [acc {:keys [type_schema type_name label]}]
                 (update acc [type_schema type_name] (fnil conj []) label))
               {})))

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
  [{:keys [type type-name column-size decimal-digits]} enum-labels-of]
  (let [size (some-> column-size long)]
    (case type
      (:varchar :char)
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
            el-type (s/normalize-type el-name)]
        (if-let [labels (and (= :other el-type) (enum-labels-of type-name))]
          {:element-type :enum :enum-values labels}
          {:element-type el-type}))

      nil)))

(defn- read-columns [^DatabaseMetaData md catalog schem tname pk-cols enums]
  (->> (rs->maps (.getColumns md catalog schem tname "%"))
       ;; table name patterns are LIKE patterns ("_" matches any char)
       (filter #(= tname (:table_name %)))
       (sort-by #(long (:ordinal_position %)))
       (mapv (fn [c]
               (let [type-name (:type_name c)
                     type      (s/normalize-type type-name (some-> (:data_type c) int))]
                 (merge
                  {:name            (:column_name c)
                   :type            type
                   :db-type         type-name
                   :nullable?       (not= "NO" (some-> (:is_nullable c) str str/upper-case))
                   :primary-key?    (contains? pk-cols (:column_name c))
                   :has-default?    (or (some? (:column_def c)) (yes? (:is_generatedcolumn c)))
                   :auto-increment? (yes? (:is_autoincrement c))}
                  (column-details {:type type :type-name type-name
                                   :column-size (:column_size c)
                                   :decimal-digits (:decimal_digits c)}
                                  #(find-enum enums % schem))))))))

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

(defn- read-unique-keys
  "Column vectors of unique indexes (including the primary key), skipping
  expression/partial-index entries without column names."
  [^DatabaseMetaData md catalog schem tname]
  (->> (rs->maps (.getIndexInfo md catalog schem tname true true))
       (filter #(and (= tname (:table_name %)) (:index_name %) (:column_name %)
                     (not (true? (:non_unique %)))))
       (group-by :index_name)
       (map (fn [[_ cols]] (mapv :column_name (sort-by #(long (:ordinal_position %)) cols))))
       distinct
       (sort-by (juxt count #(str/join "," %)))
       vec))

(defn introspect
  "Introspect `connectable` (anything next.jdbc can get a connection from).

  Options:
    :schemas          seq of schema names to read (default: all non-system)
    :include/:exclude regexes (or strings) matched against table names
    :table-types      JDBC table types (default [\"TABLE\" \"VIEW\"])
    :default-schemas  schemas rendered unqualified (default public/main/dbo)"
  ([connectable] (introspect connectable {}))
  ([connectable {:keys [schemas table-types] :as opts}]
   (with-open [conn (jdbc/get-connection connectable)]
     (let [md          (.getMetaData conn)
           catalog     (.getCatalog conn)
           types       (into-array String (or table-types ["TABLE" "VIEW"]))
           defaults    (into #{} (map str/lower-case) (or (:default-schemas opts) default-schemas))
           norm-schema (fn [sch] (when-not (or (nil? sch) (defaults (str/lower-case sch))) sch))
           enums       (when (postgres? md) (pg-enums conn))
           wanted?     (table-matcher opts)
           raw-tables  (if (seq schemas)
                         (mapcat #(rs->maps (.getTables md catalog % "%" types)) schemas)
                         (rs->maps (.getTables md catalog nil "%" types)))]
       {:tables
        (->> raw-tables
             (remove #(contains? system-schemas (some-> (:table_schem %) str/lower-case)))
             (filter #(wanted? (:table_name %)))
             (map (fn [t]
                    (let [schem (:table_schem t)
                          tname (:table_name t)
                          pk    (->> (rs->maps (.getPrimaryKeys md catalog schem tname))
                                     (filter #(= tname (:table_name %)))
                                     (sort-by #(long (:key_seq %)))
                                     (mapv :column_name))]
                      {:name         tname
                       :schema       (norm-schema schem)
                       :type         (if (= "VIEW" (:table_type t)) :view :table)
                       :columns      (read-columns md catalog schem tname (set pk) enums)
                       :primary-key  pk
                       :unique-keys  (if (= "VIEW" (:table_type t))
                                       []
                                       (read-unique-keys md catalog schem tname))
                       :foreign-keys (read-foreign-keys md catalog schem tname norm-schema)})))
             (sort-by (juxt #(or (:schema %) "") :name))
             vec)}))))
