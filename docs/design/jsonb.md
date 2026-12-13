# JSONB support (design)

> Status: **design** — nothing here is implemented yet. This document records
> the plan for JSONB support in clooq: what the feature is, where it lives in
> the architecture, what already exists in the codebase, what the advisory
> (warning-level) layer is, and in which order the pieces should be built.
> It supersedes the earlier brainstorm in `JSONB.md`; where the two
> disagree, this document wins.

clooq knows every column's type, nullability, defaults and keys. For a jsonb
column it knows exactly this much: Clojure data goes in as `CAST(? AS jsonb)`,
Clojure data comes back out. What is *inside* the document — which keys exist,
what types they have, which paths the application reads — is invisible to
PostgreSQL's catalog, and therefore to introspection, the snapshot, the
generated vars and every check built on them. `clooq.jsonb` closes that gap
three ways: a small operator DSL, typed documents checked at the boundary, and
an advisory layer that catches the drift the database cannot see.

## How jsonb is actually used

Three patterns, in order of frequency:

| Pattern | How common | What it needs |
|---|---|---|
| Write a whole document, read it back; an occasional `payload->>'type' = 'x'` filter | **The main one** (event stores, audit logs, integration payloads, configuration) | typed documents (Layer 2) |
| Regular path extraction in WHERE/SELECT | A minority | the operator DSL (Layer 1) + schema-aware paths (Layer 3) |
| Predicates inside arrays (`any item with quantity > 2`) | Rare | jsonpath — out of scope for v1 |

This is why the build order below starts with typed documents, not with the
DSL: most jsonb columns never appear in a path expression, but every one of
them crosses the boundary on every write and every read.

## What exists today

Half of the feature is already in clooq:

- `clooq.malli/column-form` supports `:overrides {column schema}`, and an
  override for a json column **keeps the `:clooq/json` marker**: the value is
  validated against the schema *and* still parsed and serialized at the
  boundary (`db-transformer`).
- `clooq.malli.generator/column-generator` generates test documents from an
  override.
- `clooq.json` auto-detects jsonista → clojure.data.json → cheshire (or
  `set-codec!`). Namespaced keywords round-trip (`:user/id` ↔ `"user/id"`),
  sets are written as arrays.
- Result decoding handles jsonb-valued expressions (`jsonb_build_object`,
  subqueries) through `Prepared`'s `json-keys` and `clooq.jdbc/builder-fn`.
- `coerce-value` renders `CAST(? AS jsonb)` for literals that meet a json
  column; named parameters remember the column and are encoded when bound.

The real gap is narrower than "add schema overrides": **`assign-problems`
validates INSERT/UPDATE values through `cm/column-validator`, which is compiled
without overrides** (its cache keys on the column record alone), and the
`:overrides` given to `prepare`/`execute!` affect result decoding only. So
today:

```clojure
(q/insert-into products/table {products/attrs {:colour "red"}}) ; typo, stored happily
```

passes every check clooq has. Closing that is priority one, and it needs no new
SQL at all.

## Prior art

In Clojure, nothing connects a schema library to jsonb at the database layer.
GitHub searches for `malli jsonb`, `honeysql jsonb`, `topic:clojure jsonb` and
`clojure jsonb validation` return zero relevant repositories. What exists sits
at other layers:

- **encoding**: `jeffpsherman/postgres-jsonb-clojure` (a 2015 example showing
  how to extend `ISQLValues`), `io-tupelo/postgres` (a next.jdbc wrapper with
  jsonb codecs), `igrashaev/pg2` (a pure-Clojure driver with first-class jsonb
  support);
- **schema tooling**: `malli.json-schema`, `luposlip/json-schema`,
  `mpenet/pact` — JSON Schema in and out, nothing database-bound;
- **the closest relative**: `tatut/specql` — spec-defined PostgreSQL CRUD.
  Notably, it too integrates schema knowledge into the *query layer* rather
  than shipping an extension of the spec library.

Malli itself already covers the codec layer a standalone library would offer:
`malli.transform/json-transformer` (JSON-shaped data ↔ schema values),
`malli.json-schema`, `malli.generator`. **The empty cell is not "malli for
JSON" — it is "malli at the database boundary".**

Other ecosystems all solved it inside the query layer, never as an extension of
the validation library:

| Ecosystem | Feature | Where it lives |
|---|---|---|
| Elixir | Ecto `embeds_one` / `embeds_many`: changeset-validated structs dumped to jsonb | inside Ecto |
| TypeScript | Drizzle `jsonb().$type<T>()` composed with zod | inside Drizzle |
| Rust | sqlx `Json<T>`: rows decode into serde types | inside sqlx |
| Java | Hibernate 6 `@JdbcTypeCode(SqlTypes.JSON)`, hypersistence-utils | inside the ORM |
| Java | jOOQ's typed jsonb function wrappers | inside jOOQ |

The structural reason: **the moment and place of encoding are known only to
the query executor.** A validation library cannot know that "this schema is
that column in this query". Ecto embeds are precisely the "describe in a DSL,
map to jsonb" idea, and they live in the query layer because that is the only
place they can.

One more piece exists on the database side: `pg_jsonschema` (a Supabase
extension) validates jsonb against JSON Schema in CHECK constraints. Since
malli emits JSON Schema (and clooq already extends `json-schema/accept` for
`:clooq/decimal`), a migration-time bridge *Malli → JSON Schema → CHECK
constraint* is possible — the "schemas in the database" option without
inventing storage. It requires an extension, so it stays an optional extra,
not the design center.

## Where the feature lives

Three homes were considered.

### Not a layer over HoneySQL

Rendering stays HoneySQL's job in any case: a private SQL renderer would lose
`q/prepare`, parameter translation, the query-shape cache and interop with
hand-written fragments. But a *syntax-only* library (rendering jsonb operators
for plain keywords, with no schema knowledge) would just be a prettier
`q/raw`, and it fails for three concrete reasons:

1. **Aliasing.** A raw fragment cannot have `products.attrs` baked in at
   construction time: a self join (`s/aliased`, `s/of`) changes the qualifier.
   The column must remain a *value* inside the expression, so that `->honey`
   translates it (`column-kw` / `s/qualifier`) at render time.
2. **Checkability.** Every check rides on Column records — scope, types,
   casts, encoding. Keyword arguments fall out of all of them, exactly as
   `q/raw` does today.
3. **Encoding and inference.** `CAST(? AS jsonb)`, `expr-info`,
   `json-keys` decoding — clooq machinery, unavailable below clooq.

### Not a layer over Malli

Malli is the *representation* of knowledge; clooq is the *context of its
application*. A standalone malli-jsonb library would either duplicate what
malli already ships (`json-transformer` and friends) or have to reinvent clooq
to be useful at the boundary. The pure functions that genuinely need nothing
but malli — the round-trip fidelity explainer, shapes → malli forms — are kept
in `clooq.malli.jsonb` with malli-only dependencies, as an extractable kernel:
a candidate for a tiny standalone library or a metosin contribution, if demand
outside clooq ever appears. Extraction on demand, not a product.

### In clooq

The feature is a bridge, and the bridge belongs to the layer that knows both
banks. Concretely: **a jsonb expression is another kind of clooq expression
that renders through HoneySQL** — like `q/on-fk`, like casts, like everything
else. What distinguishes jsonb work from the rest of clooq is not where it
renders, but *where its knowledge comes from*: relational types come from
introspection, document structure comes from hand-written Malli and observed
data. That is the only conceptual novelty here, and it is why the feature has
two halves — an assertive one (a schema contract) and an advisory one
(observed shapes).

Malli is already a hard dependency of `clooq.core`, so the namespace split is
about API surface, not dependency weight.

## Layers and namespaces

```
clooq.malli.jsonb   typed columns, document schemas, path checking, shapes
                    (pure functions depend on malli only; extractable kernel)
clooq.jsonb         operator constructors, eager checks for attached schemas
        │
clooq.core          validate / coerce / expr-info / ->honey / prepare / execute!
        │
honey.sql           the only thing that renders SQL
```

- `clooq.jsonb` — the operator DSL. Constructors take Column records (typed or
  plain), produce ordinary HoneySQL-compatible data, and **throw eagerly** on
  schema contract violations, the way `q/=` throws on type mismatches.
- `clooq.malli.jsonb` — typed columns (`cm/typed`), the fidelity explainer,
  shapes inference and lint, path validation against schemas.
- Specter is deliberately absent (see the cut list).

## Layer 2: typed documents (the main practical value)

### Associating a schema with a column

```clojure
(def attrs (cm/typed products/attrs ProductAttrs))
;; a Column record with the schema attached, as data
```

Why a typed column *value* and not a global `cm/with-schema` registry:

- a global mutable association contradicts clooq's "no session, no global
  configuration" principle and creates cache-invalidation problems;
- columns are records, and `schema-cache` keys on the whole record
  (`cache-id`) — so validators, encoders and generators for a typed column
  **cache for free, with nothing to invalidate**;
- it is explicit and opt-in: the app owns the var in its own namespace, the
  generated `products/attrs` stays untouched;
- a `with-schema` sugar can be layered on top later if wanted.

Alternative considered and deferred: an annotations file merged by codegen and
checked by the drift check (fits the "schema as code" story; the file is the
source of truth and CI compares). Typed vars are simpler and don't touch
codegen.

### Wiring (the actual gap to close)

- `column-form` / `column-validator` / `column-encoder` / generators read a
  schema attached to the column record, the way they read `:overrides` today;
- `assign-problems` then validates INSERT/UPDATE documents **before the
  transaction starts**, with malli's error messages instead of a database
  exception from deep inside one;
- the result side (`result-columns`, `row-decoder`) picks the schema up the
  same way, so `:validate?` checks real documents read back;
- `:multi` variant schemas (event payloads discriminated by
  `[:multi {:dispatch :event/type} ...]`) work as schemas today; merging the
  json marker into `:multi` props via `with-props` needs an explicit test.

One honest detail: a document schema that should catch key typos must be a
**closed map** (`[:map {:closed true}]`); open maps pass unknown keys silently.
The doc for this feature should say so, loudly.

## Layer 1: the operator DSL

### API

Paths are vectors of keywords and integers — `[:color]`, `[:size :height]`,
`[:items 0 :sku]` — matching how Clojure navigates nested maps. Namespaced
keywords render as `"user/id"`, consistent with `clooq.json`'s round trip.

| clooq | PostgreSQL | inferred result |
|---|---|---|
| `(j/text c [:color])` | `attrs #>> '{color}'` | `:string` |
| `(j/get c [:size])` | `attrs #> '{size}'` | json, decoded to data |
| `(j/number c [:size :height])` | `CAST(attrs #>> '{size,height}' AS numeric)` | `:clooq/decimal` |
| `(j/int c [...])` | `CAST(... AS integer)` — only with a schema guarantee | `:int` |
| `(j/contains c {:color "red"})` | `attrs @> CAST(? AS jsonb)` | boolean, GIN-indexable |
| `(j/has-key c :color)` | `attrs ?? 'color'` (see escaping) | boolean, GIN-indexable |
| `(j/has-any-key c :a :b)` / `(j/has-all-keys ...)` | `attrs ?| ARRAY[...]` / `attrs ?& ARRAY[...]` | boolean |
| `(j/eq c {...})` | `attrs = CAST(? AS jsonb)` | boolean; exact equality, unindexed (sugar over what `(q/= c {...})` already renders) |
| `(j/set c [:shipping :status] "shipped")` | `jsonb_set(attrs, '{shipping,status}', to_jsonb(?))` | jsonb |

`j/get` returns a form with the `:clooq/json` marker, so the existing decoder
machinery (`json-keys`, `builder-fn`) parses the value — the same path
`jsonb_build_object(...)` already takes.

### Rendering: two tiers

- **Tier 1 — function forms.** `jsonb_extract_path`, `jsonb_extract_path_text`,
  `jsonb_set`, `jsonb_insert`, `jsonb_array_elements` are ordinary PostgreSQL
  functions. The column stays an *argument* of the call — alias-safe,
  param-safe — and these already render today through `q/call`. A large part
  of the read side needs **no new rendering machinery at all**.
- **Tier 2 — infix-only operators.** `@>`, `?`, `?|`, `?&`, `||`, `-`, `#-`
  have no callable function forms. The DSL produces a `[:clooq.jsonb/op ...]`
  head that `->honey` expands into an escaped raw fragment, substituting the
  alias-aware column name and safely quoted path literals. This is the same
  discipline `[:cast v [:raw t]]` already uses: **own SQL text only as
  terminal fragments, never a bypass of HoneySQL.**

Two rules that fall out of the environment:

- **pgjdbc parses `?` as a parameter placeholder** — the jsonb existence
  operator must be escaped as `??` in the rendered SQL.
- **Paths render inline, values as parameters.** Paths are code-level
  constants, the same trust level as identifiers, which clooq already renders
  inline with quoting. And an expression index such as
  `CREATE INDEX ON products ((attrs->>'color'))` only matches a query whose
  expression contains the literal path; once a prepared statement switches to
  a generic plan, a parameterized path cannot use it.

## Type details and traps

- `#>>` always returns **text**, and SQL NULL for a missing path. A missing
  path therefore behaves like a NULL column value — which is exactly what
  clooq's existing null-comparison check expects: `(q/= (j/number c [:h]) nil)`
  is rejected with the usual advice to use `q/is-null`.
- **The `::int` trap.** jsonb numbers are `numeric`; `CAST(attrs #>>
  '{h}' AS integer)` *errors* on `"9.0"` (text → integer does not parse
  decimals). The safe default is `j/number` (via `::numeric`, reads back as
  `BigDecimal`); `j/int` is offered only when a schema guarantees integers on
  that path.
- **JSON null vs missing key**: both read back as `nil`; `?` distinguishes
  them (`'{"a":null}'::jsonb ? 'a'` is true). Documented, not "solved" —
  `j/has-key` is the way to ask the question SQL can actually answer.
- **Non-JSON values in documents**: depending on the codec, `Instant` becomes
  a string (clojure.data.json, via `toString`) or fails to encode (jsonista
  without the JSR-310 module). Documents are data; dates in them are ISO
  strings by convention. No `j/instant` in v1.
- **Inference integration points**: the new expression heads need cases in
  `expr-info` (result forms), `expr-group` (comparison type groups) and
  `keyword-operators` (result label naming). Three small, well-defined edits.

## The advisory layer: shapes

### Why advisory at all

For relational columns introspection is an *authoritative* source, so clooq is
assertive — it throws. For documents there is no authoritative source: a
hand-written schema may be wrong, and scanned data may be incomplete. Softness
here is not a compromise; it is the epistemically honest position. The design
keeps three levels, each with a different source of truth:

| Level | Source of truth | Reaction |
|---|---|---|
| **L0** | the boundary itself: round-trip types | warnings, dev only |
| **L1** | scanned data: `jsonb-shapes.edn` | warnings; CI failure, opt-in, like `codegen/check!` |
| **L2** | a hand-written Malli schema (`cm/typed`) | errors at construction, like the rest of clooq |

### The shapes artifact

```clojure
;; resources/clooq/jsonb-shapes.edn — generated in dev, committed
{["public" "products" "attrs"]
 {:paths {[:color]        #{:string}
          [:size :height] #{:int}
          [:tags]         #{:vector}}
  :documents 124331}}
```

An observed document **shape** is a flat map: path → set of observed leaf
types. The symmetry with the snapshot is the point: for tables the catalog
lives in `pg_catalog` → `schema.edn`; for documents there is no catalog, so
**the data itself becomes the catalog**.
`(clooq.jsonb.shapes/scan! ds products/attrs {:sample 10000})` runs in dev
against a database with data, the file is committed, and CI compares code
against it exactly as `clooq.codegen/check!` does. The diff of the shapes file
is, in effect, a migration review for document schemas.

### Two kinds of inconsistency

**"Writes inconsistently"** — two mechanisms:

1. *Round-trip fidelity* (L0; needs no schema, because clooq sees write
   literals inside the query data):
   - a JSON number written from `59.90M` reads back as `Double` `59.9`, so
     equality with the written value is false;
   - `Instant` becomes a string or fails to encode, codec-dependent;
   - sets come back as vectors; nil-valued keys may become JSON null or be
     dropped, depending on the codec.
   Warning at construction: *"products.attrs: BigDecimal at path [:total]
   reads back as Double; equality with the written value will be false."*
2. *Shape drift against the corpus* (L1): a new key, or a type change on a
   known path.

**"Reads inconsistently"** — unobserved paths (L1):

```clojure
{:level :warning
 :clooq/error :jsonb/unobserved-path
 :column "products.attrs"
 :path [:colour]
 :message "Path [:colour] was never observed in products.attrs (124331 documents); observed top-level keys: :color, :size, :tags. A missing path returns SQL NULL and silently filters rows."}
```

And the pair that makes this worth building: the write warns that `:colour` is
a **new key**, the read warns that `[:colour]` was **never observed** — two
warnings pointing at the same typo more precisely than any validator. Neither
is proof alone; together they are close to certain.

### Where warnings surface

- **Warnings are data**: `(q/lint q shapes)` returns a vector of problems with
  `:level :warning`, in the same shape `q/validate` returns. Nothing new to
  learn.
- **Not in the constructors.** L2 contract violations throw at the call site
  (like `q/=`); L0/L1 observations cannot — the constructor has no source of
  truth at hand, and a global registry was rejected. Lint is a separate, pure
  pass over the query data: write literals are already visible in the walk
  that `assign-problems`/`coerce*` does, no database access is needed, and it
  is trivially testable.
- **Dev sugar, opt-in**: `{:lint? true}` on `q/execute!` prints warnings to
  stderr and never throws.
- **CI**: code vs `jsonb-shapes.edn`, the drift-check pattern. Failing the
  build is a choice, as it is for `codegen/check!`.

Deliberately absent from the advisory layer: nothing runs in production (the
corpus is loaded by dev/CI code only); L1 is not blocking by default; phrasing
is always *"never observed in N documents"*, never "does not exist" (a sampled
corpus misses rare keys); variant discrimination (`:multi`) stays in L2, where
the hand-written schema actually knows it.

## What we deliberately don't build

- **Specter.** An extra hard dependency for userland code: path validation is
  `malli.util/get-in`; the validate → transform → validate helper is ten
  lines in the application; generating navigators from schemas is a different,
  bigger project.
- **Dynamic schemas stored in the database** ("option B"). The
  `pg_jsonschema` bridge makes it possible later, if ever needed; it is not
  the design center.
- **Mutation tracking.** SQLAlchemy's `MutableDict`/`MutableList` for jsonb
  columns are the canonical cautionary tale. clooq's "rows are values" stays.
- **A private SQL renderer.** The moment jsonb expressions stop being
  HoneySQL-compatible data, they lose `q/prepare`, parameter translation, the
  shape cache and interop with hand-written fragments.
- **"JSONB as nested relational tables" marketing.** The DSL covers object
  paths and containment; element predicates need jsonpath, statistics and
  constraints don't exist inside documents. See the honest limits.

## Honest limits

- The planner has **no statistics inside jsonb**: selectivity estimates for
  path filters are guesses, and plans on joins may be wrong. The DSL cannot
  fix this (partially mitigable with `CREATE STATISTICS` on expressions, by
  the user).
- **Indexes are the user's job**: GIN for `@>`/`?`, expression indexes for
  paths — and expression indexes only match literal paths (another reason
  paths render inline). The DSL should document exactly what SQL it renders,
  so indexes can be written to match.
- `jsonb_set` is **read-modify-write**: concurrent updates lose changes.
  Applications need `FOR UPDATE` or an optimistic version column.
- `||` merges **top-level keys only**.
- Classic operators are ancient and stable; **jsonpath is young and moving**
  (PG 12–17 churn). One more reason to ship classic operators first.

## Is it worth it

- A **completeness feature** for the existing PG-only audience (jOOQ-style
  coverage), not a growth driver. It removes the README's own confession:
  "JSON operators: `->`, `->>` and `@>` have to go through `q/raw`".
- The frequency-weighted value is **L2 > L1 > L3**: most jsonb columns never
  appear in path expressions, but all of them cross the boundary.
- ~60% of Layer 1 is already possible today via `q/call` with PostgreSQL's
  function forms — the DSL's marginal value is vector paths, casts, the
  infix-only operators, inference and path checking. **Build it small.**
- The fork "document storage vs queried entities" barely matters to the
  design: both need both halves; the difference is the Malli shape (a plain
  map vs `:multi` on a discriminator) and the index strategy. The DSL is
  schema-optional, which covers both.

## Build order

| # | Piece | Why this order |
|---|---|---|
| 1 | `cm/typed` + wiring into `assign-problems` (L2 typed documents) | closes the real gap; no new SQL |
| 2 | `clooq.jsonb` read side: `text` `get` `number` `contains` `has-key` + inference | replaces every `q/raw "attrs->>'…'"`; the function tier needs no new rendering |
| 3 | path checking and types from schemas (`mu/get-in`); L0 fidelity warnings | value rides on 1 and 2 |
| 4 | update operators: `j/set` (values wrapped in `to_jsonb(?)`), `j/merge`, `j/delete` | after the read side proves itself |
| 5 | shapes corpus + `q/lint` (L1 advisory, CI) | read-path lint needs DSL paths visible as data — after 2 |
| 6 | jsonpath; `pg_jsonschema` bridge | optional, later |

## Open questions

- Naming: `j/text` in a `clooq.jsonb` namespace (preferred) vs `q/json-text`
  in `clooq.core` (the brainstorm's version).
- Does `j/int` exist at all, or only `j/number`?
- Shapes scan: sample size vs full scan; how to keep the artifact small for
  wide columns.
- Lint output: data only, or also the `:lint?` stderr sugar?
- jsonpath: support `@?` / `@@` (`j/path-exists`, `j/path-query`) at all, and
  if yes, after how much demand?

## Review (2026-12-01)

> Reviewer: ECA (AI assistant), at the author's request. The text above is
> left as written; this section records where the review disagrees with it.
> Nothing here is applied to the design yet.

**Verdict.** The diagnosis is right and so is the build order: the gap is at
the boundary, not in the operator DSL, and typed documents come first. One
statement is factually wrong (finding 3), and findings 1, 2 and 5 change what
gets built.

**How this was checked.** Findings marked *(REPL)* were run against this
repository (`clojure -M:dev`, HoneySQL 2.7.1295, malli 0.20.4,
clojure.data.json as the codec) with hand-built `Column`/`Table` records and
no database. Findings marked *(PostgreSQL, not run)* come from knowledge of
PostgreSQL's behaviour and were **not** executed against a server; each needs
a test in `postgres_test.clj` before the design relies on it.

The gap described in "What exists today" is confirmed *(REPL)*:
`(q/validate (q/insert-into tbl {attrs {:colour "red"}}))` returns `[]`.

### Findings

1. **The read side of a typed document does not round-trip** *(REPL)*. With
   an override of

   ```clojure
   [:map {:closed true}
    [:id :uuid] [:at :time/instant] [:kind [:enum :a :b]]
    [:tags [:set :string]] [:total :clooq/decimal] [:n :int]]
   ```

   a value validates and encodes, but decoding the encoded text through
   `db-transformer` gives `:id` and `:at` as strings, `:kind` as `"a"`,
   `:tags` as a vector and `:total` as `Double` `59.9`. The decoded value
   fails the same schema on `:id`, `:at`, `:kind` and `:tags`. So "the result
   side picks the schema up the same way" is not enough: any schema that uses
   a non-JSON-native leaf writes fine and breaks `:validate?` on read.

   Decoding the parsed document with `mt/json-transformer` composed with
   `malli.experimental.time.transform/time-transformer` restores the uuid,
   the keyword enum, the set and the `Instant`, and the result validates. The
   wiring section should state that the json node decodes its children with
   that transformer.

   This also moves most of the L0 fidelity list out of the advisory layer:
   with a schema attached, sets, uuids, keywords and instants are *fixed* by
   decoding rather than warned about. `BigDecimal` is the exception — it
   still reads back as `Double`; `clojure.data.json` returns `59.90M` with
   `:bigdec true`, so that one is a codec option, not a schema matter.

2. **Tier 2 (`[:clooq.jsonb/op ...]` expanded to a raw fragment) is not
   needed** *(REPL)*. HoneySQL ships `honey.sql.pg-ops`, which registers
   `->`, `->>`, `#>`, `#>>`, `@>`, `<@`, `?`, `?|`, `?&`, `#-`, `@?`, `@@`.
   After requiring it:

   | form | renders |
   |---|---|
   | `[:->> col [:inline "color"]]` through `q/format` | `(products.attrs ->> 'color')` |
   | the same with `(s/of p col)` | `(p.attrs ->> 'color')` |
   | `[:? :attrs [:inline "color"]]` | `attrs ?? 'color'` |
   | `[(keyword "@>") :attrs [:cast [:lift "{}"] :jsonb]]` | `attrs @> CAST(? AS JSONB)` |

   Alias translation works and `?` is already escaped as `??`. Without the
   require, `[:->> ...]` renders as `->>(attrs, 'color')`, which is what the
   README's "have to go through `q/raw`" describes.

   The cost is that `register-op!` mutates HoneySQL process-wide, which sits
   against the README's "Nothing is extended globally". It is additive (it
   only replaces a rendering that was never valid SQL), but it is a decision
   to make explicitly. "Prior art" should mention this namespace either way.

3. **The `jsonb_set` limit is stated backwards** *(PostgreSQL, not run)*.
   `UPDATE t SET attrs = jsonb_set(attrs, ...)` is a single statement. Under
   READ COMMITTED a concurrent update of the same row waits for the row lock
   and re-evaluates the expression against the new row version, so two
   `jsonb_set` calls on different paths do not lose each other's change. The
   lost update belongs to the *main* pattern of this document: read the
   document, change it in Clojure, write it back whole. `j/set` is the remedy
   for that, not an instance of it.

   The traps that do apply to `j/set` as specified:

   - `jsonb_set` is strict: a SQL `NULL` new value returns `NULL`, so setting
     a path to `nil` would null the whole document (or fail on a NOT NULL
     column);
   - `to_jsonb(?)` depends on the type the driver declares for the parameter
     and cannot take a map or vector.

   Rendering the value as `CAST(? AS jsonb)` over `clooq.json`-encoded text —
   what `coerce-value` already does — covers scalars, collections and `nil`
   (as JSON `null`) uniformly.

4. **`j/text` renders `#>>`, but indexes are usually written on `->>`**
   *(PostgreSQL, not run)*. An expression index on `(attrs->>'color')` is
   matched by expression, and `attrs #>> '{color}'` and
   `jsonb_extract_path_text(attrs, 'color')` are different expressions. A
   user moving from `q/raw "products.attrs->>'color'"` to `j/text` would lose
   the index silently. Suggested rule: a one-segment path renders `->>` /
   `->`, longer paths render one fixed form, and the document says which.

   The API table and the rendering section also disagree with each other
   here: the table shows operators, Tier 1 says the read side uses function
   forms. `(q/call :jsonb_extract_path_text col [:inline "size"] [:inline
   "height"])` does render today *(REPL)*, as
   `JSONB_EXTRACT_PATH_TEXT(products.attrs, 'size', 'height')`.

5. **`cm/typed` leaves the gap open for the generated var.** A typed column
   is a second var for the same column. Every call site that uses
   `products/attrs` — and every `SELECT` through the table's own columns —
   stays unvalidated, which is exactly the insert shown in "What exists
   today". Mechanically the approach is sound *(REPL)*: a `Column` with an
   extra key is still a column, renders, and is currently ignored by
   validation and `result-columns`, as expected before the wiring.

   Suggestion: keep the attached schema as the primitive, but make the
   deferred alternative (annotations merged by codegen, so `products/attrs`
   itself carries the schema) the target rather than an afterthought. The
   wiring is identical for both. Precedence against a per-call `:overrides`
   entry for the same column should be defined.

6. **`with-props` fails on references, not on `:multi`** *(REPL)*. The
   `:multi` case flagged as needing a test works: the marker is merged, and
   the schema decodes and encodes. What throws is a document schema given as
   a registry reference (`::doc`, `:malli.core/invalid-schema`) or as a
   compiled `Schema` (`:malli.core/infinitely-expanding-schema`) — the usual
   way to define large or recursive documents. Wrapping instead of merging,
   `[:schema {:clooq/json true} X]`, works for all three: `json-form?` is
   true, and it decodes, encodes and validates.

7. **`mu/get-in` does not see through `:maybe` or `:multi`** *(REPL)*. It
   resolves `[:size :height]` in nested maps and `[:items 0 :sku]` through a
   vector, but returns `nil` for the same path under
   `[:size {:optional true} [:maybe [:map ...]]]` and for a key inside a
   `:multi` branch. "Path validation is `malli.util/get-in`" (cut list)
   therefore understates the work: path checking needs its own walker over
   `:maybe`, `:multi`, `:or` and references, and the event-payload case —
   the main pattern — is the hardest one. It also needs a rule for open maps,
   where an undeclared key cannot be an error.

8. **The shapes artifact is weaker than the snapshot analogy suggests.**
   `schema.edn` is reproducible from migrations; a sample of data is not. CI
   has no data to scan, so the CI check can only be "code against the
   committed file", and a scan of a dev database describes fixtures, not
   production. Every legitimate new key warns as a "new key" until someone
   edits the file by hand — at which point it is a hand-written schema, a
   weaker duplicate of L2. The `:documents` count also changes on every scan
   and makes the diff noisy.

   The scan itself is worth keeping for two other jobs:

   - bootstrap: shapes → a draft Malli schema to start L2 from;
   - conformance: report existing documents that violate an L2 schema.

   The second one is missing from the design and is needed before L2 can be
   switched on for a column with history: a closed-map schema plus
   `:validate?` will reject legacy documents on read.

### Smaller points

- `cm/typed` is placed in `clooq.malli` by its alias and in
  `clooq.malli.jsonb` by the namespace list. Attaching a schema to a column
  is not jsonb-specific (`:overrides` works for any column), so `clooq.malli`
  is the natural home.
- `clooq.jsonb.shapes/scan!` is a third namespace that the layer diagram does
  not show; it needs JDBC, so it cannot live in the malli-only kernel.
- The API table shows `?|` and `?&` unescaped; the `??` rule applies to them
  too (`??|`, `??&`).
- Paths should accept strings as well as keywords and integers, for keys that
  do not make good keywords.

### Effect on the build order

- Step 1 grows: it includes the json-aware decode (finding 1) and the
  `[:schema ...]` wrapper (finding 6), with a round-trip test per leaf type.
- Step 2 shrinks: operators come from `honey.sql.pg-ops` (finding 2), leaving
  constructors, inference and the `->>` vs `#>>` decision (finding 4).
- Step 3 is larger than "`mu/get-in`" (finding 7).
- Step 4 uses `CAST(? AS jsonb)` for values (finding 3).
- Step 5 is worth reconsidering as bootstrap + conformance (finding 8) before
  any lint is built.
