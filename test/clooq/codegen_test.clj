(ns clooq.codegen-test
  "Code generation edge cases, without a database."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc]
            [clooq.codegen :as codegen]
            [clooq.introspect]
            [clooq.schema :as s]))

(defn- tmp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "clooq-cg" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- table [n & cols]
  {:name n :schema nil :type :table
   :columns (vec (for [c (or (seq cols) ["id"])] {:name c :type :integer :db-type "int4" :nullable? true}))
   :primary-key [] :unique-keys [] :foreign-keys []})

(defn- files [dir]
  (->> (file-seq (io/file dir)) (filter #(.isFile ^java.io.File %))
       (map #(str/replace (str %) (str dir "/") "")) sort vec))

(defn- defs [^java.io.File f]
  (->> (str/split-lines (slurp f)) (keep #(second (re-matches #"\(def (\S+)" %))) vec))

(deftest colliding-names-get-their-own-files
  (let [dir    (tmp-dir)
        schema {:tables [(table "UserRoles" "a") (table "user_roles" "b")
                         (table "таблица" "имя") (table "другая" "поле")]}
        result (codegen/generate-from-schema schema {:ns-prefix 'x.db :out-dir (str dir) :snapshot nil})]
    (testing "every table gets a file; nothing is overwritten"
      (is (= 4 (count (:written result))))
      (is (= 4 (count (set (:written result))))))
    (testing "names of other scripts are kept"
      (is (some #(str/ends-with? % "x/db/таблица.clj") (files dir))))
    (testing "the drift check agrees with what was written"
      (is (:ok? (codegen/check-schema schema {:ns-prefix 'x.db :out-dir (str dir) :snapshot nil}))))
    (testing "the tag comes from the name, not the position"
      (is (= (codegen/table-namespaces 'x.db (:tables schema))
             (codegen/table-namespaces 'x.db (reverse (:tables schema))))))))

(deftest colliding-column-vars
  (let [dir (tmp-dir)
        gen (fn [cols]
              (codegen/generate-from-schema {:tables [(apply table "t" cols)]}
                                            {:ns-prefix 'y.db :out-dir (str dir) :snapshot nil})
              (defs (io/file dir "y/db/t.clj")))
        both (gen ["user_id" "userId"])
        one  (gen ["userId"])]
    (is (= 3 (count (set both))) "table + two distinct column vars")
    (is (not (some #{"user-id"} (rest both))) "neither of the colliding columns takes the plain name")
    (is (= ["table" "user-id"] one)
        "after dropping user_id, userId becomes user-id; nothing pointed at user-id before")))

(deftest print-settings-do-not-leak-into-generated-code
  (let [dir    (tmp-dir)
        schema {:tables [(table "orders" "id" "user_id" "total" "status")]}
        snap   (str (io/file dir "schema.edn"))]
    (binding [*print-length* 2 *print-level* 2]
      (codegen/generate-from-schema schema {:ns-prefix 'p.db :out-dir (str dir) :snapshot snap}))
    (is (= schema (s/read-snapshot snap)))
    (is (= ["table" "id" "user-id" "total" "status"] (defs (io/file dir "p/db/orders.clj"))))
    (is (some? (load-file (str (io/file dir "p/db/orders.clj")))))))

(deftest filtered-generation-keeps-other-files
  (let [dir  (tmp-dir)
        opts {:ns-prefix 'z.db :out-dir (str dir) :snapshot nil}]
    (codegen/generate-from-schema {:tables [(table "a") (table "b") (table "c")]} opts)
    (testing "a run with :include writes its table and deletes nothing"
      (let [r (codegen/generate-from-schema {:tables [(table "a")]} (assoc opts :include "a"))]
        (is (= [] (:deleted r)))
        (is (= 3 (count (files dir))))
        (is (:ok? (codegen/check-schema {:tables [(table "a")]} (assoc opts :include "a")))
            "and the drift check doesn't call the others stale")))
    (testing "an unfiltered run still removes files of dropped tables"
      (let [r (codegen/generate-from-schema {:tables [(table "a")]} opts)]
        (is (= 2 (count (:deleted r))))))))

(defn- generated-count [dir]
  (count (remove #{"schema.edn"} (files dir))))

(defn- h2 []
  (next.jdbc/get-datasource {:jdbcUrl (str "jdbc:h2:mem:cg" (System/nanoTime)
                                           ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")}))

(deftest a-filtered-run-keeps-the-snapshot-of-the-other-tables
  (let [ds   (h2)
        dir  (tmp-dir)
        snap (str (io/file dir "schema.edn"))
        base {:datasource ds :ns-prefix 'f.db :out-dir (str dir) :snapshot snap}
        tables #(sort (map :name (:tables (s/read-snapshot snap))))]
    (doseq [t ["alpha" "beta" "gamma"]] (next.jdbc/execute! ds [(str "CREATE TABLE " t " (id INT PRIMARY KEY, name VARCHAR(10))")]))
    (with-out-str (codegen/generate! base))
    (is (= ["alpha" "beta" "gamma"] (tables)))
    (is (= 3 (generated-count dir)))
    (next.jdbc/execute! ds ["ALTER TABLE alpha ADD COLUMN extra INT"])
    (testing "a run with :include updates its tables in the snapshot and keeps the others"
      (with-out-str (codegen/generate! (assoc base :include "alpha")))
      (is (= ["alpha" "beta" "gamma"] (tables)))
      (is (some #(= "extra" (:name %)) (:columns (first (:tables (s/read-snapshot snap)))))))
    (testing "so generating from the snapshot afterwards deletes nothing"
      (with-out-str (codegen/generate-from-snapshot! (dissoc base :datasource)))
      (is (= 3 (generated-count dir))))
    (testing ":table-types is a filter too: a run for views alone deletes nothing"
      (next.jdbc/execute! ds ["CREATE VIEW alpha_view AS SELECT id FROM alpha"])
      (with-out-str (codegen/generate! (assoc base :table-types ["VIEW"])))
      (is (= ["alpha" "alpha_view" "beta" "gamma"] (tables)))
      (is (= 4 (generated-count dir))))
    (testing "the drift check of a filtered run compares only the tables it reads"
      (is (:ok? (codegen/check (assoc base :include "alpha"))))
      (next.jdbc/execute! ds ["ALTER TABLE beta ADD COLUMN changed INT"])
      (is (:ok? (codegen/check (assoc base :include "alpha"))) "beta is not read")
      (is (not (:ok? (codegen/check base))) "but an unfiltered check sees it"))))

(deftest a-filtered-run-drops-the-tables-of-its-scope-that-are-gone
  (let [ds   (h2)
        dir  (tmp-dir)
        snap (str (io/file dir "schema.edn"))
        base {:datasource ds :ns-prefix 'h.db :out-dir (str dir) :snapshot snap}
        tables #(sort (map :name (:tables (s/read-snapshot snap))))]
    (doseq [t ["alpha" "albatross" "beta"]]
      (next.jdbc/execute! ds [(str "CREATE TABLE " t " (id INT PRIMARY KEY)")]))
    (with-out-str (codegen/generate! base))
    (next.jdbc/execute! ds ["DROP TABLE albatross"])
    (is (not (:ok? (codegen/check (assoc base :include "al.*")))) "the check sees the dropped table")
    (with-out-str (codegen/generate! (assoc base :include "al.*")))
    (is (= ["alpha" "beta"] (tables)) "albatross is in the scope of the run and gone; beta wasn't looked at")
    (is (:ok? (codegen/check (assoc base :include "al.*"))))
    (testing "the same for :schemas"
      (next.jdbc/execute! ds ["DROP TABLE beta"])
      (with-out-str (codegen/generate! (assoc base :schemas ["public"])))
      (is (= ["alpha"] (tables))))))

(deftest a-filtered-run-never-drops-what-it-did-not-read
  (let [ds   (h2)
        dir  (tmp-dir)
        snap (str (io/file dir "schema.edn"))
        base {:datasource ds :ns-prefix 'k.db :out-dir (str dir) :snapshot snap
              :default-schemas #{"public" "app"}}
        tables #(sort (map (juxt :schema :name) (:tables (s/read-snapshot snap))))]
    (next.jdbc/execute! ds ["CREATE SCHEMA app"])
    (next.jdbc/execute! ds ["CREATE TABLE alpha (id INT PRIMARY KEY)"])
    (next.jdbc/execute! ds ["CREATE TABLE app.things (id INT PRIMARY KEY)"])
    (next.jdbc/execute! ds ["CREATE VIEW alpha_view AS SELECT id FROM alpha"])
    (with-out-str (codegen/generate! base))
    (is (= [[nil "alpha"] [nil "alpha_view"] [nil "things"]] (tables)))
    (testing "one of two default schemas: the unqualified tables of the other stay"
      (with-out-str (codegen/generate! (assoc base :schemas ["public"])))
      (is (= [[nil "alpha"] [nil "alpha_view"] [nil "things"]] (tables))))
    (testing "a table type that matches nothing: tables and views stay"
      (with-out-str (codegen/generate! (assoc base :table-types ["MATERIALIZED VIEW"])))
      (is (= [[nil "alpha"] [nil "alpha_view"] [nil "things"]] (tables)))
      (is (:ok? (codegen/check (assoc base :table-types ["MATERIALIZED VIEW"])))))
    (testing "the drift check of a filtered run is clean right after that run"
      (doseq [filter [{:schemas ["public"]} {:table-types ["TABLE"]} {:table-types ["VIEW"]} {:include "al.*"}]]
        (with-out-str (codegen/generate! (merge base filter)))
        (is (nil? (:snapshot (codegen/check (merge base filter)))) (pr-str filter)))
      (next.jdbc/execute! ds ["ALTER TABLE alpha ADD COLUMN extra INT"])
      (is (= :changed (:snapshot (codegen/check (assoc base :table-types ["TABLE"]))))
          "and still sees a change in a table it reads")
      (with-out-str (codegen/generate! base)))
    (testing "views alone: a dropped view goes, tables stay"
      (next.jdbc/execute! ds ["DROP VIEW alpha_view"])
      (with-out-str (codegen/generate! (assoc base :table-types ["VIEW"])))
      (is (= [[nil "alpha"] [nil "things"]] (tables))))
    (testing "an empty :include is no filter"
      (with-out-str (codegen/generate! (assoc base :include "")))
      (is (= [[nil "alpha"] [nil "things"]] (tables))))))

(deftest a-first-filtered-run-writes-a-partial-snapshot
  (let [ds   (h2)
        dir  (tmp-dir)
        snap (str (io/file dir "schema.edn"))
        base {:datasource ds :ns-prefix 'g.db :out-dir (str dir) :snapshot snap}]
    (doseq [t ["alpha" "beta"]] (next.jdbc/execute! ds [(str "CREATE TABLE " t " (id INT PRIMARY KEY)")]))
    ;; files of both tables exist (generated earlier, by hand-run or another tool)
    (codegen/generate-from-schema (clooq.introspect/introspect ds) {:ns-prefix 'g.db :out-dir (str dir) :snapshot nil})
    (is (= 2 (generated-count dir)))
    (with-out-str (codegen/generate! (assoc base :include "alpha")))
    (is (true? (:partial? (s/read-snapshot snap))))
    (with-out-str (codegen/generate-from-snapshot! (dissoc base :datasource)))
    (is (= 2 (generated-count dir)) "beta's file is still there")))
