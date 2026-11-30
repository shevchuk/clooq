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

(defn prefixed
  "Qualify keys with \"<prefix>.<table>\"; `f` transforms table and column
  names (identity by default, e.g. `kebab`)."
  ([prefix] (prefixed prefix identity))
  ([prefix f]
   (fn [table label]
     (if (seq table)
       (keyword (str prefix "." (f table)) (f label))
       (keyword (f label))))))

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

(defn column-key
  "Key of column `col` (a clooq.schema Column) under strategy `k`."
  [k col]
  (k (:table col) (:name col)))

(defn normalize-name
  "Loose name for matching a map key back to a column: lower case, `-` = `_`."
  [s]
  (str/replace (str/lower-case (str s)) "-" "_"))
