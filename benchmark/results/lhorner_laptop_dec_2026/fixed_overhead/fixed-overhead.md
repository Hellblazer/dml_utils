# Fixed per-chunk overhead baseline (before worker reuse)

Baseline for the `dml-azl` worker-reuse redesign, measured with the real
`dml_utils.run_migration_chunks`/`process_migration_chunk` routines on the
unmodified implementation (one fresh `pg_background` worker per chunk).

- **Captured:** 2026-12-15 (UTC) on `system76-pc` (see
  [`hardware.txt`](hardware.txt)).
- **Image / database:** `dml-utils-postgres:17-alpine` (PostgreSQL 17.11),
  `fsync = on`, `synchronous_commit = on`; benchmark container preloads
  `pg_stat_statements` with `track = all` and `track_planning = on`.
- **Dataset:** 100,000 rows, one bigint primary key column (`k1`), no
  partition-wise mode (see [`dataset.txt`](dataset.txt)).
- **Sweep:** workloads `insert` and `noop`, strategies `primary_key` and
  `blocks`, `BENCH_CHUNK_SIZE` 100 / 1,000 / 10,000, threads 1 / 4 / 16,
  `BENCH_RUNS = 5`, `BENCH_WARMUP_RUNS = 1`, `BENCH_COLLECT_STATS = 1`.
- **Raw data:** [`benchmark.csv`](benchmark.csv) and
  [`benchmark-stats.csv`](benchmark-stats.csv); environment captures are
  [`dataset.txt`](dataset.txt), [`hardware.txt`](hardware.txt) and
  [`postgres-settings.txt`](postgres-settings.txt); the timing report generated
  by `benchmark/report.sh` is [`report.md`](report.md).

`ms/chunk` is the mean of `chunk_seconds * 1000 / chunks` over the five measured
runs in a cell. `all plans/chunk` and `all plan ms/chunk` are the mean per-run
`total_plans` and `total_plan_time` divided by `chunks` (all statements, because
`pg_stat_statements.track = all`); `chunk plans/chunk` and
`chunk plan ms/chunk` are the same for the rendered chunk statement only.
`WAL syncs/chunk` is `pg_stat_wal.wal_sync` divided by `chunks`; `max xmin age`
is the maximum `age(backend_xmin)` sampled every 200 ms across `pg_background`
workers while the run was active.

For `blocks`, the numeric chunk size is heap blocks, not rows: on this 100,000-row
fixture (935 blocks) chunk sizes 100, 1,000 and 10,000 produce 10, 1 and 1 chunks
per run respectively. The single-chunk cells therefore describe one full-run
worker launch, not steady-state per-chunk overhead.

### `primary_key` / `insert`

| chunk size | threads | chunks/run | ms/chunk | all plans/chunk | all plan ms/chunk | chunk plans/chunk | chunk plan ms/chunk | WAL syncs/chunk | max xmin age |
|-----------:|--------:|-----------:|---------:|----------------:|------------------:|------------------:|--------------------:|----------------:|-------------:|
|        100 |       1 |       1000 |    17.06 |           34.78 |             1.631 |              1.00 |               0.269 |            1.06 |            1 |
|        100 |       4 |       1000 |     4.81 |           35.53 |             1.491 |              1.00 |               0.236 |            1.01 |            6 |
|        100 |      16 |       1000 |     5.63 |           35.53 |             1.868 |              1.00 |               0.313 |            1.01 |           33 |
|       1000 |       1 |        100 |    18.32 |           40.14 |             1.836 |              1.00 |               0.267 |            1.09 |            1 |
|       1000 |       4 |        100 |     5.82 |           40.07 |             1.634 |              1.00 |               0.228 |            1.05 |            6 |
|       1000 |      16 |        100 |     5.67 |           40.07 |             2.060 |              1.00 |               0.312 |            1.04 |           31 |
|      10000 |       1 |         10 |    26.58 |           85.30 |             3.700 |              1.00 |               0.262 |            1.32 |            1 |
|      10000 |       4 |         10 |    11.74 |           85.00 |             3.619 |              1.00 |               0.279 |            1.30 |            0 |
|      10000 |      16 |         10 |    11.38 |           84.96 |             3.738 |              1.00 |               0.291 |            1.30 |            0 |

### `primary_key` / `noop`

| chunk size | threads | chunks/run | ms/chunk | all plans/chunk | all plan ms/chunk | chunk plans/chunk | chunk plan ms/chunk | WAL syncs/chunk | max xmin age |
|-----------:|--------:|-----------:|---------:|----------------:|------------------:|------------------:|--------------------:|----------------:|-------------:|
|        100 |       1 |       1000 |    17.31 |           35.58 |             1.486 |              1.00 |               0.079 |            1.06 |            1 |
|        100 |       4 |       1000 |     4.75 |           35.53 |             1.299 |              1.00 |               0.067 |            1.00 |            6 |
|        100 |      16 |       1000 |     5.23 |           35.53 |             1.610 |              1.00 |               0.090 |            1.00 |           33 |
|       1000 |       1 |        100 |    18.48 |           40.14 |             1.631 |              1.00 |               0.077 |            1.07 |            1 |
|       1000 |       4 |        100 |     5.05 |           40.06 |             1.499 |              1.00 |               0.068 |            1.02 |            5 |
|       1000 |      16 |        100 |     9.12 |           40.09 |             1.773 |              1.00 |               0.085 |            1.03 |           31 |
|      10000 |       1 |         10 |    19.93 |           85.20 |             3.569 |              1.00 |               0.090 |            1.26 |            0 |
|      10000 |       4 |         10 |     7.96 |           84.90 |             3.257 |              1.00 |               0.074 |            1.20 |            0 |
|      10000 |      16 |         10 |     7.75 |           84.90 |             3.376 |              1.00 |               0.078 |            1.24 |            0 |

### `blocks` / `insert`

| chunk size | threads | chunks/run | ms/chunk | all plans/chunk | all plan ms/chunk | chunk plans/chunk | chunk plan ms/chunk | WAL syncs/chunk | max xmin age |
|-----------:|--------:|-----------:|---------:|----------------:|------------------:|------------------:|--------------------:|----------------:|-------------:|
|        100 |       1 |         10 |    25.79 |           67.98 |             3.056 |              1.00 |               0.245 |            1.28 |            1 |
|        100 |       4 |         10 |    11.54 |           67.72 |             2.990 |              1.00 |               0.251 |            1.34 |            0 |
|        100 |      16 |         10 |     8.48 |           67.60 |             3.249 |              1.00 |               0.262 |            1.32 |            0 |
|       1000 |       1 |          1 |    80.90 |          326.00 |            12.880 |              1.00 |               0.241 |            3.80 |            0 |
|       1000 |       4 |          1 |   110.12 |          329.00 |            12.427 |              1.00 |               0.305 |            4.00 |            0 |
|       1000 |      16 |          1 |    92.85 |          328.00 |            12.992 |              1.00 |               0.239 |            3.80 |            0 |
|      10000 |       1 |          1 |    91.83 |          326.40 |            12.463 |              1.00 |               0.256 |            4.00 |            0 |
|      10000 |       4 |          1 |    90.14 |          328.40 |            12.254 |              1.00 |               0.266 |            4.00 |            0 |
|      10000 |      16 |          1 |    95.93 |          328.40 |            12.479 |              1.00 |               0.332 |            3.40 |            0 |

### `blocks` / `noop`

| chunk size | threads | chunks/run | ms/chunk | all plans/chunk | all plan ms/chunk | chunk plans/chunk | chunk plan ms/chunk | WAL syncs/chunk | max xmin age |
|-----------:|--------:|-----------:|---------:|----------------:|------------------:|------------------:|--------------------:|----------------:|-------------:|
|        100 |       1 |         10 |    19.67 |           67.90 |             3.000 |              1.00 |               0.089 |            1.22 |            0 |
|        100 |       4 |         10 |     7.68 |           67.60 |             2.863 |              1.00 |               0.075 |            1.20 |            0 |
|        100 |      16 |         10 |     7.18 |           67.60 |             2.943 |              1.00 |               0.083 |            1.20 |            0 |
|       1000 |       1 |          1 |    34.10 |          326.00 |            12.288 |              1.00 |               0.094 |            3.40 |            0 |
|       1000 |       4 |          1 |    47.24 |          328.00 |            12.848 |              1.00 |               0.080 |            3.00 |            0 |
|       1000 |      16 |          1 |    40.36 |          328.00 |            12.935 |              1.00 |               0.099 |            3.20 |            0 |
|      10000 |       1 |          1 |    38.62 |          326.00 |            12.422 |              1.00 |               0.094 |            3.20 |            0 |
|      10000 |       4 |          1 |    39.03 |          328.00 |            12.917 |              1.00 |               0.085 |            3.20 |            0 |
|      10000 |      16 |          1 |    35.39 |          328.00 |            11.931 |              1.00 |               0.091 |            3.00 |            0 |

## Key readings

- **Fixed overhead is about 17–20 ms per chunk at one thread.** On
  `primary_key`, `noop` took 17.31 / 18.48 / 19.93 ms per chunk at 100 / 1,000 /
  10,000-row chunks. `insert` took 17.06 / 18.32 / 26.58 ms per chunk: row work
  is small compared with fresh-worker overhead at 100 and 1,000 rows and only
  adds a clear ~6.6 ms/chunk at 10,000 rows.
- **Planning is done per fresh worker, not per chunk statement.** Every chunk
  planned roughly 35 statements at 100 rows, 40 at 1,000 rows and 85 at 10,000
  rows in total (all statements), costing ~1.5–2.1 ms/chunk at 100/1,000 rows
  and ~3.6 ms/chunk at 10,000 rows. The rendered chunk SQL itself accounts for
  only about 0.08 ms/chunk (`noop`) to 0.27 ms/chunk (`insert`), so literal
  per-chunk planning is not the bottleneck.
- **WAL flush is one per chunk.** `primary_key` runs committed about 1.0–1.1
  WAL syncs per 100/1,000-row chunk (1.2–1.3 at 10,000 rows); the one-chunk
  `blocks` cells show the whole run's 3–4 syncs over `chunks = 1`.
- **The horizon did not grow with run length.** The largest sampled
  `backend_xmin` age was 33 transactions (16-thread, 1,000-chunk cells), and
  was 1 transaction at one thread.

## Reproducing the sweep

From the repository root, with the benchmark container created by
`benchmark/setup.sh --refresh`:

```sh
export BENCH_IGNORE_LOCAL_CONFIG=1 BENCH_ROWS=100000 BENCH_PK_COLUMNS=1 \
  BENCH_PARTITION_WISE=0 BENCH_RUNS=5 BENCH_WARMUP_RUNS=1 \
  BENCH_COLLECT_STATS=1 \
  BENCH_RESULTS_DIR=results/lhorner_laptop_dec_2026/fixed_overhead
first=1
for strategy in primary_key blocks; do
  for chunk in 100 1000 10000; do
    for workload in insert noop; do
      for threads in 1 4 16; do
        reset=""
        [ "$first" = 1 ] && reset="--reset" && first=0
        BENCH_CHUNK_BY="$strategy" BENCH_CHUNK_SIZE="$chunk" \
          BENCH_WORKLOAD="$workload" \
          BENCH_THREADS_FROM="$threads" BENCH_THREADS_TO="$threads" \
          benchmark/run.sh $reset
      done
    done
  done
done
```
