# Proposal: reduce per-chunk execution overhead (worker reuse, not prepared statements)

Status: Implemented (ADR 0007). Date: 2026-12-14.

Design: [ADR 0007](../adr/0007-chunk-execution-in-long-lived-workers.md).
Before-implementation real-routine baseline: [
`benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md).
Post-implementation real-routine benchmark: [
`benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md)
(`dml-azl.12`). It measured 18.48 -> 4.01 ms/chunk for 1-thread, 1,000-row
`noop` chunks (-78%, criterion met) and 4.36x lower total time, with the
high-thread `backend_xmin` contention miss explained in a follow-up (`dml-azl.13`)
and resolved by ADR 0008's
[post-fix sweep (
`dml-kwh.9`)](../../benchmark/results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md)
(zero sampled `migration_run` lock waits; 16-thread `primary_key` totals improved
1.21x-5.39x over `after.md`). The stripped-down probe measurements
in ADR 0007 show the
long-lived-worker shape at about 2.4 ms/chunk at one thread versus about 10 ms/chunk
for fresh workers per chunk, and about 0.5 ms/chunk with `synchronous_commit = off`.

## Summary

Concern: every chunk causes a fresh parse and plan of its SQL, and the count of
statement parses and plans may be hurting throughput. Prepared statements were
suggested as a possible fix.

Findings:

1. **Each chunk runs in a brand-new backend process.** The coordinator launches
   one `pg_background` worker per chunk, and that worker exits after the chunk
   commits. Every statement the chunk runs (the wrapper `SELECT`, the PL/pgSQL
   helpers, the chunk SQL itself) is parsed and planned in a process whose
   catalog, relation and plan caches are empty.
2. **Parse and plan count is not the cost; the cold backend is.** In a probe (method below), parsing and planning the
   chunk SQL in a warm backend cost
   roughly 0.05 ms or less per chunk; a literal statement, `EXECUTE ... USING`
   and a `PREPARE`d statement were within noise of each other. Starting a fresh
   worker and planning in it cost about **7.5 ms per chunk**, about three
   quarters of the per-chunk time for a 1,000-row chunk.
3. **Prepared statements cannot help with the current design.** A prepared
   statement, and PL/pgSQL's plan cache, live in one backend's memory. A backend
   that runs one chunk and exits never reuses either. PL/pgSQL `EXECUTE` never
   caches a plan anyway, and `pg_background_launch` takes only a SQL string, with
   no parameters.
4. **Recommendation: reuse each worker for many chunks.** Launch `i_threads`
   long-lived workers per run. Each one loops: claim a boundary, run its chunk,
   complete it, `COMMIT`. `pg_background` 2.0 allows `COMMIT` inside a `CALL` in
   a worker, and the worker's `backend_xmin` advances after each commit (both
   verified below). In the probe this cut the per-chunk time from about 10 ms to
   about 2.4 ms at one thread, and from 3.8 ms to 1.5 ms wall time per chunk at
   four threads.
5. **Optional second step: per-run asynchronous commit.** Once workers are
   reused, the per-chunk `COMMIT` (a WAL flush) dominates the fixed cost. With
   `synchronous_commit = off` for the chunk transactions, the probe fell to about
   0.5 ms per chunk. The chunk DML and its completion mark commit atomically,
   so a crash loses both together and a resume redoes the chunk.
6. **Keep literal per-chunk rendering for the chunk SQL.** Once the worker is
   reused, switching to parameterised or prepared chunk SQL saves under 0.05 ms
   per chunk. It also risks generic plans, which lose the accurate per-chunk
   estimates the box predicate was chosen to give. It is worth revisiting only
   for templates whose planning time is measured in milliseconds.

## How chunk SQL is produced and executed today

Paths are relative to `dml_utils/src/main/resources/db/changelog/changes/`.

### Once per run, in the coordinator

`procedures/dml_utils_lib/coordinate_migration_chunks.sql` runs in the caller's
session (a `CALL` with `COMMIT`s between steps):

- **Key strategies** (`primary_key`, `ordered_key`):
  `functions/dml_utils_lib/prepare_chunk_sql_render.sql` (`:229` in the
  coordinator):
    - validates the template;
    - replaces `<driving_table>` and `<chunking_clause>` with sentinel characters;
    - quotes the key columns and resolves their collations.
- **`blocks`**: no run-level preparation.

### Once per chunk, in the coordinator

1. `functions/dml_utils_lib/next_migration_chunk.sql` picks the lowest pending
   boundary that is not in flight. It returns the start and end key values as
   text arrays, and the leaf for a partition-wise run.
2. The chunk is rendered to a complete SQL string with literal values:
    - **Key strategies:** `functions/dml_utils_lib/render_prepared_chunk_sql.sql`
      calls `build_chunk_boundary_literals` (validated, explicitly cast literals)
      and `build_chunk_range_boxes`. That builds a disjunction of axis-aligned
      boxes, for example
      `(t.a = 1 AND t.b >= 5) OR (t.a > 1 AND t.a < 9) OR (t.a = 9 AND t.b < 3)`.
      Its shape depends on the first key column where start and end differ, and
      on whether the chunk is the final one.
    - **`blocks`:** `functions/dml_utils_lib/render_block_chunk_sql.sql` renders
      `t.ctid >= '(s,0)'::tid AND t.ctid < '(e,0)'::tid`. It re-runs
      `assert_chunking_template` on every chunk.
3. The coordinator launches a worker with the rendered SQL as a literal (`coordinate_migration_chunks.sql:322-327`):

   ```sql
   SELECT dml_utils_lib.process_migration_chunk(<run_id>, <boundary_no>, '<rendered chunk SQL>')
   ```

   The comment at `:318-321` notes that `pg_background` has no `USING`, so the
   values have to be inlined.

### In the worker, once per chunk

The worker is a new background process; it exits after this one statement.
`functions/dml_utils_lib/process_migration_chunk.sql`:

1. Calls `claim_migration_boundary`, a `SECURITY DEFINER` helper that runs
   `SELECT ... FOR UPDATE` on the boundary row.
2. Runs `EXECUTE i_sql_text`.
3. Calls `complete_migration_boundary`, which records timings and row counts
   and advances the run counters.
4. Commits when the worker's top-level statement ends.

### Parses and plans per chunk

All of the work below happens in a cold backend:

| Statement                                                                                                       | Parsed/planned per chunk  | Why it is not reused                              |
|-----------------------------------------------------------------------------------------------------------------|---------------------------|---------------------------------------------------|
| Wrapper `SELECT dml_utils_lib.process_migration_chunk(...)`                                                     | 1                         | New backend; also a unique literal string         |
| PL/pgSQL compile of `process_migration_chunk`, `claim_migration_boundary`, `complete_migration_boundary`        | 3 compiles                | The PL/pgSQL function cache is per backend        |
| Static SQL inside those helpers (claim, complete, run-counter update)                                           | one plan per statement    | The SPI plan cache is per backend                 |
| Chunk SQL via `EXECUTE`                                                                                         | 1                         | `EXECUTE` never caches; the backend is new anyway |
| Catalog, relcache and statistics lookups for the driving table, its indexes, the target and the metadata tables | every one is a cache miss | Caches are per backend                            |

The coordinator's own static SQL is planned once and then reused, because it
runs in a long-lived session. Its per-chunk work is string building and a
few cheap queries.

## Measurements

These are not the dml_utils routines. They are a stripped-down probe with the
same structure, run to separate the costs. Use them to compare options, not as
absolute figures.

- **Environment:**
    - the repo's `dml-utils-postgres:17-alpine` image (PostgreSQL 17.11, `pg_background` 2.0);
    - defaults: `fsync` and `synchronous_commit` on;
    - Docker on the benchmark laptop (i7-12700H, 20 CPUs).
- **Data:** a 300,000-row `src(id bigint primary key, payload text)` table.
- **Workload:** 300 chunks of 1,000 rows each. Each chunk runs
  `INSERT INTO tgt SELECT ... WHERE (t.id >= <lo>::bigint AND t.id < <hi>::bigint)`,
  plus a claim (`SELECT ... FOR UPDATE`) and a completion `UPDATE` on a
  boundary table.
- **Runs:** each variant ran twice; per-chunk figures are total time / 300.

| Variant                                                            | ms per chunk | What it isolates                             |
|--------------------------------------------------------------------|-------------:|----------------------------------------------|
| A. Fresh worker per chunk, PL/pgSQL wrapper (today's shape)        |   9.96–10.32 | Baseline                                     |
| I. Fresh worker per chunk, bare literal `INSERT` (no PL/pgSQL)     |         9.89 | PL/pgSQL compile cost is negligible          |
| G. Fresh worker running `SELECT 1`                                 |    4.25–4.29 | Process start, attach and result-queue floor |
| H. One session loop, `COMMIT` per chunk, literal `EXECUTE`         |         2.39 | Chunk work plus one WAL flush per chunk      |
| E. One long-lived worker, `COMMIT` per chunk, literal `EXECUTE`    |    2.38–3.05 | **Proposed design**                          |
| F. As E, static SQL (cached plan)                                  |    2.34–2.36 | Plan reuse saves almost nothing over E       |
| J. As E, `synchronous_commit = off`                                |         0.50 | Removes the WAL flush wait                   |
| B. One session, no commits, literal `EXECUTE`                      |    0.46–0.51 | Parse, plan and execute in a warm backend    |
| C. One session, no commits, `EXECUTE ... USING`                    |    0.44–0.46 | Parameterised; no plan cache                 |
| D. One session, no commits, `PREPARE` once and `EXECUTE` per chunk |    0.45–0.51 | Plan cache                                   |
| L. Four slots, fresh worker per chunk (today's shape)              |    3.81 wall | Today's design at four threads               |
| K. Four long-lived workers, `COMMIT` per chunk                     |    1.51 wall | Proposed design at four threads              |

Reading the table:

- **Fresh worker cost.** A − E ≈ **7.5 ms per chunk**. About 4.3 ms of that is
  process start and attach (G). The other ~3 ms is planning and executing in a
  cold backend, which must load the catalog, relcache and statistics entries
  for every relation it touches.
- **Parse and plan cost.** B, C and D are within noise of each other, so
  re-parsing and re-planning a simple key-range DML in a warm backend costs
  about 0.05 ms or less. F against E shows the same inside a long-lived worker.
- **Commit cost.** H − B ≈ **1.9 ms per chunk** for the `COMMIT` WAL flush on
  this disk. This cost is inherent to committing every chunk.
- **Comparison with the real benchmark.**
  `benchmark/results/lhorner_laptop_oct_2026/strategy-comparison.md` reports
  13.0 µs/row, about 13 ms per 1,000-row chunk at one thread, for the real
  `primary_key` run.

  If the real routines pay a similar ~7.5 ms per chunk for a fresh worker,
  worker reuse would remove roughly half of today's per-chunk time at this
  chunk size. That is an estimate: confirm it with the benchmark (see
  "Measurement plan").
- **Vacuum horizon.** A long-lived worker looping with `COMMIT` and a
  single-row `SELECT ... FOR UPDATE SKIP LOCKED` per iteration showed
  `pg_stat_activity.backend_xmin` advancing after every chunk commit. Five
  samples over 2 s each showed a new xmin, so the worker does not pin the
  horizon between chunks.
- **Transaction control in the worker.** `pg_background_run('CALL p()')`, where
  `p` commits three times, produced three different transaction ids. A `DO`
  block with `COMMIT` behaved the same.

## Options considered

### 1. Long-lived worker pool (recommended)

The coordinator launches up to `i_threads` workers once per run. Each runs
`CALL dml_utils_lib.run_migration_worker(i_run_id => ...)`, a procedure that
loops:

1. **Check run state.**
    - Read `migration_run.cancelled_at` and `paused_at`, and a new run-level
      abort flag (see "Failure" below).
    - Exit if the run is cancelled, paused or aborting.
2. **Claim the next boundary.** Call a new `SECURITY DEFINER` helper,
   `claim_next_migration_boundary`. It uses the same query as
   `next_migration_chunk`, but selects with `ORDER BY boundary_no LIMIT 1 FOR
   UPDATE SKIP LOCKED` instead of excluding an in-flight array, and returns the
   boundary, leaf, start/end values and final flag.
    - `SKIP LOCKED` replaces the coordinator's `l_in_flight_boundaries`
      bookkeeping.
    - It also replaces the `P0C01` "another coordinator won" path: a locked row
      is skipped, and a completed one is not selected.
    - Exit when nothing is left.
3. **Render the chunk.** The worker calls `prepare_chunk_sql_render` once at
   start (per leaf, for a partition-wise run), then `render_prepared_chunk_sql`
   or `render_block_chunk_sql` for each boundary. That is the same literal SQL
   as today, rendered in the worker instead of the coordinator.
4. **Execute the chunk.** `EXECUTE` the rendered SQL, read `ROW_COUNT`, and call
   `complete_migration_boundary`.
    - The DML and its completion stay in one transaction, as today.
    - Run this inside a `BEGIN ... EXCEPTION` block so a transient error can be
      retried. `COMMIT` must stay outside the block, the same constraint that
      shaped the coordinator's state machine (ADR 0004).
5. **`COMMIT`.**
6. **Throttle.** Sleep `sleep_ms` in 100 ms slices that re-check pause and
   cancel. This preserves today's meaning: wait after a successful chunk before
   that slot takes another.

**Retries.** On `40001`, `40P01` or `55P03`, the worker sleeps for the backoff
and retries the same boundary, up to the run's retry budget. The counters live
in the worker, as they live in the coordinator today.

**Failure.** On any other error, the worker:

1. records the error through `record_migration_error`, in its own committed
   transaction (it is already outside the failed subtransaction);
2. sets a run-level abort marker so the other workers stop launching new chunks;
3. exits with the error.

Today's "first failure latches, in-flight chunks finish" behaviour falls out
naturally, because each worker checks the marker before claiming its next
chunk.

**The coordinator** becomes much smaller. It:

- launches the workers;
- waits with `pg_background_wait_any`;
- reads each worker's outcome;
- on cancellation, stops the workers (`stop_migration_workers`, as today);
- once all workers have exited, completes, pauses or fails the run exactly as
  it does now.

**Effect.** One backend start and one set of cold caches per thread per run,
instead of per chunk. The per-run catalog checks and render preparation also
move from once per run to once per worker. That cost is negligible against
thousands of chunks.

**Consequences and work to plan for:**

- **Ordering.** Boundaries are still claimed in `boundary_no` order, so
  progress stays approximately ordered. `SKIP LOCKED` can let a later boundary
  start before an earlier, locked one finishes, but that is also true today
  with several threads.
- **Partition-wise runs.**
    - The worker reads the leaf from the claimed row, as `next_migration_chunk`
      does now.
    - The live-tree check against the manifest, `assert_live_leaf_matches_manifest`,
      can run per leaf change in the worker. That gives a stronger guarantee than
      today's once-per-`CALL` check (see the review finding about checking the
      tree once per call).
- **Security.**
    - Unchanged: the worker runs as the launching role, and the chunk SQL still
      runs `SECURITY INVOKER`.
    - The new claim helper is `SECURITY DEFINER`, so it needs the same
      `SET search_path` and grant treatment as `claim_migration_boundary` (see
      the `search_path` issue `dml-aw7.30`).
- **Cancellation and timeouts.** A statement timeout or cancel now hits a
  worker that may be partway through many chunks. Committed chunks stay done;
  the in-progress chunk rolls back. That is the same guarantee as today, per
  chunk.
- **Interaction with open review items.** The coordinator's drain and
  cancellation logic, including the review finding that a coordinator cancel
  skips the drain, would be rewritten here. Fix them together rather than
  twice.
- **Tests.** Existing behaviour tests should carry over:
    - resume, pause, cancel, retry, failure latch, throttle;
    - partition-wise manifests;
    - `ROW_COUNT` for the `run_function_over_table` SELECT template.

  New tests are needed for:
    - the worker's `backend_xmin` advancing between chunks;
    - two concurrent coordinators sharing a run through `SKIP LOCKED`.

### 2. Asynchronous commit for chunk transactions (optional, after option 1)

Add a run setting, for example `i_synchronous_commit`, that runs
`SET synchronous_commit = off` in the worker before the loop. The default
should stay `on`.

- **Why it is safe for resume.** The chunk's DML and its
  `complete_migration_boundary` mark are in one transaction. An asynchronous
  commit can lose only a suffix of recently committed transactions after a
  crash, and loses each one whole. After recovery those boundaries are simply
  pending again, and a resume redoes them consistently.
- **What it costs.**
    - Up to about three times `wal_writer_delay` of committed chunk work can be
      lost on a crash and must be redone.
    - Chunk SQL with external side effects (notifications, calls out through
      extensions) could repeat.
    - With synchronous replication, the standby wait is skipped too.
- **Benefit.** In the probe it removed about 1.9 ms per chunk, from 2.4 ms to
  0.5 ms. It matters most for small chunks and many threads.

### 3. Parameterised or prepared chunk SQL (not recommended as the default)

**What it would take:**

- Render the template once per shape with `$n` placeholders instead of
  literals. Run it with `EXECUTE ... USING` in the worker, or `PREPARE` it once
  per worker and `EXECUTE` it per chunk.
- With today's fresh worker per chunk this gains nothing. Option 1 is a
  prerequisite.

**Why it is not worth it now:**

- **Small gain.** In a warm backend, parse and plan of the chunk SQL cost about
  0.05 ms or less per chunk (B, C and D, and F against E). That is noise next
  to the 1.9 ms commit, let alone the chunk's own DML.
- **Generic plans lose the per-chunk estimates.** A prepared statement switches
  to a generic plan after five executions if the generic plan's estimated cost
  is not worse.
    - The generic plan estimates `col >= $1 AND col < $2` with default range
      selectivity, not the chunk's actual range.
    - The box predicate with explicitly cast literals was chosen so the planner
      gets accurate per-chunk estimates. `RenderChunkSqlTest.estimatesAMidTableChunkAccurately`
      covers this, and it is why the row-comparison form was rejected.
    - Under skew, or for templates that join other tables, a generic plan can be
      much worse than any custom plan.
    - `plan_cache_mode = force_custom_plan` avoids that risk, but then every chunk
      is planned anyway and only the parse is saved.
- **Many shapes.** The box predicate's text depends on the first differing key
  column and on the final-chunk flag. An n-column key has up to about 2 (n+1)
  shapes, so a prepared design needs one statement per shape plus padding
  rules. That is significant complexity for a sub-0.05 ms gain.

**When to revisit:**

- A chunk template with expensive planning, such as many joins, partitioned
  targets with many partitions, or wide inheritance.
- If that happens, offer an opt-in mode limited to the one-column key and
  `blocks` cases, which have two shapes and one shape respectively.
- Check the planning time first. `EXPLAIN (SUMMARY)` through the `explain_*`
  routines shows it. Only planning time in milliseconds justifies this.

### 4. Larger chunks (no code change; guidance)

Every chunk pays the fixed cost: about 10 ms today, about 2.4 ms with option 1,
about 0.5 ms with options 1 and 2. Doubling the chunk size halves the fixed
cost per row. The limit is lock duration and transaction size, which is why
chunks exist in the first place.

The README could state the rule of thumb: size chunks so that the chunk SQL
takes well over the fixed per-chunk cost, for example at least 50–100 ms per
chunk with today's design.

### 5. Client-side driver with JDBC prepared statements (rejected)

A Java or psql driver with its own connection pool would reuse sessions and
could use server-side prepared statements. It would move orchestration out of
the database, contrary to the project's in-database design (ADR 0004, the
committing entry points). Option 1 gets the same session reuse inside the
database.

### 6. Small cleanups (independent)

- **`render_block_chunk_sql`** calls `assert_chunking_template` on every chunk.
  Validate once per run, as `prepare_chunk_sql_render` already does for the key
  strategies. This is a CPU saving in the coordinator, not a parse/plan saving.
- **`next_migration_chunk`** computes `max(boundary_no)` through a `LATERAL`
  subquery for every chunk. With option 1 this becomes the claim helper's
  query. Carry the terminal boundary number per run, or per leaf, instead of
  recomputing it.

## Measurement plan

Before and after implementing option 1, measure with the existing
`benchmark/` harness so the result is against the real routines:

1. Add a `BENCH_SQL` override that runs a near-free chunk template, for example
   `SELECT 1 FROM <driving_table> WHERE <chunking_clause> AND false`. The chunk
   time is then almost entirely fixed per-chunk overhead.
2. Record, per run:
    - mean chunk time at chunk sizes 100, 1,000 and 10,000 rows, for 1, 4 and 16
      threads;
    - with `pg_stat_statements` and `pg_stat_statements.track_planning = on`, the
      planning time and call counts of the chunk statements;
    - the WAL volume (`pg_stat_wal`) and the peak `backend_xmin` age while the run
      is active.
3. Expected result: today's fixed overhead on the near-free template should be
   roughly 8–12 ms per chunk, falling to roughly 2–3 ms with option 1 (and under
   1 ms with option 2) on the same hardware. If not, the probe misjudged where
   the time goes, and the design should be revisited before going further.

The baseline (before implementation) is recorded in
[
`benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md);
the post-implementation sweep (`dml-azl.12`) is in
[`after.md`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md).
The design probe numbers are in [ADR 0007](../adr/0007-chunk-execution-in-long-lived-workers.md).
The follow-up fix for the shared completion-row contention measured in the
post-implementation sweep is recorded in
[ADR 0008: Boundary-authoritative progress with sharded worker counters](../adr/0008-boundary-authoritative-progress.md);
its [post-fix benchmark sweep (
`dml-kwh.9`)](../../benchmark/results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md)
records the contention removal and remaining limits. The one-chunk
`blocks`/`noop` planning overhead was subsequently reduced in PR #306 (`dml-kwh.11`); remaining optimization paths are
tracked in epic `dml-3pz`.

## Suggested work items

1. Add the near-free-template benchmark variant and capture the current fixed
   per-chunk overhead with the real routines.
2. Implement the worker-loop procedure and the `SKIP LOCKED` claim helper
   behind the existing entry points. The public API does not change.
3. Simplify the coordinator to launch, wait, cancel and finalize. Fold in the
   open review items about drain and cancellation.
4. Add tests:
    - the worker horizon advances between chunks;
    - two coordinators share a run;
    - retry and failure-latch behaviour in the worker;
    - throttle semantics.
5. Optional: add the `synchronous_commit` run setting, with documentation of
   the redo-on-crash trade-off.
6. Validate the `blocks` template once per run.
7. Update the README's performance guidance on chunk sizing.
