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

(defn- read-columns [^DatabaseMetaData md catalog schem tname pk-cols]
  (->> (rs->maps (.getColumns md catalog schem tname "%"))
       ;; table name patterns are LIKE patterns ("_" matches any char)
       (filter #(= tname (:table_name %)))
       (sort-by #(long (:ordinal_position %)))
       (mapv (fn [c]
               (let [type-name (:type_name c)]
                 {:name            (:column_name c)
                  :type            (s/normalize-type type-name (some-> (:data_type c) int))
                  :db-type         type-name
                  :nullable?       (not= "NO" (some-> (:is_nullable c) str str/upper-case))
                  :primary-key?    (contains? pk-cols (:column_name c))
                  :has-default?    (or (some? (:column_def c)) (yes? (:is_generatedcolumn c)))
                  :auto-increment? (yes? (:is_autoincrement c))})))))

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
                       :columns      (read-columns md catalog schem tname (set pk))
                       :primary-key  pk
                       :foreign-keys (read-foreign-keys md catalog schem tname norm-schema)})))
             (sort-by (juxt #(or (:schema %) "") :name))
             vec)}))))
