# ADR 0007: Chunk execution in long-lived `pg_background` workers

- **Status:** Accepted
- **Date:** 2026-12-14
- **Beads:** `dml-azl` (epic), `dml-azl.2` (this ADR)

## Context

`dml_utils_lib.coordinate_migration_chunks` launches one fresh `pg_background`
worker per chunk. Each worker runs
`SELECT dml_utils_lib.process_migration_chunk(run_id, boundary_no, sql)`, commits
and exits. The chunk SQL is therefore parsed and planned in a backend whose
catalog, relcache, statistics and plan caches are empty, and every chunk pays for
process start-up, attach and teardown.

A stripped-down probe with the same structure (300 chunks of 1,000 rows,
PostgreSQL 17, `pg_background` 2.0, 300,000-row source) isolated the costs:

| Shape                                                     | ms per chunk |
|-----------------------------------------------------------|-------------:|
| Fresh worker per chunk (today's shape)                    |          ~10 |
| Fresh worker running `SELECT 1` (process floor)           |         ~4.3 |
| One long-lived worker, `COMMIT` per chunk                 |         ~2.4 |
| The same with `synchronous_commit = off`                  |         ~0.5 |
| Literal vs `EXECUTE ... USING` vs `PREPARE`, warm backend | within ~0.05 |
| Four threads: fresh workers vs long-lived workers (wall)  |   3.8 vs 1.5 |

The probe also verified that `pg_background` 2.0 workers can `COMMIT` inside a
top-level `CALL`, and that a looping worker's `backend_xmin` advances after every
commit.

The real-routines baseline is recorded in
[
`benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md),
and the post-implementation sweep (`dml-azl.12`) in
[
`benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md).
On 100,000 rows and a one-column primary key at one thread, `primary_key` took
17.31 / 18.48 / 19.93 ms/chunk for `noop` chunks of 100 / 1,000 / 10,000 rows and
17.06 / 18.32 / 26.58 ms/chunk for the `insert` workload. Fresh workers planned
roughly 35–85 statements per chunk in total, while the rendered chunk statement
itself needed only about 0.08–0.27 ms/chunk of planning. The fixed cost, not
chunk-SQL planning, is the target.

After the implementation, the same sweep measured 18.48 -> 4.01 ms/chunk (-78%) for 1-thread, 1,000-row `noop` chunks
and 1.878 -> 0.431 s total (4.36x),
and 18.32 -> 4.61 ms/chunk (-75%) with 1.862 -> 0.490 s total (3.80x) for
`insert`. All planning/call counts fell similarly (40 -> 12 statements/chunk at
1,000 rows, 1 thread). The 16-thread cells revealed a new miss on the vacuum
horizon criterion: sampled `age(backend_xmin)` reached 756 XIDs at 100-row
`noop` chunks (baseline 33), caused by 16 workers contending on the shared
`migration_run` completion-row update while holding a chunk snapshot. A
wall-clock probe measured worker transaction durations of 0.11–0.47 s, not
growing linearly with run length; this contention is tracked in `dml-azl.13`
and resolved by [ADR 0008: Boundary-authoritative progress with sharded worker
counters](0008-boundary-authoritative-progress.md). The
[post-fix sweep (
`dml-kwh.9`)](../../benchmark/results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md)
measured zero sampled `migration_run` lock waits, bounded worker snapshot
durations (max 41.3 ms overall; 9.9 ms at 16 threads), and 16-thread
`primary_key` total speedups of 1.21x-5.39x over the after sweep below.

## Decision

### 1. Long-lived workers, one per thread slot

The coordinator launches `min(i_threads, pending boundaries)` long-lived
`pg_background` workers per `CALL`, each running

```sql
CALL dml_utils_lib.run_migration_worker(
    i_run_id => ...,
    i_coordinator_pid => ...,
    i_attempt_started_at => ...,
    i_worker_no => ...)
```

via `pg_background_launch`. A worker loops until there is no work or it is told
to stop. It runs one chunk per transaction:

1. check the run state (cancel, pause, failure latch, coordinator liveness);
2. claim the next pending boundary;
3. render the chunk SQL;
4. execute it;
5. mark the boundary complete and advance the run counters;
6. `COMMIT`;
7. throttle (or wait out a retry backoff) in 100 ms slices that re-check the
   stop signals.

The worker reads the effective run settings (`sql_text`, schema/table/alias,
chunking strategy, partition-wise flag, key columns/kinds, `sleep_ms`,
`max_retries`, `retry_backoff_ms`) from `migration_run` at start rather than
taking them as arguments, so it always uses the stored settings. It prepares the
render context once per worker (`prepare_chunk_sql_render` for key strategies;
`assert_chunking_template` once for `blocks`), changes its `application_name`,
and runs `EXECUTE` once per chunk.

### 2. Claiming: `FOR NO KEY UPDATE ... SKIP LOCKED`

`dml_utils_lib.claim_next_migration_boundary` atomically selects the lowest
pending boundary in `boundary_no` order with

```sql
FOR NO KEY UPDATE OF b SKIP LOCKED
```

The claim row lock is held for the chunk transaction, so the boundary claim, the
chunk DML and the completion commit together; a failure rolls all three back and
leaves the boundary pending. `FOR NO KEY UPDATE` rather than `FOR UPDATE` lets a
`migration_error` insert's foreign-key check take `FOR KEY SHARE` without
blocking behind a claimed boundary. Only the claimed boundary `b` is locked, not
its neighbour, so concurrent workers do not skip each other's adjacent
boundaries.

The helper returns everything needed to render the chunk (boundary number, leaf
ordinal, chunk schema/table, start and end values, final flag, claim timestamp)
plus `o_has_more` for the worker's throttle decision. It is `SECURITY DEFINER`
with `SET search_path = pg_catalog, pg_temp` because the caller has no direct
write access to the metadata tables.

### 3. Rendering stays literal per chunk

The worker renders the same literal SQL as before: `render_prepared_chunk_sql`
for key strategies and `render_block_chunk_sql` for `blocks`. The box-disjunction
predicate keeps the planner's per-chunk estimates, and the extra parse/plan cost
in a warm backend is under 0.05 ms per chunk. Prepared or parameterised chunk SQL
is not part of this design.

### 4. Run control and supervision are database signals

- **One supervisor per run.** The coordinator acquires a session-level advisory
  processing lock derived from a namespace distinct from
  `migration_run_calculation_lock_key`. A second coordinator for the same run
  fails fast with `55006` and a message naming the holder's pid. The lock
  survives the coordinator's internal commits and is released on every exit
  path; session termination also releases it.
- **Worker liveness check.** Workers verify that the coordinator's pid still
  holds the processing lock (`pg_locks`, splitting the bigint key into
  `classid`/`objid`/`objsubid = 1`) and exit after their current chunk if it is
  gone. A crashed coordinator therefore cannot leave workers processing the run.
- **Pause, cancel and abort through the database.** Pause and cancellation use
  the existing `migration_run.paused_at`/`cancelled_at` flags. A non-retryable
  failure (or exhausted retry budget) is recorded as a `migration_error` row and
  then raised, which also tells the coordinator and the other workers to stop
  claiming. The failure latch is attempt-scoped: an error belongs to this
  processing attempt when `migration_error.created_at >= i_attempt_started_at`,
  where the attempt timestamp is taken with `clock_timestamp()` after the
  processing lock is acquired and workers start transactions after it. No abort
  column is added. The coordinator drains the in-flight workers, then raises the
  first error of the attempt via `first_migration_attempt_error`.
- **Retry budget is global and persisted.** Each boundary carries an
  attempt-scoped persisted retry counter (and retry eligibility/backoff state)
  so that SKIP LOCKED cannot let another worker take a boundary mid-backoff or
  reset its retry budget. The metadata change uses the `ddl_utils` lock-aware
  column helpers, as required for `dml_utils_data`.
- **Throttle from the claim result.** The worker sleeps `sleep_ms` after a
  successful chunk when `o_has_more` says another pending boundary remains,
  sleeping in 100 ms slices with a commit between slices. `o_is_final` is not
  used for this because it is also true at the last chunk of each partition-wise
  leaf.
- **Supervision.** The coordinator supervises the launched handles with bounded
  per-handle `pg_background_wait` calls, polls pause/cancel while waiting,
  stops/cancels workers on cancellation, and drains workers on any error,
  including `query_canceled`. An outcome that is neither cleanly completed nor
  errored/recorded is treated as an unknown failure, never as success, and is
  recorded against the run with a synthetic error.

### 5. Retries, throttle and failure recording live in the worker

The worker owns the retry loop that previously lived in the coordinator:

- retryable SQLSTATEs remain `40001`, `40P01` and `55P03`;
- the attempt count is per boundary and persisted globally for the attempt, not
  in coordinator-local arrays;
- the fixed backoff is interruptible by pause/cancel/abort/coordinator loss;
- a successful retry leaves no `migration_error` row;
- an exhausted or non-retryable failure is recorded through the direct
  `SECURITY DEFINER` `record_migration_error` helper in the worker's own
  transaction, committed before the worker re-raises the original error with
  its original SQLSTATE and message.

The worker's transaction structure keeps `COMMIT` outside any block with an
`EXCEPTION` clause (the ADR 0004 constraint), and uses single-row per-iteration
queries rather than a `FOR ... IN <query>` portal spanning commits.

### 6. `statement_timeout`, `lock_timeout` and `transaction_timeout`

A worker's `CALL` is one top-level statement, so a role, database or session
`statement_timeout` would otherwise cover the whole worker loop instead of one
chunk. Two PostgreSQL behaviours were verified on PG17 and PG19:

- `pg_background` workers inherit role/database/session GUCs at launch (the
  extension overwrites `application_name` at launch; the worker sets it again);
- `set_config('statement_timeout', '0', false)` inside the worker's `CALL` does **not** disarm the timer already armed
  for that top-level statement. A
  multi-statement launch such as `SET statement_timeout TO 0; CALL ...` runs in
  an implicit transaction block, so the worker's internal `COMMIT` fails with
  `2D000`.

Therefore the **launching session** sets `statement_timeout = 0` around
`pg_background_launch` (a transaction-local GUC is enough; the worker inherits
the value at launch), restoring its own setting afterward. Direct-worker tests
launch the same way. The coordinator's own `CALL` may still be subject to the
caller's timeout; query cancellation is handled by stopping/draining workers and
releasing the processing lock.

`lock_timeout` stays inherited and remains per lock wait inside the loop.

PG17+ `transaction_timeout` does re-arm for each new transaction started by
`COMMIT` inside the procedure, so it can act as a hard per-transaction guard.
However, a violation terminates the worker backend with `FATAL` and
`pg_background` reports the outcome as `completed = true`, `has_error = false`,
`finished_at = NULL` with no error info. Explicit outcome checking therefore
classifies that outcome as an abnormal/unknown worker exit and records a
synthetic failure; it does not preserve the original timeout SQLSTATE. The
worker also sets `statement_timeout = 0` for its own session, but that cannot
disarm an inherited timer for the current `CALL`; the launch-time setting is the
actual guarantee.

### 7. Vacuum horizon while sleeping

`PERFORM pg_sleep(...)` runs inside a transaction, so `backend_xmin` is non-NULL
during a sleep slice. The requirement is not that it be NULL during sleep, but
that no snapshot spans the whole sleep or multiple chunks. Each 100 ms sleep
slice commits before the next slice (and before the next chunk), so
`backend_xmin` advances at least once per slice; a probe with concurrent XID
churn observed it advance across successive slice commits (for example
799 → 803 → 808). The worker also avoids any query portal spanning a `COMMIT`.

### 8. Durability and optional asynchronous commit

Every chunk's DML and its boundary completion still commit in one transaction;
the default per-chunk durability is unchanged (`migration_run.synchronous_commit`
defaults to true/on) and a crash leaves pending boundaries to be redone on
resume. An unfinished run can opt into `synchronous_commit = off` through the
entry-point argument or `set_migration_run_synchronous_commit`; the worker then
sets its session `synchronous_commit` from the stored value. Whole transactions (chunk DML plus completion mark) may be
lost on a crash and redone on resume,
external side effects in chunk SQL can repeat, and synchronous standby waits are
skipped.

### 9. Observability

Per-chunk visibility in `pg_stat_activity` moves from the per-chunk worker label
to `application_name = 'dml_utils run <id> worker <n>'`, and the worker reports
progress with `pg_background_report_progress(pct, 'boundary <n>')` (best-effort
if the function is unavailable), visible through `pg_background_get_progress`.
The existing `dml_utils.migration_run_progress` remains the supported
run-level view. Note that `pg_stat_activity.backend_type` for these workers is
`pg_background` (not `pg_background worker`) on the benchmark image.

## Rejected alternatives

- **Prepared or parameterised chunk SQL.** In a warm backend it saves under
  0.05 ms per chunk. It also risks switching to generic plans that lose the
  per-chunk estimates protected by
  `RenderChunkSqlTest.estimatesAMidTableChunkAccurately`; the box predicate has
  up to about `2(n+1)` shapes for an `n`-column key. Revisit only for templates
  whose planning time is measured in milliseconds, and then only as an opt-in
  for one-column keys and `blocks`.
- **A client-side driver (JDBC/psql connection pool).** It would move
  orchestration out of the database, contrary to the in-database design of
  [ADR 0004](0004-committing-entry-points.md). Keeping workers inside the
  database gets the same session reuse while preserving transaction and
  privilege boundaries.
- **Keeping per-chunk workers and only tuning chunk size.** Larger chunks reduce
  fixed cost per row and remain useful guidance, but they are not a fix for the
  per-chunk worker start/cache cost; the baseline shows the fixed overhead is
  still paid on every chunk.

## Consequences

- A run pays one backend start and one set of cold caches per worker per run
  instead of per chunk. Each worker still commits one transaction per chunk, so
  chunk atomicity, resume behavior and the vacuum horizon are preserved.
- `SKIP LOCKED` would let two coordinators share a run safely, but the
  processing lock deliberately rejects a second coordinator: one supervisor per
  run.
- The coordinator becomes a small pool supervisor: acquire lock, launch
  `min(threads, pending)` workers, supervise their outcomes, stop them on
  cancellation, drain and fail on errors, then release the lock on every exit
  path, including `query_canceled`.
- Per-chunk visibility moves to `application_name` plus
  `pg_background_report_progress`; the worker label is no longer a per-chunk
  identifier.
- Retry state, throttling and failure recording move into workers; the failure
  latch is read from attempt-scoped `migration_error` rows, and the retry budget
  is a persisted global per-boundary counter.
- `statement_timeout` must be zeroed by the launching session rather than by the
  worker body; `transaction_timeout` FATAL exits are detected only by explicit
  outcome checking. `lock_timeout` continues to apply per lock wait.
- The old per-chunk execution path (`process_migration_chunk`,
  `claim_migration_boundary`, `next_migration_chunk`) is retired by a later
  reversible changeset once the coordinator is rewritten (`dml-azl.8`).
- The public entry-point signatures do not change except for the opt-in
  `i_synchronous_commit` setting added by `dml-azl.10` (default durable).

## Verification facts

- `COMMIT` works inside `pg_background` `CALL`s; a `DO` block with `COMMIT`
  behaves the same.
- A long-lived looping worker's `backend_xmin` advances after each chunk commit;
  sleep slices that commit each slice likewise advance it.
- `pg_background` workers inherit launcher GUCs; `statement_timeout` must be
  zeroed by the launcher because an in-loop `set_config` cannot disarm the
  top-level `CALL` timer.
- `transaction_timeout` re-arms per transaction across internal `COMMIT`s on
  PG17+, but its violation is a FATAL with an outcome that looks clean unless
  `finished_at`/outcome coherence is checked explicitly.
- The benchmark baseline and raw per-run statistics are in
  [
  `benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md);
  the post-implementation results and raw statistics are in
  [
  `fixed_overhead/after/`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md);
  the boundary-authoritative post-fix sweep is in
  [
  `worker_progress_shards/`](../../benchmark/results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md).
