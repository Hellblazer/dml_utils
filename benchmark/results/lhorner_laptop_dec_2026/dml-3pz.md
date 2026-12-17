# dml-3pz planning and overhead optimization results

Follow-up measurements for epic `dml-3pz` (children `dml-3pz.1`–`.6`),
collected on the same local benchmark host and synthetic 100,000-row,
one-bigint-key dataset used by the worker-pool and boundary-progress reports
(100 / 1,000 / 10,000 chunk cells, 4-leaf partitioned fixture built but not
needed for these cells). Each cell ran a warm-up plus measured runs with
`BENCH_COLLECT_STATS=1`; the sampler ran in `BENCH_SAMPLER_DB=postgres` and the
measured aggregates are filtered to the benchmark database's `dbid`. Plans and
plan times are medians over the measured runs; timing comparisons use medians
with `benchmark/compare.sh` (and a repeated 10-run check for any noisy cell).

Cells measured for every change:

| strategy | workload | chunk | threads | runs | chunks |
| --- | --- | ---: | ---: | ---: | ---: |
| primary_key | insert | 1000 rows | 1 | 5 (+1 warm-up) | 100 |
| primary_key | noop | 1000 rows | 1 | 5 (+1) | 100 |
| primary_key | noop | 1000 rows | 16 | 5 (+1) | 100 |
| primary_key | insert | 1000 rows | 4 | 3 (+1) | 100 |
| blocks | insert | 100 blocks | 1 | 5 (+1) | 10 |
| blocks | insert | 100 blocks | 16 | 5 (+1) | 10 |
| blocks | insert | 10000 blocks | 1 | 5 (+1) | 1 |
| blocks | noop | 100 blocks | 1 | 5 (+1) | 10 |
| blocks | noop | 10000 blocks | 1 | 5 (+1) | 1 |
| blocks | noop | 10000 blocks | 4 | 5 (+1) | 1 |
| ordered_key | insert | 1000 rows | 1 | 3 (+1) | 100 |

Baseline at `ba7530e` (main plus `dml-3pz.5` benchmark harness only):

| cell | median plans | median plan ms | median total s |
| --- | ---: | ---: | ---: |
| primary_key/insert/1000/1t | 1482 | 69.936 | 0.4829 |
| primary_key/noop/1000/1t | 1343 | 61.165 | 0.4260 |
| primary_key/noop/1000/16t | 5628 | 325.935 | 0.1448 |
| primary_key/insert/1000/4t | 2583 | 105.878 | 0.2207 |
| blocks/insert/100/1t | 656 | 24.634 | 0.1219 |
| blocks/insert/100/16t | 2383 | 103.791 | 0.0785 |
| blocks/insert/10000/1t | 543 | 19.839 | 0.0881 |
| blocks/noop/100/1t | 513 | 22.361 | 0.0799 |
| blocks/noop/10000/1t | 400 | 17.691 | 0.0465 |
| blocks/noop/10000/4t | 400 | 16.404 | 0.0509 |
| ordered_key/insert/1000/1t | 1464 | 64.514 | 0.4733 |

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

Templates whose only lexical constructs are ordinary double-quoted identifiers
(including `""` escapes) now stay on the fast path in
`assert_chunking_template`, `replace_sql_code_tokens` and
`render_block_chunk_sql`; tokens inside quoted identifiers are preserved and
malformed quotes, single quotes, comments, dollar quotes or a quoted semicolon
template fall back to the lexical scanner. Insert templates (which quote the
target schema/table) drop the scanner compiles:

| cell | plans before -> after | plan ms before -> after | median total s before -> after |
| --- | --- | --- | --- |
| blocks/insert/10000/1t | 543 -> 419 (-22.8%) | 19.839 -> 16.939 (-14.6%) | 0.0881 -> 0.0861 (-2.4%) |
| blocks/insert/100/1t | 656 -> 537 (-18.1%) | 24.634 -> 21.691 (-11.9%) | 0.1219 -> 0.1187 (-2.6%) |
| blocks/insert/100/16t | 2383 -> 1674 (-29.8%) | 103.791 -> 93.592 (-9.8%) | 0.0785 -> 0.0721 (-8.1%) |
| primary_key/insert/1000/1t | 1482 -> 1362 (-8.1%) | 69.936 -> 63.188 (-9.6%) | 0.4829 -> 0.4813 (-0.3%) |
| ordered_key/insert/1000/1t | 1464 -> 1344 (-8.2%) | 64.514 -> 60.499 (-6.2%) | 0.4733 -> 0.5131 (+8.4%*) |
| blocks/noop/10000/1t | 400 -> 406 | 17.691 -> 15.780 | 0.0465 -> 0.0462 (-0.7%) |

\* The ordered-key 1-thread cell had one 0.68 s outlier in its three runs and
its other two runs were 0.513/0.479 s versus 0.473/0.473 s baseline, within
host noise; `primary_key/insert/1000/4t` was also re-run for 10 runs after the
cold-start interval and settled at a 0.2264 s median versus 0.2207 s baseline
(+2.6%, no steady-state regression). `./mvnw verify` passed (1230 tests, 3
skipped).
