(ns build
  "Build the clooq jar: clojure -T:build jar"
  (:require [clojure.tools.build.api :as b]))

;; Choose the real Maven group (e.g. io.github.<you>/clooq) before publishing.
(def lib 'clooq/clooq)
(def version "0.0.1")

(def class-dir "target/classes")
(def jar-file (format "target/%s-%s.jar" (name lib) version))

(defn clean [_]
  (b/delete {:path "target"}))

(defn jar
  "Write pom.xml and the jar (sources + resources) to target/."
  [_]
  (clean nil)
  (let [basis (b/create-basis {:project "deps.edn"})]
    (b/write-pom {:class-dir class-dir
                  :lib       lib
                  :version   version
                  :basis     basis
                  :src-dirs  ["src"]
                  ;; add [:licenses ...] here once the project has a license
                  :pom-data  [[:description "Schema-aware SQL for Clojure on HoneySQL, next.jdbc and malli"]]})
    (b/copy-dir {:src-dirs ["src"] :target-dir class-dir})
    (b/jar {:class-dir class-dir :jar-file jar-file})
    (println "clooq: wrote" jar-file)))
