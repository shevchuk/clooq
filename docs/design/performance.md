# Performance

`clojure -M:test:perf` runs ratio-based performance tests (H2 in memory) and
prints a report. One run on a laptop:

| Scenario | Median |
|---|---|
| Fetch one row by primary key: next.jdbc | 5.0 µs |
| Fetch one row by primary key: clooq, prepared | 5.1 µs |
| Fetch one row by primary key: clooq, ad hoc query, a new id each call (cached by shape) | about 1.9× next.jdbc (another run) |
| Read 10,000 rows × 6 columns: next.jdbc `as-maps` | 5.57 ms |
| Read 10,000 rows × 6 columns: clooq, decoded | 5.86 ms |
| 500 users with their orders: a query per user (N+1) | 8.07 ms |
| 500 users with their orders: `q/with` (2 queries) | 1.43 ms |
| Validate + coerce + render a join/aggregate query | 54 µs |
| Bind the same query, prepared | 0.23 µs |
| Validate a result row: schema built each time / compiled and cached | 23.6 µs / 0.22 µs |

The tests assert ratios, not times:

- prepared clooq stays under 2× a hand-written next.jdbc call;
- reading and decoding stay under 3× next.jdbc;
- binding is more than 20× cheaper than rendering;
- cached validators are more than 20× faster than uncached ones;
- `q/with` is more than 2× faster than a query per row. That's measured in memory,
  where a query costs no network round trip; against a real server the gap grows
  with every row.
