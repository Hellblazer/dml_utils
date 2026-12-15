# Deep code review: dml_utils (2026-12-13)

Read-only review of `main` at `99ac85c`. No code was changed, no build or test
was run, and no container was started. Five independent investigations (transaction correctness, concurrency, data
integrity, PostgreSQL
compatibility, test quality) traced the routines and tests by hand; findings
reported by more than one investigation are merged below and list every
original ID. The key claims of every High finding and of the Medium findings
marked *spot-checked* were re-verified against the source by the consolidator.
DMLR-26 to DMLR-29 came from a second pass over the four cross-cutting leads
the investigations raised but did not trace; see
[Investigated leads](#investigated-leads).

Every scenario is a **proposed** reproduction, not an observed result. Each
finding states its confidence; turn the scenario into a failing test first and
only then fix.

## Conventions

- `C/` = `dml_utils/src/main/resources/db/changelog/changes/`
- `T/` = `dml_utils/src/test/java/io/github/eyupmiduck/dmlutils/`
- `COORD` = `C/procedures/dml_utils_lib/coordinate_migration_chunks.sql`
- Severity: **Critical** (silent data loss/corruption in normal use), **High**
  (wrong result or unrecoverable state under plausible conditions), **Medium**
  (edge-case failure, poor recovery, misleading error, meaningful test gap), **Low** (hardening, docs, minor).
- Beads mapping: Critical → P0, High → P1, Medium → P2, Low → P3. `type` is
  `bug`, `task` (tests/tooling) or `chore` (docs).

## Summary

| ID      | Title                                                                                                                                  | Severity | Beads type | Area                       | Also reported as    |
|---------|----------------------------------------------------------------------------------------------------------------------------------------|----------|------------|----------------------------|---------------------|
| DMLR-01 | `timestamptz` boundaries rendered via session DateStyle/TimeZone; rows silently skipped                                                | High     | bug        | Data integrity / PG compat | PG-01, DI-01        |
| DMLR-02 | Cancel / `statement_timeout` on the coordinator skips the drain; orphaned workers keep committing                                      | High     | bug        | Transactions / Concurrency | TX-01, CC-01, TQ-01 |
| DMLR-03 | PG 18+: ordered-key NOT NULL check accepts `NOT NULL ... NOT VALID` columns                                                            | High     | bug        | PG compat                  | PG-02               |
| DMLR-04 | Unknown / NULL worker outcome treated as success; failing boundary relaunched forever                                                  | Medium   | bug        | Transactions / Tests       | TX-02, TQ-02        |
| DMLR-05 | No per-run coordinator lock: two coordinators can process one run                                                                      | Medium   | bug        | Concurrency                | CC-02               |
| DMLR-06 | Worker-slot shortage aborts the run; `threads = max_worker_processes` accepted                                                         | Medium   | bug        | Concurrency / Transactions | TX-04, CC-03, TQ-11 |
| DMLR-07 | Partition-wise calculation holds the xmin horizon across all leaves                                                                    | Medium   | bug        | Transactions               | TX-03               |
| DMLR-08 | Leaf calculation locks the run row for the whole leaf scan; pause/setters block                                                        | Low      | bug        | Concurrency                | CC-04               |
| DMLR-09 | Key-column collation change not detected on resume                                                                                     | Medium   | bug        | Data integrity             | DI-02               |
| DMLR-10 | Leaf high-water snapshot taken in a separate statement; tail delete makes the run unprocessable                                        | Medium   | bug        | Data integrity             | DI-03               |
| DMLR-11 | `blocks` strategy does not check the table access method                                                                               | Medium   | bug        | PG compat                  | PG-03               |
| DMLR-12 | pg_background version/schema/`max_workers` requirements undocumented and unchecked                                                     | Medium   | bug        | PG compat                  | PG-04               |
| DMLR-13 | `i_threads` concurrency cap never measured by tests                                                                                    | Medium   | task       | Tests                      | TQ-03               |
| DMLR-14 | Retry-backoff interruption tests cannot distinguish interrupted from full backoff                                                      | Medium   | task       | Tests                      | TQ-04               |
| DMLR-15 | Per-boundary retry bookkeeping and the abort latch untested                                                                            | Medium   | task       | Tests                      | TQ-05               |
| DMLR-16 | `stop_migration_workers` / failure-recording handlers untested though reachable                                                        | Medium   | task       | Tests                      | TQ-06               |
| DMLR-17 | `TEST_COVERAGE_MATRIX.md` stale; coordinator not mapped; P0002 vs P0C01                                                                | Medium   | chore      | Tests                      | TQ-07               |
| DMLR-18 | `claim_migration_boundary` uses `FOR UPDATE`; error-row FK check blocks behind claims                                                  | Low      | bug        | Concurrency                | CC-05               |
| DMLR-19 | Rollbacks of 009/012 restore narrower checks `NOT VALID` and never refuse wider data                                                   | Low      | bug        | Data integrity             | DI-04               |
| DMLR-20 | `leaf_terminal_boundary_id` tests `FOUND` after `EXECUTE ... INTO`                                                                     | Low      | bug        | Data integrity             | DI-05               |
| DMLR-21 | Temporary driving tables pass validation, then fail inside the worker                                                                  | Low      | bug        | PG compat                  | PG-05               |
| DMLR-22 | Completion trusts counters; a test fabricates inconsistent metadata                                                                    | Low      | task       | Tests                      | TQ-08               |
| DMLR-23 | Weak / contradictory assertions in failure and pass-through tests                                                                      | Low      | task       | Tests                      | TQ-09               |
| DMLR-24 | Wall-clock tests with tight margins                                                                                                    | Low      | task       | Tests                      | TQ-10               |
| DMLR-25 | README describes the PK predicate as a row comparison; code renders a box disjunction                                                  | Low      | chore      | PG compat                  | PG-06               |
| DMLR-26 | Run path never checks that the template is one statement or that `<chunking_clause>` is in executable SQL                              | Medium   | bug        | Data integrity             | Lead 1 follow-up    |
| DMLR-27 | "Key columns must not change" contract is undocumented for `primary_key` runs and not detected; re-keying templates process rows twice | Medium   | bug        | Data integrity             | Lead 4              |
| DMLR-28 | Key strategies accept traditional `INHERITS` parents, breaking the unique-key precondition                                             | Low      | bug        | PG compat                  | Lead 2              |
| DMLR-29 | Partition tree checked once per `CALL`; detach/drop/replace during processing not detected per chunk                                   | Low      | bug        | Data integrity             | Lead 3              |

Suggested dependencies (for `bd dep add`):

- DMLR-05 and DMLR-06 both change the coordinator's exit paths; do DMLR-02
  first so the new `QUERY_CANCELED` handler also releases the run lock.
- DMLR-08 is best addressed together with DMLR-07 (both restructure leaf
  calculation).
- DMLR-04's fault-injection test and DMLR-16 share a test helper (launching
  real/bogus pg_background handles).
- DMLR-22 should land before or with any fix that tightens
  `complete_migration_run`.
- DMLR-26 and DMLR-21/DMLR-28 all tighten up-front validation of the run's
  inputs; they can share one "reject before any run row exists" test class.

---

## High

### DMLR-01: `timestamptz` boundaries rendered via session DateStyle/TimeZone; rows silently skipped

- **Also reported as**: PG-01, DI-01
- **Severity**: High (silent skip, run reports completed; needs a non-ISO
  DateStyle, which pgJDBC never uses but psql/libpq/role defaults can). One
  reviewer rated it Critical; downgraded because the trigger is configuration
  that JDBC callers cannot hit.
- **Confidence**: High that the code path exists (*spot-checked*: only
  `search_path` is pinned). Medium on the exact mis-parse on PG 16/17; PG 18
  consults the session zone's abbreviations first, which narrows but may not
  close it.
- **Source locations**:
    - `C/functions/dml_utils_lib/migration_key_pair_values.sql:12` (only `SET search_path`), `:116-117`
      (`timestamptz_values[i]::text`)
    - `C/functions/dml_utils_lib/migration_key_values.sql:9,87` (leaf high-water end)
    - `C/functions/dml_utils_lib/next_migration_chunk.sql:67-70,103`
    - `C/functions/dml_utils_lib/build_chunk_boundary_literals.sql:121-125` (re-parse), `:206-211` (`%L::timestamptz`)
    - `COORD:281-327` (render in caller session, launch worker)
    - `C/functions/dml_utils/explain_migration_run_chunk.sql:185` (same path)
    - Contrast: `C/functions/dml_utils_lib/leaf_partitions.sql:24-31`, `assert_live_leaf_matches_manifest.sql:19-26` pin
      `TimeZone`/`DateStyle` for bound text
    - `C/functions/README.md:1100,1119` assumes the text round-trips
- **Description**: Stored boundaries are correct `timestamptz[]`, but each
  chunk converts them to text under the caller's GUCs and re-parses the text (in the coordinator's validation cast and
  again in the worker, which inherits
  the caller's GUCs). Under `DateStyle` `SQL`/`Postgres`/`German` the output
  uses a zone abbreviation (`CST` for Asia/Shanghai, `IST` for Asia/Kolkata or
  Europe/Dublin summer). Input resolves abbreviations via
  `timezone_abbreviations` (`CST` = US Central −06, `IST` = Israel +02), so
  every boundary shifts. A constant shift leaves `[min, min+Δ)` outside every
  chunk; a DST zone creates mid-table gaps/overlaps. The coordinator's own
  validation cast mis-parses identically, so nothing is detected.
- **Reproducible scenario** (PG 17, custom image):
    1. Fixture `dml_utils_fixtures.test_timestamptz_pk (created_at timestamptz PRIMARY KEY, payload text)`; insert 48
       rows `'2026-01-01 00:00+00' + n * interval '1 hour'`, n = 0..47.
    2. In **psql** (not JDBC): `SET TimeZone = 'Asia/Shanghai'; SET DateStyle = 'SQL, MDY';`
    3.
    `CALL dml_utils.run_migration_chunks(i_label => 'ds', i_sql_text => 'UPDATE <driving_table> SET payload = ''done'' WHERE <chunking_clause>', i_driving_table_schema_name => 'dml_utils_fixtures', i_driving_table_name => 'test_timestamptz_pk', i_chunk_size => 10);`
    4. Expected: 48 rows `done`. Hypothesised actual: 34 rows (00:00Z–13:00Z untouched), run reported complete.
    5. Repeat on PG 18 as the version-behaviour control.

    - JDBC-only variant: a test-only wrapper function declared with
      `SET datestyle = 'SQL, MDY' SET timezone = 'Asia/Shanghai'` that calls `next_migration_chunk` +
      `render_prepared_chunk_sql` and asserts the rendered literal equals the stored value (function-level `SET` is
      restored on exit, so pgJDBC never sees a `ParameterStatus` change). Or drive via
      `container.execInContainer("psql", ...)`.
- **Why existing tests don't catch it**: `RunMigrationChunksTest.processesATimestamptzPrimaryKeyRun` /
  `resumesATimestamptzPrimaryKeyRun`, `MigrationKeyPairValuesTest`, `BuildChunkBoundaryLiteralsTest`,
  `RenderPreparedChunkSqlTest`, `PopulateMigrationBoundariesTest` all run over pgJDBC, which forces `DateStyle=ISO`
  (numeric offset, round-trips). The only TimeZone-varying test,
  `LeafPartitionsTest.ordersTimestamptzBoundsIndependentlyOfTimeZone`, covers partition bounds only.
- **Suggested fix**: Pin `SET datestyle = 'ISO, YMD'` and `SET timezone = 'UTC'` on `migration_key_pair_values`,
  `migration_key_values` and `build_chunk_boundary_literals` (matching `leaf_partitions`), or render via
  `to_char(v AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"+00"')`.
- **Suggested regression test**: the wrapper round-trip test above for both single-relation and partition-wise leaf
  ends; an end-to-end psql run asserting all rows processed; a `pg_proc.proconfig` assertion that the routines pin
  `datestyle`/`timezone`.

### DMLR-02: Cancel / `statement_timeout` on the coordinator skips the drain; orphaned workers keep committing

- **Also reported as**: TX-01, CC-01, TQ-01
- **Severity**: High (operator stops a harmful run; up to `threads × chunk_size`
  more rows are still changed, `cancel_migration_run` cannot stop them, and an
  archived run can become undeletable).
- **Confidence**: High that the handler does not run (*spot-checked*: `COORD:617-618` is `WHEN OTHERS` only; PL/pgSQL
  `OTHERS` excludes `QUERY_CANCELED`). Medium that orphans run to completion (pg_background internals;
  `RunResolutionHelpersTest` comments assert the same for the creation worker). Medium that `statement_timeout` spans
  the whole `CALL` across internal COMMITs.
- **Source locations**:
    - `COORD:617-638` (handler; drain uses `i_cancel => false`)
    - `COORD:322-330` (handles held in locals), `COORD:357` (`pg_background_wait_any`, where a cancel usually lands)
    - Contrast `C/functions/dml_utils_lib/create_migration_run.sql:63-91` and `calculate_next_leaf_in_worker.sql:26-53`
      (`WHEN QUERY_CANCELED OR OTHERS`, cancel the worker)
    - `C/functions/dml_utils/cancel_migration_run.sql:46-56` (`FOR UPDATE SKIP LOCKED` skips orphan-held boundaries)
    - `C/functions/dml_utils/delete_archived_migration_runs.sql:37-42` (skips runs with pending boundaries)
    - Docs silent on `statement_timeout`: `README.md:105-125`, `C/procedures/README.md:15-33`
- **Description**: `pg_cancel_backend`, client cancel (psql Ctrl-C, JDBC
  `Statement.cancel` / `setQueryTimeout`) and `statement_timeout` raise 57014,
  which bypasses the drain. In-flight workers are neither cancelled, waited on
  nor detached; they keep their row locks, finish and commit after the caller
  saw the error. The follow-up `cancel_migration_run` marks the run but
  `SKIP LOCKED` skips orphan-held boundaries and no coordinator remains to call
  `stop_migration_workers` / `mark_migration_run_cancelled`. If an orphan fails,
  no `migration_error` row is written and its boundary stays pending on a
  cancelled run, so after archiving `delete_archived_migration_runs` skips it
  forever. Also, a role/session `statement_timeout` (common in production) kills
  a long `CALL` even though every pass is short, and workers inherit the same
  GUC, so the caller cannot bound chunks independently.
- **Reproducible scenario**:
    1. Insert 6 rows (ids 1..6) into the bigint fixture.
    2. Session A (record pid):
       `CALL dml_utils.run_migration_chunks(i_sql_text => 'UPDATE <driving_table> SET payload = ''done'' WHERE <chunking_clause> AND pg_sleep(5) IS NOT NULL', i_driving_table_schema_name => '<s>', i_driving_table_name => '<t>', i_label => 'cc01', i_chunk_size => 2, i_threads => 2);`
    3. Session C: poll `pg_stat_activity` until two `SELECT dml_utils_lib.process_migration_chunk(%` backends exist (the
       `awaitWorker` pattern from `RunResolutionHelpersTest`).
    4. Session C: `SELECT pg_cancel_backend(<A pid>);` → A gets 57014.
    5. Expected: workers cancelled, 0 rows done, boundaries 0–1 pending, no worker backends left. Hypothesised actual:
       both workers still running; ~5 s later 4 rows `done` and boundaries 0–1 completed.
    6. Variant (orphan failure): template `... AND pg_sleep(5) IS NOT NULL AND 1/0 = 1`; after step 4 run
       `cancel_migration_run('cc01')`, `archive_migration_run('cc01')`; once workers die,
       `delete_archived_migration_runs('cc01')` keeps returning 0 and no `migration_error` row exists.
    7. Variant (`statement_timeout`): in A `SET statement_timeout = '2s'`, run 10 one-second chunks with
       `i_threads => 1`; the `CALL` fails with 57014 after ~2 s although no single pass took 2 s.
- **Why existing tests don't catch it**: `RunMigrationChunksCancellationTest` (`cancelsAnInFlightRunAndStopsItsWorkers`,
  `callerCanCancelAnInFlightRun`, `cancellationInterruptsAThrottleSleep`) only uses the cooperative
  `cancel_migration_run` flag. `RunMigrationChunksEdgeCasesTest.unexpectedRenderFailureDrainsTheInFlightWorker` reaches
  the handler via 22023, which `OTHERS` catches. `RunResolutionHelpersTest.cancelledWaitCancelsTheWorkerAndLeavesNoRun`
  covers only the creation wait. `cancelBackend` appears in `TransientRetryTest:66-76` and
  `RunMigrationChunksBloatTest:186` only as timeout cleanup. Replacing the handler with `WHEN QUERY_CANCELED OR OTHERS`,
  or deleting it, fails no test.
- **Suggested fix**: Handler `WHEN QUERY_CANCELED OR OTHERS`; on 57014 call
  `stop_migration_workers(..., i_cancel => true, ...)` with cancel-safe nested handlers (as in `create_migration_run`),
  then re-raise. Document that the calling session should use `statement_timeout = 0` and that workers inherit it;
  optionally `SET LOCAL statement_timeout` inside the worker SQL for a per-chunk bound. Document that
  `pg_terminate_backend` / crash still orphans workers, and consider having `cancel_migration_run` `pg_cancel_backend`
  any backend running `process_migration_chunk(<run_id>, ...)`.
- **Suggested regression test**: new `RunMigrationChunksInterruptionTest` with (a) `pg_cancel_backend`, (b)
  `statement_timeout`, (c) `pg_terminate_backend` on the coordinator mid-run (threads > 1, slow chunks, accumulating
  template). Assert: no worker backend for the run remains after a bounded wait; in-flight boundaries are pending (not
  half-claimed); rows unchanged; `total_chunks_completed` equals completed boundaries; a re-`CALL` from a fresh
  connection processes every row exactly once.

### DMLR-03: PG 18+: ordered-key NOT NULL check accepts `NOT NULL ... NOT VALID` columns

- **Also reported as**: PG-02
- **Severity**: High (rows with NULL keys silently skipped, or a late 22023 after earlier chunks committed; PG 18/19
  only, which CI runs).
- **Confidence**: High on the code (*spot-checked*: the check reads `a.attnotnull` only). Medium on PG 18 catalog
  semantics (PG 18 added `NOT NULL ... NOT VALID`; `attnotnull` is documented as "possibly unvalidated") — verify on 18.
- **Source locations**:
    - `C/functions/dml_utils_lib/ordered_key_column_attributes.sql:50,95-100`
    - `C/functions/dml_utils_lib/format_boundary_population_sql.sql` (ASC puts NULLs last; DESC terminal row picks NULL
      first)
    - `C/functions/dml_utils_lib/build_chunk_range_boxes.sql` (`=`, `<`, `>` never match NULL)
- **Description**: The guard exists because range predicates cannot order
  NULLs. On PG ≤ 17 `attnotnull` implies no NULLs; on 18+ an unvalidated
  constraint sets it too. Rows with a NULL in a non-leading key column fall
  outside every box; a NULL in the maximum group makes the terminal row NULL and
  the run fails late with 22023. Primary keys are unaffected (PK requires a
  validated not-null).
- **Reproducible scenario** (PG 18):
    1.
    `CREATE TABLE s.o (a int NOT NULL, b int, done bool DEFAULT false); CREATE UNIQUE INDEX o_ab ON s.o(a, b); INSERT INTO s.o(a, b) SELECT g/10, g%10 FROM generate_series(0, 999) g; INSERT INTO s.o(a, b) VALUES (5, NULL), (50, NULL); ALTER TABLE s.o ADD CONSTRAINT b_nn NOT NULL b NOT VALID;`
    2.
    `CALL dml_utils.run_migration_chunks(..., i_driving_table_name => 'o', i_chunk_size => 10, i_chunk_by => 'ordered_key', i_boundary_key_index => 'o_ab', ...)`
    with a template setting `done = true`.
    3. Expected: rejected with `0A000` ("must be NOT NULL"). Hypothesised actual: accepted; `(5,NULL)` and `(50,NULL)`
       stay `done = false`, or the run ends with 22023.
    4. Control: on PG 16/17 step 1 fails at `NOT VALID`.
- **Why existing tests don't catch it**: `OrderedKeyColumnAttributesTest` covers only a plain nullable column. No test
  uses `NOT VALID` not-null constraints; CI runs PG 18/19 but has no version-specific case.
- **Suggested fix**: on `server_version_num >= 180000` also require a validated `pg_constraint` row
  (`contype = 'n' AND conkey = ARRAY[attnum] AND convalidated`). Apply the same to the partition-wise leaf index
  validation.
- **Suggested regression test**: the scenario, `assumeTrue(serverVersionNum >= 180000)`, asserting `0A000` before any
  run row exists; plus a leaf-level variant.

---

## Medium

### DMLR-04: Unknown / NULL worker outcome treated as success; failing boundary relaunched forever

- **Also reported as**: TX-02, TQ-02
- **Severity**: Medium (hang with no error recorded and no backoff; no false
  completion because `complete_migration_run` requires the counters).
- **Confidence**: High on the code path (*spot-checked*: `COORD:413` is `IF l_outcome.has_error THEN`, so NULL/false
  fall through). Medium-Low on frequency: pg_background 2.0.4 documents that `pg_background_outcome` leaves unavailable
  fields NULL and that a worker failing before `pq_redirect_to_shm_mq` reports `completed = true, has_error = false`.
  What a `pg_terminate_backend`-killed worker reports is unverified.
- **Source locations**:
    - `COORD:395-400` (reads only `has_error`, `sqlstate`, `error_message`), `COORD:413`, `COORD:487-507` (throttle),
      `COORD:272-289` (relaunch)
    - `C/functions/dml_utils_lib/next_migration_chunk.sql:71-76` (lowest pending, not in flight → same boundary)
    - Contrast `C/functions/dml_utils_lib/record_migration_worker_failure.sql:42-44`, `COORD:577-579` (treat
      `completed IS NOT TRUE` as failure); `C/functions/dml_utils_lib/finalize_calculated_run.sql:56` backed by
      `prepare_partition_wise_execution.sql:82-85`
    - `COORD:594-598` (`COALESCE(l_error_sqlstate, 'P0001')` anticipates NULL SQLSTATE)
- **Description**: Settle never checks that the boundary was actually
  completed. A worker whose outcome reports no error but did not complete (killed, early failure, outcome fetch failure)
  is counted as success; its
  boundary is still pending and no longer in flight, so it is relaunched
  immediately, outside `max_retries`/`retry_backoff_ms`, without a
  `migration_error` row. A persistent fault spins the coordinator forever.
- **Reproducible scenario** (fault injection, superuser, scratch DB):
    1. Wrap `public.pg_background_outcome(int, bigint)` to return `has_error = NULL` for workers labelled
       `run <id> chunk 3` (or copy the 2.0 body and null the field).
    2. 10 rows, chunk size 1, template raising 22012 for boundary 3's row
       (`... AND (CASE WHEN t.id = 4 THEN 1/0 ELSE 1 END) = 1`).
    3.
    `CALL dml_utils.run_migration_chunks(..., i_label => 'tx02', i_chunk_size => 1, i_threads => 1, i_max_retries => 0)`
    with a 30 s client timeout.
    4. Expected: bounded failure with a `migration_error` row for boundary 3. Hypothesised actual: other boundaries
       complete; boundary 3 is relaunched continuously; `migration_error` empty; the `CALL` ends only at the client
       timeout.
    5. Real-world variant: `pg_terminate_backend(<chunk worker pid>)` mid-chunk (advisory-lock slow template as in
       `RunMigrationChunksCancellationTest.slowTemplate`) and observe outcome/behaviour.
- **Why existing tests don't catch it**: every worker failure in the suite is a clean `RAISE` / division by zero
  (`RunMigrationChunksTest.propagatesChunkErrors`, `aFailedChunkStopsLaunchingFurtherChunks`, `TransientRetryTest.*`,
  `RunMigrationChunksEdgeCasesTest.*`), which always yields `has_error = true` with a SQLSTATE.
  `MigrationErrorTest:53,72` test the NULL-SQLSTATE fallback only by calling the function directly. Mutating `COORD:413`
  to `IF COALESCE(l_outcome.has_error, false)` or `IF l_outcome.sqlstate IS NOT NULL` fails no test.
  `TEST_COVERAGE_MATRIX.md:219-257` lists this fault injection as not covered.
- **Suggested fix**: treat `has_error IS NOT FALSE OR completed IS NOT TRUE` as failure (synthetic SQLSTATE, e.g.
  `55000`/`XX000`); better, after a "successful" outcome verify `completed_at IS NOT NULL` for the boundary and
  otherwise route through retry/record/abort.
- **Suggested regression test**: the outcome-wrapper test (bounded attempts, error row); a `pg_terminate_backend` test
  asserting the CALL outcome, `migration_error` row (e.g. `57P01`), boundary pending, counters unchanged, and that
  resume completes it exactly once. Same for the cancellation-mark and failure-recording workers.

### DMLR-05: No per-run coordinator lock: two coordinators can process one run

- **Also reported as**: CC-02
- **Severity**: Medium
- **Confidence**: High (*spot-checked*: no advisory lock or lease in `COORD` or `C/procedures/dml_utils/*.sql`).
- **Source locations**:
    - `COORD:250-259`, `362-371` (pause/cancel poll); `COORD:271` (launching resumes as soon as `paused_at` is NULL)
    - `COORD:413-428` (benign `P0C01`), `COORD:487-507` (throttle skipped after a benign claim)
    - `C/functions/dml_utils_lib/next_migration_chunk.sql:71-76` (excludes only this coordinator's in-flight boundaries)
    - `C/functions/dml_utils_lib/resolve_migration_run.sql:76-80,150-192`;
      `C/functions/dml_utils/resume_migration_run.sql:37-41`
    - `docs/adr/0003*` §3: "resume with resume_migration_run and then call run_migration_chunks again"
- **Description**: Only the boundary claim arbitrates between coordinators.
  Following the documented pause → resume → re-`CALL` while coordinator A is
  still draining a long chunk makes A resume launching (line 271) alongside B.
  A dropped client connection (`client_connection_check_interval = 0`) plus a
  reconnecting job does the same. Consequences: (1) throttle defeated — a
  worker blocked on a boundary gets `P0C01`, which skips `sleep_ms`, so chunks
  run back-to-back; (2) up to 2 × `threads` worker slots, half in tuple-lock
  waits holding snapshots; (3) a non-transient failure executes twice (duplicate
  `migration_error` rows) and with a role `lock_timeout` waiters burn retries
  with 55P03; (4) `set_migration_run_sql_text` between starts makes the two run
  different SQL.
- **Reproducible scenario**:
    1. 20 rows; template
       `UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause> AND pg_sleep(1) IS NOT NULL`;
       `chunk_size => 2`, `threads => 1`, `sleep_ms => 2000`, label `cc02`.
    2. Session A: `CALL dml_utils.run_migration_chunks(...)`.
    3. Session C: after boundary 0 completes, `pause_migration_run('cc02')`; while A's worker for boundary 1 is in
       `pg_sleep`, `resume_migration_run('cc02')`.
    4. Session B: `CALL dml_utils.run_migration_chunks(...same args...)`.
    5. Expected: consecutive `completed_at` gaps ≥ ~3 s and ≤ 1 `process_migration_chunk(<run_id>, …)` backend at a
       time. Hypothesised actual: many gaps ≈ 1 s; two workers visible, one with `wait_event_type = 'Lock'`.

    - Simpler variant: two concurrent `CALL`s on the same label without pausing.
- **Why existing tests don't catch it**:
  `RunMigrationChunksEdgeCasesTest.treatsABoundaryClaimedByAnotherCoordinatorAsBenign` simulates the other coordinator
  with a manual `FOR UPDATE` and checks only completion/no error row. `RunMigrationChunksPauseTest` never resumes while
  the first coordinator drains. `PartitionWiseRunnerTest.concurrentCalculationFailsClosed` covers calculation only.
- **Suggested fix**: hold a session-level `pg_advisory_lock` keyed on the run (distinct namespace from the calculation
  key) for the coordinator's lifetime, released on every exit path including the DMLR-02 handler; a second `CALL` fails
  with 55000 naming the holding pid (or waits). Latch pause: once a coordinator has seen `paused_at`, it drains and
  returns even if the pause is cleared.
- **Suggested regression test**: two concurrent `CALL`s on one label → second raises 55000 (or completed_at gaps ≥
  `sleep_ms`); pause → resume-while-draining → re-`CALL` → never more than one worker per run.

### DMLR-06: Worker-slot shortage aborts the run; `threads = max_worker_processes` accepted

- **Also reported as**: TX-04, CC-03, TQ-11
- **Severity**: Medium
- **Confidence**: High on control flow (*spot-checked*: validator uses `>` at
  `assert_threads_within_max_worker_processes.sql:18`; launches unguarded). High that the logical-replication launcher
  holds a slot by default. Medium on the exact SQLSTATE (pg_background raises `53000` "could not register background
  process").
- **Source locations**:
    - `C/functions/dml_utils_lib/assert_threads_within_max_worker_processes.sql:17-23`
    - `COORD:272-331` (fill loop; launch at `322-327`), `COORD:538-544` (retry relaunch)
    - `COORD:617-638` (drain without cancel, up to 30 s per worker, re-raise)
    - `COORD:463-467` → `C/functions/dml_utils_lib/record_migration_worker_failure.sql:20-53` (needs a slot; launch
      failure is only a WARNING)
    - `COORD:566-589` (cancel-mark worker; WARNING only)
- **Description**: `max_worker_processes` is shared with the logical-replication
  launcher, parallel query, other runs and extensions; the only check is a
  one-off `threads <= max_worker_processes`. Any mid-run launch failure tears
  the run down after draining, with no `migration_error` row and no retry,
  although a later launch would succeed. With `threads = max_worker_processes`
  on a default server the last launch always fails, and because the stored
  `threads` is reused on resume, every re-`CALL` fails the same way. The
  failure-recording and cancel-mark workers can silently be dropped for lack of
  a slot (error row lost, boundaries left pending under a cancelled run).
- **Reproducible scenario**:
    1. Default config (`max_worker_processes = 8`, logical replication launcher running), 100 rows.
    2.
    `CALL dml_utils.run_migration_chunks(..., i_label => 'tx04', i_chunk_size => 1, i_threads => current_setting('max_worker_processes')::int)`.
    3. Expected: rejected up front, or runs with fewer workers / waits. Hypothesised actual: the 8th launch raises
       53000; 7 chunks drain and commit; `CALL` raises 53000; `migration_error` empty; re-`CALL` repeats.
    4. Variant: Session C occupies all but one slot with `pg_background_launch('SELECT pg_sleep(600)')`; run
       `i_threads => 2` → aborts instead of waiting. With exactly two free slots and a template failing on boundary 0
       while boundary 1 sleeps → WARNING "could not launch the failure-recording worker", no error row, CALL raises
       22012.
- **Why existing tests don't catch it**: `RunMigrationChunksTest.rejectsTooManyThreads` and `ResolveMigrationRunTest` (~
  line 310) test only `max + 1`; `setMigrationRunThreadsRejectsMoreThanMaxWorkerProcesses` (~727-750) asserts the
  ceiling is *accepted* but never runs with it.
  `RunMigrationChunksEdgeCasesTest.failureRecordingFailureDoesNotReplaceTheChunkError` uses a failing trigger, not slot
  exhaustion. No test consumes worker slots.
- **Suggested fix**: catch `insufficient_resources` (53000) around launch in the fill loop; if anything is in flight
  stop filling this pass; if nothing is in flight back off and retry, failing (and recording) only after a bounded wait.
  Reserve headroom in the validator (`threads < max_worker_processes`, ideally also accounting for
  `max_logical_replication_workers`) and document that recording/marking need a free slot; retry the recording worker.
- **Suggested regression test**: occupy all but one slot with sleepers, start a 2-thread run, release after 1 s → run
  completes; failure-recording variant asserts the error row exists; validator test for the reserved headroom.

### DMLR-07: Partition-wise calculation holds the xmin horizon across all leaves

- **Also reported as**: TX-03
- **Severity**: Medium (documented in ADR/procedures README, but unguarded and on exactly the large partitioned tables
  this mode targets; contradicts the README's VACUUM-friendly framing).
- **Confidence**: High (*spot-checked*: `prepare_partition_wise_execution` is called at `COORD:185-201`, before the
  loop's first COMMIT).
- **Source locations**:
    - `COORD:185-201`
    - `C/functions/dml_utils_lib/prepare_partition_wise_execution.sql:22-44`
    - `C/functions/dml_utils_lib/calculate_migration_run_boundaries.sql:62-67` (xact-scoped advisory lock), `:97-113`
      (leaf loop)
    - Docs: `C/procedures/README.md:32-33`, `docs/adr/0004-committing-entry-points.md:55-56`; `README.md:88-125` lacks
      the caveat
- **Description**: Each leaf commits in its own worker, but the coordinator
  loops over every leaf inside one statement of one transaction, pinning its
  `backend_xmin` from the first leaf to finalization — potentially hours on
  large trees, blocking VACUUM database-wide and building wraparound pressure;
  on PG 17+ `transaction_timeout` would kill the session.
- **Reproducible scenario**:
    1. Partitioned fixture, 3 leaves × ~50k rows; unrelated table `u` with autovacuum off.
    2. Make calculation slow (bigger leaves, or a test-only delay).
    3. Session A: `CALL dml_utils.run_migration_chunks(..., i_partition_wise => true, i_label => 'tx03')`.
    4. Session B, while leaf 2 calculates: `UPDATE u SET x = x + 1` (10k rows); `VACUUM (VERBOSE) u`; sample A's
       `backend_xmin`.
    5. Expected (commit between leaves): `backend_xmin` advances; VACUUM removes `u`'s dead tuples. Hypothesised actual:
       `backend_xmin` constant until the first processing pass; tuples "dead but not yet removable".
- **Why existing tests don't catch it**: `RunMigrationChunksBloatTest.runMigrationChunksResetsTheTransactionBoundary` /
  `runFunctionOverTableResetsTheTransactionBoundary` sample `backend_xmin` only during chunk processing of
  non-partition-wise runs. `PartitionWiseRunnerTest` checks correctness/resumability only.
- **Suggested fix**: move the leaf loop into the coordinator state machine as a `calculate` phase (one leaf per pass,
  COMMIT after each); replace the xact-scoped advisory lock with a session lock released on every exit (or rely on the
  run-row lock). Until then, add the caveat to README "Keeping VACUUM effective".
- **Suggested regression test**: partition-wise case in `RunMigrationChunksBloatTest` asserting more than one distinct
  `backend_xmin` across leaf calculations.

### DMLR-09: Key-column collation change not detected on resume

- **Also reported as**: DI-02
- **Severity**: Medium (silent skip/double processing, but requires an operator to change a key column's collation
  mid-run).
- **Confidence**: High (*spot-checked*: `resume_migration_run.sql:95,134` compares only columns and kinds).
- **Source locations**:
    - `C/functions/dml_utils_lib/resume_migration_run.sql:94-99,133-140`
    - `C/functions/dml_utils_lib/migration_run_boundary_key.sql` (descriptor = columns + kinds)
    - `C/sql_changes/007-create-migration-tables.sql` (stores `*_key_columns` / `*_key_kinds`, no collation)
    - `C/functions/dml_utils_lib/build_key_render_columns.sql:91-110` (collation read live from `pg_attribute`)
    - `C/functions/dml_utils_lib/ordered_key_column_attributes.sql` (index collation = column collation, not =
      creation-time collation)
- **Description**: Boundaries are computed under the collation at calculation
  time; predicates use the collation at processing time. `ALTER COLUMN ... TYPE
  text COLLATE "C"` keeps name and kind and rebuilds the PK/unique index, so
  resume passes and the half-open ranges no longer tile the remaining rows. The
  partition manifest does not check collation either.
- **Reproducible scenario**:
    1. `CREATE TABLE s.t (id text COLLATE "en-x-icu" PRIMARY KEY, payload text);` insert `a, B, c, D, e, g`.
    2. Run with `i_chunk_size => 2`, `i_threads => 1`, template failing for `id = 'c'`
       (`... SET payload = CASE WHEN id = 'c' THEN (1/0)::text ELSE 'done' END ...`). ICU order `a B c D e g` →
       boundaries `a, c, e`, terminal `g`; chunk 0 completes, chunk 1 fails.
    3. `ALTER TABLE s.t ALTER COLUMN id TYPE text COLLATE "C";`
    4. `set_migration_run_sql_text` to a non-failing template; re-run the label.
    5. Expected: 6 rows done, or 55000. Hypothesised actual: completes; `D` never processed (`'D' < 'c'` under `C`).
- **Why existing tests don't catch it**: `RunResolutionHelpersTest.resumeRejectsAChangedPrimaryKeyOrder` /
  `resumeRejectsADroppedPrimaryKey` and `ResolveMigrationRunTest.resumeUsesTheStoredOrderedKeyDescriptor` change
  columns/order/index, never collation. `RenderPreparedChunkSqlTest` / `PrepareChunkSqlRenderTest` use one stable
  collation.
- **Suggested fix**: snapshot each key column's collation (and opclass) with the run (or fold into the kind descriptor);
  compare in `resume_migration_run`, `migration_run_boundary_key` and leaf checks; fail with 55000. Schema change via a
  new changeset using ddl_utils helpers.
- **Suggested regression test**: the scenario asserting 55000 on resume; same for an ordered key on a text column and
  for a partition-wise leaf.

### DMLR-10: Leaf high-water snapshot taken in a separate statement; tail delete makes the run unprocessable

- **Also reported as**: DI-03
- **Severity**: Medium (fails loudly but unrecoverably without archiving and recalculating every leaf; misleading
  error).
- **Confidence**: High (*spot-checked*: `calculate_migration_leaf.sql:27-57`; the in-code comment acknowledges separate
  snapshots and guards only the all-or-nothing case).
- **Source locations**:
    - `C/functions/dml_utils_lib/calculate_migration_leaf.sql:27` (starts INSERT), `:44` (separate
      `leaf_terminal_boundary_id`), `:57` (`(count > 0) = (terminal IS NULL)` guard)
    - `C/functions/dml_utils_lib/calculate_next_leaf_in_worker.sql:22-23` (READ COMMITTED worker)
    - `C/functions/dml_utils_lib/next_migration_chunk.sql:103` (leaf's last chunk ends at stored terminal)
    - `C/functions/dml_utils_lib/render_prepared_chunk_sql.sql:130` (reversed range → 22023)
    - Contrast `format_boundary_population_sql.sql` (single-relation starts + terminal in one statement)
- **Description**: If rows at or above the last start are deleted between the
  two statements, the stored terminal is below the last start. The leaf is
  marked `calculated` and never recalculated, and every processing attempt
  raises 22023 "chunk start boundary must be less than the end boundary". A
  single delete of the leaf's max key suffices when its last chunk has one row.
  The blocks path reads `pg_relation_size` twice and has the analogous issue.
- **Reproducible scenario**:
    1. `test_partitioned`, leaf p1 holds ids 1..3, run `chunk_size 2` (starts 1, 3).
    2. As in `PartitionBoundaryCalculationTest.reportsAPopulationSnapshotMismatch`, add an owner-created
       `AFTER INSERT ... FOR EACH STATEMENT` trigger on `dml_utils_data.migration_boundary` that runs
       `DELETE FROM dml_utils_fixtures.test_partitioned WHERE id = 3`.
    3. `calculate_migration_leaf(run)` succeeds (count 2, terminal = 2); `finalize_migration_boundaries`.
    4. Run the label. Expected: 55000 at calculation (leaf retryable) or rows processed. Hypothesised actual: 22023 on
       every attempt.
- **Why existing tests don't catch it**: `PartitionBoundaryCalculationTest.reportsAPopulationSnapshotMismatch` covers
  only suppressed starts; no test makes the terminal fall below the last start.
- **Suggested fix**: compute the terminal in the same statement as the starts (CTE / `RETURNING`), or run the leaf
  transaction at REPEATABLE READ; at minimum reject `terminal < max(start)` with 55000 so the leaf is `failed` and
  retryable. Same for blocks.
- **Suggested regression test**: the trigger scenario asserting 55000 at calculation, leaf `failed`, success on retry.

### DMLR-11: `blocks` strategy does not check the table access method

- **Also reported as**: PG-03
- **Severity**: Medium (reviewer rated High for installs with non-heap AMs; downgraded because no non-heap table AM
  ships in core and the target image has none).
- **Confidence**: High that the check is missing (*spot-checked*: `relam` only appears in
  `assert_ordered_key_index_usable.sql`, for indexes). Low–Medium on the exact per-AM failure.
- **Source locations**:
    - `C/functions/dml_utils_lib/assert_plain_heap.sql:36`
    - `C/functions/dml_utils_lib/assert_partitioned_leaf_relations.sql:24`
    - `C/functions/dml_utils_lib/assert_live_leaf_matches_manifest.sql:95`
    - `C/functions/dml_utils_lib/build_block_boundary_population_sql.sql:29`,
      `build_block_leaf_boundary_population_sql.sql:30`, `leaf_terminal_boundary_id.sql:39`
      (`pg_relation_size / block_size`)
    - `C/functions/README.md:76-78,95-98` ("plain heap")
- **Description**: Since PG 12 `relkind = 'r'` may use any table AM (Citus
  columnar, OrioleDB, …), where `ctid` is often virtual and unrelated to
  `pg_relation_size`, and TID range scans may be unsupported. Block boundaries
  can then cover only part of the TID space (rows never selected) or 0 blocks (run completes with 0 chunks).
- **Reproducible scenario**: core-only guard test:
  `CREATE ACCESS METHOD heap2 TYPE TABLE HANDLER heap_tableam_handler; CREATE TABLE s.c (id bigint) USING heap2;` then a
  `blocks` run → expected 42809, actual accepted. Real-world: Citus `USING columnar`, 1e6 rows, `blocks` run → sum of
  `rows_affected` < 1e6 or 0 chunks.
- **Why existing tests don't catch it**: `RunMigrationChunksBlockTest` uses heap fixtures only; no test creates a table
  `USING` another AM.
- **Suggested fix**: require `c.relam = (SELECT oid FROM pg_am WHERE amname = 'heap')` in the single-relation and leaf
  assertions.
- **Suggested regression test**: the dummy-AM test for single-relation and partition-wise blocks runs, asserting 42809.

### DMLR-12: pg_background version/schema/`max_workers` requirements undocumented and unchecked

- **Also reported as**: PG-04
- **Severity**: Medium (install succeeds; first call fails; unusable on most managed services without the docs saying
  so).
- **Confidence**: High on code/docs. Medium that pg_background 1.x lacks the handle/cookie API and that 2.x caps
  per-session workers via `pg_background.max_workers` (default 16).
- **Source locations**:
    - `COORD:44,62-65,322,357,399-400,572`; `C/functions/dml_utils_lib/create_migration_run.sql:22,34,100`;
      `finalize_calculated_run.sql:12,49`; `calculate_next_leaf_in_worker.sql:10-22` (hard-coded
      `public.pg_background_*` 2.x API, `pgbackground_role`)
    - `C/functions/dml_utils_lib/assert_threads_within_max_worker_processes.sql`
    - `README.md:76,392,493,882-883`; `C/procedures/README.md:95-96`; only `benchmark/run.sh:244-260` and
      `benchmark/README.md:307` mention the cap
- **Description**: PL/pgSQL resolves `DECLARE` types lazily, so the changelog
  installs with pg_background 1.x, in another schema, or absent; the first
  `CALL` then fails (e.g. `type public.pg_background_handle does not exist`).
  The README names no version or schema and does not warn that RDS/Aurora/Cloud
  SQL/Azure generally lack pg_background. Thread validation ignores
  `pg_background.max_workers`, so `i_threads` between 17 and
  `max_worker_processes` passes validation and fails mid-run.
- **Reproducible scenario**: (1) stock `postgres:17` + roles, apply changelog → succeeds;
  `CALL run_migration_chunks(...)` → 42704. (2) custom image with `max_worker_processes = 32`: `i_threads => 20`,
  `i_chunk_size => 1`, 100 rows → run created, 17th launch errors. (3) `CREATE EXTENSION pg_background SCHEMA ext` →
  every call fails.
- **Why existing tests don't catch it**: every test uses the custom image where `roles.sql.tmpl:69` installs
  pg_background 2.0.4 into `public`; `rejectsTooManyThreads` / `setMigrationRunThreadsRejectsMoreThanMaxWorkerProcesses`
  test only `max_worker_processes + 1` with the default 8 (< 16).
- **Suggested fix**: document "pg_background ≥ 2.0 in schema `public`; not available on most managed services"; add a
  Liquibase precondition (or runtime check) on `pg_extension` version/schema; extend the thread validator with
  `current_setting('pg_background.max_workers', true)`.
- **Suggested regression test**: `SET pg_background.max_workers = 2` then `i_threads => 3` → 22023 before any run row;
  scratch DB without the extension → clear precondition error.

### DMLR-13: `i_threads` concurrency cap never measured by tests

- **Also reported as**: TQ-03
- **Severity**: Medium · **Confidence**: High
- **Source locations**: `COORD:272` (`WHILE cardinality(l_in_flight) < l_effective_threads`);
  `T/RunMigrationChunksTest.java:894` (`processesAllChunksWithSeveralThreads`), `:1280`
  (`storedThreadsGovernSchedulingOnResume`), `:1254` (`aFailedChunkStopsLaunchingFurtherChunks`);
  `T/RunMigrationChunksPauseTest.java:61`
- **Description**: no test samples how many workers are alive at once, although `threads` is the production-safety knob
  for load, lock pressure and worker slots.
- **Reproducible scenario**: change `<` to `<=` at `COORD:272` (threads + 1 in flight). Traced:
  `aFailedChunkStopsLaunchingFurtherChunks` still sees `< 5` rows done; `pausesAnInFlightRunAndLeavesItResumable`
  serializes on one advisory key; the rest assert completion only → all pass. Only the always-1 mutation is caught,
  incidentally, by `TransientRetryTest.pauseDuringBackoffDrainsOtherInFlightWorkers`.
- **Why existing tests don't catch it**: they assert outcomes (rows done, run complete), never peak concurrency.
- **Suggested test**: template records `(pg_backend_pid(), clock_timestamp())` before and after a 200 ms sleep into a
  probe table (or a sampler thread counts `backend_type = 'pg_background'` workers for the run); assert peak ==
  `threads`, that stored threads govern on resume, and that `set_migration_run_threads` takes effect.

### DMLR-14: Retry-backoff interruption tests cannot distinguish interrupted from full backoff

- **Also reported as**: TQ-04
- **Severity**: Medium · **Confidence**: High
- **Source locations**: `COORD:519-527`; `T/TransientRetryTest.java:229`
  (`pauseInterruptsTheRetryBackoffAndLeavesTheRunResumable`), `:316` (`cancellationInterruptsTheRetryBackoff`), `:60`
  (`awaitCoordinator` 10 s vs `retry_backoff_ms = 5000`)
- **Description**: the deadline exceeds the backoff, so a coordinator that sleeps the full backoff passes. The
  throttle-sleep tests do this correctly (60 s sleep / 10 s deadline; `run.get(2s)`).
- **Reproducible scenario**: pause — change `COORD:527` to `ELSIF l_sleep_remaining_ms <= 0 THEN`: returns at ~5.1 s,
  all assertions (including resume) pass. Cancel — change `COORD:525` to `IF false THEN`: after 5 s the relaunch sees
  `l_cancelled_at` and cancels; `cancel_migration_run` already marked both boundaries (nothing locked during backoff),
  so `> 0 cancelled` holds and no error row exists → passes.
- **Why existing tests don't catch it**: deadline > backoff; the `> 0 cancelled boundaries` assertion is satisfied by
  `cancel_migration_run` alone.
- **Suggested test**: backoff 60 000 ms with `run.get(5, SECONDS)` (or elapsed < 3 s); for cancel also assert the retry
  probe sequence was not advanced after cancellation.

### DMLR-15: Per-boundary retry bookkeeping and the abort latch untested

- **Also reported as**: TQ-05
- **Severity**: Medium · **Confidence**: High
- **Source locations**: `COORD:433-457` (`IF NOT l_aborting AND sqlstate IN (...)`, parallel `l_retry_boundaries` /
  `l_retry_counts`); `T/TransientRetryTest.java` (all cases one failing boundary)
- **Description**: no test has two boundaries failing transiently, one boundary failing transiently twice against a
  budget, or a transient failure arriving while a permanent failure is aborting.
- **Reproducible scenario**: (a) replace the per-boundary lookup at `:436-445` with a run-wide counter → all tests pass
  (single chunk); with two chunks each failing once and `max_retries = 1` the mutant fails, but no such test exists. (b)
  delete `NOT l_aborting AND` at `:433` → a transient failure during abort is relaunched and may commit, its error
  unrecorded; untested.
- **Why existing tests don't catch it**: one failing boundary, one failure mode per test.
- **Suggested test**: per-id `retry_mixed` sequences: ids 1 and 2 each raise `40P01` once, `max_retries = 1`,
  `threads = 2` → completes, probe count exactly 4; id 1 raises `40P01` twice with `max_retries = 1` → exhaustion
  recorded for boundary 0; id 1 raises `22012` while id 2 raises `40P01` → exactly one error row, id 2 not relaunched,
  CALL raises 22012. Also assert `boundary_no` and `message` in `retryExhaustionRecordsTheFinalError` (currently
  SQLSTATE only).

### DMLR-16: `stop_migration_workers` / failure-recording handlers untested though reachable

- **Also reported as**: TQ-06
- **Severity**: Medium · **Confidence**: High
- **Source locations**: `C/functions/dml_utils_lib/stop_migration_workers.sql:52-57,78-80,82-85,92-95`; `COORD:577-588`;
  `C/functions/dml_utils_lib/record_migration_worker_failure.sql:49-52`; `T/StopMigrationWorkersTest.java` (validation
  only); `T/RunMigrationChunksEdgeCasesTest.java:89`; `TEST_COVERAGE_MATRIX.md` "Remaining gap"
- **Description**: the matrix says these need extension replacement or low-level fault injection; most are reachable
  directly. They sit on cancel/failure paths where raising instead of warning would report the wrong error or lose a
  cancellation.
- **Reproducible scenario**: delete any of the three `EXCEPTION` clauses in `stop_migration_workers.sql`, or change
  `COORD:580` `RAISE WARNING` → `RAISE EXCEPTION` → no test fails.
- **Why existing tests don't catch it**: `StopMigrationWorkersTest` never passes a valid-shape argument set; no test
  makes the mark worker fail.
- **Suggested test**: `stop_migration_workers(ARRAY[1], ARRAY[1], true, 100)` with a bogus handle → returns, three
  WARNINGs captured via `SQLWarning`; live `pg_background_launch('SELECT pg_sleep(5)')` with
  `i_cancel => false, i_wait_ms => 100` → returns < 1 s, warns "did not stop in time", detached; `i_cancel => true` →
  worker gone; cancellation with a `BEFORE UPDATE` trigger on `migration_boundary` raising when `cancelled_at` changes →
  CALL returns, WARNING emitted, run cancelled, in-flight boundary pending.

### DMLR-17: `TEST_COVERAGE_MATRIX.md` stale; coordinator not mapped; P0002 vs P0C01

- **Also reported as**: TQ-07
- **Severity**: Medium · **Confidence**: High
- **Source locations**: `TEST_COVERAGE_MATRIX.md` ("Bottom line", the `run_migration_chunks` row with 70 branches, "Gaps
  closed" item 1, "Unmeasured, high-risk branches"); `COORD` (667 lines);
  `C/procedures/dml_utils/run_migration_chunks.sql` (113-line shim);
  `C/functions/dml_utils_lib/claim_migration_boundary.sql` (P0C01)
- **Description**: claims 119 routines / 113 classes / 912 tests vs. ~123 routines / 132 test classes / ~1023 tests now;
  no `coordinate_migration_chunks` row (its branches are attributed to the shim); says the benign claim is `P0002`, but
  production uses `P0C01` and treats chunk-SQL `P0002` as a failure
  (`RunMigrationChunksTest.chunkSqlNoDataFoundIsNotTreatedAsABenignClaim`).
- **Reproducible scenario**: `grep -c coordinate TEST_COVERAGE_MATRIX.md` → 0.
- **Why existing tests don't catch it**: nothing validates the matrix.
- **Suggested test**: regenerate the matrix (add the coordinator, fix P0C01, cross-reference DMLR-02/04/06/13–16 as
  known gaps); optionally a contract test that every routine file under `C/functions` and `C/procedures` appears in it.

### DMLR-26: Run path never checks that the template is one statement or that `<chunking_clause>` is in executable SQL

- **Also reported as**: follow-up to unconfirmed lead 1 (see [Investigated leads](#investigated-leads))
- **Severity**: Medium. A template mistake (for example a commented-out `WHERE`) silently turns every chunk into a
  whole-table statement. The trigger is a caller error, but the result is severe and unguarded, and the run path breaks
  AGENTS.md's rule to "reject input that cannot be safely parameterized (for example a fragment with multiple statements
  or a comment)".
- **Confidence**: High on the code (consolidator-traced). That PL/pgSQL `EXECUTE` runs every statement in a
  multi-statement string is stated by the project's own README (`C/functions/README.md`, `assert_single_statement`
  section).
- **Source locations**:
    - `C/functions/dml_utils_lib/assert_chunking_template.sql:28-53`: counts the tokens as raw substrings. The error
      HINT and the COMMENT say the tokens "must appear in executable SQL", but nothing checks it.
    - `C/functions/dml_utils_lib/prepare_chunk_sql_render.sql:56-57`, `render_prepared_chunk_sql.sql:155-156`,
      `render_block_chunk_sql.sql:75-78`: plain textual `replace()` of the tokens, with no regard for lexical context.
    - `C/functions/dml_utils_lib/process_migration_chunk.sql:30-31`:
      `EXECUTE i_sql_text; GET DIAGNOSTICS l_rows_affected = ROW_COUNT;`
    - `C/functions/dml_utils_lib/assert_single_statement.sql`: a full lexer (literals, quoted identifiers, dollar
      quotes, nested comments). Its only caller is `explain_query_plan.sql:39`, so `explain_*` rejects a multi-statement
      template that `run_migration_chunks` accepts.
    - Call sites of `assert_chunking_template`: `COORD:97`, `C/functions/dml_utils/set_migration_run_sql_text.sql:14`,
      `prepare_chunk_sql_render.sql:26`, `render_block_chunk_sql.sql:26`.
    - `C/functions/dml_utils_lib/build_function_chunk_template.sql:69-79`: `run_function_over_table` splices `i_filter`
      raw as `AND (<filter>\n)`. Comments are explicitly allowed, and unbalanced parentheses are not checked.
- **Description**:
    1. **Token outside executable SQL.** In `UPDATE <driving_table> SET done = true /* WHERE <chunking_clause> */`, the
       token count is 1, so validation passes. The renderer substitutes the predicate inside the comment. Each chunk
       then runs an unrestricted `UPDATE` of the whole driving table. A token inside a string literal behaves the same
       way.
    2. **Several statements.** `UPDATE <driving_table> SET x = 1 WHERE <chunking_clause>; UPDATE audit SET n = n + 1`
       runs its second statement once per chunk. `ROW_COUNT`, and so `rows_affected`, reports only the last statement,
       so the run's progress metrics are wrong too.
    3. **Filter breakout** (`run_function_over_table`). The filter `true) OR (true` renders
       `WHERE <chunking_clause> AND (true) OR (true\n)`. That evaluates to `(clause AND true) OR true`, so every chunk
       calls the function for every row in the table. A filter like `1=1); DELETE FROM x; SELECT (1` adds statements
       that run per chunk.

    - Per the project's threat model this is not privilege escalation: the caller could run the same SQL directly. It is
      a correctness guard that the tool advertises and has the machinery for (`assert_single_statement`), but does not
      apply on the path that executes the SQL.
- **Reproducible scenario**:
    1. Insert 100 rows into the bigint fixture, each with `n = 0`.
    2.
    `CALL dml_utils.run_migration_chunks(i_sql_text => 'UPDATE <driving_table> SET n = n + 1 /* WHERE <chunking_clause> */', i_driving_table_schema_name => 'dml_utils_fixtures', i_driving_table_name => '<bigint fixture>', i_label => 'tmpl', i_chunk_size => 10, i_threads => 1);`
    3. Expected: rejected with `22023` before any run row exists. Hypothesised actual: the run completes with 10 chunks,
       every row has `n = 10`, and `total_rows_affected = 1000`.
    4. Multi-statement variant: template `UPDATE <driving_table> SET n = n + 1 WHERE <chunking_clause>; SELECT 1`.
       Expected `22023`. Hypothesised actual: completes, and every boundary records `rows_affected = 1`, the `SELECT`'s
       row count.
    5. Filter variant: `CALL dml_utils.run_function_over_table(..., i_filter => 'true) OR (true', i_chunk_size => 10)`
       on the mixed fixture. The function runs 10 times per row.
- **Why existing tests don't catch it**:
    - `AssertSingleStatementTest` exercises the lexer only as a standalone function, and `ExplainQueryPlanTest` only
      through `explain_query_plan`.
    - The `RunMigrationChunksTest` template-rejection cases cover a missing or duplicated token and the reserved
      sentinels. No test puts a token in a comment or literal, or passes a multi-statement template, to the run path.
    - `RunFunctionOverTableTest.java:776-795` checks that a trailing `--` comment cannot swallow the closing
      parenthesis. It never tries to break out with an unbalanced parenthesis.
- **Suggested fix**:
    - Extend the lexer, or add a sibling routine, to return the tokens' positions in `code` state. Have
      `assert_chunking_template` require each token to occur exactly once in code state, and to call
      `assert_single_statement`.
    - Pin `standard_conforming_strings = on` on the routines that validate and execute, as `explain_query_plan` already
      does. PostgreSQL 19 removed the off setting, so this only matters for 16–18.
    - For `i_filter`, require balanced parentheses in code state, a single expression, and no statement terminator.
      Alternatively, validate the whole spliced template with the same code-state check.
- **Suggested regression test**: run-path rejections (`22023`, no run row) for: the token in a block comment, the token
  in a line comment, the token in a string literal, the token in a dollar-quoted body, a multi-statement template, and a
  filter with an unbalanced parenthesis. Add positive cases proving that a semicolon or token *inside* a literal still
  passes.

### DMLR-27: "Key columns must not change" contract is undocumented for
`primary_key` runs and not detected; re-keying templates process rows twice

- **Also reported as**: unconfirmed lead 4 (see [Investigated leads](#investigated-leads))
- **Severity**: Medium. A non-idempotent template silently processes rows twice. The trigger is a template that changes
  the key, as in re-keying or ID-remapping migrations, and the default strategy does not warn against it.
- **Confidence**: High on the mechanism (consolidator-traced). Ranges are key predicates evaluated against live data at
  chunk time, and completed boundaries are never revisited. High that the documentation gap exists.
- **Source locations**:
    - `README.md:506-511` and `C/functions/README.md:64-68`: the "chunk SQL must not modify the key columns" contract is
      stated only for `ordered_key`.
    - `C/functions/dml_utils_lib/build_chunk_range_boxes.sql`: the predicates are on live key values.
    - `C/functions/dml_utils_lib/next_migration_chunk.sql:71-76`: only pending boundaries are picked, in boundary order.
- **Description**: In a `primary_key` run, a template that raises a row's key moves the row into a later, still-pending
  range, where a later chunk processes it again. This can cascade until the row's key exceeds the terminal boundary. The
  same happens when other sessions update key values during a run. Partition-wise runs fail loudly instead: chunks
  target the leaf directly, so an `UPDATE` that changes the partition key raises `23514` (new row violates the partition
  constraint) rather than moving the row. That outcome is also undocumented.
- **Reproducible scenario**:
    1. Table `s.k (id bigint PRIMARY KEY, n int NOT NULL DEFAULT 0)` with ids `10, 20, ..., 1000` (100 rows).
    2.
    `CALL dml_utils.run_migration_chunks(i_sql_text => 'UPDATE <driving_table> SET id = id + 105, n = n + 1 WHERE <chunking_clause>', ..., i_driving_table_name => 'k', i_chunk_size => 10, i_threads => 1, i_label => 'rekey');`
        - The boundaries are 10, 110, ..., 910, with terminal 1000. The `+105` offset ends in 5, so it never collides
          with an existing id.
    3. Expected: every row has `n = 1`, or the documentation forbids this. Hypothesised actual: rows from the early
       chunks have `n` of 2 or more, because the moved keys fall into the next pending range, and
       `sum(rows_affected) > 100`.
    4. Partition-wise control: on a list-partitioned fixture with `PRIMARY KEY (status, id)`, a template
       `SET status = 'archived'` fails with `23514` on the first chunk.
- **Why existing tests don't catch it**: no test template modifies a key or partition-key column. A search for
  `SET id =` and similar patterns across `T/` finds none. The exactly-once accumulating templates (`ByteaKeyTest`,
  `FourColumnKeyTest`, `OrderedKeyIntegrationTest`) increment non-key columns only.
- **Suggested fix**:
    - Document the contract for every strategy, partition-wise included, and recommend an `INSERT ... SELECT` into a new
      table for re-keying.
    - Optionally add a cheap, best-effort guard: warn or fail when `sum(rows_affected)` for a completed run exceeds the
      row count estimated at calculation time.
- **Suggested regression test**:
    - The re-keying scenario, pinning whichever behaviour is chosen: a documented double count, or a rejection.
    - A partition-wise test asserting `23514` and a recorded error when the template changes the partition key.

---

## Low

### DMLR-08: Leaf calculation locks the run row for the whole leaf scan; pause/setters block

- **Also reported as**: CC-04 (also noted cross-cutting in TX-03)
- **Severity**: Low (intended and documented for cancel; undocumented for pause and setters; callers with `lock_timeout`
  get 55P03 and may think the control call failed) · **Confidence**: High
- **Source locations**: `C/functions/dml_utils_lib/claim_next_migration_leaf.sql:24-32` (`FOR UPDATE` on run row);
  `calculate_migration_leaf.sql:15-33`; `calculate_next_leaf_in_worker.sql:27` (untimed `pg_background_wait`);
  `C/functions/dml_utils/pause_migration_run.sql:22-29`, `resume_migration_run.sql:22-29`,
  `set_migration_run_threads.sql:27` (and other `set_*`), `archive_migration_run.sql:20-25`; `C/functions/README.md` ~
  575 (cancel documents it) vs ~520 (pause doesn't), ADR 0003.
- **Description**: the leaf worker holds the run row `FOR UPDATE` while scanning a possibly huge leaf; every control
  call waits, and the coordinator cannot poll meanwhile.
- **Reproducible scenario**: Session X `BEGIN; LOCK TABLE <leaf1> IN ACCESS EXCLUSIVE MODE;`; Session A partition-wise
  `CALL ... i_label => 'cc04'`; Session C, once `calculate_migration_leaf` is visible:
  `SET lock_timeout = '1s'; SELECT dml_utils.pause_migration_run('cc04');` → expected immediate `run_id`, actual 55P03
  (blocks without a timeout).
- **Why existing tests don't catch it**: `PauseMigrationRunTest.pauseWaitsForTheRunRowEvenWhenAlreadyPaused` uses a
  manually held lock; `PartitionWiseRunnerTest.cancellationDuringCalculationStopsBeforeProcessing` accepts the wait; no
  pause-during-leaf test with `lock_timeout`.
- **Suggested fix**: claim the leaf by locking the leaf row (`FOR NO KEY UPDATE`) and hold the run row only briefly (or
  rely on the advisory lock), re-checking `cancelled_at` before inserting boundaries; at minimum document the blocking.
  Consider together with DMLR-07.
- **Suggested regression test**: the scenario asserting pause returns within `lock_timeout` and calculation stops after
  the current leaf.

### DMLR-18: `claim_migration_boundary` uses `FOR UPDATE`; error-row FK check blocks behind claims

- **Also reported as**: CC-05
- **Severity**: Low (only reachable when a second worker holds the same boundary — via DMLR-02 orphans, DMLR-05 double
  coordinators, or retries) · **Confidence**: High (*spot-checked*: `claim_migration_boundary.sql:24`)
- **Source locations**: `C/functions/dml_utils_lib/claim_migration_boundary.sql:17-24`;
  `C/sql_changes/007-create-migration-tables.sql` ~545-551 (`migration_error` → `migration_boundary` FK);
  `C/functions/dml_utils_lib/record_migration_worker_failure.sql:26-38` (synchronous `pg_background_run`);
  `COORD:463-467`; `C/functions/dml_utils/cancel_migration_run.sql:46-51` (`SKIP LOCKED` also skips a `KEY SHARE`-locked
  boundary)
- **Description**: the FK check on `migration_error` insert needs `FOR KEY SHARE` on the boundary, which conflicts with
  the claim's `FOR UPDATE`. Coordinator A then sits in `pg_background_run` for B's whole chunk, unable to poll or
  settle. Neither the claim nor completion changes key columns, so `FOR NO KEY UPDATE` suffices.
- **Reproducible scenario**: 4 rows; template
  `UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause> AND (pg_sleep(5) IS NOT NULL AND 1/0 = 1)`,
  `chunk_size 2`, `threads 1`, `max_retries 0`, label `cc05`; start `CALL`s in A and B ~0.5 s apart → expected A raises
  22012 at ~5 s; actual ~10 s, A's recording worker blocked by B's chunk worker (`pg_blocking_pids`).
- **Why existing tests don't catch it**: `ClaimMigrationBoundaryTest` covers claim vs claim only; `MigrationErrorTest` /
  `RunMigrationChunksEdgeCasesTest` never insert an error row while another session holds the claim.
- **Suggested fix**: `FOR NO KEY UPDATE` in `claim_migration_boundary` (optionally in `mark_migration_run_cancelled`).
- **Suggested regression test**: hold a claim in one connection; insert a `migration_error` row for the same boundary in
  another with `lock_timeout = '500ms'` → succeeds.

### DMLR-19: Rollbacks of 009/012 restore narrower checks `NOT VALID` and never refuse wider data

- **Also reported as**: DI-04
- **Severity**: Low · **Confidence**: High on mechanism
- **Source locations**: `C/rollback/010-validate-ordered-key-shape-check-rollback.sql`, `011-…-rollback.sql`,
  `013-…-rollback.sql`, `014-…-rollback.sql` (all `SELECT 1`); `C/rollback/009-allow-bytea-key-kinds-rollback.sql`,
  `012-allow-four-column-keys-rollback.sql` (use `ddl_utils.add_check_constraint`, which adds `NOT VALID`);
  `C/rollback/008-add-bytea-key-kind-rollback.sql` (drops `bytea_values`, and with it every stored bytea boundary key —
  documented only in a SQL comment)
- **Description**: after rolling back below 009/012 the `migration_run_*_key_shape_check` constraints stay `NOT VALID`
  (the released baseline had them validated), runs with bytea/4-column descriptors survive, and the 008 rollback then
  silently discards bytea boundary data.
- **Reproducible scenario**: apply full changelog; create a 4-column PK run; roll back to the tag before 012 → expected
  refusal or validated check; actual succeeds, `convalidated = false`, run row remains.
- **Why existing tests don't catch it**: `ChangelogRoundTripContract` rolls back to empty; `BaselineUpgradeTest` /
  `FourColumnKeyUpgradeTest` go forward only.
- **Suggested fix**: 009/012 rollbacks fail clearly when non-archived runs use the wider shapes; 010/011/013/014
  rollbacks re-validate (`ensure_check_constraint`). Note: this edits rollback SQL of deployed changesets — confirm the
  policy in AGENTS.md ("do not modify an already-deployed changeset unless explicitly instructed") before acting.
- **Suggested regression test**: roll back to pre-012 with and without a 4-column run; assert refusal or a validated
  narrower check.

### DMLR-20: `leaf_terminal_boundary_id` tests `FOUND` after `EXECUTE ... INTO`

- **Also reported as**: DI-05
- **Severity**: Low (correct today by accident) · **Confidence**: High (*spot-checked*:
  `leaf_terminal_boundary_id.sql:86`; PL/pgSQL docs: `EXECUTE` does not change `FOUND`)
- **Source locations**: `C/functions/dml_utils_lib/leaf_terminal_boundary_id.sql:78-89`; masking `CASE` in
  `calculate_migration_leaf.sql`
- **Description**: for an empty leaf `FOUND` still reflects the earlier `SELECT ... INTO l_descriptor` (true), so the
  function returns `ROW(NULL,…)::migration_key` rather than SQL NULL. Current callers use composite `IS NULL` (true for
  all-NULL rows); a future caller using `IS NOT DISTINCT FROM NULL`, `coalesce` or a direct store would see a phantom
  high-water key.
- **Reproducible scenario**: manifest leaf with no rows;
  `SELECT dml_utils_lib.leaf_terminal_boundary_id(run, ordinal) IS NOT DISTINCT FROM NULL` → false (expected true).
- **Why existing tests don't catch it**: `PartitionBoundaryCalculationTest.emptyLeavesFinalizeWithZeroChunks` checks
  only the end result.
- **Suggested fix**: `GET DIAGNOSTICS l_rows = ROW_COUNT` after `EXECUTE` (or test the arrays) and return SQL NULL.
  `plpgsql_check` does not flag this; consider whether a linter rule is worthwhile.
- **Suggested regression test**: assert SQL NULL for an empty leaf.

### DMLR-21: Temporary driving tables pass validation, then fail inside the worker

- **Also reported as**: PG-05
- **Severity**: Low · **Confidence**: High on the missing check (*spot-checked*: no `relpersistence` reference in any
  routine); Medium on the exact worker error ("cannot access temporary tables of other sessions")
- **Source locations**: `C/functions/dml_utils_lib/assert_table_exists.sql:29`; `assert_plain_heap.sql:36`;
  `create_migration_run.sql:34`
- **Description**: run creation and every chunk run in other backends, so a temp driving table always fails, surfaced as
  a worker error instead of a precondition.
- **Reproducible scenario**: `CREATE TEMP TABLE tt (id bigint PRIMARY KEY);`
  `CALL dml_utils.run_migration_chunks(..., i_driving_table_schema_name => pg_my_temp_schema()::regnamespace::text, i_driving_table_name => 'tt', ...)` →
  expected up-front 0A000/42809; actual worker error.
- **Why existing tests don't catch it**: no test uses a temp table.
- **Suggested fix**: reject `relpersistence = 't'` in `assert_table_exists` and the leaf assertions.
- **Suggested regression test**: the scenario asserting the up-front SQLSTATE and no run row.

### DMLR-22: Completion trusts counters; a test fabricates inconsistent metadata

- **Also reported as**: TQ-08
- **Severity**: Low–Medium · **Confidence**: High
- **Source locations**: `C/functions/dml_utils_lib/complete_migration_run.sql`
  (`total_chunks_completed >= total_chunks`, no pending-boundary check); `COORD:651`;
  `T/RunMigrationChunksPauseTest.java:154` (`aPausedRunWithEveryChunkCompleteCompletesInsteadOfStayingPaused`);
  `T/RunMigrationChunksTest.java:486` (`resumesFromTheFirstUnclaimedBoundary` hand-edits counters)
- **Description**: the pause test sets `total_chunks_completed = total_chunks` with every boundary still pending and
  asserts completion, so the suite *enforces* "counters win over boundary state". Counter drift would complete a run
  with unexecuted chunks; under-counting makes a successful CALL leave the run incomplete. No end-to-end test asserts
  the counter/boundary invariant.
- **Reproducible scenario**: adding `AND NOT EXISTS (pending non-terminal boundary)` to `complete_migration_run`
  (arguably safer) fails the existing pause test; a counter double-increment would be caught only by
  `CompleteMigrationBoundaryTest`.
- **Why existing tests don't catch it**: fixture shortcuts update counters by hand instead of completing boundaries via
  `complete_migration_boundary`.
- **Suggested test**: rewrite the pause test to complete boundaries through `complete_migration_boundary` (as
  `RunMigrationChunksEdgeCasesTest.completeBoundary` does); add a shared `assertRunConsistent(runId)` (counters match
  boundaries, `total_rows_affected` = Σ `rows_affected`, successful CALL ⇒ `completed_at` set) called at the end of
  every end-to-end run test.

### DMLR-23: Weak / contradictory assertions in failure and pass-through tests

- **Also reported as**: TQ-09
- **Severity**: Low · **Confidence**: High
- **Source locations**: `T/RunMigrationChunksTest.java:913-941` (comment says deterministic, asserts
  `1 <= doneCount <= 3`); `T/RunMigrationChunksTest.java:1236` and `T/RunFunctionOverTableTest.java:574`
  (`…PassesThroughThePollTimeout`); `T/RunMigrationChunksEdgeCasesTest.java:89`
  (`failureRecordingFailureDoesNotReplaceTheChunkError`); `T/TransientRetryTest.java:340` (`> 0` cancelled)
- **Description**: with 4 one-row chunks and 4 threads the contract (`COORD:469-478`: in-flight siblings commit)
  requires rows 1, 2, 4 done, but a range is asserted; the poll-timeout tests only assert completion (a hard-coded `1`
  passes); the error-recording test's "0 error rows" is guaranteed by the injected trigger and the WARNING is never
  captured; `> 0 cancelled` is satisfied by `cancel_migration_run` alone.
- **Reproducible scenario**: add `stop_migration_workers(..., i_cancel => true, ...)` in the `'fail'` path before
  `RAISE` at `COORD:596` → with fast chunks some siblings are cancelled and `>= 1` still passes.
- **Why existing tests don't catch it**: range/existence assertions instead of exact expected state.
- **Suggested test**: slow siblings (`pg_sleep(0.5)` for ids ≠ 3) and assert exactly 3 done with boundaries 0, 1, 3
  completed; assert the poll timeout observably or drop the claim; capture SQL warnings; assert the specific in-flight
  boundary was cancelled by the coordinator.

### DMLR-24: Wall-clock tests with tight margins

- **Also reported as**: TQ-10
- **Severity**: Low (flakiness risk) · **Confidence**: Medium
- **Source locations**: `T/RunMigrationChunksCancellationTest.java:59` (0 completed boundaries with a 1 s chunk sleep;
  cancel must land within the 100 ms poll + ~50 ms `wait_any`); `T/RunMigrationChunksTest.java:1183`
  (`skipsSleepAfterTheFinalChunk`: whole run incl. creation worker < 1500 ms)
- **Description**: on a loaded runner (CI runs a 4-version matrix) scheduling and worker startup can consume most of the
  window.
- **Reproducible scenario**: run the container with `--cpus=0.25`; both assertions approach their margins.
- **Why existing tests don't catch it**: n/a (stability issue).
- **Suggested test**: make the chunk block on an advisory lock the test holds (released only after the CALL returns);
  measure from the final boundary's `completed_at` to the run's `completed_at` instead of total wall time.

### DMLR-25: README describes the PK predicate as a row comparison; code renders a box disjunction

- **Also reported as**: PG-06
- **Severity**: Low (docs) · **Confidence**: High
- **Source locations**: `README.md:151-153` (contradicts `README.md:142-145`);
  `C/functions/dml_utils_lib/build_chunk_range_boxes.sql`; `RenderChunkSqlTest.estimatesAMidTableChunkAccurately` (shows
  the row form mis-plans)
- **Description**: operators reading `explain_*` output will expect `(t.a, t.b) >= (...)` but see an OR of AND boxes
  (BitmapOr / index scan).
- **Reproducible scenario**: `dml_utils_lib.render_chunk_sql` on a 2-column key outputs
  `(t.a = ... AND t.b >= ...) OR (...)`.
- **Why existing tests don't catch it**: documentation is not tested.
- **Suggested fix**: replace lines 151-153 with a box-form example.
- **Suggested regression test**: none.

### DMLR-28: Key strategies accept traditional `INHERITS` parents, breaking the unique-key precondition

- **Also reported as**: unconfirmed lead 2 (see [Investigated leads](#investigated-leads))
- **Severity**: Low. Mostly a late, loud failure or a performance problem, and inheritance parents are rare in new
  schemas.
- **Confidence**: High on the code (consolidator-traced). Medium on the exact failure for each shape.
- **Source locations**:
    - `C/functions/dml_utils_lib/assert_table_exists.sql:29`: accepts `relkind IN ('r', 'p')` and never checks
      `relhassubclass`/`pg_inherits`.
    - `C/functions/dml_utils_lib/assert_plain_heap.sql:42-50`: `blocks` explicitly rejects an inheritance parent. The
      key strategies have no equivalent check.
    - `C/functions/dml_utils_lib/format_boundary_population_sql.sql`: scans `FROM %I.%I` without `ONLY`, so child rows
      are included. Its own comment says "the boundary key must be unique".
    - The rendered chunk SQL also uses the table name without `ONLY`, so each chunk scans and updates the children too.
- **Description**: A primary key or unique index on an inheritance parent does not cover its children, so the key the
  boundary logic assumes is unique can hold duplicates. There are three failure modes:
    1. Duplicate keys can make two consecutive chunk starts equal. That gives an empty range, which fails `22023` at
       processing time, after earlier chunks have committed.
    2. The terminal row picked by `ORDER BY … DESC LIMIT 1` is ambiguous when keys tie.
    3. Children without a matching index force a sequential scan of every child on every chunk, so the run reads the
       children in full N times.

    - None of this is documented. `blocks` users get a clear `42809`; key-strategy users get nothing.
- **Reproducible scenario**:
    1.
    `CREATE TABLE s.par (id bigint PRIMARY KEY, n int DEFAULT 0); CREATE TABLE s.ch () INHERITS (s.par); INSERT INTO s.par (id) SELECT generate_series(1, 10); INSERT INTO s.ch (id) SELECT generate_series(5, 14);`
    2.
    `CALL dml_utils.run_migration_chunks(i_sql_text => 'UPDATE <driving_table> SET n = n + 1 WHERE <chunking_clause>', ..., i_driving_table_name => 'par', i_chunk_size => 1, i_threads => 1, i_label => 'inh');`
    3. Expected: `42809` before any run row exists, matching `blocks`. Hypothesised actual: the run is created, and
       processing raises `22023` ("chunk start boundary must be less than the end boundary") at the first duplicated
       key, after earlier chunks have committed.
- **Why existing tests don't catch it**: `AssertPlainHeapTest` covers inheritance parents for `blocks` only. No fixture
  or test runs a `primary_key` or `ordered_key` run over an inheritance parent.
- **Suggested fix**: reject inheritance parents (`EXISTS (SELECT 1 FROM pg_inherits WHERE inhparent = oid)` for
  `relkind = 'r'`) for every strategy with `42809`, or document the precondition and render `ONLY` in both the scan and
  the chunk SQL.
- **Suggested regression test**: the scenario, asserting `42809` and no run row, for both `primary_key` and
  `ordered_key`.

### DMLR-29: Partition tree checked once per `CALL`; detach/drop/replace during processing not detected per chunk

- **Also reported as**: unconfirmed lead 3 (see [Investigated leads](#investigated-leads))
- **Severity**: Low. The operator contract ("detach/attach only while no partition-wise run is active") is documented.
  The gaps are that the wording overstates what is detected, and that automated partition maintenance makes the contract
  easy to break without noticing.
- **Confidence**: High (consolidator-traced).
- **Source locations**:
    - `C/functions/dml_utils_lib/prepare_partition_wise_execution.sql:92-95`: `assert_migration_tree_unchanged` runs
      once, before processing, in the coordinator's first transaction.
    - `COORD:185-201`: the `ACCESS SHARE` lock taken by that check is released at the coordinator's first `COMMIT`.
    - `C/functions/dml_utils_lib/assert_migration_leaf_unchanged.sql`: the per-leaf check is called only from
      `claim_next_migration_leaf.sql:69` and `append_terminal_boundary.sql:119`, which are calculation-time callers.
    - `C/functions/dml_utils_lib/next_migration_chunk.sql:60-90`: chunks target the leaf by its stored schema and name.
      There is no OID check per chunk.
    - Docs: `AGENTS.md` ("A changed leaf set, identity, bound, or per-leaf blocks filepath raises `55000` before
      calculation/processing continues"); `C/functions/README.md` "Changed tree".
- **Description**: After the first `COMMIT`, a partition can be changed while processing is under way, and the effect
  depends on the change:
    - **Detached leaf:** still processed by name as a standalone table.
    - **Dropped leaf:** fails `42P01` on its first chunk. The resume then fails `55000`, so the only way out is to
      archive the run and start again.
    - **Dropped and recreated under the same name:** processed against the stale key ranges.
    - **Blocks leaf rewritten** (`VACUUM FULL`, `CLUSTER`) after the check: rows are skipped or processed twice. This
      matches the documented single-relation limitation, but is not stated for leaves.
    - **Newly attached partition:** its rows are never processed, and the run completes. That is consistent with "rows
      inserted later are not covered", but it is not documented for partition-wise runs.
    - Scheduled partition maintenance (`pg_partman` run_maintenance, retention jobs) routinely creates, detaches or
      drops partitions. During a run that lasts hours this breaks the contract with no warning.
- **Reproducible scenario**:
    1. Use the range-partitioned fixture `test_partitioned` with three leaves. Template
       `UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause> AND pg_sleep(0.5) IS NOT NULL`, `chunk_size`
       1, `threads` 1, label `detach`.
    2. Once leaf 1's first chunk has completed, Session C runs
       `ALTER TABLE dml_utils_fixtures.test_partitioned DETACH PARTITION <leaf 3>;`.
    3. Expected, per the AGENTS.md wording: `55000` before any leaf-3 chunk runs. Hypothesised actual: leaf 3's chunks
       run against the detached table and the run completes.
    4. Drop variant: `DROP TABLE <leaf 3>` at step 2. Processing raises `42P01`; re-calling the label raises `55000`.
- **Why existing tests don't catch it**: the partition-wise guard tests in `PartitionWiseRunnerTest` and
  `PartitionBoundaryCalculationTest` (rename, bound change, replaced leaf, blocks filepath) all change the tree between
  calculation and processing, or between `CALL`s. None changes it while processing is in progress.
- **Suggested fix**:
    - Re-check the leaf's OID (and, for `blocks`, its filepath) in `next_migration_chunk` whenever processing moves to a
      new leaf, or before every chunk, which is a cheap catalog lookup. Raise `55000` on a mismatch.
    - Correct the AGENTS.md and README wording to "checked before calculation, at the start of processing, and when each
      leaf starts".
    - Name partition-maintenance tools in the docs as something to pause during a run.
- **Suggested regression test**: the detach-mid-processing scenario, asserting `55000` before any chunk of the detached
  leaf runs, with the earlier leaves' progress kept.

---

## Investigated leads

The first pass raised four cross-cutting notes without tracing them. A second
read-only pass on the same day traced each one:

1. **`standard_conforming_strings = off` vs template validation: not confirmed as stated; it uncovered DMLR-26
   instead.**
    - The run path does no lexical scanning that depends on the setting. `assert_chunking_template` counts tokens as raw
      substrings, substitution is a textual `replace()`, and `assert_single_statement`, the only lexer, is called only
      by `explain_query_plan`, which pins `standard_conforming_strings = on`.
    - Boundary literals are emitted independent of the setting (`build_chunk_boundary_literals.sql:197`; bytea goes
      through hex).
    - PostgreSQL 19 removed the `off` setting altogether (noted in `LeafPartitionsTest.java:324`).
    - So no validation and execution mismatch exists. The real gap is that the run path does not use the lexer at all
      (DMLR-26). The pinning the original note suggested is folded into DMLR-26's fix.
2. **Key strategies on a traditional `INHERITS` parent: confirmed, filed as DMLR-28.**
3. **Partition detach/attach during processing: confirmed, filed as DMLR-29.**
    - The tree is checked once per `CALL`, before processing starts. Nothing checks it per chunk or per leaf during
      processing.
    - The AGENTS.md wording overstates what is detected.
4. **Row movement and key updates during a run: partly confirmed, filed as DMLR-27.**
    - For `primary_key` (the default) and single-relation runs, a template that changes the key processes rows twice.
      The contract against this is documented only for `ordered_key`.
    - For partition-wise runs the feared silent row movement cannot happen. Chunks target the leaf directly, so a
      partition-key change fails loudly with `23514` instead. That outcome is undocumented and untested.
    - Concurrent writers in other sessions changing keys remain a general caller contract, shared by any key-range
      chunking tool, and need no separate issue beyond DMLR-27's documentation fix.

## Areas reviewed with no findings

- **Claim protocol / exactly-once**: `claim_migration_boundary` re-checks under the row lock (READ COMMITTED); claim,
  chunk SQL, completion and counters commit in one worker transaction; benign `P0C01` accepted only when the boundary is
  actually completed/cancelled; spoofed `P0C01`/`P0002` from chunk SQL treated as failures.
- **Coordinator state machine**: COMMIT outside the EXCEPTION block; in-flight arrays survive subtransaction rollback;
  handles kept until reap/detach; failure > pause > completion precedence; transient retry slicing polls cancel/pause
  every 100 ms.
- **Run creation**: atomic population in one worker transaction; creation-wait cancel handled; 23505 adoption accepts
  only a visible winner; partial unique index on label.
- **Lock ordering** between workers, `mark_migration_run_cancelled`, `cancel_migration_run`, pause/resume and
  `complete_migration_run`: no lock-order deadlock found; coordinator holds no metadata row lock while waiting on
  workers.
- **Calculation advisory lock**: 64-bit namespaced, xact-scoped (cannot leak), re-entrant across the two calculate
  calls.
- **Box predicate tiling** (`build_chunk_range_boxes`) for 1–4 columns: gap-free, non-overlapping, inclusive on final
  chunk and leaf last chunks; reversed/empty ranges rejected.
- **Single-relation boundary SQL**: starts + terminal in one statement; empty table → 0 chunks; single row valid.
- **Key kinds, collation and literal rendering** (except DMLR-01/09): exact-type mapping; domains/varchar/citext
  rejected; ordered-key opclass/collation/partial/expression/DESC checks; bytea via hex (independent of `bytea_output`/
  `standard_conforming_strings`); `%L` quoting.
- **`migration_key_is_canonical`** matches the pack expression for 1–4 columns.
- **Partition manifest**: deterministic ordering, pinned-GUC bound text, OID/relkind/filepath checks; empty leaves
  recorded; detached leaf detected via NULL bound.
- **Upgrade ordering**: 008 before re-applied 006 with HALT precondition; constraints swapped `NOT VALID` via ddl_utils
  helpers and validated in `runInTransaction="false"` changesets; no raw `ALTER TABLE` on `dml_utils_data`.
- **Blocks range math**: `ceil(block_count / chunk_size)` starts, half-open ctid ranges, terminal capped at 2^32 − 1;
  relfilenode/filepath guards (relfilenode preserved by `pg_upgrade` on 15+).
- **Version floor vs features**: `CREATE OR REPLACE TRIGGER`, TID Range Scan, `pg_partition_tree`, MERGE/`ROW_COUNT`,
  `MATERIALIZED` CTEs all fit the 16+ floor; CI runs `verify` on 16/17/18/19.
- **READ COMMITTED gate** and entry-point COMMIT ordering; no procedure-level `SET` clauses blocking COMMIT.
- **Test suite strengths**: claim/complete primitives incl. real two-session races; exact-SQL render tests; exactly-once
  accumulating templates for ordered-key, four-column, bytea and upgrade resume; pause/cancel of the run row with strict
  throttle deadlines; partition-wise guards and resume; `RunMigrationChunksBloatTest` xmin sampling;
  `BaselineUpgradeTest` exactly-once resume; fail-closed linter whitelist (empty).
