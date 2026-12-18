#!/bin/sh
# Run a small end-to-end smoke test of the benchmark harness.
#
# Creates an isolated benchmark database, runs one measured run per chunking
# strategy (primary_key, blocks and ordered_key) with two threads, then one
# partition-wise run for each strategy, then a noop-workload sweep with
# statistics and horizon collection, and removes the database again.
# The dataset is tiny and deterministic, and config.local.env is ignored, so the
# result does not depend on a developer's personal sweep.
#
# Intended for CI (see .github/workflows/benchmark-smoke.yml) and for checking a
# changelog or benchmark change locally. Pass --keep to leave the database
# running for inspection.
#
# Usage: benchmark/smoke.sh [--keep]

set -eu

here="$(cd "$(dirname "$0")" && pwd)"

keep=0
for arg in "$@"; do
    case "$arg" in
        --keep) keep=1 ;;
        -h|--help) echo "usage: $0 [--keep]" >&2; exit 0 ;;
        *) echo "unknown argument: $arg" >&2; exit 2 ;;
    esac
done

# Isolate the smoke database from a developer's benchmark stack, and keep the
# dataset and sweep independent of config.env's published defaults and of
# config.local.env.
BENCH_IGNORE_LOCAL_CONFIG=1
# Scope the names to this invocation so two concurrent smoke runs (or a run next
# to a developer's benchmark stack) cannot stop each other's database. Include
# random bits: a PID can be reused, and a previous --keep run with the same PID
# would otherwise collide with (and rm -rf) its resources. Fail rather than
# silently falling back to an empty random component.
random_bits="$(od -An -N4 -tx1 /dev/urandom 2>/dev/null | tr -d ' \n')" || random_bits=""
case "$random_bits" in
    [0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) ;;
    *)
        echo "could not generate a random smoke suffix" >&2
        exit 1
        ;;
esac
suffix="$$_$random_bits"
BENCH_CONTAINER="dml_utils_benchmark_smoke_pg_$suffix"
BENCH_VOLUME="dml_utils_benchmark_smoke_pgdata_$suffix"
BENCH_NETWORK="dml_utils_benchmark_smoke_net_$suffix"
# No published port: the names are the isolation point, and two concurrent runs
# must not collide on a fixed host port.
BENCH_HOST_PORT=
BENCH_ROWS=2000
BENCH_PK_COLUMNS=4
BENCH_CHUNK_SIZE=500
BENCH_THREADS_FROM=1
BENCH_THREADS_TO=2
BENCH_RUNS=1
BENCH_WARMUP_RUNS=0
BENCH_PARTITIONED_LEAVES=3
BENCH_SCHEMA=benchmark
BENCH_CHUNK_BY=primary_key
BENCH_PARTITION_WISE=0
BENCH_WORKLOAD=insert
BENCH_COLLECT_STATS=0
BENCH_SYNCHRONOUS_COMMIT=1
BENCH_TRUNCATE_TARGET=1
BENCH_DB=dml_utils
BENCH_SAMPLER_DB=postgres
BENCH_SQL_TEMPLATE=
BENCH_SQL=
BENCH_PARTITIONED_SQL=
BENCH_ORDERED_SQL=
BENCH_PARTITIONED_ORDERED_SQL=
# Scope the output directory by the same invocation suffix as the Docker
# resources, so two concurrent smoke runs cannot delete or append to each
# other's CSVs/report; the assertions derive every path from this variable.
BENCH_RESULTS_DIR="results/smoke_$suffix"
BENCH_CSV=benchmark.csv
BENCH_REPORT=report.md
BENCH_STATS_CSV=benchmark-stats.csv
export BENCH_IGNORE_LOCAL_CONFIG BENCH_CONTAINER BENCH_VOLUME BENCH_NETWORK \
    BENCH_HOST_PORT BENCH_ROWS BENCH_PK_COLUMNS BENCH_CHUNK_SIZE \
    BENCH_THREADS_FROM BENCH_THREADS_TO BENCH_RUNS BENCH_WARMUP_RUNS \
    BENCH_PARTITIONED_LEAVES BENCH_SCHEMA BENCH_CHUNK_BY BENCH_PARTITION_WISE \
    BENCH_WORKLOAD BENCH_COLLECT_STATS BENCH_SYNCHRONOUS_COMMIT \
    BENCH_TRUNCATE_TARGET BENCH_DB BENCH_SAMPLER_DB BENCH_SQL_TEMPLATE \
    BENCH_SQL BENCH_PARTITIONED_SQL BENCH_ORDERED_SQL \
    BENCH_PARTITIONED_ORDERED_SQL BENCH_RESULTS_DIR BENCH_CSV BENCH_REPORT \
    BENCH_STATS_CSV

# The published artifact allowlist in results/.gitignore must stay in lockstep
# with config.env's output names, so a rename cannot silently leave new reports
# untracked.
if command -v git >/dev/null 2>&1 \
    && git -C "$here/.." rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    for _artifact in "$BENCH_CSV" "$BENCH_REPORT" "$BENCH_STATS_CSV"; do
        if git -C "$here/.." check-ignore -q \
            "benchmark/results/lhorner_laptop_dec_2026/$_artifact"; then
            echo "results/.gitignore ignores published benchmark artifact $_artifact" >&2
            exit 1
        fi
    done
fi

cleanup() {
    status=$?
    # Do not let an EXIT trap re-enter; a signal trap exits below.
    trap - EXIT INT TERM
    if [ "$keep" = 1 ]; then
        echo "leaving the smoke database running (--keep)" >&2
    else
        # Do not let a cleanup failure be swallowed, but do not overwrite a
        # non-zero status from the test itself.
        teardown_status=0
        "$here/teardown.sh" || teardown_status=$?
        if [ "$teardown_status" -ne 0 ]; then
            echo "teardown.sh failed" >&2
            [ "$status" -eq 0 ] && status=$teardown_status
        fi
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"$here/setup.sh"

results_dir="$here/$BENCH_RESULTS_DIR"
# The directory is per-invocation; start clean rather than inheriting rows from
# a previous run with the same PID (PIDs can be reused).
rm -rf "$results_dir"
mkdir -p "$results_dir"

# The documented host-file recipe: psql.sh must stream a host file into the
# container, which cannot see host paths itself.
printf 'SELECT 1;\n' > "$results_dir/psql-probe.sql"
probe="$results_dir/psql-probe.sql"
"$here/psql.sh" -f "$probe" >/dev/null
"$here/psql.sh" --file "$probe" >/dev/null
"$here/psql.sh" -f"$probe" >/dev/null
"$here/psql.sh" --file="$probe" >/dev/null
"$here/psql.sh" -qAtf "$probe" >/dev/null
"$here/psql.sh" -qAtf"$probe" >/dev/null
"$here/psql.sh" --fil "$probe" >/dev/null
"$here/psql.sh" --fil="$probe" >/dev/null
"$here/psql.sh" -f - < "$probe" >/dev/null
printf 'SELECT 1;\n' | "$here/psql.sh" --file=- >/dev/null

# A trailing -f with no file must fail rather than consume a rewritten copy of
# an earlier argument (the rewrite appends copies to the same argument list).
if "$here/psql.sh" -c 'SELECT 1' -f >/dev/null 2>&1; then
    echo "psql.sh accepted a trailing -f without a file" >&2
    exit 1
fi
if "$here/psql.sh" -qAtf >/dev/null 2>&1; then
    echo "psql.sh accepted a grouped -f without a file" >&2
    exit 1
fi
# Multiple host-file arguments are rejected instead of silently dropping one.
if "$here/psql.sh" -f "$probe" --fil="$probe" >/dev/null 2>&1; then
    echo "psql.sh accepted two host files" >&2
    exit 1
fi
# A directory is not a readable SQL file.
if "$here/psql.sh" -f "$results_dir" >/dev/null 2>&1; then
    echo "psql.sh accepted a directory as a SQL file" >&2
    exit 1
fi

for strategy in primary_key blocks ordered_key; do
    BENCH_PARTITION_WISE=0 BENCH_CHUNK_BY="$strategy" BENCH_CSV="smoke-$strategy.csv" \
        "$here/run.sh" --reset
done

# One run per strategy inside its partitioned fixture (the range-partitioned
# bigint copy for primary_key/blocks, the hash-partitioned UUID copy for
# ordered_key), so the leaf manifest, per-leaf calculation and leaf rendering are
# exercised end to end too.
for strategy in primary_key blocks ordered_key; do
    BENCH_PARTITION_WISE=1 BENCH_CHUNK_BY="$strategy" \
        BENCH_CSV="smoke-partitioned-$strategy.csv" "$here/run.sh" --reset
done

# One small sweep exercises the opt-in asynchronous commit setting, which
# forwards i_synchronous_commit => false to the procedure and stores false on
# the run rows.
BENCH_PARTITION_WISE=0 BENCH_CHUNK_BY=primary_key BENCH_SYNCHRONOUS_COMMIT=0 \
    BENCH_CSV="smoke-async-primary_key.csv" "$here/run.sh" --reset
async_runs="$("$here/psql.sh" -At -c "SELECT count(*) FROM dml_utils_data.migration_run WHERE synchronous_commit = false AND completed_at IS NOT NULL")"
[ "$async_runs" = 2 ] || {
    echo "expected two completed asynchronous runs, got $async_runs" >&2
    exit 1
}

# One noop-workload sweep exercises BENCH_WORKLOAD=noop, the workload column,
# BENCH_COLLECT_STATS=1 (pg_stat_statements, pg_stat_wal and horizon sampling)
# and report.sh's workload grouping.
BENCH_PARTITION_WISE=0 BENCH_CHUNK_BY=primary_key BENCH_WORKLOAD=noop \
    BENCH_COLLECT_STATS=1 BENCH_CSV="smoke-noop-primary_key.csv" \
    "$here/run.sh" --reset
noop_csv="$results_dir/smoke-noop-primary_key.csv"
head -n 1 "$noop_csv" | grep -q ',workload$'
awk -F, 'NR > 1 { if (NF != 12 || $12 != "noop") { print "bad noop CSV row: " $0 > "/dev/stderr"; exit 1 } }' "$noop_csv"
[ -s "$results_dir/benchmark-stats.csv" ]
expected_stats_header='strategy,chunk_unit,chunk_size,threads,run,workload,partition_wise,pk_columns,total_plans,total_plan_time,total_calls,chunk_plans,chunk_plan_time,chunk_calls,wal_records,wal_bytes,wal_sync,max_xmin_age,max_worker_snapshot_ms,max_worker_lock_waiters,migration_run_lock_wait_samples,max_migration_run_lock_waiters'
if [ "$(head -n 1 "$results_dir/benchmark-stats.csv")" != "$expected_stats_header" ]; then
    echo "unexpected stats CSV header in $results_dir/benchmark-stats.csv" >&2
    exit 1
fi
awk -F, 'NR > 1 {
    if (NF != 22) { print "bad stats CSV row: " $0 > "/dev/stderr"; exit 1 }
    if ($1 == "" || $2 !~ /^(rows|blocks)$/ || $3 !~ /^[0-9]+$/ || $4 !~ /^[0-9]+$/ \
        || $5 !~ /^[0-9]+$/ || $6 == "" || $7 !~ /^(yes|no)$/ || $8 == "") {
        print "bad stats CSV key fields: " $0 > "/dev/stderr"; exit 1
    }
    for (i = 9; i <= 22; i++)
        if ($i !~ /^[0-9]+(\.[0-9]+)?$/) {
            print "non-numeric stats field " i ": " $0 > "/dev/stderr"; exit 1
        }
    rows++
}
END { if (rows != 2) { print "expected 2 stats rows, got " rows > "/dev/stderr"; exit 1 } }' \
    "$results_dir/benchmark-stats.csv"

# The sampler runs in BENCH_SAMPLER_DB (postgres), not the benchmark database, so
# its pg_stat_activity query must not be recorded in the benchmark database's
# pg_stat_statements totals.
sampler_rows="$("$here/psql.sh" -At -v ON_ERROR_STOP=1 \
    -c "SELECT count(*) FROM public.pg_stat_statements WHERE dbid = (SELECT oid FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database()) AND query LIKE '%pg_stat_activity%' AND query NOT LIKE '%pg_stat_statements%'")"
[ "$sampler_rows" = 0 ] || {
    echo "benchmark sampler polluted pg_stat_statements ($sampler_rows rows)" >&2
    exit 1
}

# The sampler database must be distinct from the benchmark database, so a typo
# cannot silently reintroduce sampler overhead into measured plan stats.
if BENCH_SAMPLER_DB=dml_utils BENCH_PARTITION_WISE=0 BENCH_CHUNK_BY=primary_key \
    BENCH_WORKLOAD=noop BENCH_COLLECT_STATS=1 \
    BENCH_RESULTS_DIR="$BENCH_RESULTS_DIR/bad-sampler" BENCH_CSV=bad.csv \
    "$here/run.sh" --reset >"$results_dir/bad-sampler.log" 2>&1; then
    echo "run.sh accepted BENCH_SAMPLER_DB equal to BENCH_DB" >&2
    exit 1
fi
grep -q 'BENCH_SAMPLER_DB must differ' "$results_dir/bad-sampler.log"

# run.sh must refuse to append the new 22-column stats layout to a pre-existing
# stats CSV with the old 18-column header instead of writing ragged rows.
mkdir -p "$results_dir/old-stats"
printf 'strategy,chunk_unit,chunk_size,threads,run,workload,partition_wise,pk_columns,total_plans,total_plan_time,total_calls,chunk_plans,chunk_plan_time,chunk_calls,wal_records,wal_bytes,wal_sync,max_xmin_age\n' \
    > "$results_dir/old-stats/benchmark-stats.csv"
if BENCH_PARTITION_WISE=0 BENCH_CHUNK_BY=primary_key BENCH_COLLECT_STATS=1 \
    BENCH_RESULTS_DIR="$BENCH_RESULTS_DIR/old-stats" BENCH_CSV="old.csv" \
    "$here/run.sh" >"$results_dir/old-stats/run.log" 2>&1; then
    echo "run.sh appended to an incompatible stats CSV header" >&2
    exit 1
fi
grep -q 'incompatible header' "$results_dir/old-stats/run.log"

# The report must keep the partition-wise rows in their own group and keep every
# thread value (the CSV grouping keys on the flag and the thread count).
report_dir="$results_dir/smoke-report"
rm -rf "$report_dir"
mkdir -p "$report_dir"
{
    head -n 1 "$results_dir/smoke-primary_key.csv"
    tail -n +2 "$results_dir/smoke-primary_key.csv"
    tail -n +2 "$results_dir/smoke-blocks.csv"
    tail -n +2 "$results_dir/smoke-ordered_key.csv"
    tail -n +2 "$results_dir/smoke-partitioned-primary_key.csv"
    tail -n +2 "$results_dir/smoke-partitioned-blocks.csv"
    tail -n +2 "$results_dir/smoke-partitioned-ordered_key.csv"
    tail -n +2 "$results_dir/smoke-noop-primary_key.csv"
} > "$report_dir/combined.csv"
BENCH_RESULTS_DIR="$BENCH_RESULTS_DIR/smoke-report" BENCH_CSV=combined.csv \
    "$here/report.sh" >/dev/null
# Every generated chart must actually be an SVG document (the awk filter must
# not leak CSV rows before the SVG element).
svg_count=0
for svg in "$report_dir"/report-*.svg; do
    [ -f "$svg" ] || continue
    svg_count=$((svg_count + 1))
    head -n 1 "$svg" | grep -q '^<svg xmlns="http://www.w3.org/2000/svg"'
done
[ "$svg_count" -gt 0 ]
# A non-partitioned group must exist (the first loop pins
# BENCH_PARTITION_WISE=0), and the partition-wise groups must stay separate.
grep -q '^### strategy `primary_key`, key k1+k2+k3+k4, chunk_size 500 rows$' \
    "$report_dir/report.md"
grep -q '^### strategy `blocks`, key k1+k2+k3+k4, chunk_size 500 blocks$' \
    "$report_dir/report.md"
grep -q '^### strategy `ordered_key`, key created_at+id, chunk_size 500 rows$' \
    "$report_dir/report.md"
grep -q '^### strategy `primary_key`, key k1+k2+k3+k4, chunk_size 500 rows (partition-wise)$' \
    "$report_dir/report.md"
grep -q '^### strategy `blocks`, key k1+k2+k3+k4, chunk_size 500 blocks (partition-wise)$' \
    "$report_dir/report.md"
grep -q '^### strategy `ordered_key`, key created_at+id, chunk_size 500 rows (partition-wise)' \
    "$report_dir/report.md"
grep -q '^### strategy `primary_key`, key k1+k2+k3+k4, chunk_size 500 rows (workload `noop`)$' \
    "$report_dir/report.md"
# Every group's table carries both thread values, each one exactly once. A page-
# wide grep or a count of two rows would pass with a duplicated value.
awk '/^### strategy `/{group = $0; t1[group] = 0; t2[group] = 0; next}
     /^\| 1 \|/{t1[group]++}
     /^\| 2 \|/{t2[group]++}
     END {
         for (g in t1)
             if (t1[g] != 1 || t2[g] != 1) {
                 print "missing or duplicated thread row in " g > "/dev/stderr"
                 exit 1
             }
     }' "$report_dir/report.md"
# compare.sh compares medians per cell, accepts itself as a no-regression pair,
# and flags a deliberately slower candidate.
"$here/compare.sh" --max-regression-pct 0 \
    "$report_dir/combined.csv" "$report_dir/combined.csv" > "$results_dir/compare.md"
grep -q '^| strategy | chunk unit |' "$results_dir/compare.md"
grep -q '| primary_key | rows | 500 |' "$results_dir/compare.md"
awk -F, 'BEGIN { OFS = "," } NR == 1 { print; next } { $9 = sprintf("%.6f", $9 * 2); print }' \
    "$report_dir/combined.csv" > "$results_dir/slower.csv"
compare_log="$results_dir/compare-regression.log"
if "$here/compare.sh" --max-regression-pct 10 \
    "$report_dir/combined.csv" "$results_dir/slower.csv" \
    >"$compare_log" 2>&1; then
    echo "compare.sh did not flag a regression" >&2
    exit 1
fi
if ! grep -q '\*\*REGRESSION' "$compare_log"; then
    cat "$compare_log" >&2 || true
    echo "compare.sh failed without reporting a regression" >&2
    exit 1
fi
if ! grep -q 'regressions: [1-9]' "$compare_log"; then
    cat "$compare_log" >&2 || true
    echo "compare.sh did not report a non-zero regression count" >&2
    exit 1
fi
rm -rf "$report_dir"

# Remove the whole per-invocation output directory (the report directory is
# inside it); the results parent and published snapshots are untouched.
rm -rf "$results_dir"
echo "benchmark smoke test passed" >&2
