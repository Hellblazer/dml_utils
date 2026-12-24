# dml_utils

## Purpose

dml_utils rewrites large PostgreSQL tables without one long-running statement (and one long transaction) on the table.
You hand it a DML template — anything PostgreSQL can run, including `UPDATE`,
`DELETE` or `INSERT ... SELECT` with joins and subqueries — and it
applies that template over the table in fixed-row chunks, each committed in one
transaction by a long-lived background worker, so a multi-million-row backfill
makes durable progress and a re-run resumes where it stopped (see
[Processing a table in chunks](#processing-a-table-in-chunks)). Chunks can be
processed in parallel by a pool of long-lived workers, a run can be paused and
resumed without losing progress, and each completed chunk records the rows it
changed so progress and an ETA are queryable.

It works on a table with a **primary key of up to four columns**, each of type
`smallint`, `integer`, `bigint`, `text`, `uuid`, `timestamptz` or `bytea` (the
column names need not be `id`); the chunks are primary-key ranges, so the
planner can use the primary-key index.

It is packaged as Liquibase-managed SQL, so installing it means applying the
bundled changelog with the Liquibase CLI — there is nothing to build and no
Docker required (see
[Installing with the Liquibase CLI](#installing-with-the-liquibase-cli)).

## What is in the box

Liquibase loads three application schemas, layered so nothing lower depends on
anything above it:

- **`dml_utils`** — the caller-facing API: the `dml_utils.run_migration_chunks`
  procedure and the `run_function_over_table` procedure, plus the run controls (`set_migration_run_sql_text`,
  `set_migration_run_function`,
  `set_migration_run_threads`, `set_migration_run_sleep_ms`,
  `set_migration_run_retries`, `pause_migration_run`, `resume_migration_run`,
  `archive_migration_run`, `cancel_migration_run`), the read-only explain
  helpers (`explain_migration_chunks`/`explain_migration_chunk`,
  `explain_migration_run_chunk`, and
  `explain_function_over_table`/`explain_function_over_table_chunk`) and the
  inspection and cleanup helpers (`migration_run_summary`,
  `migration_run_leaves`, `migration_run_progress`, `migration_boundaries`,
  `migration_errors`, `delete_archived_migration_runs`). It depends on the two
  schemas below.
- **`dml_utils_lib`** — the engine: the generic catalog and template helpers,
  the worker-pool supervisor, the long-lived `run_migration_worker` body, and the
  internal helpers that populate boundaries, claim chunks, record errors and
  maintain the run. It may use `dml_utils_data`, never `dml_utils`.
- **`dml_utils_data`** — the data layer: the shared domains (`non_null_text`,
  `positive_integer`, `non_negative_integer`, `non_null_boolean`,
  `non_null_bigint`, `non_negative_bigint`, `positive_bigint`,
  `non_null_timestamptz`, `non_null_oid`), the
  `migration_key` composite type that packs a boundary's key value (position-aligned arrays, one per key kind, including
  `timestamptz` and `bytea`), and the
  fixed-row chunk migration tables `migration_run` / `migration_boundary` /
  `migration_run_leaf` / `migration_run_worker_progress` (`migration_error`
  records failed chunks), plus their trigger functions. `migration_boundary` is
  the authoritative completion record, `migration_run` holds control/configuration
  state and finalized totals, and `migration_run_worker_progress` holds the
  per-worker progress shards and the reserved reconciliation/baseline shard.

Liquibase's own tracking tables are kept out of all three schemas: they live in
a dedicated `liquibase` schema as `liquibase.dml_utils_databasechangelog` and
`liquibase.dml_utils_databasechangeloglock`.

Every table carries `created_at`/`updated_at` (both `timestamptz NOT NULL
DEFAULT now()`), and the shared `dml_utils_data.set_updated_at()` trigger keeps
`updated_at` current on every `UPDATE`, so a caller cannot bypass it.

## Processing a table in chunks

`dml_utils.run_migration_chunks` runs a DML statement over a large table in
fixed-row chunks using a pool of long-lived `pg_background` workers, so a
long-running backfill does not hold one giant statement (and one long
transaction) on the table. Each worker executes one chunk per transaction and
commits it, so progress is durable and a re-run resumes where it stopped; the
worker stays alive for the next chunk instead of paying process start-up and cold
cache costs on every chunk.

The chunks can be processed in parallel: `i_threads` (default `1`) sets how many
long-lived workers run at once (capped at the number of pending chunks), so a run
can use several CPU cores and finish sooner on a fast storage system. It is not
free — parallel chunks contend for the same table's locks and pages, and it must
not exceed both `max_worker_processes` and `pg_background.max_workers` (default

16) — so tune it to the workload (see [How it works](#how-it-works)).

### Why pg_background

The work is done through [`pg_background`](https://github.com/vibhorkum/pg_background),
which runs SQL in a background worker with an **autonomous transaction**: a
worker's `COMMIT` is independent of the caller's transaction, so a chunk is
committed while the calling `run_migration_chunks` is still running, and each
worker is a separate backend.

This used to be a function. The entry point is now a stored procedure that
`COMMIT`s after every supervisor loop pass: a procedure is the only in-database
way to commit, and without that commit each statement's snapshot would hold the
vacuum horizon for the whole run. The coordinator's `backend_xmin` is renewed at
every pass, and each long-lived worker commits one transaction per chunk (and
commits between its 100 ms throttle/retry slices), so neither the coordinator
nor a worker holds one snapshot across chunks. That matters because `VACUUM`
removes a dead row only once no snapshot in the database can still see it, and a
snapshot is held by every backend that is inside a statement or transaction. A
function would run the whole migration as one statement, and that statement's
snapshot would hold the vacuum horizon until the call returned, so the table
would bloat by the whole migration instead of one chunk. The next section covers
the measured difference.

Because each `pg_background` worker is its own backend, its dead tuples become
reclaimable as soon as that chunk commits, so the bloat stays bounded by a single
chunk. The committing coordinator and the per-chunk worker transactions are what
let `VACUUM` reclaim those chunks while the run is still going.

### Keeping VACUUM effective

`run_migration_chunks` is a **procedure**, not a function: a function cannot
`COMMIT`, and one `SELECT` would run the whole migration as a single statement
whose snapshot pins the vacuum horizon until it returns. The procedure `COMMIT`s
after every supervisor loop pass, so its `backend_xmin` is renewed at every pass,
and the long-lived workers commit once per chunk and between 100 ms sleep slices.
`run_function_over_table` is a procedure for the same reason and delegates to it.

Measured on PostgreSQL 17 with autovacuum off on the driving table, 12,000 rows
in chunks of 1,000 with a 400 ms delay and a `VACUUM (VERBOSE)` five chunks in:

| Entry point                        | Coordinator `backend_xmin` over the run               | `VACUUM (VERBOSE)` after 5 chunks committed                |
|------------------------------------|-------------------------------------------------------|------------------------------------------------------------|
| function form (before this change) | one value in all 176 samples                          | 0 removed, 5,000 dead but not yet removable (all 5 chunks) |
| `run_migration_chunks` (procedure) | 13 distinct values in 186 samples, renewed every step | 4,492 removed, 0 dead but not yet removable                |

A backend still holds a snapshot while a statement or transaction is running (a
coordinator pass, or a worker chunk or 100 ms sleep slice), so `backend_xmin` is
not null in most samples; what changes is that each snapshot is new, taken after
every earlier chunk committed, instead of one snapshot from the start of the
call.

Because the entry points `COMMIT`, they must be `CALL`ed at top level: not inside
an explicit transaction block (`BEGIN ... COMMIT`), not from a function, and not
through a client that wraps the call in a transaction. The first `COMMIT` then
fails with `2D000` (`invalid_transaction_termination`) before any run exists; see
[`procedures/README.md`](dml_utils/src/main/resources/db/changelog/changes/procedures/README.md).
The design record is [`docs/adr/0004-committing-entry-points.md`](docs/adr/0004-committing-entry-points.md).

### How it works

You supply a SQL **template** with two placeholders that must each appear
exactly once in executable SQL, in a single statement:

- `<driving_table>` — replaced by `"<schema>"."<table>" "<alias>"`.
- `<chunking_clause>` — replaced by the chunk's key range over the order chosen
  by `i_chunk_by` (see [Choosing the chunking key](#choosing-the-chunking-key)).
  For key strategies the predicate is a **disjunction of axis-aligned boxes**,
  so a composite key compares column by column and the planner can use the key
  index with accurate per-chunk estimates. For example, a two-column key range
  from `('1', 'x')` to `('2', 'y')` renders as:

  ```sql
  (t.a = '1'::bigint AND t.b >= 'x'::text
   OR t.a > '1'::bigint AND t.a < '2'::bigint
   OR t.a = '2'::bigint AND t.b < 'y'::text)
  ```

  The alternative row-value comparison `(t.a, t.b) >= (...)` is exact but the
  planner estimates it poorly (often as a large fraction of the table); the box
  disjunction gives it independent per-column ranges to estimate, so the key
  index is used and the estimated row count stays in the same order as the
  actual chunk. Every start and end is an explicitly cast literal; the upper
  bound is `<` for every chunk except the last, which uses `<=` so the captured
  maximum row is included. The box count grows with the number of key columns
  where the bounds differ (at most about `2(n + 1)` shapes for an `n`-column key).

The template is validated before any run exists: it must be one statement, both
tokens must occur exactly once in executable SQL (they are counted with comments,
string literals, quoted identifiers and dollar-quoted bodies masked out), and
only code-state occurrences are substituted. Tokens inside comments or literals
are preserved as data. A semicolon or token inside a literal is therefore fine,
while a token only inside a comment/literal or a multi-statement template is
rejected with `22023`. The same lexical rules are used when validating and
executing the SQL (`standard_conforming_strings = on` is pinned). For
`run_function_over_table`, `i_filter` must be one executable expression with
balanced parentheses and no statement terminator in code state; parentheses,
semicolons and tokens inside a comment or literal are allowed.

For the default `primary_key` strategy, the driving table must have a **primary
key of up to four columns**, each of type `smallint`, `integer`, `bigint`, `text`,
`uuid`, `timestamptz` or `bytea`; the column names are read from the catalog, so
they need not be `id`. Chunks are cut by row number over the primary-key order;
rows inserted later with keys above the captured maximum are outside the final
chunk and are not processed. `ordered_key` uses the named unique index instead of
the primary key, and `blocks` uses physical heap ranges.

Each `CALL` launches a pool of **long-lived workers**:
`min(i_threads, pending_boundaries)` `pg_background` processes. A worker reads
the stored run settings, prepares its render context once, sets
`application_name = 'dml_utils run <id> worker <n>'`, and loops until no work or
a stop condition remains:

1. check cancellation, pause, the attempt failure latch, and that the
   coordinator's processing lock is still held;
2. claim the lowest pending chunk-start boundary in boundary order with
   `FOR NO KEY UPDATE ... SKIP LOCKED`, so concurrent workers take disjoint
   chunks without waiting on each other;
3. render the chunk SQL literally from the prepared context and execute it;
4. mark the boundary complete with its `ROW_COUNT` and increment the current
   worker's progress shard in the same transaction, then `COMMIT`;
5. throttle (or wait out a transient-retry backoff) in 100 ms slices that commit
   between slices and re-check the stop signals.

The chunk SQL is kept as literal per-chunk `EXECUTE` (not `PREPARE` or
parameterized SQL) because a warm worker plans the rendered statement in under
0.05 ms per chunk, while the literal box-disjunction predicate is what preserves
the planner's accurate per-chunk estimates; parameterizing it risks a generic
plan that loses them. There is no mid-run relaunch: a worker exits normally only
when no eligible boundary remains or it is paused, cancelled, latched by an
attempt error, or lost its coordinator. The coordinator takes one session-level
processing lock per run, waits for worker outcomes with bounded per-handle
`pg_background_wait` calls, detects pause/cancel at most every 100 ms, records
unknown or unreported worker outcomes as failures rather than success,
drains/cancels workers on error or cancellation, and releases the lock on every
exit path.

The first call for a `label` computes the boundaries (via
`populate_migration_boundaries`) and then processes them. Re-running with the
same `label` is safe: it resumes at the first unprocessed chunk using the SQL,
chunk size and driving table recorded when the run was created (a differing
`i_sql_text`, `i_chunk_size` or `i_driving_table_*` is ignored, with a notice),
and a run that is already complete is a no-op. To change the SQL of an existing run deliberately, use
`dml_utils.set_migration_run_sql_text`. Progress, rows affected and completion are visible through
`dml_utils.migration_run_summary`, `dml_utils.migration_run_progress` and
`dml_utils.migration_boundaries` (see
[Inspecting, pausing and restarting a run](#inspecting-pausing-and-restarting-a-run)).

### Progress, completion and cleanup

Completion progress is **boundary-authoritative**
([ADR 0008](docs/adr/0008-boundary-authoritative-progress.md)):

- `dml_utils_data.migration_boundary` is the authoritative completion record. A
  chunk is complete only when its boundary row's `completed_at` and
  `rows_affected` commit in the same transaction as the chunk SQL. Completed
  chunk starts (boundaries with a following boundary; the terminal high-water
  boundary is not a chunk) determine the exact completed-chunk and
  rows-affected totals.
- In that same chunk transaction, each worker atomically increments its own row
  in `dml_utils_data.migration_run_worker_progress`, keyed by
  `(run_id, pg_backend_pid())`. A new run also receives a zero-valued reserved
  baseline/reconciliation shard (`worker_pid = 0`) in its creation transaction.
  These shards are a bounded-size fast-path cache: `migration_run_progress` and
  `migration_run_summary` sum them when the baseline shard is present and
  consistent, and otherwise derive exact totals read-only from completed
  chunk-start boundaries.
- `migration_run` is control/configuration state plus finalized totals. It is **not updated per chunk**;
  `complete_migration_boundary` touches only the
  boundary row and the current worker's shard. `complete_migration_run` writes
  exact boundary-derived `total_chunks_completed`, `total_rows_affected` and
  `completed_at` atomically and replaces all progress shards with one exact
  baseline row, so progress, summary and the finalized run agree.
- Legacy runs (or runs with missing/stale shards) remain readable through the
  boundary-derived fallback. `resume_migration_run` and the coordinator
  reconcile a missing baseline shard from completed boundaries before launching
  workers, discarding partial/stale shards; finalization always recomputes from
  boundaries. Progress and summary reads never lock or update run or shard rows.
- Progress is readable for every state: **active**/ **calculating** (rates and
  ETA are NULL until boundaries are calculated and at least one chunk has
  completed), **paused** (workers finish their current chunk, pending boundaries
  remain resumable and progress stays readable), **cancelled** (terminal;
  completed chunks remain visible and pending boundaries are marked cancelled), **completed** (terminal; finalized
  totals and one exact baseline shard agree
  with progress/summary, and completion is idempotent), and **archived** (still
  readable until deleted; archiving an unfinished run cancels it first, and
  `delete_archived_migration_runs` removes the run's boundaries, errors, leaf
  manifest and progress shards by cascade).

### Choosing a chunk size

Every chunk pays a fixed per-chunk cost (claim, render, execute, completion
update and commit). With the real routines on the benchmark fixture, long-lived
workers with boundary-authoritative progress measured about **4.0 ms per chunk**
at one thread for a 1,000-row `noop` chunk and **4.4 ms** for a 1,000-row
`insert` chunk, down from **18.5 ms** and **18.3 ms** with a fresh worker per
chunk (about 4x lower total fixed overhead); planning fell from about 40
statements/chunk to about 12 before the progress change and up to about 16
after it, with the rendered chunk statement itself still under 0.03 ms. The
stripped-down ADR
0007 probe had shown the worker shape at about 2.4 ms/chunk versus about 10 ms
for fresh workers, and about 0.5 ms with `synchronous_commit = off` (available
as the opt-in per-run setting below). See the
[before baseline](benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md),
the [first after sweep](benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md)
and the [post-fix sweep](benchmark/results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md)
for the full cell-by-cell results and caveats. The post-fix sweep removed the
16-thread completion-row contention: 16-thread `primary_key` totals improved
1.21x-5.39x over the first after sweep, with zero sampled `migration_run` lock
waits and bounded worker snapshot durations (raw XID age at 100-row chunks
remains above the baseline due to XID churn, justified in the report by
measured wall-clock snapshot durations). The one-chunk `blocks`/`noop` planning
overhead identified there was reduced in PR #306 (one-chunk `blocks`/`noop`
plans 519 -> 401, plan time about 20.1 -> 15.5 ms); remaining optimization
paths are tracked in epic `dml-3pz`.

A useful rule of thumb is to size chunks so the chunk SQL's own work is well
above that fixed cost — for example, **at least 50 ms of work per chunk** —
while keeping each chunk's transaction short enough for your lock-duration,
WAL-burst and autovacuum constraints. Larger chunks amortise the fixed cost over
more rows, but they hold locks and generate WAL for longer and make each retry or
cancellation wait longer; smaller chunks give finer granularity and a lower
impact per chunk but pay more fixed overhead. Use `explain_migration_chunks` /
`explain_migration_run_chunk` to check the plan and row estimate, and the
benchmark harness under `benchmark/` to measure a representative workload.

### Timeouts and cancellation

A role-, database- or session-level `statement_timeout` does **not** limit an
individual chunk inside a worker: the coordinator sets `statement_timeout = 0`
transaction-locally around the worker launches so each worker's single top-level
`CALL` inherits it, and the worker also pins it to `0` for its session. Use these
controls instead:

- **`lock_timeout`** remains inherited by workers and applies to each lock wait,
  so it still bounds how long a chunk waits on a blocked table or row lock.
- **Run-level cancellation** is `dml_utils.cancel_migration_run(i_label)`; it
  stops the workers and marks the run and remaining boundaries cancelled. You can
  also cancel the coordinator query/backend (`pg_cancel_backend`), which stops
  and detaches its workers, releases the processing lock and re-raises `57014`;
  terminating the coordinator backend releases the lock and the workers exit
  after their current chunk.
- **`transaction_timeout`** (PostgreSQL 17+) re-arms for each transaction the
  worker starts after a `COMMIT`, so it can act as a per-chunk hard guard. Set it
  above the expected chunk transaction time. A violation terminates the worker
  with a `FATAL`, so the coordinator records a synthetic worker failure rather
  than preserving the timeout SQLSTATE.
- The coordinator's own `CALL` may still be subject to the caller's
  `statement_timeout`; a timeout there cancels the coordinator query, which stops
  its workers and releases the lock as above.

### Monitoring workers

While a run is active, its worker rows in `pg_stat_activity` have
`application_name = 'dml_utils run <run_id> worker <n>'` and
`backend_type = 'pg_background'`. For run 42:

```sql
SELECT pid, application_name, state, wait_event, xact_start, query_start
FROM pg_stat_activity
WHERE application_name LIKE 'dml_utils run 42 worker %';

-- Run-level progress, rows and ETA:
SELECT status,
       completed_chunks,
       total_chunks,
       percent_complete,
       total_rows_affected,
       chunks_per_second,
       estimated_remaining_ms
FROM dml_utils.migration_run_progress(i_run_id => 42);
```

Each worker reports its current chunk percentage and `boundary <n>` message with
`pg_background_report_progress`, readable through
`pg_background_get_progress(pid, cookie)` for a handle tracked by the launching
session (for example from `pg_background_list`); the persisted run-level view is
`dml_utils.migration_run_progress`. Use `dml_utils.migration_boundaries` for
per-boundary timestamps, rows and durations.

### Concurrency and worker lifecycle

- **One coordinator per run.** The coordinator takes a session-level advisory
  processing lock keyed by the run id; a second `CALL` for the same active run
  fails fast with `55006` (`object_in_use`) naming the holder pid, without
  disturbing the first coordinator. Different runs have different keys and can
  process concurrently.
- **Pause** leaves the run resumable: workers finish their current chunk and stop
  claiming; **cancel** is terminal and cancels/stops the in-flight workers.
- **Orphaned workers stop.** Workers verify that the coordinator's pid still
  holds the processing lock. If the coordinator session ends or its backend is
  terminated, the session-level lock is released and workers exit after their
  current chunk; no new boundaries are claimed. A fresh `CALL` can resume the
  run.

### Choosing the chunking key

`i_chunk_by` selects the order the rows are cut in:

| `i_chunk_by`            | Order                                | Key                     |
|-------------------------|--------------------------------------|-------------------------|
| `primary_key` (default) | primary-key order                    | the table's primary key |
| `ordered_key`           | a caller-selected unique index order | `i_boundary_key_index`  |
| `blocks`                | physical heap order                  | `ctid` ranges           |

Use `primary_key` when the primary key is a useful order (a sequence, a time, a
natural key). Use `ordered_key` when the primary key is random — for example a
UUIDv4 — or when a separate index is the order the workload actually uses, such
as `(created_at, id)`. `blocks` is a physical fallback with strong
preconditions; see `dml_utils/src/main/resources/db/changelog/changes/functions/README.md`
for its limitations.

Any of the three strategies can also be applied **partition-wise** to a
declarative partitioned parent by adding `i_partition_wise => true`: `i_chunk_by`
then selects the strategy used *inside each leaf*, and every chunk is rendered
against its leaf. See [Partition-wise chunking](#partition-wise-chunking).

#### Key-column mutation contract

For **every** key strategy — `primary_key`, `ordered_key`, and each leaf of a
partition-wise run — the chunk SQL and concurrent sessions must not change the
run's key columns. Boundaries are predicates evaluated against live key values at
chunk time, and completed boundaries are never revisited:

- raising a row's key can move it into a later pending range, where that chunk
  processes it again (the same row can be processed repeatedly; if a moved key
  collides with an existing key, the chunk fails with a uniqueness error);
- lowering or moving it behind an already-processed range can skip it;
- in a partition-wise run, changing the partition key is rejected loudly by the
  leaf's partition constraint with `23514` (new row violates partition
  constraint), recorded as a chunk error, rather than moving the row to another
  leaf.

This is a caller contract (inspecting the template for key writes is
unreliable), not detected. For re-keying or ID-remapping migrations, use
`INSERT ... SELECT` into a new table rather than `UPDATE` of key columns. A run
whose key was mutated should be archived after correcting the data and restarted.
Both key strategies snapshot each key column's resolved collation with the run;
resume and boundary-key resolution fail closed with `55000` if a text key's
collation changed, while legacy rows without a collation snapshot remain
resumable. Ordered-key indexes are also re-validated on resume.

#### Ordered-key chunks

An ordered key is a **unique btree index on the driving table**. Naming the
index rather than passing a column list is deliberate: the catalog must prove
that the order exists, and the run records the resolved descriptor so resume and
EXPLAIN use exactly the same key.

The index must be:

- a valid, live, unique btree index on a plain table, or for a partition-wise run
  the matching unique btree index on the partitioned parent (every leaf's child
  index is validated);
- one to four **simple** key columns — no expressions, no partial index, no
  exclusion constraint — and every key column must be `NOT NULL`;
- ascending with `NULLS LAST`, using the type's default btree operator class and
  the column's own collation;
- on key columns of type `smallint`, `integer`, `bigint` (all collapsed to
  `bigint`), `text`, `uuid`, `timestamptz` or `bytea`.

The order is lexicographic. A one-column key is a scalar range; a composite key
compares column by column, so a second column (for example `id`) is the
tiebreaker for duplicate leading values. A non-unique index plus a separate
tiebreaker is not supported; use a composite unique index such as
`(created_at, id)`.

The key columns must not be modified by the chunk SQL; see the key-column
mutation contract above. A resumed ordered run re-validates the stored index and
descriptor and fails with `55000` if the index was dropped, redefined or is no
longer usable, or if the key columns' collations no longer match the snapshot.

Non-goals: chunking by hash value, non-unique keys without a composite unique
index, expression/partial/exclusion indexes, non-default operator classes,
`DESC`/`NULLS FIRST`, and `date`/`numeric` keys.
Partition-wise chunking supports range, list, hash and multi-level partitioned
parents (see below).

Example: a UUIDv4 primary key with a useful time/ID order:

```sql
CREATE TABLE app.orders
(
    id           uuid PRIMARY KEY,
    created_at   timestamptz NOT NULL,
    processed_at timestamptz
);

CREATE UNIQUE INDEX orders_created_at_id_key
    ON app.orders (created_at, id);

CALL dml_utils.run_migration_chunks(
        i_sql_text =>
            'UPDATE <driving_table> SET processed_at = now() WHERE <chunking_clause>',
        i_driving_table_schema_name => 'app',
        i_driving_table_name => 'orders',
        i_label => 'orders-processed',
        i_chunk_size => 10000,
        i_threads => 4,
        i_chunk_by => 'ordered_key',
        i_boundary_key_index => 'orders_created_at_id_key');
```

`i_boundary_key_index` is required for `ordered_key` and rejected for the other
strategies. To inspect the plan without running anything, pass the same
`i_chunk_by` and `i_boundary_key_index` to
`dml_utils.explain_migration_chunks`; for one real chunk of a run, use
`dml_utils.explain_migration_run_chunk(i_run_id, i_boundary_no)`. See
`docs/adr/0001-ordered-key-chunking.md` for the design.

### Partition-wise chunking

A normal run treats the driving table as one relation. For a declarative
partitioned table, that means the parent plan touches every partition and the
range predicate is not a partition-pruning constraint. Set
`i_partition_wise => true` to enumerate the storage leaves, run the chosen
`i_chunk_by` strategy inside each leaf, and render every chunk against its leaf:

```sql
CREATE TABLE app.events
(
    id         bigint      NOT NULL,
    created_at timestamptz NOT NULL,
    payload    jsonb,
    PRIMARY KEY (created_at, id)
) PARTITION BY RANGE (created_at);

CREATE TABLE app.events_2026_01 PARTITION OF app.events
    FOR VALUES FROM ('2026-01-01') TO ('2026-02-01');
CREATE TABLE app.events_2026_02 PARTITION OF app.events
    FOR VALUES FROM ('2026-02-01') TO ('2026-03-01');

CALL dml_utils.run_migration_chunks(
        i_sql_text =>
            'UPDATE <driving_table> SET payload = payload WHERE <chunking_clause>',
        i_driving_table_schema_name => 'app',
        i_driving_table_name => 'events',
        i_label => 'events-partition-backfill',
        i_chunk_size => 10000,
        i_threads => 4,
        i_chunk_by => 'primary_key',
        i_partition_wise => true);
```

`i_partition_wise` is a modifier, not a fourth `i_chunk_by` value: `primary_key`,
`ordered_key` and `blocks` all work inside leaves. The parent must be a
declarative partitioned table (`relkind = 'p'`); range, list, hash and
multi-level (sub-partitioned) trees are supported. Leaves must be ordinary
tables — a foreign-table partition is rejected — and a `blocks` run requires each
leaf to be a plain heap. Ordered-key runs resolve the parent unique index and
validate every leaf's matching child index before the run is created.

The leaf order is deterministic: partition-bound expression, then schema, name
and OID, compared byte-wise. That order is the manifest contract for boundary
numbering, resume and EXPLAIN, so the same tree always produces the same leaf
ordinals. An empty leaf is still a manifest row: it is calculated with zero
boundaries rather than omitted. If every leaf is empty, the run has
`total_chunks = 0` and no terminal boundary.

**Manifest and resume.** Creating a partition-wise run first commits the run and
one `dml_utils_data.migration_run_leaf` row per leaf (ordinal, schema/name/OID,
partition bound, per-leaf block filepath, state). Boundaries are then calculated
one leaf per worker transaction, in ordinal order; each leaf is its own
coordinator pass with a `COMMIT` after it (so the coordinator's `backend_xmin`
is renewed between leaves instead of pinning the vacuum horizon for the whole
tree), and each leaf's starts are appended after the previous leaf's with its
high-water key snapshotted. A failure leaves the earlier leaves committed and
the failed leaf marked `failed` with its SQLSTATE and message;
`boundaries_calculated_at` stays NULL. Re-running the same label resumes at the
first `pending` or `failed` leaf instead of processing; a `calculated` leaf is
never recalculated. The leaf claim locks only the manifest leaf row (`FOR NO KEY
UPDATE`), not the run row, so `pause_migration_run`, `resume_migration_run`,
cancellation and the setters do not block behind a long leaf scan. A pause stops
before the next leaf and lets the current leaf finish. Inspect calculation
progress with the public helper rather than querying the internal table:

```sql
SELECT leaf_ordinal,
       leaf_schema_name,
       leaf_name,
       state,
       boundary_count,
       calculated_at,
       error_sqlstate,
       error_message
FROM dml_utils.migration_run_leaves(i_run_id => 42);
```

**Changed tree.** Before continuing calculation and before processing, the live
leaf set is compared with the manifest: ordinal, schema, name, OID, partition
bound and (for `blocks`) the leaf's physical filepath. Any difference fails
closed with `55000` and leaves existing progress committed; the stored ranges are
stale, so archive the run and start a new one with a new label. Do not try to
attach/detach or rebind a partition while a partition-wise run is calculating or
processing.

**Pause and cancellation.** `pause_migration_run` during calculation stops
launching new leaves; leaves already calculated keep their boundaries, the
remaining leaves stay `pending`, and `boundaries_calculated_at` stays NULL. The
run is resumable: `resume_migration_run` continues at the first
`pending`/`failed` leaf. `cancel_migration_run` is terminal — archive the run and
start a new one rather than resuming it.

**Explain.** A rendered chunk targets exactly its leaf (no parent `Append`).
`explain_migration_chunks` and `explain_migration_chunk` accept
`i_partition_wise` and an `i_leaf_ordinal` selector (NULL means the first leaf);
the returned rows identify the resolved leaf schema/name/ordinal. To explain a
real stored chunk without decoding its key or choosing a leaf, use
`explain_migration_run_chunk(run_id, boundary_no)`; it uses the boundary's stored
leaf and high-water snapshot and fails closed (`55000`) if the tree changed. A
`blocks` leaf chunk is a ctid range on that leaf's heap.

`run_function_over_table` supports the same `i_boundary_key_index` and
`i_partition_wise` arguments; the function still receives the driving table's
primary-key column types in key order, and the chunk key is independent.

### Example: backfill a column

Given a table with a single `bigint` primary key (any supported key type works
the same way):

```sql
CREATE TABLE app.events
(
    id      bigint PRIMARY KEY,
    payload jsonb,
    region  text
);
```

Backfill `region` in chunks of 10,000 rows:

```sql
CALL dml_utils.run_migration_chunks(
        i_sql_text =>
            'UPDATE <driving_table> SET region = ''unknown'' WHERE <chunking_clause>',
        i_driving_table_schema_name => 'app',
        i_driving_table_name => 'events',
        i_label => 'events-region-backfill',
        i_chunk_size => 10000);
```

`i_chunk_size` defaults to `1000` and must be positive; omit it to use the
default; see [Choosing a chunk size](#choosing-a-chunk-size). `i_threads`
defaults to `1` and launches that many long-lived workers (capped at the pending
chunk count) to process chunks in parallel; if one chunk fails, no worker claims
a new boundary after the failure latch, the in-flight chunks commit, the
coordinator drains the pool and raises the error, leaving the run to be resumed.
It must not exceed both `max_worker_processes` and
`pg_background.max_workers` (default 16); if fewer background-worker slots are
free than requested, the call runs with the workers that started and raises a
warning, or fails if none started. Parallel chunks still contend for the same
table's locks and pages, so it is not always faster. The thread count is recorded
on the run like the SQL text: a resumed run uses the recorded value (a differing
`i_threads` is ignored, with a notice), and you can change it on an unfinished
run with `dml_utils.set_migration_run_threads(i_label, i_threads)`.

To slow a run instead of speeding it up, set `i_sleep_ms` (default `0`). It is
typed by the `dml_utils_data.non_negative_integer` domain, so `0` is a valid
no-op but NULL and negative values are rejected. It is the number of milliseconds
a worker sleeps after each successfully completed chunk when more pending work
remains, which reduces the chunk completion rate and therefore WAL generation.
The sleep is taken in 100 ms slices that commit and re-check pause/cancel/failure/
coordinator state, so it is interrupted promptly and does not pin the vacuum
horizon; the final chunk does not sleep. The value is recorded on the run like
the thread count: a resumed run uses the stored value and a differing `i_sleep_ms`
is ignored with a notice. Change it on an unfinished run with
`dml_utils.set_migration_run_sleep_ms(i_label, i_sleep_ms)`; workers already
running keep the settings they read at start, so that affects the next call.

The sleep is per completed chunk, not a global rate limit: with `i_threads`
workers, up to that many chunks can still be in flight, and a large chunk still
generates its WAL in one burst. For strict pacing, use a small thread count
and/or smaller chunks in addition to the sleep. A sleep of `0` is a no-op.

By default every chunk transaction commits with `synchronous_commit = on`, so
its DML and boundary completion are durable before `COMMIT` returns. The
per-run `i_synchronous_commit => false` option (stored in
`migration_run.synchronous_commit`, changeable on an unfinished run with
`dml_utils.set_migration_run_synchronous_commit`) sets `synchronous_commit = off`
in the worker session to skip the per-chunk WAL flush wait. This can
substantially reduce fixed per-chunk latency, but recently committed chunks can
be lost whole on a crash and are redone on resume; chunk SQL with external side
effects can repeat, and synchronous-standby waits are skipped. The default stays
durable (`true`).

A chunk that fails with a transient SQLSTATE — `40001` (serialization failure),
`40P01` (deadlock detected) or `55P03` (lock not available) — is retried
automatically. A new run stores `i_max_retries` (default `3`, retries after the
first attempt; `0` disables retries) and `i_retry_backoff_ms` (default `1000`, a
fixed delay between attempts; `0` retries immediately). A resumed run uses the
stored policy; change it on an unfinished run with
`dml_utils.set_migration_run_retries(i_label, i_max_retries, i_retry_backoff_ms)`
before the next call. A pause, cancellation, failure latch or coordinator loss during the backoff
stops the wait at the next 100 ms slice and follows the normal stop path. Any other SQLSTATE is recorded
immediately, and a successful retry leaves no error row and counts the chunk
once.

The worker SQL for the first chunk is:

```sql
UPDATE "app"."events" "t"
SET region = 'unknown'
WHERE ((t.id) >= ('1'::bigint) AND (t.id) < ('10001'::bigint))
```

and the final chunk uses `(t.id) <= ('<max>'::bigint)`.

### Example: a custom alias

If the template refers to the driving table more than once, give it an alias so
every reference resolves:

```sql
CALL dml_utils.run_migration_chunks(
        i_sql_text =>
            'UPDATE <driving_table> SET payload = payload || ''{"migrated":true}'''
                ' WHERE <chunking_clause>',
        i_driving_table_schema_name => 'app',
        i_driving_table_name => 'events',
        i_label => 'events-payload-migrate',
        i_chunk_size => 5000,
        i_driving_table_alias => 'e');
```

### Example: running a function over every row

If a developer finds the template SQL hard to write, they can encapsulate the
per-row work in a `void` function whose arguments are the driving table's
primary-key columns, in key order, and let
`dml_utils.run_function_over_table` build the template and run it chunk by chunk:

```sql
CREATE FUNCTION app.review_dog(p_breed text)
    RETURNS void
    LANGUAGE sql AS
$$
UPDATE app.dogs
SET status = 'reviewed'
WHERE breed = p_breed;
$$;
```

```sql
CALL dml_utils.run_function_over_table(
        i_driving_table_schema_name => 'app',
        i_driving_table_name => 'dogs',
        i_function_schema_name => 'app',
        i_function_name => 'review_dog',
        i_chunk_size => 1000);
```

The wrapper validates the function up front (it must return `void` and take the
primary-key column types in key order, raising `22023` otherwise), derives a
resume label from the table and function, and delegates to
`run_migration_chunks`. It accepts the same `i_chunk_by`,
`i_boundary_key_index` and `i_partition_wise` arguments as the template runner,
so an ordered-key or partition-wise function run works the same way; the function
arguments remain the primary-key columns. Point an unfinished run at a different
function with `dml_utils.set_migration_run_function`. See
`examples/dog_breeds_function/` for a full runnable script.

### Requirements and behavior

- **`pg_background` 2.0 or later installed in schema `public`** is required; the
  routines call `public.pg_background_*` directly. It is generally not available
  on managed services (for example RDS/Aurora, Cloud SQL and Azure Database)
  unless the extension can be installed there. The caller must also hold
  `pgbackground_role` (the custom image's init script grants it to
  `dml_utils_caller`). The worker count must not exceed both
  `max_worker_processes` and `pg_background.max_workers` (default 16); both the
  runner and `set_migration_run_threads` reject a larger value with `22023`.
- `run_migration_chunks` and `run_function_over_table` are procedures that
  `COMMIT` after every supervisor pass (and workers commit once per chunk), so
  `CALL` them at top level. Calling either inside an explicit transaction block
  or from a function fails with `2D000` (`invalid_transaction_termination`)
  before any run is created.
- `run_migration_chunks` and `run_migration_worker` are `SECURITY INVOKER`: the
  chunk SQL runs with the caller's privileges and needs whatever privileges that
  SQL needs on the driving table (typically `UPDATE`). The caller role is granted
  only `USAGE`/`EXECUTE` plus `SELECT` on the migration metadata; grant
  application-table privileges to the application/login role that runs the
  migration.
- `ordered_key` additionally requires the unique btree index described in
  [Ordered-key chunks](#ordered-key-chunks), and the caller needs
  `SELECT` on the driving table for the boundary scan plus whatever the chunk SQL
  needs. The run stores the resolved descriptor; a resume re-validates it and
  fails with `55000` if the index changed. The chunk SQL must not modify the key
  columns.
- Metadata writes are delegated to owner-owned `SECURITY DEFINER` helpers (`claim_next_migration_boundary`,
  `complete_migration_boundary`,
  `complete_migration_run`, `reconcile_migration_run_progress`,
  `mark_migration_run_cancelled`, and `record_migration_error`) so the invoker-owned worker does not need direct DML
  on `dml_utils_data`. Those helpers are callable by the caller because the
  same role runs the invoker-owned SQL; this centralizes writes and prevents
  accidental direct metadata DML, but it is **not a hard authorization boundary
  against a malicious template**. Use trusted callers or a parser/template
  allowlist if the SQL is untrusted.
- `populate_migration_boundaries` is owner-owned so it can write metadata, but
  it explicitly checks the caller's `SELECT` privilege on the driving table
  before scanning it. The owner role must also be able to `SELECT` the driving
  table (grant it if the application owns that table); the caller check prevents
  using the definer context to read a table the caller cannot read directly.
- The routines are not an authorization boundary by design. `dml_utils_caller`
  is granted only the `EXECUTE`/`USAGE`/`SELECT` it needs (see
  `999-grant-privileges.sql`), and `ALTER DEFAULT PRIVILEGES` keeps future
  objects off `PUBLIC`; security comes from the grant set and the application
  role's privileges, not from per-call checks.
- Run under `READ COMMITTED`, and do not hold locks (or uncommitted writes) on
  the driving table across the call: a worker that needs a row the caller holds
  cannot make progress.
- The chunk SQL should be idempotent: a chunk whose worker failed is retried on
  the next run, and a chunk that committed is not run again.
- A failed chunk is retried automatically when its SQLSTATE is transient:
  `40001` (serialization failure), `40P01` (deadlock detected) or `55P03` (lock
  not available). The run stores `max_retries` (default `3`, retries after the
  first attempt) and `retry_backoff_ms` (default `1000`, fixed delay between
  attempts); set them when creating a run with `i_max_retries` /
  `i_retry_backoff_ms`, or change them on an unfinished run with
  `dml_utils.set_migration_run_retries`. Any other SQLSTATE, including `57014`
  (`query_canceled`), is recorded immediately. A recovered retry leaves no error
  row and counts the chunk once.
- Each completed boundary records the statement's `ROW_COUNT` as
  `rows_affected` (0 for a productive chunk that matched no rows) and increments
  the current worker's progress shard in the same transaction; the shared
  `migration_run` totals are finalized from completed boundaries when the run
  completes. Failed chunks roll all of it back, so a retry cannot double-count.
  For a `run_function_over_table` template, `ROW_COUNT` is the number of rows
  passed to the function.

### Inspecting, pausing and restarting a run

Helper functions summarise a label's runs and report a run's progress,
boundaries, leaf manifest and errors by run id. They return progress for every
status without locking run progress rows; a run with its baseline shard uses the
sharded fast path, while a legacy run or one with missing/stale shards falls
back to exact boundary-derived counts until reconciled or finalized (see
[Progress, completion and cleanup](#progress-completion-and-cleanup)):

```sql
-- One row per run for the label, with boundary/error counts, the stored
-- partition and chunk totals, leaf counts, and whether it is done, cancelled or
-- archived. Take the run_id from here.
SELECT run_id,
       partition_wise,
       total_chunks,
       total_chunks_completed,
       boundary_count,
       completed_boundary_count,
       leaf_count,
       leaves_calculated,
       leaves_failed,
       leaves_pending,
       completed_at,
       cancelled_at,
       archived_at
FROM dml_utils.migration_run_summary(i_label => 'events-region-backfill');

-- One row for the run's derived status, percent complete, throughput, rows and
-- ETA, including the pause and retry policy. Rates and the ETA are NULL while
-- calculating, paused, cancelled, or when no chunk has completed yet.
SELECT status,
       total_chunks,
       completed_chunks,
       remaining_chunks,
       percent_complete,
       total_rows_affected,
       elapsed_ms,
       chunks_per_second,
       rows_per_second,
       estimated_remaining_ms,
       estimated_completion_at,
       paused_at,
       max_retries,
       retry_backoff_ms
FROM dml_utils.migration_run_progress(i_run_id => 42);

-- Per-chunk progress (completed_at IS NULL means still to do). boundary_id is a
-- migration_key: position-aligned arrays, one per key kind. Index i is the i-th
-- key column, so (boundary_id).bigint_values[1] reads the first column
-- of a bigint key.
SELECT boundary_no,
       (boundary_id).bigint_values[1],
       leaf_ordinal,
       rows_affected,
       started_at,
       completed_at,
       cancelled_at,
       duration_ms
FROM dml_utils.migration_boundaries(i_run_id => 42);

-- The errors recorded for the run, so it can be diagnosed without the worker
-- logs.
SELECT boundary_no, sqlstate, message, created_at
FROM dml_utils.migration_errors(i_run_id => 42);
```

For a partition-wise run, `migration_run_leaves(i_run_id => 42)` returns the
manifest rows (ordinal, schema/name/OID, bound, state, boundary count,
calculated/updated timestamps and any error); use it instead of querying
`dml_utils_data.migration_run_leaf`.

To explain a real chunk of a stored run, give the run id and boundary number; no
key decoding or leaf selection is needed:

```sql
SELECT o_plan_kind,
       o_sql_text,
       o_plan,
       o_leaf_schema_name,
       o_leaf_name,
       o_leaf_ordinal
FROM dml_utils.explain_migration_run_chunk(i_run_id => 42, i_boundary_no => 0);
```

It renders the same SQL the runner would execute, ends the last chunk of a
partition-wise leaf at the manifest high-water snapshot, and rejects a terminal
or missing boundary; a changed partition tree fails with `55000`.

To explain a template that is not tied to a stored run, `explain_migration_chunks`
returns the synthetic representative plans, and `explain_migration_chunk` takes
explicit start/end boundary values — one text value per key column, in key order
— plus whether it is the final chunk:

```sql
SELECT o_plan_kind, o_sql_text, o_plan
FROM dml_utils.explain_migration_chunk(
        i_sql_text => 'UPDATE <driving_table> SET ... WHERE <chunking_clause>',
        i_driving_table_schema_name => 'public',
        i_driving_table_name => 'events',
        i_start_values => ARRAY ['0'],
        i_end_values => ARRAY ['1000'],
        i_is_final => false);
```

For an ordered-key chunk, pass the same `i_chunk_by => 'ordered_key'` and
`i_boundary_key_index` used by the run. Both explain helpers also accept
`i_partition_wise` and `i_leaf_ordinal` for a synthetic partition-wise plan.
`dml_utils.explain_function_over_table_chunk` is the equivalent for a
`run_function_over_table` call. Block chunks render a ctid range; use the
run-based helper for a real one.

To pause a run without losing progress, from another session:

```sql
SELECT dml_utils.pause_migration_run(i_label => 'events-region-backfill');
```

The workers stop claiming new chunks (or leaves), finish their current chunk,
and the coordinator returns. The run stays unfinished and resumable; it is not
cancelled, and pending boundaries/leaves remain pending. A paused partition-wise
run whose boundaries are not finalized keeps `boundaries_calculated_at` NULL, so
the next call continues the leaf calculation. Re-calling `run_migration_chunks`
while paused is a no-op with a notice; resume first:

```sql
SELECT dml_utils.resume_migration_run(i_label => 'events-region-backfill');
```

Then call `run_migration_chunks` with the same label. Completion wins over a
pause that races the last chunk: if every chunk is done, the coordinator records
completion and returns instead of leaving the run paused.

To stop an in-flight run, cancel it from another session:

```sql
SELECT dml_utils.cancel_migration_run(i_label => 'events-region-backfill');
```

Cancellation is terminal and wins over pause: the coordinator stops/cancels the
running workers and marks the run and its remaining boundaries cancelled. Archive it before starting a new run with the
same label.

To re-run a label from scratch (for example after changing the chunk size),
archive the current run first; then the label is free again:

```sql
SELECT dml_utils.archive_migration_run(i_label => 'events-region-backfill');
```

Archived runs can be deleted — all of them, or just one label's — in bounded
batches; call it in a loop until it returns 0 (0 can also mean the remaining
candidates are locked by another session, so retry later):

```sql
SELECT dml_utils.delete_archived_migration_runs(); -- up to 1000 runs
SELECT dml_utils.delete_archived_migration_runs(
               i_label => 'events-region-backfill', i_limit => 100);
```

A cancelled run whose claimed boundary was never marked (the coordinator died
between cancelling and marking it) is skipped; recover it with
`dml_utils_lib.mark_migration_run_cancelled(run_id)` and retry.

## Requirements

- PostgreSQL 17, 18 or 19 (CI builds and tests all three; 17 is the
  default).
- Java 25 and the Maven Wrapper (`./mvnw`) for the build and tests.
- Docker for the jOOQ codegen and the integration tests (Testcontainers).

## ddl_utils dependency

dml_utils assumes **ddl_utils is installed in the same database**. Changes to
the `dml_utils_data` tables use ddl_utils' lock-aware DDL helpers (for example
`ddl_utils.drop_constraint`, `ddl_utils.add_check_constraint` and
`ddl_utils.ensure_check_constraint`) instead of a raw `ALTER TABLE`, so a
migration does not hold an unbounded `ACCESS EXCLUSIVE` lock.

The helpers the changelog calls are `ddl_utils.drop_constraint`,
`ddl_utils.add_check_constraint` and `ddl_utils.ensure_check_constraint`, which
in turn call `ddl_utils.get_lock_settings` and the `ddl_utils_lib` helpers.
dml_utils is built and tested against the `ddl-utils.version` pinned in the
root POM; use v1.0.0 or later. The three helpers have the same signatures in
every release back to v0.1.0, but v1.0.0 is the first release whose
`ensure_check_constraint` takes its advisory lock with the table-qualified
64-bit key that the later releases use. The changelog checks for the helpers,
for `USAGE` on both schemas and for `EXECUTE` on each function they call in a
precondition on changeset `008-add-bytea-key-kind`, the first one that changes
a type the routines build. A database that lacks any of them halts there, before
anything changes, and the migration can be re-run after ddl_utils is installed.

Install ddl_utils' changelog **before** dml_utils' changelog, and grant its
caller role to the role that runs the dml_utils migration:

```sql
GRANT ddl_utils_caller TO dml_utils_owner;
```

dml_utils' own changelog does not create ddl_utils. The versioned
`io.github.eyupmiduck:ddl_utils` Maven artifact (`ddl-utils.version`) supplies
the changelog to the test suite and the jOOQ code generator (unpacked into
`target/classes/db/changelog-install/ddl-utils`), the local development stack (`scripts/postgres/migrate.sh`) and the
benchmark (`benchmark/setup.sh`). It is
used only by that test/codegen/local tooling and is not part of the published
jar.

The build resolves the artifact from GitHub Packages, so a local Maven build
needs a `github-ddl-utils` server (a token with `read:packages`) alongside the
existing `github` server in `~/.m2/settings.xml`. CI supplies both through
`.github/scripts/settings.xml`.

## Upgrading an installed database

Upgrade with no migration run active: stop or let finish every
`run_migration_chunks` / `run_function_over_table` call and its pg_background
workers first. Changeset `008-add-bytea-key-kind` adds an attribute to the
`dml_utils_data.migration_key` type, and the routines that build a key are
replaced by later changesets of the same Liquibase run. A worker that starts in
between runs a routine that builds the old, narrower key, and fails with
`Input has too few columns`. Boundaries and leaf terminals stored by an earlier
release stay readable, so a run that was stopped or failed before the upgrade
resumes under its label afterwards.

Changesets `012` to `014` raise the primary-key and ordered-key limit from three
columns to four. `012` replaces the `migration_run_primary_key_shape_check` and
`migration_run_ordered_key_shape_check` checks through the ddl_utils helpers,
adding the new checks `NOT VALID`, and `013` and `014` validate them outside a
transaction. The boundary key type needs no change, because its arrays are as
long as the key. They need the same ddl_utils as `009` to `011`, and run after
the routines have been replaced.

Rolling back past `008` discards the stored bytea arrays, and rolling back past
`009` leaves `NOT VALID` checks that reject updates to a run whose primary or
ordered key includes bytea; rolling back past `012` does the same for a run whose
primary or ordered key has four columns. The rollback files say what to archive
first.

## Building and testing

```sh
scripts/build-postgres-image.sh postgres:17-alpine   # once, or after scripts/postgres/ changes
./mvnw verify
```

`verify` runs the unit tests, the container-backed integration tests, SQLFluff
over the changelog `.sql` files, and the Liquibase changelog linter. Docker must
be running.

The container tests inherit the shared contracts from `liquibase-validation`
(layout, routine files, schema layering, comments, audit columns, routine
signatures/documentation, privileges, routine security, tracking tables, round
trip and re-apply) and read the one
`PostgresTestBase.PROFILE` value, so the schemas, roles, image, changelog,
rollback directories and installed ddl_utils baseline cannot drift.
`ChangelogRoundTripTest` applies the plain production changelog, rolls it back,
checks the dml schemas are gone while the ddl_utils baseline survives, and
re-applies; `ChangelogReapplyTest` applies it twice and requires the second run
to be a no-op. Both are live Testcontainers tests and belong in `verify`, not
the per-change unit loop. The hygiene rules (routine `runOnChange`, `CREATE OR
REPLACE TRIGGER`, author/file/id conventions, body `SELECT *`/transaction
control, argument naming) are on by default; the opt-in
`require-not-valid-constraint` and `require-if-exists-on-drop` rules are enabled
in `.liquibase-linter.yml`.

`BaselineUpgradeTest` upgrades from the latest published release below the
current revision to the current changelog and compares the two catalogs. It is
enabled in `verify`; disable it only while a baseline is edited in place, and
re-enable it after the replacement release.

- One test: `./mvnw -pl dml_utils -am test -Dtest=DomainTest`
- Skip SQLFluff: `./mvnw verify -Dskip.sqlfluff`
- Skip the changelog linter: `./mvnw verify -Dskip.liquibase-linter`

## Benchmark

The thread-scaling benchmark is self-contained under `benchmark/`:

```sh
benchmark/setup.sh    # create the dedicated database and fixture
benchmark/run.sh      # run the sweep configured in benchmark/config.env
benchmark/report.sh   # summarise the accumulated results
```

`BENCH_CHUNK_BY` selects `primary_key`, `ordered_key` or `blocks`, and
`BENCH_PARTITION_WISE=1` runs the configured strategy inside its partitioned
fixture with `BENCH_PARTITIONED_LEAVES` leaves (the range-partitioned bigint copy
for `primary_key`/`blocks`, the hash-partitioned UUID copy for `ordered_key`). See
[`benchmark/README.md`](benchmark/README.md) for the parameters, the
partition-wise variant and a worked example.

## Local development database

```sh
scripts/build-postgres-image.sh postgres:17-alpine   # once
scripts/start-local-db.sh                            # up -d --wait
```

This starts a `dml-utils-postgres:17-alpine` container plus a one-shot Liquibase
service that applies the changelog as the `dml_utils_owner` role. Liquibase's
tracking tables live in the `liquibase` schema, created by the image's init
script. Connect with:

```sh
psql -h localhost -p 5433 -U postgres -d dml_utils   # password: postgres
```

The port is bound to `127.0.0.1` only and is `5433` here (set in the root
`.env`, so it can run alongside the ddl_utils dev database on `5432`); the
credentials and the stack are defined in `scripts/compose.yaml`. Data lives in
the `dml_utils_pgdata` volume: `scripts/stop-local-db.sh` keeps it, while
`scripts/refresh-local-db.sh` wipes it and re-runs the migrations.

## Installing with the Liquibase CLI

Installing dml_utils means applying the bundled Liquibase changelog to your
database. There is nothing to compile or package: clone the repository and point
the Liquibase CLI at `db.changelog-master.xml`.

### Prerequisites

- PostgreSQL 17, 18 or 19 (CI builds and tests all three; 17 is the
  default).
- Liquibase 5.0.x on your `PATH` (it needs Java 17+). Liquibase 5 ships without
  database drivers, so add the PostgreSQL driver once:

  ```sh
  liquibase lpm add postgresql --global
  ```

- A login role that owns the objects (`dml_utils_owner` below) with `CREATE` on
  the target database and schema.
- A role the routines and tables are granted to (`dml_utils_caller` below). The
  last changeset grants to it, so it must exist **before** you run the
  changelog. Applications connect as this role (or a role granted it).
- The [`pg_background`](https://github.com/vibhorkum/pg_background) extension,
  required by the chunking routines.

### 1. Create the roles

Connect to the target database as a superuser (or a role that can `CREATE ROLE`)
and create the owner and caller roles:

```sql
CREATE ROLE dml_utils_owner LOGIN PASSWORD 'change-me';
CREATE ROLE dml_utils_caller; -- no login; the routines are granted to it

GRANT CREATE ON DATABASE mydb TO dml_utils_owner;
\connect mydb
GRANT CREATE ON SCHEMA public TO dml_utils_owner;

-- Liquibase keeps its tracking tables in a dedicated schema and does not create
-- the schema itself, so create it here, owned by the role that runs the
-- migration.
CREATE SCHEMA liquibase AUTHORIZATION dml_utils_owner;
```

`dml_utils_owner` needs `CREATE` on the database and schema so Liquibase can
create its tracking tables and the `dml_utils`, `dml_utils_lib` and
`dml_utils_data` schemas. Never run the migration as `postgres`.

**Ownership policy.** The migration role is the permanent owner of the three
application schemas and their objects: it is the role enumerated in
`999-grant-privileges.sql` and in the `ALTER DEFAULT PRIVILEGES` statements, so
run every migration/upgrade as that same stable role (not a transient admin
account). `dml_utils_caller` holds `USAGE`/`EXECUTE` and `SELECT` on the
migration metadata, but no direct metadata DML, and can never `ALTER` or `DROP`
an object, so ownership stays separate from the caller grants. The application/
login role (a member of `dml_utils_caller`) needs the application-table
privileges the chunk SQL uses.
Creating objects otherwise (as a different role) leaves them with that role's
default privileges, which the least-privilege grants do not cover.

### 2. Run the changelog

From the repository root, connect as the owner:

```sh
git clone https://github.com/eyupmiduck/dml_utils.git
cd dml_utils

liquibase \
  --url=jdbc:postgresql://localhost:5432/mydb \
  --username=dml_utils_owner \
  --password=change-me \
  --changelog-file=dml_utils/src/main/resources/db/changelog/db.changelog-master.xml \
  --liquibase-schema-name=liquibase \
  --database-changelog-table-name=dml_utils_databasechangelog \
  --database-changelog-lock-table-name=dml_utils_databasechangeloglock \
  update
```

`liquibase status` reports pending changesets; re-running `update` is safe (Liquibase skips changesets it has already
applied).

### Rolling back

Every changeset ships a rollback. Pass the same connection flags and replace
`update` with `rollback-count --count=<n>` to undo the last `n` changesets:

```sh
liquibase \
  --url=jdbc:postgresql://localhost:5432/mydb \
  --username=dml_utils_owner \
  --password=change-me \
  --changelog-file=dml_utils/src/main/resources/db/changelog/db.changelog-master.xml \
  --liquibase-schema-name=liquibase \
  --database-changelog-table-name=dml_utils_databasechangelog \
  --database-changelog-lock-table-name=dml_utils_databasechangeloglock \
  rollback-count --count=1
```

## Custom PostgreSQL image

The build and local dev database use a custom image (`dml-utils-postgres:<ver>-alpine`) built from the official
`postgres:<ver>-alpine`
image. It bakes in a roles init script (`scripts/postgres/roles.sql`) that
creates the application roles and the `liquibase` schema before Liquibase runs:

- `dml_utils_owner` — owns the schemas and objects; Liquibase connects as this
  role (never as `postgres`).
- `dml_utils_caller` — the role privileges are granted to.
- `dml_utils_test` — granted `dml_utils_caller`; used by the integration tests.

The image also compiles two extensions from source (pinned and
checksum-verified), so they are available in dev databases:

- [`plpgsql_check`](https://github.com/okbob/plpgsql_check) — static analysis
  of the routines.
- [`pg_background`](https://github.com/vibhorkum/pg_background) — runs SQL in
  background workers with autonomous transactions, used by the chunking
  routines.

Both are created by the init script and in every test database (via the
migrated template).

The init script only runs on first initialization, so an existing data volume
keeps its roles and installed extensions as-is; recreate the volume (`scripts/refresh-local-db.sh`) to pick up a new
image.

## Repository layout

```
dml_utils/src/main/resources/db/changelog/   Liquibase changelog (master + changes)
dml_utils/src/test/java/io/github/eyupmiduck/dmlutils/   JUnit tests
scripts/                                     workflow_library submodule: custom image
                                             (postgres/, compose.yaml), local DB,
                                             release helpers, shared .sqlfluff
.env                                         Dev-stack config (HOST_PORT)
.sqlfluff                                    Symlink to scripts/.sqlfluff
```

## Running against a different PostgreSQL version

The PostgreSQL version the build runs against is a single source of truth
controlled by the `postgres.version` Maven property (`17-alpine` by default). It
is used for jOOQ code generation and the integration tests, and it drives the
custom image tag:

```sh
# Build the custom image for that version, then run the build/tests
scripts/build-postgres-image.sh postgres:18-alpine
./mvnw verify -Dpostgres.version=18-alpine

# Local dev database: build the image for that version, then start the stack
POSTGRES_IMAGE=dml-utils-postgres:18-alpine scripts/start-local-db.sh
```

The build rejects a stock `postgres` image at `validate` (it lacks the
application roles and the compiled extensions). CI builds the custom image and
runs the full build against PostgreSQL 17, 18 and 19 (see
`.github/workflows/maven.yml`).

## Changelog validation dependency

Changelog validation (changeset and SQL naming, orphaned SQL files) lives in the
[`liquibase_validation`](https://github.com/eyupmiduck/liquibase_validation)
project and is consumed as the test-scoped `io.github.eyupmiduck:liquibase-validation`
artifact from GitHub Packages. GitHub Packages requires authentication even for
public packages, so a classic personal access token with the `read:packages`
scope must be configured under the `github` server id in `~/.m2/settings.xml`
for local builds. See that project's README for the settings snippet and the CI
access requirements.

## Open source projects

dml_utils is built on and maintained with these open source projects:

- [PostgreSQL](https://www.postgresql.org/) — the database these helpers target
  and exercise.
- [Liquibase](https://www.liquibase.org/) — applies and versions the database
  schema changes.
- [jOOQ](https://www.jooq.org/) — generates the type-safe Java classes used by
  the tests and consumers.
- [Testcontainers](https://testcontainers.com/) — runs the throwaway PostgreSQL
  container for jOOQ code generation and the integration tests.
- [JUnit 5](https://junit.org/) — the test framework.
- [pg_background](https://github.com/vibhorkum/pg_background) — runs each chunk
  in a background worker with an autonomous transaction.
- [plpgsql_check](https://github.com/okbob/plpgsql_check) — statically analyses
  the PL/pgSQL routines.
- [SQLFluff](https://sqlfluff.com/) — lints the changelog SQL files.
- [liquibase-validation](https://github.com/eyupmiduck/liquibase_validation) —
  the changelog linter and the `plpgsql_check`/audit-column test helpers.
- [CodeQL](https://codeql.github.com/) — static analysis of the Java code in CI.
- [Dependabot](https://github.com/dependabot) — keeps the Maven and GitHub
  Actions dependencies up to date.
- [OpenJDK](https://openjdk.org/) — provides the Java runtime (Java 25) the
  project targets.
- [Apache Maven](https://maven.apache.org/) — builds the project and manages
  dependencies (through the Maven Wrapper).
- [OpenCodeReview](https://open-codereview.ai/) — runs the AI code review on
  pull requests.

## More

- [CONTRIBUTING.md](CONTRIBUTING.md) — build, test, and changelog conventions
- [AGENTS.md](AGENTS.md) — repository layout and development principles
- [SECURITY.md](SECURITY.md) — how to report a security issue

## License

See [LICENSE](LICENSE).
