# The database boundary

| Column | Written as | Read as |
|---|---|---|
| timestamptz | `Instant` (sent as `OffsetDateTime`) | `Instant` |
| timestamp / date / time / timetz | `LocalDateTime` / `LocalDate` / `LocalTime` / `OffsetTime` | same, read without loss |
| enum | string, `CAST(? AS mood)`, checked against the labels | string |
| array | vector (nested for more dimensions). `q/format` and `q/prepare` render a literal as `CAST(ARRAY[?, …] AS t[])`; `q/execute!` of a query map and named parameters send the vector as one PG array literal, `CAST(? AS t[])`. The stored value is the same. A vector that holds a column or an expression always stays `ARRAY[…]` | vector, each element read like a column of its type (bytea elements as byte arrays) |
| json / jsonb | any Clojure data, sent as JSON text with a cast | Clojure data (keyword keys) |
| real | `Double` | `Double`, widened without float noise |
| numeric(p,s) | number, checked against p and s | `BigDecimal` |
| bit(n) / varbit, and arrays of them | a string of 0s and 1s, sent as `CAST(? AS varbit)` (`varbit[]` for arrays) | string |
| money | a string or a number, sent as `CAST(? AS money)`; compared with a string or a number the same way | string (the text form depends on the server's locale) |

Values PostgreSQL accepts are accepted as written: any number for a float column, a `BigInt`
for an integer column, an `OffsetDateTime`, `ZonedDateTime` or `java.util.Date` for timestamptz.
Lengths count characters as PostgreSQL does (an emoji is one).

Known limits: a `bit(n)[]` column can be written but not compared with a literal (PostgreSQL has
no operator for `bit[] = varbit[]`); json elements of arrays with two or more dimensions are read as JSON text (one
dimension is decoded); a map next to a json column is always data, so a subquery written as a
bare map can't be compared with or assigned to a json column (wrap it in `[:raw ...]`); a plain
`java.util.Date` can't be compared with a `timestamp` or `date` column (the driver can't bind it:
use a `LocalDateTime`, a `java.sql.Timestamp` or an `Instant` for timestamptz). Arrays of three or
more dimensions are read from their text when the driver's result set can't read them.

JSON goes through jsonista or cheshire when one is on the classpath, otherwise through
clojure.data.json, which comes with clooq; or through a codec set with `clooq.json/set-codec!`.
Namespaced keys keep their namespace (`:user/id` is stored as `"user/id"`), and sets are
stored as arrays.
