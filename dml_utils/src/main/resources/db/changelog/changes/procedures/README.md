# Stored procedures

One procedure per `.sql` file, grouped by the schema that owns it, loaded by
`changes/procedures.xml` (one `createProcedure` per `runOnChange` changeset; the
matching drop lives in `changes/procedures-rollback/`).

A routine is a procedure only when it has to `COMMIT`: a function cannot commit,
so it can never leak transaction control into code that must run inside the
caller's transaction. Everything else in dml_utils is a function (see
[`../functions/README.md`](../functions/README.md)). The procedures here are
`SECURITY INVOKER`, like the functions they replace.

## Committing entry points

`dml_utils.run_migration_chunks` and `dml_utils.run_function_over_table` are
procedures. Each `COMMIT`s after every supervisor loop pass, so the coordinator
never holds one snapshot across chunks: its `backend_xmin` is renewed at every
pass instead of staying at the value from the start of the call. The long-lived
`pg_background` workers run one transaction per chunk, commit autonomously, and
also commit between 100 ms throttle/retry slices; `VACUUM` can reclaim the rows
of every chunk already committed while the run is still going.

A procedure that `COMMIT`s must be `CALL`ed at top level: not inside an explicit
transaction block (`BEGIN ... COMMIT`), not from a function, and not through a
client that wraps the call in a transaction. PostgreSQL then fails the first
`COMMIT` with `2D000` (`invalid_transaction_termination`). Both entry points
`COMMIT` as their first statement, so a misplaced call fails before any run
exists and changes nothing. The coordinator's `READ COMMITTED` check runs in the
transaction that `COMMIT` starts, so a session whose default isolation is
`REPEATABLE READ` or `SERIALIZABLE` is rejected with `0A000`, also before the run
exists. A partition-wise run's boundary calculation runs inside the coordinator
loop as a `calculate` phase, one leaf per pass with the loop's `COMMIT` after
each, so the coordinator's `backend_xmin` is renewed between leaves too.

```sql
CALL dml_utils.run_migration_chunks(
        i_sql_text => 'UPDATE <driving_table> SET payload = ''done'' WHERE <chunking_clause>',
        i_driving_table_schema_name => 'app',
        i_driving_table_name => 'big_table',
        i_label => 'backfill-payload');
```

## `dml_utils`

### `dml_utils.run_migration_chunks(...)`

`dml_utils.run_migration_chunks(i_sql_text, i_driving_table_schema_name, i_driving_table_name, i_label, i_chunk_size [, i_threads, i_driving_table_alias, i_chunk_by, i_poll_timeout_ms, i_sleep_ms, i_boundary_key_index, i_partition_wise, i_max_retries, i_retry_backoff_ms, i_synchronous_commit])`

```sql
i_sql_text                  dml_utils_data.non_null_text
i_driving_table_schema_name dml_utils_data.non_null_text
i_driving_table_name        dml_utils_data.non_null_text
i_label                     dml_utils_data.non_null_text
i_chunk_size                dml_utils_data.positive_integer DEFAULT 1000
i_threads                   dml_utils_data.positive_integer DEFAULT 1
i_driving_table_alias       dml_utils_data.non_null_text DEFAULT 't'
i_chunk_by                  dml_utils_data.chunking_strategy DEFAULT 'primary_key'
i_poll_timeout_ms           dml_utils_data.positive_integer DEFAULT 1
i_sleep_ms                  dml_utils_data.non_negative_integer DEFAULT 0
i_boundary_key_index        name DEFAULT NULL
i_partition_wise            dml_utils_data.non_null_boolean DEFAULT FALSE
i_max_retries               dml_utils_data.non_negative_integer DEFAULT 3
i_retry_backoff_ms          dml_utils_data.non_negative_integer DEFAULT 1000
i_synchronous_commit        dml_utils_data.non_null_boolean DEFAULT TRUE
```

This is a `PROCEDURE` (`CALL`, not `SELECT`), `VOLATILE`, `SECURITY INVOKER`. It `COMMIT`s after every supervisor
pass, so the calling session never holds one snapshot across chunks. It processes every chunk of the driving table,
resolving or creating the run for the label and recording completion. `i_chunk_by`
selects the strategy: `primary_key` (the default) chunks fixed rows in primary-key
order; `ordered_key` chunks fixed rows in the order of `i_boundary_key_index`, a
unique btree index on the driving table; `blocks` chunks physical heap block
ranges and requires a quiescent, read-only plain table (see "Chunking strategies"
in the functions README). `i_boundary_key_index` is required for `ordered_key`
and rejected for a new run of the other strategies (`22023`); when resuming an
existing run the stored strategy and index win, and a differing index is ignored
with a notice.

The coordinator is a worker-pool supervisor. It takes a session-level per-run
processing lock, so a second concurrent coordinator for the same run fails fast
with `55006` without disturbing the first. It then launches
`min(i_threads, pending)` long-lived `pg_background` workers (with the launching
session's `statement_timeout` pinned to `0` transaction-locally so workers
inherit it) and supervises them. Each worker reads the stored run settings,
claims one pending chunk-start boundary at a time with
`FOR NO KEY UPDATE ... SKIP LOCKED` in boundary order, renders the chunk SQL
literally, runs it, records the boundary completion and row count, and commits
one transaction per chunk. A second worker takes the next boundary without
waiting on the first. When no eligible boundary remains the worker exits.

`pg_background` 2.0 or later must be installed in schema `public` (the public
entry points check this before any run row, and the changelog halts on a server
without it). `i_threads` must not exceed both `max_worker_processes` and
`pg_background.max_workers` (default 16) (`22023` otherwise). If the
launch of one of the requested workers fails because no background-worker slot is
free, the coordinator continues with the workers that did start and raises a
`WARNING` naming the shortfall; if none started, it releases the lock and raises
the launch error. Parallel execution is not always faster: chunks never overlap,
but they still contend for the same table's locks and pages. `i_sleep_ms` adds a
delay after each successfully completed chunk (except when no pending boundary
remains), which throttles WAL generation and therefore helps when replication
lag is the constraint. The worker sleeps it in 100 ms slices that re-check stop
signals and commit between slices, so pause/cancel remain responsive and the
vacuum horizon advances during the sleep too. A NULL or negative value is
rejected by the `non_negative_integer` domain with a domain violation (`23514`);
there is no arbitrary upper bound. It is stored on the run like `i_threads`; a
resumed run uses the stored value, and `set_migration_run_sleep_ms` adjusts it
between calls.

`i_synchronous_commit` seeds the run's commit durability (default `TRUE`,
durable). Each worker sets its session-level `synchronous_commit` from the stored
value before its loop: `true` uses `on` so every chunk `COMMIT` waits for the WAL
flush, while `false` uses `off` so the flush is asynchronous and the per-chunk
fixed cost drops. Asynchronous commit remains atomic: the chunk DML and its
`complete_migration_boundary` mark commit together, so after a crash each lost
recent chunk disappears whole, its boundary is pending again, and resume redoes
it. Up to about three `wal_writer_delay` intervals of committed chunks can be
lost on a crash; chunk SQL with external side effects can repeat, and
synchronous-standby waits are skipped. A resumed run uses the stored value (a
differing argument is ignored with a notice); change it on an unfinished run
with `set_migration_run_synchronous_commit(i_label, i_synchronous_commit)`.
Workers already processing the run keep the value they read at start.

`i_sql_text` is a single SQL statement template with `<driving_table>` and
`<chunking_clause>` appearing exactly once each in executable SQL (comments,
literals, quoted identifiers and dollar-quoted bodies are masked when counting
and their tokens are preserved; see `assert_chunking_template`). Each worker
prepares the render context once and renders the literal SQL per chunk; the
box-disjunction predicate keeps the planner's per-chunk estimates. Reuses the
current run for the label, or creates it by
running `dml_utils_lib.populate_migration_boundaries` in a worker so its
boundaries commit before the chunks run (run resolution is delegated to
`dml_utils_lib.resolve_migration_run`). A resumed run uses the recorded SQL text,
chunk size, strategy, key, threads, sleep and driving table; a differing input is
ignored with a notice, so the boundaries and the rendered chunk SQL always refer
to the same table. Use `set_migration_run_sql_text`, `set_migration_run_threads`
or `set_migration_run_sleep_ms` to change the recorded SQL text, thread count or
per-chunk delay of an unfinished run. Because a boundary claim and its chunk
transaction commit together, a re-run resumes at the first unprocessed boundary.
The run records three actual-server-time (`clock_timestamp()`) milestones:
`started_at` when the run begins (the boundary calculation starts) and
`boundaries_calculated_at` when the range calculation finishes, both written by
`populate_migration_boundaries` in its worker's transaction so they commit with
the run and persist across a failed processing attempt; and `completed_at` when
the chunks finish, written in the caller's transaction so a failed attempt rolls
it back.

On a failed chunk the worker records the error (best effort) in
`dml_utils_data.migration_error` and re-raises it with its original SQLSTATE,
which latches the attempt: no worker claims a new boundary after the error
becomes visible; workers already inside a chunk finish and commit that chunk, and
the coordinator drains them and re-raises the first error of the attempt in the
format `chunk % for run % failed: %`. A transient chunk failure with SQLSTATE
`40001` (serialization), `40P01` (deadlock) or `55P03` (lock not available) is
retried by the worker up to the run's stored `max_retries` after a fixed
`retry_backoff_ms`; the failure is recorded only after the budget is exhausted. A
worker-slot shortage during launch is handled as described above, and a worker
that ends without a clean outcome (for example a `transaction_timeout` FATAL or a
terminated backend) is never treated as success: the coordinator records a worker
failure against the first pending boundary and fails the call.

A run that is already cancelled when the call starts raises
`object_not_in_prerequisite_state` (`55000`): cancellation is terminal, so
archive it and create a new run instead of treating the call as a successful
no-op. A run cancelled with `cancel_migration_run` while this call is running
stops the workers, marks the run and its remaining boundaries cancelled and
returns; cancellation wins over pause. The coordinator stops/cancels its
in-flight workers when its own query is cancelled or terminated (on cancellation
it releases the processing lock and re-raises `57014`; on backend termination the
session-level lock is released by PostgreSQL and workers exit after their current
chunk when they see the coordinator lock gone). Requires `READ COMMITTED`
(`assert_read_committed` raises `0A000` otherwise), because the coordinator
observes workers' autonomous commits and polls the run row.

A run paused with `pause_migration_run` lets the in-flight workers finish their
current chunk, stops further claims, leaves the remaining boundaries pending and
returns; re-calling it while paused is a no-op with a notice until
`resume_migration_run` clears the flag. Completion wins if every chunk already
finished. With `i_partition_wise` the parent is declarative partitioned: the
coordinator's `calculate` phase first finishes one-leaf-per-committed-pass
boundary calculation under a session calculation lock (released on every exit),
finalizes, then workers process each chunk against its boundary's leaf. A leaf
claim locks the manifest leaf row `FOR NO KEY UPDATE`, not the run row, so pause,
resume, cancellation and the setters do not block behind a long leaf scan; pause
stops before the next leaf after the current one finishes. The live tree is
compared with the manifest before calculation and processing, and any change
fails closed with `object_not_in_prerequisite_state` (`55000`).

`i_poll_timeout_ms` controls how long one supervision pass waits for a worker
outcome before returning to re-check run state. Each sweep checks every
in-flight handle with a 1 ms `pg_background_wait`; a stale cookie or a detached
handle raises the worker error and enters cleanup. A timeout alone does not
fail a slow worker. Between empty sweeps the pass sleeps with adaptive backoff
(50 ms doubling to 500 ms), capped by the remaining timeout, so the default `1`
notices completions promptly while a larger setting cuts coordinator CPU for
long-running chunks at the cost of added detection and state-check latency. It
must be positive (`0` is rejected by the argument domain). Each completed
boundary records the statement's `ROW_COUNT` in
`migration_boundary.rows_affected` and increments the current worker's
`migration_run_worker_progress` shard in the same transaction; the
shared `migration_run` totals are finalized from completed boundaries by
`complete_migration_run`. Before launching workers the coordinator backfills a
legacy run's missing baseline shard with
`reconcile_migration_run_progress` (as `resume_migration_run` also does);
progress reads of a legacy or untrusted run fall back read-only to completed
chunk-start boundaries until then, and finalization replaces all shards with
one exact baseline row.

Because the procedure `COMMIT`s, it must be `CALL`ed at top level: not inside an
explicit transaction block (`BEGIN ... COMMIT`), not from a function, and not
through a client that wraps the call in a transaction (otherwise the first
`COMMIT` fails with `2D000` before the run is created). A session whose default
isolation is not `READ COMMITTED` is rejected with `0A000` once that `COMMIT` has
started its transaction.

### `dml_utils.run_function_over_table(...)`

`dml_utils.run_function_over_table(i_driving_table_schema_name, i_driving_table_name, i_function_schema_name, i_function_name [, i_chunk_size, i_threads, i_label, i_filter, i_chunk_by, i_poll_timeout_ms, i_sleep_ms, i_boundary_key_index, i_partition_wise, i_max_retries, i_retry_backoff_ms, i_synchronous_commit])`

```sql
i_driving_table_schema_name dml_utils_data.non_null_text
i_driving_table_name        dml_utils_data.non_null_text
i_function_schema_name      dml_utils_data.non_null_text
i_function_name             dml_utils_data.non_null_text
i_chunk_size                dml_utils_data.positive_integer DEFAULT 1000
i_threads                   dml_utils_data.positive_integer DEFAULT 1
i_label                     text DEFAULT NULL
i_filter                    text DEFAULT NULL
i_chunk_by                  dml_utils_data.chunking_strategy DEFAULT 'primary_key'
i_poll_timeout_ms           dml_utils_data.positive_integer DEFAULT 1
i_sleep_ms                  dml_utils_data.non_negative_integer DEFAULT 0
i_boundary_key_index        name DEFAULT NULL
i_partition_wise            dml_utils_data.non_null_boolean DEFAULT FALSE
i_max_retries               dml_utils_data.non_negative_integer DEFAULT 3
i_retry_backoff_ms          dml_utils_data.non_negative_integer DEFAULT 1000
i_synchronous_commit        dml_utils_data.non_null_boolean DEFAULT TRUE
```

This is a `PROCEDURE` (`CALL`, not `SELECT`), `VOLATILE`, `SECURITY INVOKER`. It delegates to `run_migration_chunks`, so
it `COMMIT`s after every supervisor pass and must be called at top level too. A wrapper for `run_migration_chunks` that
calls
a user-supplied function once per row of the driving table, chunk by chunk.
Instead of a hand-written template, the caller supplies a function whose
arguments are the driving table's primary-key columns, in key order, and which
returns `void`. The wrapper builds the per-row template
(`SELECT <fn>(t.<pk1>, ...) FROM <driving_table> WHERE <chunking_clause>`) and
delegates to `run_migration_chunks`, so it resumes by label exactly like a base
run and requires `READ COMMITTED` for the same reason. The function's argument types must equal the primary-key column
types in key
order and it must return `void`; a missing function, a non-`void` return, or
mismatched argument types raise `invalid_parameter_value` (`22023`) before any
run is created. When `i_label` is NULL a deterministic label is derived from the
driving table, function, filter, chunking strategy, ordered-key index and
partition flag, so re-running the same call resumes the same run and calls that
differ only in those derive different runs. The strategy is rendered as its bare
text label (not the enum value), so the derived label is identical from any
session; `search_path` is not pinned here because the routine forwards the
caller's session to `run_migration_chunks`, whose `pg_background` calls rely on
their own unqualified type names. A non-NULL `i_filter` is ANDed onto every
chunk's range predicate (referencing the driving table through the fixed alias
`t`), so only the rows it matches are passed to the function. In executable SQL
the filter must be one expression with balanced parentheses, no statement
terminator and no `<driving_table>`/`<chunking_clause>` token; those characters
and tokens inside comments or string literals are allowed. `i_chunk_by`
selects the strategy; `blocks` requires a quiescent, read-only driving table and
is unsafe when the function updates the driving table in place. Because a resumed
run uses the recorded SQL text and strategy, use `set_migration_run_function` to
point an unfinished run at a different function or filter. `i_poll_timeout_ms` and
`i_sleep_ms` are passed through to `run_migration_chunks` (see there for their
meaning); `i_sleep_ms` seeds a new run and a resumed run uses the stored value.
A differing `i_chunk_by`, `i_boundary_key_index` or `i_partition_wise` is ignored
on resume with a notice (the stored values win).
`i_boundary_key_index` and `i_partition_wise` are forwarded to the base engine,
so an ordered-key or partition-wise function run works like a template run; the
function still receives the primary-key columns in key order. `i_max_retries` and
`i_retry_backoff_ms` seed a new run's transient-retry policy; a resumed run uses
the stored values. `i_synchronous_commit` seeds the run's commit durability (true, the default, keeps durable
synchronous commits; false is forwarded to the
worker session as `synchronous_commit = off` with the same crash-durability
trade-off and resume semantics as `run_migration_chunks`), and a resumed run
uses the stored value.

## `dml_utils_lib`

### `dml_utils_lib.run_migration_worker(i_run_id, i_coordinator_pid, i_attempt_started_at, i_worker_no)`

```sql
i_run_id             dml_utils_data.non_null_bigint
i_coordinator_pid    dml_utils_data.positive_integer
i_attempt_started_at dml_utils_data.non_null_timestamptz
i_worker_no          dml_utils_data.positive_integer
RETURNS void
```

`VOLATILE`, `SECURITY INVOKER`. The long-lived per-thread worker body for the
worker-pool execution model (ADR 0007). Reads the stored run settings (`sql_text`, driving schema/name/alias,
`chunk_by`, `partition_wise`, key
columns/kinds, `sleep_ms`, `max_retries`, `retry_backoff_ms`,
`synchronous_commit`), sets session `synchronous_commit` to `on` for true and
`off` for false, requires `READ COMMITTED`, pins `standard_conforming_strings = on` for its session,
resolves and checks key strategies through `migration_run_boundary_key` (which verifies the stored key and its
collations),
prepares the key render context once (or validates and prepares a blocks template
with `prepare_block_chunk_sql_render` once, so literal-bearing blocks templates
are not re-masked per chunk), and sets
`application_name = 'dml_utils run <id> worker <n>'`.
Each loop iteration checks cancel/pause/attempt-failed/coordinator-alive in one
query, claims one boundary with `claim_next_migration_boundary`, re-verifies a
partition-wise leaf through `assert_live_leaf_matches_manifest` and
`assert_migration_leaf_key_collations` when moving to a new leaf and on every
partition-wise blocks chunk (a heap rewrite invalidates ctid boundaries), renders
and executes the chunk with `ROW_COUNT` (key chunks render through
`render_prepared_chunk_sql`; blocks chunks expand the prepared sentinels through
`render_prepared_block_chunk_sql`), reports
progress through `pg_background_report_progress`, and completes the boundary in the same
transaction before `COMMIT`. It owns transient retries (`40001`, `40P01`,
`55P03`): the persisted attempt-scoped per-boundary retry counter/backoff is
updated by `record_migration_boundary_retry`, retries are globally eligible
after `retry_after`, and a retryable or non-retryable terminal failure is
recorded with `record_migration_error`, committed, and re-raised with its
original SQLSTATE/message. Throttle and retry-backoff sleeps are 100 ms slices
that `COMMIT` between slices and re-check all four stop signals. Exits normally on
cancel, pause, failure latch, coordinator loss, or no eligible work. The
launching coordinator must zero `statement_timeout` in its launching session (workers inherit it); `lock_timeout`
remains inherited.

### `dml_utils_lib.coordinate_migration_chunks(...)`

`dml_utils_lib.coordinate_migration_chunks(i_sql_text, i_driving_table_schema_name, i_driving_table_name, i_label, i_chunk_size, i_threads, i_driving_table_alias, i_chunk_by, i_poll_timeout_ms, i_sleep_ms, i_boundary_key_index, i_partition_wise, i_max_retries, i_retry_backoff_ms, i_synchronous_commit)`

A `PROCEDURE`, `SECURITY INVOKER`. The one worker-pool supervisor behind
`dml_utils.run_migration_chunks` and `dml_utils.run_function_over_table`. It runs
the preamble (`assert_read_committed`, `assert_chunking_template`,
`resolve_migration_run`, cancelled/paused/completed handling), takes the per-run
session processing lock, records the attempt timestamp with
`clock_timestamp()`, and `COMMIT`s so workers can observe the committed state.

Its loop has one pass per `COMMIT`, with phases `calculate` (partition-wise
only), `launch`, `supervise`, `finish` and `cancel`:

- **calculate** runs one leaf calculation (or finalization) per pass under a
  session calculation lock, then `COMMIT`s, so the coordinator's snapshot is
  renewed between leaves. It handles cancellation during calculation, pause (stops before the next leaf), and the
  pre-processing tree check.

- **launch** counts pending chunk-start boundaries and launches
  `min(i_threads, pending)` long-lived
  `CALL dml_utils_lib.run_migration_worker(...)` workers through
  `pg_background_launch`, with `statement_timeout = 0` set transaction-locally
  for the launches. A slot shortage after at least one start emits a `WARNING`
  and continues with the started pool; no start re-raises the launch error.
- **supervise** checks each handle with `pg_background_wait`, reaps
  finished handles with `pg_background_outcome`/`pg_background_result_info`
  (checking both `completed` and `finished_at`), detaches them, remembers the
  first worker error as a fallback, records an unknown outcome as a synthetic
  `XX000` worker failure against the first pending boundary, records an errored
  outcome that left no error row, and polls `cancelled_at`/`paused_at` at most
  every 100 ms when a wait returns (a longer `i_poll_timeout_ms` can delay the
  state check by up to that timeout). There is no mid-run relaunch.
- **finish** runs after no worker is in flight: a failure of the attempt raises
  the first attempt error with its SQLSTATE; a remembered worker error that could
  not be persisted raises the fallback; a paused run completes if every chunk is
  done or returns with a notice; pending boundaries with no worker (for example a
  pause cleared by a concurrent resume after the workers exited) return with a
  notice leaving the run resumable; otherwise all chunks are complete and
  `complete_migration_run` records completion.
- **cancel** stops/cancels the in-flight workers with `stop_migration_workers`
  (`i_cancel => true`, `i_wait_ms => 5000`), marks the run and remaining
  boundaries cancelled in an autonomous worker, and returns.

The pass is wrapped in an exception handler that stops/cancels in-flight workers
and releases the processing lock before re-raising; `query_canceled` is named
explicitly because `WHEN OTHERS` does not catch it. Normal return releases the
lock too. None of the old per-chunk coordinator machinery remains (no in-flight
SQL list, per-boundary retry arrays, per-chunk renders, or per-chunk sleeps): the
100 ms state poll is the coordinator's only timer besides the wait timeout.
Because the procedure `COMMIT`s, it must be `CALL`ed at top level.
