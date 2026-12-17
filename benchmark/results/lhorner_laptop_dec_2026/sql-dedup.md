# PostgreSQL routine deduplication results

Measurements for the routine deduplication on `refactor/dml-utils-sql-dedup`
against `main` at `dfef286`, on the same local benchmark host and the standard
100,000-row, one-bigint-key dataset (4 partition leaves). The worker hot path
was deliberately left monolithic; no new PL/pgSQL helper calls were added to
the per-chunk loop, claim/completion routines, key packing, chunk rendering or
the lexical scanner.

## Scope

1. **Blocks renderer.** `dml_utils_lib.render_block_chunk_sql` now delegates to
   the worker's prepared pair (`prepare_block_chunk_sql_render` and
   `render_prepared_block_chunk_sql`) instead of repeating the template fast
   paths, lexical fallback, clause formatting and sentinel expansion. Its two
   range guards remain in the wrapper ahead of preparation to preserve the
   original range-first diagnostic precedence. The worker keeps calling the
   prepared pair directly, so its per-chunk path is unchanged.
2. **Explain target resolution.** `explain_migration_chunk` and
   `explain_migration_chunks` now share
   `dml_utils_lib.resolve_explain_chunk_target` for schema/table/index
   validation, partition-leaf selection and key column/kind resolution. The
   helper takes the explicit-chunk flag that rejects blocks (`0A000`) before
   the strategy/index check; for the chunks wrapper it validates blocks with
   `assert_plain_heap` after leaf resolution, preserving both callers' order
   and diagnostics.
3. **Background worker cleanup.** `coordinate_migration_chunks` merged its
   duplicate `WHEN query_canceled` / `WHEN OTHERS` handlers into one handler.
   The repeated best-effort cancel/detach blocks in `create_migration_run` and
   `calculate_next_leaf_in_worker` share `cleanup_background_worker`, and the
   repeated autonomous cancellation attempt shares
   `mark_migration_run_cancelled_in_worker`. These routines only run on error,
   cancellation or drain paths, never on the normal per-chunk path.

The optional monitoring/finalization fallback-SQL consolidation was not applied,
so monitoring and finalization calls keep their existing statement shapes.

## Item 1 — one-shot blocks renderer

`pg_stat_statements` (restricted to the benchmark database, after reset) for
`render_block_chunk_sql` with the simple token template:

| scenario                                     | internal plans before -> after | top-level calls before -> after | wall per call before -> after |
|----------------------------------------------|-------------------------------:|--------------------------------:|------------------------------:|
| render_block_simple cold                     |                       15 -> 22 |                          1 -> 1 |               4.39 -> 5.98 us |
| render_block_simple (10 calls, same backend) |                       15 -> 22 |                          1 -> 1 |                             — |

The 7 additional compile plans are the wrapper's one-time internal statement
plans across the two shared helpers. The one-shot wrapper adds about 1.6 us per
call (`psql \timing` median of 500 calls, five alternating baseline/candidate
repetitions: 2.195 ms -> 2.992 ms). This is the cold one-shot API used by
explain wrappers and ad-hoc callers; the worker's per-chunk prepared path was
not touched and the benchmark cells below show no time or plan change.

## Item 2 — explain target resolver

Paired baseline/candidate `pg_stat_statements` medians (five alternating
repetitions per scenario) and wall-clock medians from ten calls per `\timing`
statement (five alternating repetitions):

| scenario                                    | plans before -> after | calls before -> after | wall (10 calls) before -> after | delta |
|---------------------------------------------|----------------------:|----------------------:|--------------------------------:|------:|
| chunks primary key (cold)                   |            312 -> 314 |              64 -> 65 |            5.994 ms -> 6.100 ms | +1.8% |
| chunks ordered key (cold)                   |            363 -> 365 |              62 -> 63 |            5.455 ms -> 5.268 ms | -3.4% |
| chunks partition-wise (cold)                |            333 -> 335 |              74 -> 75 |            7.573 ms -> 7.778 ms | +2.7% |
| explicit chunk primary key (cold)           |            225 -> 227 |              38 -> 39 |            3.888 ms -> 3.968 ms | +2.1% |
| chunks primary key (10 calls, same backend) |            312 -> 314 |              64 -> 65 |                               — |     — |

Each call adds one PL/pgSQL helper invocation and two internal plans; the
per-call overhead is about 11-12 us on top of a 0.39-0.76 ms explain call. The
sum of `pg_stat_statements.total_exec_time` is not used for the timing column
because nested statement accounting double-counts the helper's inner queries.
The 37 existing `ExplainMigrationChunksTest` cases and the new direct
`ResolveExplainChunkTargetTest` cases pass, including block rejection,
partition-leaf selection, ordered-key resolution and missing-table diagnostics.

## Item 3 — background cleanup and worker benchmark

The worker benchmark sweep compares `refactor-base` (`dfef286`) with the final
branch. Median plans and total calls are unchanged for the hot cells (the
`primary_key/noop/1000/16t` plan median moved only within host measurement
noise; its call count is identical):

| cell                       | plans before -> after | calls before -> after | plan ms before -> after |
|----------------------------|----------------------:|----------------------:|------------------------:|
| blocks/insert/100/1t       |            529 -> 529 |            271 -> 271 |        21.339 -> 19.735 |
| blocks/noop/100/1t         |            516 -> 516 |            270 -> 270 |        21.622 -> 20.552 |
| blocks/insert/100/16t      |          1703 -> 1703 |            424 -> 424 |        95.127 -> 64.858 |
| blocks/insert/10000/1t     |            421 -> 421 |            100 -> 100 |        17.206 -> 15.607 |
| blocks/noop/10000/1t       |            408 -> 408 |              99 -> 99 |        16.422 -> 15.543 |
| blocks/noop/10000/4t       |            408 -> 408 |              99 -> 99 |        16.176 -> 15.090 |
| ordered_key/insert/1000/1t |          1337 -> 1337 |          2227 -> 2227 |        61.988 -> 60.368 |
| primary_key/insert/1000/1t |          1355 -> 1355 |          2256 -> 2256 |        64.713 -> 61.337 |
| primary_key/noop/1000/1t   |          1341 -> 1341 |          2254 -> 2254 |        61.330 -> 58.678 |
| primary_key/insert/1000/4t |          2255 -> 2255 |          2364 -> 2364 |       105.281 -> 91.489 |
| primary_key/noop/1000/16t  |          5602 -> 5564 |          2791 -> 2791 |      342.741 -> 279.499 |

The host is bimodal at high thread counts, so the first 5-run comparison showed
apparent swings in two cells. A paired same-container recheck (alternating
baseline/candidate function definitions, three repetitions of ten measured runs)
settled them:

| cell                       | baseline median (s) | candidate median (s) | delta |
|----------------------------|--------------------:|---------------------:|------:|
| blocks/insert/100/16t      |            0.076659 |             0.076549 | -0.1% |
| primary_key/insert/1000/4t |            0.225577 |             0.226050 | +0.2% |

A ten-run recheck of `blocks/noop/10000/1t` gave 0.048347 s versus the
five-run baseline median 0.048873 s (-1.1%). `benchmark/smoke.sh` passed.

## Verification

- `./mvnw verify`: **1245 tests**, 0 failures/errors, 3 skipped (PostgreSQL 18+
  probe cases); SQLFluff and the Liquibase linter are green.
- `PlpgsqlCheckTest`, `RoutineDocumentationTest`, `RoutineSignatureTest`,
  `PrivilegeTest`, `RollbackSignatureTest`, `ResolveExplainChunkTargetTest` and
  the existing render/explain/cancellation suites pass.
- `benchmark/smoke.sh` passes.
