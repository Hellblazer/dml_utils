# ADR 0008: Boundary-authoritative progress with sharded worker counters

- **Status:** Accepted
- **Date:** 2026-12-16
- **Beads:** `dml-kwh` (epic), `dml-kwh.1` (this ADR), `dml-azl.13` (contention
  follow-up)

## Context

The long-lived worker pool in
[ADR 0007](0007-chunk-execution-in-long-lived-workers.md) cut fixed per-chunk
overhead by about 4x, but the post-implementation sweep in
[
`benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md`](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md)
found a new high-concurrency bottleneck:

- `dml_utils_lib.complete_migration_boundary` updated the single
  `dml_utils_data.migration_run` row (`total_chunks_completed` and
  `total_rows_affected`) in every chunk transaction.
- At 16 threads every worker queued on that row's tuple or transactionid lock
  while holding a chunk snapshot. Sampled `age(backend_xmin)` reached 756 XIDs
  for 100-row `noop` chunks (baseline 33), 230 at 1,000 rows, and 719/266 for
  `insert`.
- The 16-thread scaling gains narrowed (1.30x for 1,000-row insert versus 3.80x
  at one thread), and a wall-clock probe showed 0.11-0.47 s worker transactions
  from waiting on the shared row rather than a run-wide snapshot leak.

`migration_boundary` already records `started_at`, `completed_at` and
`rows_affected` for every chunk in the same transaction as the chunk SQL. It is
the durable completion record; the shared run counter is only a progress cache.
The fix must keep chunk atomicity, retry/resume, pause/cancel/failure-latch
semantics, least-privilege grants and the existing public progress/summary
output shapes.

## Decision

### 1. `migration_boundary` is the authoritative completion record

A chunk is complete when its boundary row has `completed_at` (and
`rows_affected`) committed in the same transaction as the chunk SQL. Completed
chunk-start boundaries (a boundary with a following boundary; the terminal
high-water boundary has no successor and is not a chunk) determine the exact
completed-chunk and rows-affected totals. A duplicate completion still raises
`P0C02` without touching any counter; a failed chunk rolls back its boundary,
shard and chunk DML together.

### 2. Remove the per-chunk `migration_run` update

`complete_migration_boundary` no longer updates `dml_utils_data.migration_run`.
`migration_run.total_chunks_completed` and
`migration_run.total_rows_affected` become finalized summary totals: they are
written atomically by `complete_migration_run` together with `completed_at` (and
clearing `paused_at`). The reject trigger keeps them mutable for finalization
while continuing to guard the immutable run identity and timestamps.

### 3. Sharded per-worker progress rows

Add `dml_utils_data.migration_run_worker_progress`, one row per
`(run_id, worker_pid)`, with:

- `run_id bigint NOT NULL` with a foreign key to
  `migration_run(run_id) ON DELETE CASCADE`;
- `worker_pid integer NOT NULL` (primary key with `run_id`);
- `completed_chunks bigint NOT NULL DEFAULT 0`;
- `rows_affected bigint NOT NULL DEFAULT 0`;
- `created_at` / `updated_at` (`timestamptz NOT NULL DEFAULT now()`) and the
  shared `set_updated_at()` `BEFORE UPDATE` trigger;
- checks for non-negative counters, `worker_pid >= 0`, and
  `worker_pid = 0 OR completed_chunks > 0` (a real worker shard is only created
  when it completes a chunk).

A chunk completion upserts only the current backend's shard using
`pg_backend_pid()` inside the same transaction:

```sql
INSERT INTO dml_utils_data.migration_run_worker_progress AS progress
    (run_id, worker_pid, completed_chunks, rows_affected)
VALUES (i_run_id, pg_catalog.pg_backend_pid(), 1, i_rows_affected)
ON CONFLICT (run_id, worker_pid) DO UPDATE
    SET completed_chunks = progress.completed_chunks + 1,
        rows_affected    = progress.rows_affected + EXCLUDED.rows_affected;
```

Different live workers update distinct rows. There is no shared row lock per
chunk. The foreign key check on the first row for a worker takes a one-time
`FOR KEY SHARE` lock on the run row (as any FK insert does); subsequent
completions for that worker only update its own shard row, and concurrent
workers' key-share checks are compatible with each other. The shard table is a
bounded cache, not the source of truth.

#### Shard identity and the reserved reconciliation shard

- Real shards are keyed by `pg_backend_pid()`. Two live backends cannot share a
  PID. Sequential PID reuse is safe: a later backend reusing a finished PID
  updates the same row cumulatively, which is correct because completed chunks
  are never un-completed and the counters only increase. No attempt timestamp
  or reset is part of the key.
- `worker_pid = 0` is reserved for a **reconciliation/baseline shard**. It stores
  exact totals derived from completed chunk-start boundaries at protocol
  boundaries. The row is the marker that a run's shards are a trustworthy cache
  of `migration_boundary`, so progress reads can aggregate at most O (threads)
  rows instead of scanning boundaries.
- A new run inserts a zero-valued baseline shard in its creation transaction (in
  `populate_migration_boundaries`). A legacy run created before this protocol has
  no baseline shard. `dml_utils_lib.reconcile_migration_run_progress` backfills
  one exact boundary-derived baseline row for a run that has none and discards
  any stale or partial worker shards in the same transaction. It is called when
  resuming a run (public `resume_migration_run`) and by the coordinator under
  the per-run processing lock before launching workers. It is a no-op once the
  baseline exists; concurrent calls serialize on the run row. It locks the
  existing shard rows before reading boundaries (and the run-row lock makes a
  first shard insert wait on the foreign-key key-share check), so an in-flight
  completion either commits before the boundary snapshot is taken or lands in a
  fresh shard after the replacement.

### 4. Progress and summary read semantics

`dml_utils.migration_run_progress` and `dml_utils.migration_run_summary` keep
their output columns, types, ordering and status/rate/ETA rules. Their
completed-chunk and rows-affected values come from:

- **Fast path:** `SUM(completed_chunks)` and `SUM(rows_affected)` over the run's
  shards when the reconciliation/baseline shard is present and the values are
  consistent (`0 <= completed_chunks <= total_chunks`; for a completed run, the
  shard sums must also equal the finalized `migration_run` totals).
- **Boundary fallback:** otherwise (legacy runs without a baseline, a run whose
  baseline or shards are missing/stale, or inconsistent finalized metadata),
  the read-only SQL derives exact totals from completed chunk-start
  `migration_boundary` rows. Both functions stay `STABLE`, `SECURITY INVOKER`,
  and never lock or update run/shard rows.

Behavior across lifecycle states:

- **calculating:** `total_chunks = 0`, completed = 0; the baseline row (if
  present) is zero; status and no-rate/no-ETA rules are unchanged.
- **active / paused:** shard aggregate is exact for protocol runs; pause does
  not finalize or rewrite shards; legacy/partial states fall back to boundaries.
- **cancelled:** completed boundaries remain authoritative; shards (when
  present) still sum to them; no finalization is implied.
- **completed:** finalization writes exact run totals and replaces every shard
  with one exact baseline row; progress reports 100% and agrees with
  `migration_run`. If finalized metadata is later inconsistent, the fallback
  derives the boundary totals instead of returning corrupted values.
- **archived:** progress remains readable and consistent; archive does not
  delete shards. `delete_archived_migration_runs` deletes runs and the FK
  cascade removes all progress shards, leaving no orphans. It already only
  deletes terminal runs.

### 5. Finalization, reconciliation and cleanup

`dml_utils_lib.complete_migration_run` computes exact completed-chunk and
`rows_affected` totals from completed chunk-start boundaries, then atomically:

1. guards `completed_at IS NULL`, `cancelled_at IS NULL`,
   `boundaries_calculated_at IS NOT NULL`, `completed_chunks = total_chunks`,
   and no pending chunk-start boundary (so an uncalculated partition-wise run
   cannot complete as 0 of 0 and the terminal high-water boundary never vetoes);
2. writes `total_chunks_completed`, `total_rows_affected`, `completed_at` and
   `paused_at = NULL` in one `UPDATE`, satisfying
   `migration_run_completed_progress_check` and time-order constraints;
3. deletes every progress shard for the run and inserts one exact baseline shard (`worker_pid = 0`) with the finalized
   totals. A second call is a no-op and
   leaves timestamps and shards unchanged.

This makes finalization independent of stale/missing shard rows and stale run
counters. `resume_migration_run` and the coordinator reconcile legacy runs
before continuing; a resumed previous-release active/paused run therefore keeps
its old completed chunks, adds new shard increments on top of the boundary
baseline, and finalizes with exact totals without double counting across
attempts, thread-count changes or PID reuse.

Privileges remain least-privilege: `dml_utils_caller` receives only `SELECT`
(and row-type `USAGE`) on the new table; public and caller DML are revoked.
Worker writes happen only through owner-owned `SECURITY DEFINER` completion,
reconciliation and finalization helpers whose `search_path` is pinned to
`pg_catalog, pg_temp`.

## Alternatives rejected

- **Boundary-only aggregation on every progress read (no cache).** Correct but
  O (chunks) per progress/summary call on production-sized runs; the shard cache
  keeps the normal path O (threads) while boundaries remain authoritative and
  drive the legacy/fallback path.
- **Coordinator-batched counter updates.** A coordinator polling workers would
  either delay durable progress, lose counts on coordinator failure, or
  reintroduce a shared row lock on batches while complicating pause/resume.
- **Append-only per-completion ledger.** Unbounded growth and cleanup/index
  cost; `migration_boundary` already is the append/completion ledger.
- **Fillfactor/HOT or retry tuning on `migration_run`.** Still a single row
  serialized across all workers; HOT does not remove the row lock and leaves the
  contention and horizon problem in place.
- **Non-transactional or asynchronous counters.** Would allow progress to drift
  from committed boundaries and could double count on retry/crash; rejected
  because boundary completion and shard increment must commit atomically.

## Consequences

- Chunk completion updates one boundary row and one per-worker shard row in the
  chunk transaction; the shared `migration_run` row is untouched per chunk.
  Workers no longer queue on the same tuple/transactionid while holding a chunk
  snapshot. The post-fix sweep (`dml-kwh.9`, see
  [
  `worker-progress-shards.md`](../../benchmark/results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md))
  measured zero sampled lock waiters (including `migration_run` tuple and
  transactionid waits) in all 180 runs, bounded worker snapshot durations (max 41.3 ms overall; 9.9 ms at 16 threads),
  and 16-thread `primary_key` total
  speedups of 1.21x-5.39x over the first after sweep with no regression at
  1-thread fixed overhead or 10,000-row `insert`.
- Schema changes are additive: new table, comments, set_updated_at trigger,
  grants and rollback files; existing public API signatures and output columns
  are unchanged except internal metadata columns now hold finalized totals.
- Progress/summary query cost is O (shards) for protocol runs; legacy or
  untrusted runs pay a boundary scan until reconciliation or finalization, which
  is bounded to legacy/fallback states.
- Archive/delete cleanup relies on the FK cascade and the existing terminal-only
  delete filter; no orphan shards remain after deletion.
- The `dml-kwh.8` benchmark metrics add worker snapshot-duration and
  migration-run lock-wait fields to `benchmark-stats.csv` while preserving old
  CSVs; `dml-kwh.9` ran the post-fix sweep against the existing benchmark
  harness with a non-overwriting results directory. Its remaining one-chunk
  `blocks`/`noop` planning-overhead limitation was addressed by `dml-kwh.11`
  (PR #306); further optimization paths are tracked in epic `dml-3pz`.

## Related

- [ADR 0007: Chunk execution in long-lived `pg_background` workers](0007-chunk-execution-in-long-lived-workers.md)
- [PR #297 after sweep](../../benchmark/results/lhorner_laptop_dec_2026/fixed_overhead/after.md)
- [Post-fix sweep (
  `dml-kwh.9`)](../../benchmark/results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md)
- Beads `dml-kwh`, `dml-azl.13`, `dml-kwh.11` and `dml-3pz`
