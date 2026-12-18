# Chunked-migration thread-scaling benchmark

A self-contained, repeatable benchmark of `dml_utils.run_migration_chunks` against
a synthetic table. It runs the migration with 1 thread, then 2, then 3, ... up to
a maximum you choose, several times at each value, and reports how long the
chunk-boundary calculation and the per-chunk workload took on average, for the
`primary_key`, `ordered_key` and `blocks` chunking strategies. All three can also
be measured partition-wise: `primary_key` and `blocks` inside a range-partitioned
copy of the bigint-keyed data, and `ordered_key` inside a hash-partitioned copy of
the UUID-keyed ordered fixture.

Everything needed to reproduce a run lives in this directory.

## Published results

- [Fixed per-chunk overhead baseline](results/lhorner_laptop_dec_2026/fixed_overhead/fixed-overhead.md)
- [Worker-pool after sweep](results/lhorner_laptop_dec_2026/fixed_overhead/after.md)
- [Boundary-authoritative progress post-fix sweep](results/lhorner_laptop_dec_2026/worker_progress_shards/worker-progress-shards.md)
- [dml-3pz planning and overhead follow-ups](results/lhorner_laptop_dec_2026/dml-3pz.md)
- [SQL routine deduplication measurements](results/lhorner_laptop_dec_2026/sql-dedup.md)
- [Per-run synchronous_commit benchmark](results/lhorner_laptop_dec_2026/synchronous-commit.md)

The design decisions and measured outcomes are described in
[ADR 0007](../docs/adr/0007-chunk-execution-in-long-lived-workers.md) and
[ADR 0008](../docs/adr/0008-boundary-authoritative-progress.md). The post-fix
report's one-chunk `blocks`/`noop` planning overhead was reduced in PR #306;
remaining optimization paths are tracked in epic `dml-3pz`.

## How to run a benchmark, step by step

The worked example below runs **threads 1..20 with 10 measured runs each** on a **1,000,000-row** table. No prior
knowledge of the scripts is assumed.

### Step 0 — prerequisites

- Docker is installed and running (`docker info` works).
- The repository is checked out and its `scripts/` submodule is present (`git submodule update --init` if
  `scripts/start-local-db.sh` is missing).
- The first setup needs internet access: the Liquibase container downloads its
  PostgreSQL JDBC driver. `setup.sh` also builds the custom PostgreSQL image
  automatically if it is not present.

### Step 1 — set the parameters

Open [`config.env`](config.env) in an editor and set the values for the sweep. For
the example, the file should contain these lines (each is `NAME=value`; the file
is sourced by the scripts, so do not `export` them):

```sh
BENCH_ROWS=1000000
BENCH_PK_COLUMNS=1
BENCH_CHUNK_SIZE=1000
BENCH_CHUNK_BY=primary_key
BENCH_THREADS_FROM=1
BENCH_THREADS_TO=20
BENCH_RUNS=10
BENCH_WARMUP_RUNS=1
```

Set `BENCH_CHUNK_BY=blocks` to benchmark the physical block (ctid) strategy
instead, and `BENCH_PK_COLUMNS` to `2`, `3` or `4` for a two-, three- or four-column bigint
primary key (see [Parameters](#parameters)). Set `BENCH_CHUNK_BY=ordered_key` to
benchmark a UUIDv4 primary key with a `(created_at, id)` unique index on
`bench_ordered_source`; `BENCH_PK_COLUMNS` does not apply to it, and
`BENCH_CHUNK_SIZE` is in rows.

Set `BENCH_PARTITION_WISE=1` to run the configured strategy inside the leaves of
its partitioned fixture: `bench_partitioned_source`, a range-partitioned copy of
the bigint-keyed source with `BENCH_PARTITIONED_LEAVES` leaves (default 4), for
`primary_key` and `blocks`; or `bench_partitioned_ordered_source`, a
hash-partitioned copy of the UUID-keyed ordered fixture with the same leaf count,
for `ordered_key`. The results are recorded and reported separately from the
non-partitioned runs, so all variants can coexist in one CSV; see
[Partition-wise runs](#partition-wise-runs).

These are all the defaults, so the example works out of the box. Edit the file
rather than overriding the environment: each script sources `config.env`, so a
value exported for only one of them is not seen by the others, and `report.sh`
would then describe the wrong settings.

To keep personal settings out of git, copy
[`config.local.env.example`](config.local.env.example) to `config.local.env`
(gitignored) and set only the values you want to change there; it is sourced after
`config.env`, so it overrides the defaults.

For a one-off override without editing either file, export it in your shell so
every script sees it:

```sh
export BENCH_ROWS=100000000
benchmark/setup.sh
benchmark/run.sh
benchmark/report.sh
```

A `BENCH_ROWS=100000000 benchmark/setup.sh` prefix also works, but then repeat it
for `run.sh` and `report.sh`, or they fall back to the file's default.

### Step 2 — create the benchmark database (once)

From the repository root:

```sh
benchmark/setup.sh
```

This starts a dedicated PostgreSQL container, applies the `ddl_utils` changelog
and then the `dml_utils` changelog to it, and loads the deterministic
1,000,000-row source table. It is safe to
re-run. If you later change a **server setting** (for example
`BENCH_MAX_WORKER_PROCESSES`) or the **dataset**, recreate the container and
data with:

```sh
benchmark/setup.sh --refresh
```

### Step 3 — run the sweep

```sh
benchmark/run.sh --reset
```

- `--reset` starts a fresh results file. Omit it to add more runs to the
  existing file (the means then cover every recorded run).
- It prints one line per measured run as it finishes, and one per warm-up.
- This example runs `1..20` threads × (`1` warm-up + `10` measured) = **220
  runs**, each processing the whole table, so it can take a while (tens of
  minutes to a few hours depending on the machine). You can stop it with
  `Ctrl-C` at any time; the results already written are kept.
- To resume after a failure (or to add runs for only some thread values), set
  `BENCH_THREADS_FROM`/`BENCH_THREADS_TO` to the range you still need and run
  without `--reset`; the mean then covers every run recorded for that thread
  value. Use `--reset` instead to discard everything and start clean.
- The CSV is appended to without a lock, so run one sweep per results file at a
  time. To sweep concurrently, give each invocation its own `BENCH_RESULTS_DIR`
  (and therefore its own CSV), as `benchmark/smoke.sh` does.

### Step 4 — format the results

```sh
benchmark/report.sh
```

This writes the findings page to `results/lhorner_laptop_oct_2026/3_col_pk/report.md` and prints its
path. Re-run it any time to refresh the means after more runs.

### Step 5 — read the results

Open `results/lhorner_laptop_oct_2026/3_col_pk/report.md`. It contains:

- the **configuration** that produced the results and a **dataset** section (live
  source rows and blocks, captured now — the CSV accumulates runs, so a report
  regenerated after changing `BENCH_ROWS` or the fixtures divides older rows by
  the current size),
- the **hardware and PostgreSQL settings** captured on this machine,
- a **results table per strategy, chunk unit, key and chunk size**, one row per
  thread value, with the number of chunks, the `rows/chunk` and `blocks/chunk`
  averages, the mean range-calculation time, the mean chunk-run time, the mean
  total, and the speedup relative to the lowest thread value,
- a **chart per strategy, chunk unit, key and chunk size**
  (`report-<strategy>[-partitioned]-<chunk_unit>-<chunk_size>-<pk_columns>[-workload-<name>].svg`,
  generated next to the page) of the mean total time against the thread count,
  embedded in the page.

The raw per-run data is `results/lhorner_laptop_oct_2026/3_col_pk/benchmark.csv` (one row per measured
run, tagged with the strategy and chunk unit); `results/lhorner_laptop_oct_2026/3_col_pk/hardware.txt`,
`results/lhorner_laptop_oct_2026/3_col_pk/postgres-settings.txt` and
`results/lhorner_laptop_oct_2026/3_col_pk/dataset.txt` hold
the captured environment and dataset.

### Comparing two results files

Host timing at high thread counts is noisy, so compare two timing CSVs with
`benchmark/compare.sh` rather than a single pair of means:

```sh
benchmark/compare.sh baseline/benchmark.csv candidate/benchmark.csv
```

It groups both CSVs by `(strategy, chunk unit, chunk size, threads, key,
partition_wise, workload)`, computes the median of `total_seconds` and
`chunk_seconds` in each cell, and prints the candidate/baseline ratios. Pass
`--max-regression-pct 10` to exit non-zero when a matched cell's median total
time exceeds the baseline median by more than 10%. The script accepts the
current timing CSV and the older 10- and 11-column layouts.

For the cleanest comparison, run baseline and candidate builds in separate
result directories with the same dataset and settings, alternating baseline and
candidate invocations (paired A/B) so host drift affects both equally, and use
several measured runs per cell (`BENCH_RUNS`). `report.sh` still reports means
for the full sweep; use the medians from `compare.sh` for noisy cells.

## What is measured

Each run calls `run_migration_chunks` once and reads the run's timestamps back:

| column in the CSV | meaning                                                                            |
|-------------------|------------------------------------------------------------------------------------|
| `strategy`        | the chunking strategy (`primary_key`, `ordered_key` or `blocks`)                   |
| `chunk_unit`      | the chunk-size unit: `rows` for `primary_key`/`ordered_key`, `blocks` for `blocks` |
| `chunk_size`      | the configured chunk size, in `chunk_unit`                                         |
| `threads`         | the thread count                                                                   |
| `run`             | the measured run number                                                            |
| `chunks`          | the number of chunks the run processed                                             |
| `range_seconds`   | `boundaries_calculated_at - started_at` — the boundary calculation                 |
| `chunk_seconds`   | `completed_at - boundaries_calculated_at` — the workload over all chunks           |
| `total_seconds`   | `completed_at - started_at`                                                        |
| `pk_columns`      | the key columns, joined by `+` (`k1+k2`, or `created_at+id` for `ordered_key`)     |
| `partition_wise`  | `yes` for a run inside the partitioned fixture, `no` otherwise                     |
| `workload`        | the workload name (`insert` by default, `noop` for the near-free template)         |

Warm-up runs are not recorded. `report.sh` groups the rows by `(strategy,
chunk_size, pk_columns, partition_wise, workload)` and averages the timing
columns per group and thread value, so runs with different chunk sizes, key
shapes, partition-wise flags or workloads are never combined. Older CSVs
without a `workload` column are reported as `insert`.

### Collected statistics (`BENCH_COLLECT_STATS=1`)

With `BENCH_COLLECT_STATS=1`, `run.sh` appends one row per measured run to
`results/<BENCH_STATS_CSV>` (default `benchmark-stats.csv`) in addition to the
timing CSV; newer runs append the extra worker-snapshot and lock-wait columns
described below (older CSVs without them remain readable):

- before each measured run it calls `pg_stat_statements_reset()` and
  `pg_stat_reset_shared('wal')`;
- after each run it records totals from `pg_stat_statements` across all
  statements (`total_plans`, `total_plan_time` in ms, `total_calls`) and for
  statements matching the chunk template (`chunk_plans`, `chunk_plan_time` in
  ms, `chunk_calls`; the default INSERT templates match the run's target table,
  and the noop template matches SELECTs against the driving source table);
- it records `wal_records`, `wal_bytes` and `wal_sync` from `pg_stat_wal`;
- while the run is active, a side `psql` loop samples every 200 ms from
  `BENCH_SAMPLER_DB` (default `postgres`, which must differ from `BENCH_DB`), and
  the measured `pg_stat_statements` aggregate is restricted to the benchmark
  database's `dbid`, so the sampler's own queries are excluded from plan totals:
    - the maximum `age(backend_xmin)` over active `dml_utils run ... worker ...`
      `pg_background` backends for the current database in `pg_stat_activity`,
      recorded as `max_xmin_age`;
    - the maximum active worker transaction wall-clock duration, using
      `clock_timestamp() - xact_start` of those worker backends with a non-NULL
      `xact_start`, in milliseconds, recorded as `max_worker_snapshot_ms` (the
      largest single sample; a sample interval can miss shorter transactions);
    - the peak number of `dml_utils run ... worker ...` backends waiting on any
      lock (`wait_event_type = 'Lock'`), recorded as `max_worker_lock_waiters`;
    - the number of samples with at least one worker waiting specifically on the
      `migration_run` row lock, recorded as `migration_run_lock_wait_samples`,
      and the peak simultaneous count of such workers, recorded as
      `max_migration_run_lock_waiters`. The sampler counts ungranted tuple locks on
      `dml_utils_data.migration_run` and `transactionid` waits whose blocker holds
      a `migration_run` relation or tuple lock. Sampling is a side observation and
      cannot catch every instant; pair it with `max_xmin_age` and end-to-end
      timing.

The identifying columns are `strategy`, `chunk_unit`, `chunk_size`, `threads`,
`run`, `workload`, `partition_wise` and `pk_columns`, matching the timing CSV.
Older `benchmark-stats.csv` files (including the baseline and after sweeps)
predate `max_worker_snapshot_ms`, `max_worker_lock_waiters`,
`migration_run_lock_wait_samples` and `max_migration_run_lock_waiters`; treat
missing fields as absent/unknown. `run.sh` refuses to append to a stats CSV
whose header differs from the current layout; use `--reset` or a new
`BENCH_STATS_CSV` when starting a new layout. `report.sh` and `chart.awk` read the timing
CSV, so they render old and new statistics files identically without requiring
the new columns. `setup.sh` preloads `pg_stat_statements` with
`pg_stat_statements.track = all` and `pg_stat_statements.track_planning = on`,
and creates the extension in the benchmark database. Only the benchmark
container is configured this way; the test image and `scripts/postgres` are
unchanged.

## Partition-wise runs

A partition-wise run passes `i_partition_wise => true`, so `run_migration_chunks`
applies the configured strategy inside each leaf of a partitioned parent and
renders every chunk against its leaf. Set:

```sh
BENCH_PARTITION_WISE=1
BENCH_CHUNK_BY=primary_key   # or ordered_key or blocks
BENCH_PARTITIONED_LEAVES=4
```

and run the usual `setup.sh` / `run.sh` / `report.sh` sequence. For
`primary_key` and `blocks` the harness uses `bench_partitioned_source` and
`bench_partitioned_target`; for `ordered_key` it uses
`bench_partitioned_ordered_source` and `bench_partitioned_ordered_target`, so the
two fixtures cannot be mixed. Each CSV row records `partition_wise=yes`. A
`primary_key` run is the direct comparison for the non-partitioned
`primary_key` run on the same synthetic data; the `blocks` run applies the ctid
strategy to each leaf's heap, so its leaf chunks are not comparable with a
single-relation `blocks` chunk at the same numeric chunk size.

`bench_partitioned_source` is a `RANGE (k1)` copy of the same deterministic rows,
split into `BENCH_PARTITIONED_LEAVES` balanced ranges; every leaf has the same
columns and primary key as the parent, so it is a valid partition-wise fixture
for `primary_key` and `blocks`. `bench_partitioned_ordered_source` is a
`HASH (id)` copy of the UUIDv4-keyed ordered fixture, also split into
`BENCH_PARTITIONED_LEAVES` leaves, with a parent `(created_at, id)` unique index
that PostgreSQL mirrors on every leaf. Its partition key is the UUID `id`, so
the leaves are hash buckets rather than `created_at` ranges; compare the
partition-wise `ordered_key` rows with the non-partitioned `ordered_key` rows of
the same key and chunk size.

To put several variants in one report, run them without `--reset` in any order:

```sh
BENCH_PARTITION_WISE=0 BENCH_CHUNK_BY=ordered_key benchmark/run.sh
BENCH_PARTITION_WISE=1 BENCH_CHUNK_BY=ordered_key benchmark/run.sh
benchmark/report.sh
```

`report.sh` emits one table and chart per `(strategy, key, chunk size,
partition-wise)` group; the partition-wise heading and chart file name carry a
`partitioned` marker.

## Parameters

All parameters live in [`config.env`](config.env) and are documented there; put
personal overrides in a gitignored `config.local.env` (copy
`config.local.env.example`). The ones you are most likely to change:

| parameter                                 | default                                       | purpose                                                                                    |
|-------------------------------------------|-----------------------------------------------|--------------------------------------------------------------------------------------------|
| `BENCH_ROWS`                              | `1000000`                                     | synthetic source rows                                                                      |
| `BENCH_PK_COLUMNS`                        | `1`                                           | number of bigint primary-key columns (1 to 4)                                              |
| `BENCH_ORDERED_SOURCE_TABLE`              | `bench_ordered_source`                        | UUIDv4-keyed ordered-key source                                                            |
| `BENCH_ORDERED_TARGET_TABLE`              | `bench_ordered_target`                        | throwaway ordered-key destination                                                          |
| `BENCH_ORDERED_INDEX`                     | `bench_ordered_created_at_id_idx`             | the `(created_at, id)` unique index                                                        |
| `BENCH_PARTITIONED_SOURCE_TABLE`          | `bench_partitioned_source`                    | range-partitioned source for partition-wise `primary_key`/`blocks`                         |
| `BENCH_PARTITIONED_TARGET_TABLE`          | `bench_partitioned_target`                    | throwaway partition-wise destination                                                       |
| `BENCH_PARTITIONED_ORDERED_SOURCE_TABLE`  | `bench_partitioned_ordered_source`            | hash-partitioned source for partition-wise `ordered_key`                                   |
| `BENCH_PARTITIONED_ORDERED_TARGET_TABLE`  | `bench_partitioned_ordered_target`            | throwaway partition-wise ordered-key destination                                           |
| `BENCH_PARTITIONED_ORDERED_INDEX`         | `bench_partitioned_ordered_created_at_id_idx` | the partition-wise `(created_at, id)` unique index                                         |
| `BENCH_PARTITIONED_LEAVES`                | `4`                                           | leaves in both partitioned sources (the range copy needs at most the distinct `k1` values) |
| `BENCH_PARTITION_WISE`                    | `0`                                           | `1` runs the configured strategy inside its partitioned fixture                            |
| `BENCH_SYNCHRONOUS_COMMIT`                | `1`                                           | `1` keeps durable synchronous commits; `0` runs workers with `synchronous_commit = off`    |
| `BENCH_CHUNK_SIZE`                        | `1000`                                        | chunk size, in the unit of `BENCH_CHUNK_BY`                                                |
| `BENCH_CHUNK_BY`                          | `primary_key`                                 | chunking strategy: `primary_key`, `ordered_key` or `blocks`                                |
| `BENCH_THREADS_FROM` / `BENCH_THREADS_TO` | `1` / `20`                                    | thread sweep                                                                               |
| `BENCH_RUNS`                              | `10`                                          | measured runs per thread value (the mean is over these)                                    |
| `BENCH_WARMUP_RUNS`                       | `1`                                           | unrecorded warm-up runs per thread value                                                   |
| `BENCH_SQL`                               | INSERT into the target                        | the workload run once per chunk                                                            |
| `BENCH_SQL_TEMPLATE`                      | empty                                         | optional template override applied to every strategy instead of the default INSERT         |
| `BENCH_WORKLOAD`                          | `insert`                                      | workload name recorded in the CSV/report; `noop` selects the near-free preset              |
| `BENCH_COLLECT_STATS`                     | `0`                                           | `1` collects planning, WAL and horizon statistics into `BENCH_STATS_CSV`                   |
| `BENCH_CHUNK_QUERY_PATTERN`               | empty                                         | optional SQL `LIKE` pattern selecting the chunk statements in `pg_stat_statements`         |
| `BENCH_SAMPLER_DB`                        | `postgres`                                    | sampler database; must differ from `BENCH_DB` so sampler queries stay out of plan stats    |
| `BENCH_STATS_CSV`                         | `benchmark-stats.csv`                         | filename of the optional statistics CSV                                                    |
| `BENCH_ORDERED_SQL`                       | INSERT into the ordered target                | the ordered-key workload                                                                   |
| `BENCH_MAX_WORKER_PROCESSES`              | `30`                                          | must cover `BENCH_THREADS_TO`                                                              |
| `BENCH_SHARED_BUFFERS`                    | `512MB`                                       | server setting for the run                                                                 |

`BENCH_SQL` must contain `<driving_table>` and `<chunking_clause>` exactly once;
the driving table is aliased `t`. The default keeps the source table untouched by
copying each chunk into `benchmark.bench_target`, which is truncated before every
run. Any identifier used in a template is quoted, so a reserved word or a name
that needs quoting is safe. The same contract applies to `BENCH_ORDERED_SQL`,
which copies the UUID key, `created_at` and payload into `bench_ordered_target`
for `ordered_key`; to `BENCH_PARTITIONED_SQL`, which copies the bigint key and
payload into `bench_partitioned_target` for a partition-wise
`primary_key`/`blocks` run; and to `BENCH_PARTITIONED_ORDERED_SQL`, which copies
the UUID key, `created_at` and payload into `bench_partitioned_ordered_target` for
a partition-wise `ordered_key` run.

`BENCH_SQL_TEMPLATE` is a strategy-independent override: when set, `run.sh`
passes it to `run_migration_chunks` instead of the default INSERT (and instead
of the ordered or partition-wise INSERT templates). It must contain
`<driving_table>` and `<chunking_clause>` exactly once. `BENCH_WORKLOAD=noop`
is a named preset that sets `BENCH_SQL_TEMPLATE` to
`SELECT 1 FROM <driving_table> WHERE <chunking_clause> AND false`, so the chunk
does no row work and its time is almost all fixed per-chunk overhead. Set
`BENCH_WORKLOAD` to a name when using a custom `BENCH_SQL_TEMPLATE`, so the CSV
and report label it; the default workload name is `insert`. `BENCH_COLLECT_STATS`
is optional and requires a container created (or refreshed) by the current
`setup.sh`, which preloads `pg_stat_statements`.

The derived values (`BENCH_PK_COLS_CSV`, `BENCH_PK_SELECT` and the default
workload SQL) are built *after* `config.local.env` is sourced, so overriding
`BENCH_PK_COLUMNS` there also changes the generated key columns and templates.
Every other setting is validated at the same point; an invalid value fails the
script before any DDL or measurement instead of silently changing the workload.

`BENCH_CHUNK_BY` selects the strategy: `primary_key` (the default) chunks a fixed
number of rows in primary-key order; `ordered_key` chunks a fixed number of rows
in the order of `BENCH_ORDERED_INDEX`, a `(created_at, id)` unique index on
`bench_ordered_source`; `blocks` chunks a fixed number of physical
heap blocks (`BENCH_CHUNK_SIZE` blocks) and requires a quiescent, read-only source,
which the default INSERT-into-target workload provides. `primary_key` and
`blocks` are not directly comparable at the same numeric chunk size: a block holds
a variable number of rows. `primary_key` and `ordered_key` both chunk fixed rows,
so compare those two by `rows/chunk`; each uses its own source/target shape.
`BENCH_PARTITION_WISE=1` applies the configured strategy inside each leaf of its
partitioned fixture; see [Partition-wise runs](#partition-wise-runs).
`run.sh` records the strategy, chunk unit, partition-wise flag and workload in
each CSV row, and `report.sh` reports them separately (one table and chart per
strategy, chunk unit, key, chunk size, flag and workload).

## The benchmark database

The benchmark uses its **own** PostgreSQL container, not the shared dev stack, so
the server settings a reproducible sweep needs can be set without touching the dev
database:

- **Image**: `dml-utils-postgres:17-alpine` (the custom image with the
  `dml_utils_owner` / `dml_utils_caller` roles, `plpgsql_check` and
  `pg_background`).
- **Container / volume / network**: `BENCH_CONTAINER`, `BENCH_VOLUME`,
  `BENCH_NETWORK` in `config.env`. `BENCH_HOST_PORT` is optional (empty by
  default): set it to publish a loopback port for inspection, at the cost of
  preventing concurrent benchmark stacks from sharing the host.
- **`max_worker_processes`**: set to `BENCH_MAX_WORKER_PROCESSES` (default 30).
  `run_migration_chunks` refuses a thread count above `max_worker_processes`, so
  this must be at least `BENCH_THREADS_TO` plus headroom for autovacuum and other
  workers. Changing it needs `setup.sh --refresh`, as does rebuilding the image
  under the same tag: `setup.sh` compares the running container's image id with
  the current image and refuses a container built from stale code.
- **`pg_background.max_workers`**: pg_background independently caps concurrent
  workers per session (default 16). `run.sh` raises it to the run's thread count
  in the session that calls `run_migration_chunks`, so a sweep past 16 threads
  needs no server change.
- **`pg_stat_statements`**: the benchmark container preloads it with
  `shared_preload_libraries=pg_stat_statements`, `pg_stat_statements.track = all`
  and `pg_stat_statements.track_planning = on`, and `setup.sh` creates the
  extension in the benchmark database. This is benchmark-container-only and
  supports `BENCH_COLLECT_STATS=1`.
- **Schema**: the changelog is applied to the container's `dml_utils` database by
  the Liquibase image, so the routines under test are exactly the repository's.
- **Data**: `sql/create-source.sql` creates `benchmark.bench_source` with
  `BENCH_PK_COLUMNS` bigint key columns (`k1..kN`) and deterministic key tuples
  and payloads, so refreshing the database reproduces the table exactly.
  `sql/create-ordered-source.sql` creates `benchmark.bench_ordered_source` with
  deterministic UUIDv4-format primary keys and a `(created_at, id)` unique index;
  ten consecutive rows share a timestamp, so `id` is the tiebreaker.
  `sql/create-partitioned-source.sql` creates
  `benchmark.bench_partitioned_source` with the same key tuples and payloads as
  `bench_source`, range-partitioned on `k1` into `BENCH_PARTITIONED_LEAVES`
  balanced leaves. `sql/create-partitioned-ordered-source.sql` creates
  `benchmark.bench_partitioned_ordered_source` with the same deterministic
  UUIDv4 rows and `(created_at, id)` index as the ordered fixture, hash-partitioned
  on `id` into `BENCH_PARTITIONED_LEAVES` leaves. Their throwaway destinations are
  `benchmark.bench_target`, `benchmark.bench_ordered_target`,
  `benchmark.bench_partitioned_target` and
  `benchmark.bench_partitioned_ordered_target`.

All database access goes through `docker exec`, so no host `psql` is required;
use `benchmark/psql.sh` for an interactive session. Its `-f file` reads the SQL
file on the host and streams it into the container (the container cannot see
host paths); `-f -` reads stdin, as does piping a file in. To remove the
container and reclaim its disk space, run `benchmark/teardown.sh` (the host
results are kept; recreate with `benchmark/setup.sh`).

## Smoke test

`benchmark/smoke.sh` runs a small end-to-end check without touching the
configured benchmark database. It creates an isolated container, volume and
network, loads 2,000 rows, runs one measured run per chunking strategy (`primary_key`, `blocks` and `ordered_key`) with
two threads, then one
partition-wise run for each strategy over its three-leaf partitioned fixture, then one
`BENCH_WORKLOAD=noop` sweep with `BENCH_COLLECT_STATS=1`, and tears everything
down again. It also checks the workload column and the statistics CSV, verifies
the sampler query does not appear in benchmark `pg_stat_statements`, checks that
`BENCH_SAMPLER_DB=BENCH_DB` is rejected, runs `report.sh` over a mixed
partitioned/non-partitioned/noop CSV, checks that every group and thread value
appears in the page (including a noop section), exercises `compare.sh` with a
self-comparison and a deliberately slower candidate, and fails if the
partition-wise `ordered_key` group is missing.
Pass `--keep` to leave the isolated database running (published on port 55434)
for inspection.

The script ignores `config.local.env` (`BENCH_IGNORE_LOCAL_CONFIG=1`) and uses
its own container names, so it is safe to run next to a configured sweep. CI
runs the same script from `.github/workflows/benchmark-smoke.yml` when the
benchmark, a changelog or the build files change; run it locally after changing
a routine or the harness.

## Files

```
benchmark/
  config.env              every parameter (edit this to change the sweep)
  config.local.env.example  template for gitignored personal overrides
  setup.sh                create/refresh the dedicated benchmark database
  run.sh                  run the sweep, appending results/<BENCH_CSV>
  report.sh               format the results into results/<BENCH_REPORT>
  compare.sh              compare two timing CSVs cell by cell using medians
  chart.awk               render the mean total time as the report's SVG chart
  psql.sh                 open a psql session on the benchmark container
  smoke.sh                small isolated end-to-end check, used by CI
  teardown.sh             remove the container, data volume and network
  sql/create-source.sql   deterministic synthetic source table + data
  sql/create-target.sql   throwaway destination the workload inserts into
  sql/create-ordered-source.sql  UUIDv4 source with a (created_at, id) index
  sql/create-ordered-target.sql  throwaway ordered-key destination
  sql/create-partitioned-source.sql  range-partitioned source for partition-wise runs
  sql/create-partitioned-ordered-source.sql  hash-partitioned ordered source
  results/                generated: benchmark.csv, benchmark-stats.csv (when
                          stats are collected), report.md,
                          report-<strategy>[-partitioned]-<chunk_unit>-<chunk_size>-<pk_columns>[-workload-<name>].svg,
                          dataset.txt, ...
```

## Caveats

- The data is synthetic; absolute times are not production numbers. Use it to
  compare thread values on the same machine and dataset.
- The default workload is an `INSERT ... SELECT` from the source into a
  throwaway target, so the source is read-only and each run starts clean. Point
  `BENCH_SQL` or `BENCH_SQL_TEMPLATE` at a different statement to benchmark
  something else, or use `BENCH_WORKLOAD=noop` to measure fixed per-chunk
  overhead. `run_migration_chunks` assumes idempotent chunk SQL when resuming.
- The `blocks` strategy requires a quiescent, read-only, plain-heap source (see
  the block-chunking limitations in the routines README), or plain-heap leaves
  in a partition-wise run. The default INSERT-into-target workload satisfies
  this; a `BENCH_SQL` that updates the source does not.
- The partition-wise variant uses a partitioned copy of the synthetic data: the
  range-partitioned bigint copy for `primary_key`/`blocks`, and the
  hash-partitioned UUID copy for `ordered_key`. Compare each partition-wise row
  with the non-partitioned row of the same strategy, key and chunk size; a
  partition-wise `blocks` run applies ctid ranges per leaf, so its `blocks/chunk`
  averages cover the leaf heaps rather than one relation.
- `ordered_key` uses a separate UUIDv4 source and target, so its absolute numbers
  include that table's shape; compare it with `primary_key` by `rows/chunk`
  rather than by raw chunk size. It needs the `(created_at, id)` index to stay
  valid for the whole run; the harness recreates it in `setup.sh`. The
  partition-wise ordered fixture hashes on `id`, so its leaves are hash buckets
  rather than `created_at` ranges.
- Autovacuum, checkpoints and other background activity add noise, especially
  at 16 threads. Increase `BENCH_RUNS` to tighten the means and use
  `benchmark/compare.sh` for median-based, paired comparisons; warm-ups are
  excluded.
- Each thread is one `pg_background` worker, capped by `max_worker_processes`.
