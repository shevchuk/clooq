(ns clooq.json
  "JSON codec for json/jsonb columns: jsonista, clojure.data.json or
  cheshire — whichever is on the classpath (in that order) — or one set
  with `set-codec!`. Object keys are read as keywords.")

(defonce ^:private codec (atom nil))

(defn set-codec!
  "Use {:read (fn [string] data) :write (fn [data] string)}."
  [{:keys [read write] :as c}]
  (when-not (and (ifn? read) (ifn? write))
    (throw (ex-info "A JSON codec needs :read and :write functions" {:clooq/error :invalid-codec})))
  (reset! codec c))

(defn- try-resolve [sym]
  (try (requiring-resolve sym) (catch Exception _ nil)))

(defn- detect []
  (or (when-let [read-value (try-resolve 'jsonista.core/read-value)]
        (let [mapper ((try-resolve 'jsonista.core/object-mapper) {:decode-key-fn true})
              write  (try-resolve 'jsonista.core/write-value-as-string)]
          {:read #(read-value % mapper) :write #(write %)}))
      (when-let [read-str (try-resolve 'clojure.data.json/read-str)]
        (let [write-str (try-resolve 'clojure.data.json/write-str)]
          {:read #(read-str % :key-fn keyword) :write #(write-str %)}))
      (when-let [parse (try-resolve 'cheshire.core/parse-string)]
        (let [generate (try-resolve 'cheshire.core/generate-string)]
          {:read #(parse % true) :write #(generate %)}))))

(defn current-codec []
  (or @codec
      (reset! codec
              (or (detect)
                  (throw (ex-info (str "No JSON library for json/jsonb columns: add jsonista, "
                                       "clojure.data.json or cheshire, or call clooq.json/set-codec!")
                                  {:clooq/error :no-json-codec}))))))

(defn read-json [s] (when s ((:read (current-codec)) s)))
(defn write-json [v] ((:write (current-codec)) v))
