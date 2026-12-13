# Getting started

This section gets clooq into a project. The [tutorial](tutorial/index.md#tutorial-your-first-queries) after it
shows the everyday calls, and the [cookbook](cookbook/index.md#sql-to-clooq-cookbook) maps SQL you know to clooq.

clooq needs a **PostgreSQL** database (see [Database support](background/should-you-use-it.md#database-support)),
a JDK and the Clojure CLI tools.

## 1. Add the dependency

clooq is on [Clojars](https://clojars.org/net.clojars.shevchuk/clooq). In your project's
`deps.edn`:

```clojure
{:deps {net.clojars.shevchuk/clooq {:mvn/version "0.0.2"}
        org.postgresql/postgresql   {:mvn/version "42.7.7"}}}  ; the JDBC driver
```

clooq needs Clojure 1.11 or newer. HoneySQL, next.jdbc, malli and clojure.data.json (the default
codec for json/jsonb columns) come in with clooq; the JDBC
driver is yours to choose. Add `org.clojure/test.check` to your test alias if you want
[generated test data](guides/malli.md#malli).

To use a checkout instead (to try a change, for example), depend on its path:
`clooq/clooq {:local/root "../clooq"}`, or on a revision of the repository:
`io.github.shevchuk/clooq {:git/url "https://github.com/shevchuk/clooq" :git/sha "<sha>"}`.

## 2. Add aliases for generation and the drift check

The aliases in this repository's `deps.edn` belong to clooq itself. In your project,
define your own:

```clojure
{:aliases
 {:clooq/gen   {:exec-fn clooq.codegen/generate!
                :exec-args {:ns-prefix myapp.db :out-dir "src"}}
  :clooq/regen {:exec-fn clooq.codegen/generate-from-snapshot!   ; no database needed
                :exec-args {:ns-prefix myapp.db :out-dir "src"}}
  :clooq/check {:exec-fn clooq.codegen/check!
                :exec-args {:ns-prefix myapp.db :out-dir "src"}}}}
```

`:ns-prefix` is the namespace prefix of the generated code (`myapp.db.users`,
`myapp.db.orders`, ...). The JDBC driver and clooq must be on the classpath, which
they are when they're in the top-level `:deps`.

## 3. Generate the code from your database

Point it at a database whose schema is current (for example your local development
database):

```bash
clojure -X:clooq/gen :jdbc-url '"jdbc:postgresql://localhost/app?user=app"'
```

This writes two things. **Commit both.**

| File | What |
|---|---|
| `resources/clooq/schema.edn` | The snapshot of the schema |
| `src/myapp/db/<table>.clj` | One namespace per table, with a `table` var and one var per column |

`:schemas`, `:include` / `:exclude` (table-name regexes), `:snapshot` and
`:clean?` are described in [Code generation and the snapshot](schema/code-generation.md#code-generation-and-the-snapshot).
Never edit the generated files by hand: the drift check reports edited files.

## 4. Create a datasource

Any next.jdbc connectable works:

```clojure
(require '[next.jdbc :as jdbc])

(def ds (jdbc/get-datasource {:dbtype "postgresql" :dbname "app" :user "app"}))
;; or a connection pool such as HikariCP, or a transaction
```

## 5. Keep it in sync

After every migration, regenerate the code and review the diff:

```bash
clojure -X:clooq/gen :jdbc-url '"jdbc:postgresql://localhost/app?user=app"'
```

A column that disappears from the database becomes an unresolved var in your code,
so the compiler and clj-kondo point at every place that used it.

In CI, apply your migrations to an empty database and run the drift check. It
writes nothing and exits with status 1 if the database, the snapshot and the
generated code disagree (see [How the check works](schema/drift-check.md#how-the-check-works)):

```bash
createdb app_ci
your-migration-tool migrate --url postgresql://localhost/app_ci
clojure -X:clooq/check :jdbc-url '"jdbc:postgresql://localhost/app_ci"'
```

To get the generated code back without a database (a fresh checkout, a CI job that
only builds), run `clojure -X:clooq/regen` from the committed snapshot.

You can also skip code generation and read the snapshot at runtime; see
[Code generation and the snapshot](schema/code-generation.md#code-generation-and-the-snapshot).

## Adopting it gradually

A clooq query is a HoneySQL map, so you don't have to convert everything at once.
Pass an existing map to `q/execute!`: it runs, but plain keywords aren't checked, and the
result values and keys can differ from next.jdbc's (see the migration section). Replace keywords with generated vars query by query, and those
queries get the checks.

[Moving from HoneySQL to clooq](migrating-from-honeysql.md#moving-from-honeysql-to-clooq) walks through it step by
step, including what changes in the results.
