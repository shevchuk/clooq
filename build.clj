(ns build
  "Build and release clooq.

    clojure -T:build jar       build target/clooq-<version>.jar
    clojure -T:build install   install it into ~/.m2, to try it from another project
    clojure -T:build deploy    push it to Clojars

  Releasing (see the README, section Releasing): commit, tag v<version> on that commit,
  push, then

    CLOJARS_USERNAME=<clojars user> CLOJARS_PASSWORD=<clojars deploy token> \\
      clojure -T:build deploy

  A Clojars version can never be replaced, so `deploy` refuses to run unless the working
  tree is clean and the tag v<version> points at HEAD."
  (:require [clojure.string :as str]
            [clojure.tools.build.api :as b]
            [deps-deploy.deps-deploy :as dd]))

;; net.clojars.<user> is a group Clojars verifies automatically for every account.
(def lib 'net.clojars.shevchuk/clooq)
(def version "0.0.1")

(def repo-url "https://github.com/shevchuk/clooq")

(def class-dir "target/classes")
(def jar-file (format "target/%s-%s.jar" (name lib) version))

(defn clean [_]
  (b/delete {:path "target"}))

(defn jar
  "Write pom.xml and the jar (sources, license) to target/."
  [_]
  (clean nil)
  (let [basis (b/create-basis {:project "deps.edn"})]
    (b/write-pom {:class-dir class-dir
                  :lib       lib
                  :version   version
                  :basis     basis
                  :src-dirs  ["src"]
                  :scm       {:url                 repo-url
                              :connection          "scm:git:git://github.com/shevchuk/clooq.git"
                              :developerConnection "scm:git:ssh://git@github.com/shevchuk/clooq.git"
                              :tag                 (str "v" version)}
                  :pom-data  [[:description "Schema-aware SQL for Clojure on HoneySQL, next.jdbc and malli"]
                              [:url repo-url]
                              [:licenses
                               [:license
                                [:name "Eclipse Public License 1.0"]
                                [:url "https://www.eclipse.org/legal/epl-v10.html"]
                                [:distribution "repo"]]]]})
    (b/copy-dir {:src-dirs ["src"] :target-dir class-dir})
    (b/copy-file {:src "LICENSE" :target (str class-dir "/META-INF/LICENSE")})
    (b/jar {:class-dir class-dir :jar-file jar-file})
    (println "clooq: wrote" jar-file)))

(defn- pom-file []
  (b/pom-path {:lib lib :class-dir class-dir}))

(defn install
  "Build the jar and install it into ~/.m2 (nothing is sent anywhere)."
  [_]
  (jar nil)
  (dd/deploy {:installer :local
              :artifact  (b/resolve-path jar-file)
              :pom-file  (pom-file)})
  (println "clooq: installed" (str lib) version "into ~/.m2"))

(defn- git [& args]
  (some-> (b/git-process {:git-args (vec args)}) str not-empty))

(def ^:private jar-inputs
  "What the jar is built from. These must match the tagged commit exactly."
  ["src" "LICENSE" "deps.edn" "build.clj"])

(defn- editor-file?
  "A `git status --porcelain` line for a file the jar build leaves out anyway
  (tools.build's copy-dir skips editor backup and lock files)."
  [line]
  (let [file (last (str/split (str/replace line #"^.. " "") #"/"))]
    (boolean (some #(re-matches % file) [#".*~" #"#.*#" #"\.#.*" #"\.DS_Store"]))))

(defn- check-release!
  "Stop unless this is a release we would be happy to keep forever."
  []
  (let [tag       (str "v" version)
        head      (git "rev-parse" "HEAD")
        tagged    (git "rev-parse" "--verify" "--quiet" (str tag "^{commit}"))
        dirty     (git "status" "--porcelain" "--untracked-files=no")
        ;; the jar is built from the working tree, so an untracked file under
        ;; src/ (or an untracked LICENSE) would ship without being in the tag,
        ;; and so would a file git ignores
        untracked (->> (some-> (apply git "status" "--porcelain" "--untracked-files=all" "--ignored" "--" jar-inputs)
                               str/split-lines)
                       (remove editor-file?)
                       (str/join "\n")
                       not-empty)
        user      (System/getenv "CLOJARS_USERNAME")
        token     (System/getenv "CLOJARS_PASSWORD")]
    (cond
      dirty  (throw (ex-info (str "Uncommitted changes to tracked files; commit first:\n" dirty) {}))
      untracked (throw (ex-info (str "Untracked files would go into the jar; commit or remove them:\n" untracked) {}))
      (nil? tagged) (throw (ex-info (str "Tag " tag " doesn't exist. Create it on the release commit: git tag -a " tag " -m " tag) {}))
      (not= head tagged) (throw (ex-info (str "Tag " tag " points at " (subs tagged 0 7) ", but HEAD is " (subs head 0 7)
                                              ". Tag the release commit (git tag -fa " tag ") before deploying.") {}))
      (or (nil? user) (nil? token)) (throw (ex-info "Set CLOJARS_USERNAME and CLOJARS_PASSWORD (a Clojars deploy token, not your password)." {})))))

(defn check
  "Run the release checks only (clean tree, tag at HEAD, credentials set).
  Builds nothing and sends nothing."
  [_]
  (check-release!)
  (println "clooq: ready to release" (str lib) version))

(defn deploy
  "Build the jar and push it to Clojars. Needs CLOJARS_USERNAME and CLOJARS_PASSWORD
  (a deploy token). Versions on Clojars are permanent."
  [_]
  (check-release!)
  (jar nil)
  (dd/deploy {:installer :remote
              :artifact  (b/resolve-path jar-file)
              :pom-file  (pom-file)})
  (println "clooq: deployed" (str lib) version "to Clojars"))
