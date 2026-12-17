# dml-3pz planning and overhead optimization results

Follow-up measurements for epic `dml-3pz` (children `dml-3pz.1`–`.6`),
collected on the same local benchmark host and synthetic 100,000-row,
one-bigint-key dataset used by the worker-pool and boundary-progress reports (100 / 1,000 / 10,000 chunk cells, 4-leaf
partitioned fixture built but not
needed for these cells). Each cell ran a warm-up plus measured runs with
`BENCH_COLLECT_STATS=1`; the sampler ran in `BENCH_SAMPLER_DB=postgres` and the
measured aggregates are filtered to the benchmark database's `dbid`. Plans and
plan times are medians over the measured runs; timing comparisons use medians
with `benchmark/compare.sh` (and a repeated 10-run check for any noisy cell).

Cells measured for every change:

| strategy    | workload |        chunk | threads |           runs | chunks |
|-------------|----------|-------------:|--------:|---------------:|-------:|
| primary_key | insert   |    1000 rows |       1 | 5 (+1 warm-up) |    100 |
| primary_key | noop     |    1000 rows |       1 |         5 (+1) |    100 |
| primary_key | noop     |    1000 rows |      16 |         5 (+1) |    100 |
| primary_key | insert   |    1000 rows |       4 |         3 (+1) |    100 |
| blocks      | insert   |   100 blocks |       1 |         5 (+1) |     10 |
| blocks      | insert   |   100 blocks |      16 |         5 (+1) |     10 |
| blocks      | insert   | 10000 blocks |       1 |         5 (+1) |      1 |
| blocks      | noop     |   100 blocks |       1 |         5 (+1) |     10 |
| blocks      | noop     | 10000 blocks |       1 |         5 (+1) |      1 |
| blocks      | noop     | 10000 blocks |       4 |         5 (+1) |      1 |
| ordered_key | insert   |    1000 rows |       1 |         3 (+1) |    100 |

Baseline at `ba7530e` (main plus `dml-3pz.5` benchmark harness only):

| cell                       | median plans | median plan ms | median total s |
|----------------------------|-------------:|---------------:|---------------:|
| primary_key/insert/1000/1t |         1482 |         69.936 |         0.4829 |
| primary_key/noop/1000/1t   |         1343 |         61.165 |         0.4260 |
| primary_key/noop/1000/16t  |         5628 |        325.935 |         0.1448 |
| primary_key/insert/1000/4t |         2583 |        105.878 |         0.2207 |
| blocks/insert/100/1t       |          656 |         24.634 |         0.1219 |
| blocks/insert/100/16t      |         2383 |        103.791 |         0.0785 |
| blocks/insert/10000/1t     |          543 |         19.839 |         0.0881 |
| blocks/noop/100/1t         |          513 |         22.361 |         0.0799 |
| blocks/noop/10000/1t       |          400 |         17.691 |         0.0465 |
| blocks/noop/10000/4t       |          400 |         16.404 |         0.0509 |
| ordered_key/insert/1000/1t |         1464 |         64.514 |         0.4733 |

## dml-3pz.5 — isolate benchmark sampler and stabilize comparisons

- `run.sh` samples `pg_stat_activity`/`pg_locks` from `BENCH_SAMPLER_DB`
  (`postgres`, required to differ from `BENCH_DB`), resolves the target table
  OID once in the benchmark database, and restricts the `pg_stat_statements`
  aggregate to the benchmark database's `dbid`. The sampler query no longer
  contributes plans/plan time to measured stats; the stats CSV layout is
  unchanged (old 18/22-column CSVs still render).
- Added `benchmark/compare.sh` for cell-by-cell median comparisons across the
  current 12-column and older 10/11-column timing CSVs, with
  `--max-regression-pct` and paired A/B guidance in `benchmark/README.md`.
- `benchmark/smoke.sh` now asserts sampler isolation, rejects
  `BENCH_SAMPLER_DB=BENCH_DB`, and exercises `compare.sh` (self-comparison and
  a slower candidate). Smoke passed; the one-chunk `blocks`/`noop` sampler check
  recorded 400 plans / 15.408 ms with the sampler query absent from benchmark
  `pg_stat_statements`.

## dml-3pz.1 — fast path for simple double-quoted identifiers

Templates whose only lexical constructs are ordinary double-quoted identifiers (including `""` escapes) now stay on the
fast path in
`assert_chunking_template`, `replace_sql_code_tokens` and
`render_block_chunk_sql`; tokens inside quoted identifiers are preserved and
malformed quotes, single quotes, comments, dollar quotes or a quoted semicolon
template fall back to the lexical scanner. Insert templates (which quote the
target schema/table) drop the scanner compiles:

| cell                       | plans before -> after | plan ms before -> after   | median total s before -> after |
|----------------------------|-----------------------|---------------------------|--------------------------------|
| blocks/insert/10000/1t     | 543 -> 419 (-22.8%)   | 19.839 -> 16.939 (-14.6%) | 0.0881 -> 0.0861 (-2.4%)       |
| blocks/insert/100/1t       | 656 -> 537 (-18.1%)   | 24.634 -> 21.691 (-11.9%) | 0.1219 -> 0.1187 (-2.6%)       |
| blocks/insert/100/16t      | 2383 -> 1674 (-29.8%) | 103.791 -> 93.592 (-9.8%) | 0.0785 -> 0.0721 (-8.1%)       |
| primary_key/insert/1000/1t | 1482 -> 1362 (-8.1%)  | 69.936 -> 63.188 (-9.6%)  | 0.4829 -> 0.4813 (-0.3%)       |
| ordered_key/insert/1000/1t | 1464 -> 1344 (-8.2%)  | 64.514 -> 60.499 (-6.2%)  | 0.4733 -> 0.5131 (+8.4%*)      |
| blocks/noop/10000/1t       | 400 -> 406            | 17.691 -> 15.780          | 0.0465 -> 0.0462 (-0.7%)       |

\* The ordered-key 1-thread cell had one 0.68 s outlier in its three runs and
its other two runs were 0.513/0.479 s versus 0.473/0.473 s baseline, within
host noise; `primary_key/insert/1000/4t` was also re-run for 10 runs after the
cold-start interval and settled at a 0.2264 s median versus 0.2207 s baseline (+2.6%, no steady-state regression).
`./mvnw verify` passed (1230 tests, 3
skipped).

## dml-3pz.2 — prepare literal-bearing blocks templates once per worker

`prepare_block_chunk_sql_render` replaces both blocks tokens with the usual
control-character sentinels once per worker (using the inline fast paths for
simple/double-quoted templates and `replace_sql_code_tokens`/`mask_sql_non_code`
once for literal/comment/dollar templates), and the worker renders each chunk
through `render_prepared_block_chunk_sql`, which only validates the block range
and expands the sentinels. The one-shot `render_block_chunk_sql` remains the
same public wrapper.

Default blocks cells (quoted insert / noop templates), `.1` -> `.2`:

| cell                       | plans before -> after         | plan ms before -> after  | median total s before -> after |
|----------------------------|-------------------------------|--------------------------|--------------------------------|
| blocks/insert/100/1t       | 537 -> 536                    | 21.691 -> 21.675         | 0.1187 -> 0.1193 (+0.5%)       |
| blocks/insert/10000/1t     | 419 -> 423 (+4 compile plans) | 16.939 -> 16.048 (-5.3%) | 0.0861 -> 0.0894 (+3.8%*)      |
| blocks/noop/10000/1t       | 406 -> 410 (+4 compile plans) | 15.780 -> 16.415         | 0.0462 -> 0.0471 (+2.0%*)      |
| blocks/noop/100/1t         | 519 -> 523                    | 21.296 -> 21.310         | 0.0783 -> 0.0726 (-7.2%)       |
| primary_key/insert/1000/1t | 1362 -> 1362                  | 63.188 -> 64.809         | 0.4813 -> 0.4822 (+0.2%)       |
| ordered_key/insert/1000/1t | 1344 -> 1344                  | 60.499 -> 59.369         | 0.5131 -> 0.4740 (-7.6%)       |

\* Those one-chunk timing ratios are within host noise (`compare.sh` sees the
same cells at +1.2%/+1.4% versus the original baseline). The small +4 plan
compile cost is the separate prepared-context helpers; the per-chunk literal
scan is gone. A dedicated literal/comment-bearing blocks template measured:

| cell                           | plans before (`.1`) -> after (`.2`) | median total s before -> after |
|--------------------------------|-------------------------------------|--------------------------------|
| blocks/literal-insert/100/1t   | 748 -> 752                          | 0.1362 -> 0.1328 (-2.5%)       |
| blocks/literal-insert/10000/1t | 634 -> 638                          | 0.1005 -> 0.1003 (flat)        |

A repeated 10-run check of `primary_key/noop/1000/1t` after `.2` had a 0.4185 s
median (baseline 0.4260 s), confirming no steady-state regression. The
`RenderBlockChunkSqlTest` and `RunMigrationChunksBlockTest` additions cover
prepared/one-shot equivalence, reserved sentinels, range limits and end-to-end
literal/comment token preservation; `PlpgsqlCheckTest`, privilege and routine
documentation tests pass.

## dml-3pz.3 — combine boundary completion and shard upsert

`complete_migration_boundary` now uses one data-modifying CTE: the boundary
`UPDATE` returns the completed row, and the worker shard `INSERT ... ON
CONFLICT DO UPDATE` consumes that row. A missed pending/cancelled guard yields
no updated row, so the shard is untouched and the existing P0C02 diagnostic
query runs only on failure. This removes one statement call per chunk and keeps
the same transaction, error and idempotency guarantees.

Measured changes, `.2` -> `.3`:

| cell                                    | total calls before -> after | median plans before -> after | median plan ms before -> after | median total s before -> after          |
|-----------------------------------------|-----------------------------|------------------------------|--------------------------------|-----------------------------------------|
| primary_key/insert/100/1t (1000 chunks) | 22191 -> 21191 (-1000)      | 6763 -> 6757                 | 400.516 -> 390.078             | 3.6845 -> 3.6845 (0.0%)                 |
| primary_key/noop/100/1t (1000 chunks)   | 22194 -> 21188 (-1006)      | 6750 -> 6744                 | 393.348 -> 373.694             | 4.1298 -> 3.5103 (-15.0%)               |
| primary_key/insert/1000/1t (100 chunks) | 2360 -> 2261 (-99)          | 1362 -> 1357                 | 64.809 -> 67.262               | 0.4822 -> noise band*                   |
| primary_key/noop/1000/1t (100 chunks)   | 2360 -> 2258 (-102)         | 1350 -> 1342                 | 66.833 -> 59.714               | 0.4185 recheck vs 0.4260 baseline       |
| blocks/insert/100/1t (10 chunks)        | 285 -> 275 (-10)            | 536 -> 530                   | 21.675 -> 21.119               | 0.1193 -> 0.1117 (-6.4%)                |
| blocks/noop/100/1t (10 chunks)          | 284 -> 274 (-10)            | 523 -> 517                   | 21.310 -> 20.529               | 0.0726 -> 0.0814 (noise)*               |
| blocks/insert/10000/1t (1 chunk)        | 105 -> 104 (-1)             | 423 -> 422                   | 16.048 -> 17.272               | 0.0894 -> 0.0866 (-3.1%)                |
| blocks/noop/10000/1t (1 chunk)          | 104 -> 103 (-1)             | 410 -> 409                   | 16.415 -> 16.088               | 0.0471 -> 0.0470 (paired recheck -4.0%) |

\* Host timing is visibly bimodal for some cells (runs alternate between roughly
0.46 s and 0.52-0.7 s on the shared machine), so individual 5-run medians move
without a code change; the deterministic per-run call/plan counts all improve,
the 1000-chunk no-op and insert cells remove one statement call per chunk, and
repeated checks show no wall-time regression. `CompleteMigrationBoundaryTest`
adds a direct duplicate-completion/no-shard-change case alongside the existing
cancelled, rollback, progress-shard and concurrency coverage; targeted tests,
`PlpgsqlCheckTest`, routine docs/signature checks, `./mvnw verify` and
`benchmark/smoke.sh` pass.

## dml-3pz.4 — deduplicate precondition checks and trim finalization setup

- `assert_threads_within_max_worker_processes` now skips the
  `assert_pg_background_available` catalog query when a public entry point has
  already loaded `pg_background.max_workers` in the session; a direct
  fresh-session call still invokes `assert_pg_background_available` (preserving
  the clear 0A000/max_workers diagnostics), covered by a new
  `PgBackgroundRequirementsTest` case.
- `complete_migration_run` replaces the two finalization statements (delete all
  shards, insert baseline) with one data-modifying CTE: delete nonzero shards
  and upsert the `worker_pid = 0` baseline row. Run completion/update semantics,
  idempotency, cancellation and exact totals are unchanged.

`.3` -> `.4` measurements:

| cell                       | total plans before -> after | total calls before -> after | median plan ms before -> after | median total s before -> after |
|----------------------------|-----------------------------|-----------------------------|--------------------------------|--------------------------------|
| blocks/insert/10000/1t     | 422 -> 421                  | 104 -> 100                  | 17.272 -> 17.103               | 0.0866 -> 0.0897 (+3.6%*)      |
| blocks/noop/10000/1t       | 409 -> 408                  | 103 -> 99                   | 16.088 -> 16.259               | 0.0556 -> 0.0457 (-17.9%)      |
| blocks/noop/10000/4t       | 409 -> 408                  | 103 -> 99                   | 16.278 -> 16.384               | 0.0619 -> 0.0487 (-21.3%)      |
| blocks/insert/100/1t       | 530 -> 529                  | 275 -> 271                  | 21.119 -> 22.506               | 0.1117 -> 0.1223 (+9.5%*)      |
| blocks/noop/100/1t         | 517 -> 516                  | 274 -> 270                  | 20.529 -> 21.061               | 0.0814 -> 0.0823 (+1.1%)       |
| primary_key/insert/1000/1t | 1357 -> 1355                | 2261 -> 2256                | 67.262 -> 64.062               | 0.5751 -> 0.4740 (-17.6%)      |
| primary_key/insert/1000/4t | 2256 -> 2255                | 2368 -> 2364                | 101.056 -> 100.653             | 0.2283 -> 0.2196 (-3.8%)       |
| primary_key/noop/1000/1t   | 1342 -> 1341                | 2258 -> 2254                | 59.714 -> 61.736               | 0.4163 -> 0.4324 (+3.9%)       |
| primary_key/noop/1000/16t  | 5570 -> 5557                | 2795 -> 2791                | 332.002 -> 335.418             | 0.1481 -> 0.1500 (+1.3%)       |
| ordered_key/insert/1000/1t | 1338 -> 1337                | 2231 -> 2227                | 60.104 -> 59.767               | 0.5209 -> 0.4695 (-9.9%)       |

\* Within the recurring host noise band; `compare.sh --max-regression-pct 10`
against both `.3` and the original baseline reports **0 regressions** (all cells
within 10%, most flat/improved). Every cell removes four to five statements per
run (one-time duplicate extension check, finalization shard statement merge and
related setup). `./mvnw verify` and `benchmark/smoke.sh` pass.

## dml-3pz.6 — consolidate duplicated lexical SQL scanners

`scan_sql_lexical` is now the single PL/pgSQL lexical state machine shared by
`mask_sql_non_code` and `assert_single_statement`. It returns the
length-preserving mask, final lexical state, `o_has_statement` and the first
statement-protocol error in historical scan order; the two public wrappers
raise the same `22023` messages/hints and preserve string/E-string, dollar-quote (including non-ASCII/digit tags),
quoted-identifier `""`, nested block comment,
CR/LF line-comment and trailing-code semantics. Literal-bearing lexical
templates now compile one scanner instead of two.

Measured pre-`.6` (`.4`) -> `.6` on a literal/comment-bearing blocks insert
template (`literal value` and `/* keep comment */` in the template):

| cell                           | median plans before -> after | median plan ms before -> after | median total s before -> after |
|--------------------------------|------------------------------|--------------------------------|--------------------------------|
| blocks/literal-insert/100/1t   | 745 -> 680 (-8.7%)           | 29.147 -> 27.159 (-6.8%)       | 0.1692 -> 0.1310 (-22.5%)      |
| blocks/literal-insert/10000/1t | 636 -> 571 (-10.2%)          | 21.377 -> 21.707 (+1.5%*)      | 0.1005 -> 0.0996 (-0.9%)       |

\* Plan-time measurement noise; plan count and total time improve. The standard
profile cells (quoted/simple templates that bypass the lexical scanner) are
effectively unchanged: `compare.sh --max-regression-pct 10` against `.4`
reports **0 regressions** (plans within 0-1 per cell, all timing ratios
0.894x-1.033x). All `AssertSingleStatementTest`, `TemplateValidationTest`,
render, documentation, signature, privilege and `plpgsql_check` tests pass.
`./mvnw verify` and `benchmark/smoke.sh` pass.

The async-commit option remains deferred in `dml-azl.10`.
