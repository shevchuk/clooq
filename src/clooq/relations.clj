(ns clooq.relations
  "Relations between tables, derived from foreign keys — nothing is declared.

  A relation spec (made by clooq.core/with) is data:
    {:table orders            ; the related table
     :as    :orders           ; result key (default: from the strategy, see `result-key`)
     :fk    \"orders_user_fk\"  ; pick a foreign key when several connect the tables
     :kind  :many | :one      ; pick a direction (needed for self-references)
     :query {...}             ; fragment for the related rows: WHERE, ORDER BY, SELECT ...
     :with  [spec ...]}       ; nested relations of the related rows

  :many (has-many): the related table has a FK to the parent; a vector of rows.
  :one  (belongs-to): the parent has a FK to the related table; a row or nil."
  (:require [clojure.string :as str]
            [clooq.keys :as keys]
            [clooq.schema :as s]))

(defn parent-table
  "The Table a query reads from (the first Table in FROM), or nil."
  [q]
  (let [from (:from q)]
    (first (filter s/table? (if (sequential? from)
                              (map #(if (vector? %) (first %) %) from)
                              [from])))))

(defn- refers-to? [table ref]
  (and (= (:name table) (:table ref)) (= (:schema table) (:schema ref))))

(defn- show [t] (s/qualifier t))

(defn resolve-relation
  "{:relation {...}} or {:problem {...}} for `spec` under `parent`.
  A relation: {:kind :parent-cols :child-cols :fk :child :spec}."
  [parent {:keys [table fk kind] :as spec}]
  (cond
    (nil? parent)
    {:problem {:clooq/error :no-parent-table
               :message "q/with needs a query that reads FROM a clooq table"}}

    (not (s/table? table))
    {:problem {:clooq/error :invalid-relation
               :message (str "q/with needs a clooq table, got " (pr-str table))}}

    :else
    (let [fk-name (some-> fk name)
          many    (for [f (:foreign-keys table) :when (refers-to? parent (:references f))]
                    {:kind :many :fk f
                     :parent-cols (get-in f [:references :columns]) :child-cols (:columns f)})
          one     (for [f (:foreign-keys parent) :when (refers-to? table (:references f))]
                    {:kind :one :fk f
                     :parent-cols (:columns f) :child-cols (get-in f [:references :columns])})
          found   (cond->> (concat many one)
                    fk-name (filter #(= fk-name (:name (:fk %))))
                    kind    (filter #(= kind (:kind %))))]
      (case (count found)
        0 {:problem {:clooq/error :no-relation
                     :message (str "No foreign key relates " (show parent) " and " (show table)
                                   (when (or fk-name kind)
                                     (str " (with " (pr-str (select-keys spec [:fk :kind])) ")")))}}
        1 {:relation (assoc (first found) :child table :spec spec)}
        {:problem {:clooq/error :ambiguous-relation
                   :message (str "Several relations between " (show parent) " and " (show table) ": "
                                 (str/join ", " (map #(str (name (:kind %)) " via " (:name (:fk %))) found))
                                 " — pass :fk and/or :kind to q/with")}}))))

(defn- label
  "Default label: the related table for :many; for :one the FK column
  without its _id suffix (orders.user_id -> user), else the table."
  [{:keys [kind parent-cols child]}]
  (if (and (= kind :one) (= 1 (count parent-cols))
           (re-find #"(?i)_id$" (first parent-cols)))
    (subs (first parent-cols) 0 (- (count (first parent-cols)) 3))
    (:name child)))

(defn result-key
  "The key the related rows are attached under: the spec's :as, else
  (strategy parent-table label)."
  [parent relation strategy]
  (or (get-in relation [:spec :as])
      (strategy (keys/table-name parent) (label relation))))

(defn child-query
  "The query for the related rows (before the link condition is added):
  FROM the related table, the spec's :query fragment (SELECT defaults to all
  columns; WHERE is AND-ed), and its nested :with."
  [{:keys [child spec]}]
  (let [frag (:query spec)
        base (merge {:from [child]} (dissoc frag :where :clooq/with))
        base (if (or (:select base) (:select-distinct base)) base (assoc base :select (s/columns child)))
        base (if-let [w (:where frag)] (assoc base :where w) base)
        nested (concat (:clooq/with frag) (:with spec))]
    (if (seq nested) (assoc base :clooq/with (vec nested)) base)))

(defn link-condition
  "WHERE condition selecting the rows whose `cols` match one of `tuples`."
  [cols tuples]
  (if (= 1 (count cols))
    [:in (first cols) (mapv first tuples)]
    (into [:or] (map (fn [t] (into [:and] (map (fn [c v] [:= c v]) cols t))) tuples))))

(defn link-key
  "Key of column `col` in a row under key strategy `k`."
  [k col]
  (keys/column-key k col))
