# Why clooq is not an ORM

An ORM (object-relational mapper) turns database rows into objects and then manages those
objects for you: it gives them identity, tracks their changes, loads their relations on
access, saves whole object graphs, and usually hides the SQL behind an API. clooq does none
of that. It is closer to jOOQ than to Hibernate: a generated model of your schema, and
queries checked against it.

| What an ORM typically does | What clooq does instead |
|---|---|
| Turns rows into entity objects with an identity | Rows are **plain Clojure maps**. They are values: two rows with the same contents are equal, and nothing remembers where they came from. |
| Tracks changes and saves them for you | **Nothing is tracked.** Changing a map changes only the map. You write the statement: `(q/update users/table (q/set {...}) (q/where ...))`. |
| Loads related objects lazily, when you touch them | **Nothing loads on access.** Without `q/with` a row has no related rows. With it, you get one extra query per relation, and you asked for it. |
| Saves an object graph (a parent and its children) | **One statement writes to one table.** A parent and its children are separate statements in a transaction (example below). |
| Needs entities declared by hand | **Nothing is declared.** Tables, columns and relations are read from the database. |
| Hides SQL behind an object API | **SQL stays visible.** A query is a HoneySQL map, and `q/format` shows the SQL and parameters before anything runs. |
| Keeps a session or unit of work, often global | **No session, no global configuration.** Any next.jdbc connectable works, including a transaction. The only shared state is internal caches of compiled queries and schemas (`q/clear-caches!` empties them). |

Saving a parent with its children, without an object graph:

```clojure
(jdbc/with-transaction [tx ds]
  (let [user (q/execute-one! tx (q/insert-into users/table {users/email "fay@x.io" users/name "Fay"}
                                               (q/returning users/id)))
        id   (:users/id user)]
    (q/execute! tx (q/insert-into orders/table [{orders/user-id id orders/total 10.00M}
                                                {orders/user-id id orders/total 5.50M}]))))
```

Reading it back shows plain rows, with no hidden loading:

```clojure
(q/execute! ds (q/select [users/email orders/total] (q/from users/table)
                         (q/join orders/table (q/on-fk orders/table users/table))
                         (q/where (q/= users/id id)) (q/order-by orders/total)))
;; => [{:users/email "fay@x.io" :orders/total 5.50M}
;;     {:users/email "fay@x.io" :orders/total 10.00M}]
```

## What it shares with ORMs

Two things come close to what ORMs do, so be clear about them:

- **Mapping values.** clooq converts values between SQL and Clojure types by column type
  (`timestamptz` ↔ `Instant`, `jsonb` ↔ Clojure data, enums, arrays). That is the *mapping*
  half of "object-relational mapping", without objects. See
  [The database boundary](../guides/database-boundary.md#the-database-boundary).
- **Knowing the relations.** It reads foreign keys and uses them for `q/on-fk` and
  `q/with`, which nests related rows under their parents. You still ask for each of them in
  the query, and the result is plain nested maps. See [Related rows](../guides/related-rows.md#related-rows-qwith).

## Why this matters

- **What you see is what runs.** There are no queries you didn't write, so no N+1 queries
  appear by surprise.
- **Nothing to get out of sync.** There is no session to flush, no detached or stale
  object, and no cache between your code and the database.
- **Results are data.** Rows print, compare, serialize and go straight into tests.
- **You keep SQL's power.** Anything HoneySQL can render still works, so window functions,
  CTEs and upserts are not limited by an object model.

The cost is that you do the work an ORM would do for you: you write the `UPDATE`, you decide
when to fetch related rows, and you order parent and child writes yourself. If you want that
done automatically, an ORM may suit you better; clooq is for people who want SQL, with the
schema checked.
