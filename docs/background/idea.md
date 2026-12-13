# The idea behind clooq

clooq makes **the database schema part of your Clojure code**.

Everything else follows from that one decision: generated vars for tables and columns,
checks on queries before they run, values converted by column type, and Malli schemas
that come from the database instead of being written a second time.

It takes the part of jOOQ that matters most, "the schema is code", and brings it to
Clojure without leaving the Clojure ecosystem. It does not bring its own SQL engine or an
ORM. Its query functions build HoneySQL maps, and it sits on top of HoneySQL, next.jdbc
and Malli.

## 1. The problem

The usual Clojure stack for PostgreSQL is:

- **next.jdbc** talks to the database;
- **HoneySQL** builds SQL from Clojure data;
- **Malli** validates data;
- a migration tool (Ragtime, Migratus, Flyway, ...) changes the schema.

A query in that stack looks like this:

```clojure
(sql/format {:select [:users.email]
             :from   [:users]
             :where  [:= :users.id 42]})
```

That is correct HoneySQL. But HoneySQL knows how to *build SQL*, not what *your database*
looks like. It does not know whether:

- the table `users` exists;
- the column `email` exists;
- `users.id` is an integer, a UUID or something else;
- the column accepts NULL, or has a maximum length;
- an enum column accepts the value you are passing.

Now a migration renames `users.email` to `users.email_address`. Your Clojure code still
compiles. The query is still constructed. Everything looks fine until that code path runs
in production and PostgreSQL answers `column users.email does not exist`.

The database and the application code are two descriptions of the same thing, and nothing
connects them. clooq connects them.

## 2. How it works

Three steps, each one a function of the previous.

### Step A: the schema becomes code

clooq connects to PostgreSQL, reads the real structure (tables, columns, types, nullability,
defaults, keys, enum labels) and writes it down as an EDN **snapshot**
(`resources/clooq/schema.edn`). From the snapshot it generates one Clojure namespace per
table.

```sql
CREATE TABLE users (
  id     BIGSERIAL PRIMARY KEY,
  email  VARCHAR(255) NOT NULL,
  age    INTEGER,
  status user_status NOT NULL
);
```

becomes, conceptually:

```
myapp.db.users/table
myapp.db.users/id
myapp.db.users/email
myapp.db.users/age
myapp.db.users/status
```

You write those vars instead of typing keywords. **This is the most important part.**
Rename `email` to `email_address`, regenerate, and the var `users/email` is gone. The
compiler and clj-kondo now point at every place that used the old column, and "find
references" lists them. The mistake is found while you edit, not in production.

### Step B: queries know the schema

```clojure
(q/select [users/email]
          (q/from users/table)
          (q/where (q/= users/id 42)))
```

This is still a HoneySQL map underneath. clooq adds checks on top, so this fails when the
query is built, with a message, before any SQL is sent:

```clojure
(q/= users/id "42")
;; Type mismatch in [:= :users.id "42"]: users.id is bigint (numeric), but "42" is text
```

It also catches:

- columns used that are not in `FROM`/`JOIN`;
- enum values that do not exist;
- NULL assigned to a NOT NULL column;
- values longer than a `varchar(n)`;
- required columns missing from an `INSERT`;
- joins between tables that have no foreign key (`q/on-fk`).

Be precise about *when*. The vars give **compile-time** protection against missing or renamed
columns. The type, NULL, enum and length checks run at **runtime**, when the query is built,
which is still before it reaches the database.

### Step C: the schema becomes Malli schemas

The same snapshot can produce Malli schemas for:

- database rows;
- `INSERT` and `UPDATE` payloads;
- query results;
- API request and response validation;
- test data.

```clojure
(cm/insert users/table {:keys :unqualified})   ; payload for POST /users
(cm/result recent-spenders)                    ; what a query returns
```

A column such as `email VARCHAR(255) NOT NULL` already says what an incoming payload must
look like. You do not maintain that constraint again in an API schema and again in test
fixtures. The database is the common source.

### In one picture

```
PostgreSQL
    |
    v
introspection ──> schema.edn (the snapshot, in git)
                      |
                      +──> generated Clojure namespaces   (vars for tables and columns)
                      |
                      +──> query validation               (types, NULLs, enums, scope)
                      |
                      +──> JDBC encoders and decoders     (values converted by column type)
                      |
                      +──> Malli schemas                  (rows, payloads, results, test data)
```

A CI check closes the loop: it compares the database, the snapshot and the generated code,
and fails the build when they disagree. A migration merged without regenerating cannot slip
through.

## 3. What this gives you

Four things follow from knowing the schema, beyond the basic checks.

### Joins from foreign keys

You can write the join condition yourself:

```clojure
(q/join orders/table (q/= orders/user-id users/id))
```

or let clooq take it from the database, since the foreign key already says it:

```clojure
(q/left-join orders/table (q/on-fk orders/table users/table))
```

This is more than shorthand. The database already knows the relationship, so there is no
reason to declare it a second time in application code, where it can drift.

### Related rows without N+1

Users with their orders. An ORM that loads them lazily sends one query for the users and
one more per user. `q/with` sends **one extra query per relation**, in batches:

```clojure
(q/execute! ds
  (q/select [users/email]
            (q/from users/table)
            (q/with orders/table)))
```

For 500 users that is two queries, not 501. It nests (orders with their items), and the
relations come from the foreign keys, so nothing is declared.

### Values converted by column type

clooq uses the column's type to encode what you write and decode what you read, so you do
not keep a pile of custom JDBC conversion rules.

| PostgreSQL | In Clojure |
|---|---|
| `timestamptz` | `java.time.Instant` |
| `timestamp` | `LocalDateTime` |
| `date` | `LocalDate` |
| `numeric` | `BigDecimal` |
| `jsonb` | Clojure data |
| enum | string (cast added for you) |
| arrays | vector |

### Results with a known shape

clooq can work out what a query returns: the columns, their types, whether they can be
NULL, and how a `LEFT JOIN` makes columns nullable.

```clojure
(cm/result recent-spenders)
;; [:vector [:map [:users/email [:string {:max 255}]]
;;                [:spent [:maybe :clooq/decimal]]]]
```

`:spent` is `[:maybe ...]` because a user without orders has none. That schema can check
real rows, document an endpoint, or generate test data.

## 4. What it deliberately is not

- **Not an ORM.** SQL stays visible. A clooq query is a HoneySQL map you can print, merge
  and test, and anything HoneySQL can render still works.
- **Not a new SQL engine.** HoneySQL already renders SQL, and next.jdbc already talks to the
  database. clooq's functions (`q/select`, `q/where`, ...) only build HoneySQL maps. What clooq
  adds is the one missing piece: knowledge of the schema.
- **Not a migration tool.** It reads the schema your migrations produce and checks that the
  code still matches it.

## 5. The costs, honestly

- **PostgreSQL only.** Enums, arrays, jsonb and result inference use PostgreSQL's rules.
- **A generation step becomes part of the workflow:** migrate, introspect, regenerate,
  commit, and run the drift check in CI. That is the price of the schema being code.
- **Raw SQL is not checked.** `q/raw` and plain keywords bypass the validation for the
  parts that use them.
- **Not everything in the database is understood.** Check constraints, triggers, view
  definitions and permissions are out of scope, and so is a change of *meaning* when the
  type stays the same (a column that now holds cents instead of euros).
- **Early.** Version 0.0.2, and the API may still change.

## Where to go from here

- The [tutorial](../tutorial/index.md) walks through queries step by step, the
  [cookbook](../cookbook/index.md) puts SQL next to its clooq form, and
  [moving from HoneySQL](../migrating-from-honeysql.md) converts an existing project.
- [Malli](../guides/malli.md) explains the Malli side in detail.
- [architecture.svg](../architecture.svg) is the picture of the build-time and run-time flow.
