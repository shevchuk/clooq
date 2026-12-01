(ns clooq.keys
  "One key strategy for every map clooq produces or reads: malli schemas,
  inferred query results and the rows read from the database. Keys that mean
  the same thing everywhere in a program are keys that can be trusted.

  A strategy is a function (fn [table label] keyword):
    table  the real table name a value comes from, or nil for computed values
    label  the column name or SQL alias

  Presets:
    :default            :users/created_at   (table-qualified, as next.jdbc)
    :unqualified        :created_at
    :kebab              :users/created-at
    :unqualified-kebab  :created-at
    (prefixed \"myapp\")         :myapp.users/created_at
    (prefixed \"myapp\" kebab)   :myapp.users/created-at"
  (:require [camel-snake-kebab.core :as csk]
            [clojure.string :as str]))

(defn kebab
  "Kebab-case the way next.jdbc's kebab builders do: created_at -> created-at,
  userId -> user-id."
  [s]
  (csk/->kebab-case (str s)))

(defn- qualified [f]
  (fn [table label]
    (if (seq table) (keyword (f table) (f label)) (keyword (f label)))))

(def default (qualified identity))
(defn unqualified [_ label] (keyword label))
(def kebab-case (qualified kebab))
(defn unqualified-kebab [_ label] (keyword (kebab label)))

(def ^:private ^java.util.concurrent.ConcurrentHashMap prefixed-fns
  (java.util.concurrent.ConcurrentHashMap.))

(defn- prefixed* [prefix f]
  ;; one function per (prefix, f), also under concurrent first use
  (.computeIfAbsent prefixed-fns [prefix f]
                    (reify java.util.function.Function
                      (apply [_ _]
                        (fn [table label]
                          (if (seq table)
                            (keyword (str prefix "." (f table)) (f label))
                            (keyword (f label))))))))

(defn prefixed
  "Qualify keys with \"<prefix>.<table>\"; `f` transforms table and column
  names (identity by default, e.g. `kebab`). The same arguments give the same
  function, so strategies can be compared. Each distinct pair is kept for the
  life of the program: pass long-lived functions, not a new closure per call."
  ([prefix] (prefixed prefix identity))
  ([prefix f] (prefixed* prefix f)))

(def presets
  {:default default
   :unqualified unqualified
   :kebab kebab-case
   :unqualified-kebab unqualified-kebab})

(defn strategy
  "Resolve a key strategy: nil (= :default), a preset keyword or a function
  of [table label]."
  [x]
  (cond
    (nil? x) default
    (keyword? x) (or (presets x)
                     (throw (ex-info (str "Unknown key strategy " (pr-str x) "; use one of "
                                          (str/join ", " (sort (keys presets)))
                                          ", (clooq.keys/prefixed ...) or (fn [table label] key)")
                                     {:clooq/error :unknown-key-strategy :keys x})))
    (fn? x) x
    :else (throw (ex-info (str "A key strategy is a preset keyword or a function, got " (pr-str x))
                          {:clooq/error :unknown-key-strategy :keys x}))))

(defn table-name
  "The table name a strategy receives for a Column or a Table: \"users\" for
  a table in the default schema, \"audit.users\" for one in another schema,
  so audit.users and users don't get the same keys."
  [x]
  (let [t (if (contains? x :column-order) (:name x) (:table x))]
    (when t (if-let [sch (:schema x)] (str sch "." t) t))))

(defn column-key
  "Key of column `col` (a clooq.schema Column) under strategy `k`."
  [k col]
  (k (table-name col) (:name col)))

(def name-variants
  "Every key name a column name can appear as under the built-in styles:
  as is, kebab-case (addr1 -> addr-1), camelCase, snake_case. Memoized: it is
  looked up for every key of every written row."
  (memoize
   (fn [n]
     (let [n (str n)]
       (hash-set n (kebab n) (csk/->camelCase n) (csk/->snake_case n) (csk/->PascalCase n))))))

(defn normalize-name
  "Loose name for matching a map key back to a column: lower case, `-` = `_`."
  [s]
  (str/replace (str/lower-case (str s)) "-" "_"))
