#!/bin/sh
# Run the thread-scaling benchmark.
#
# For each thread value from BENCH_THREADS_FROM to BENCH_THREADS_TO it runs
# BENCH_WARMUP_RUNS unrecorded warm-ups, then BENCH_RUNS measured runs of
# dml_utils.run_migration_chunks, and appends one CSV row per measured run to
# results/<BENCH_CSV>. BENCH_CHUNK_BY selects the strategy; set
# BENCH_PARTITION_WISE=1 to run it inside the matching partitioned fixture
# instead (the range-partitioned bigint copy for primary_key/blocks, the
# hash-partitioned UUID copy for ordered_key). BENCH_SQL_TEMPLATE overrides the
# workload SQL for every strategy, and BENCH_WORKLOAD=noop selects the built-in
# near-free template; the workload name is recorded in the CSV. With
# BENCH_COLLECT_STATS=1 each measured run also appends planning, WAL, horizon,
# worker-snapshot-duration and migration-run lock-wait statistics to
# results/<BENCH_STATS_CSV> (a second CSV). The side sampler connects to
# BENCH_SAMPLER_DB (a different database in the same container) so its own
# queries are not counted in the benchmark database's pg_stat_statements totals.
# Results accumulate across invocations; pass --reset to start fresh CSVs. The CSVs are
# not locked, so run one sweep per results file at a time (give concurrent runs
# their own BENCH_RESULTS_DIR, as smoke.sh does). Format the timing CSV with
# report.sh.
#
# Usage: benchmark/run.sh [--reset]

set -eu

here="$(cd "$(dirname "$0")" && pwd)"
. "$here/config.env"
# Optional personal overrides, kept out of git (copy config.local.env.example).
# BENCH_IGNORE_LOCAL_CONFIG=1 skips them, so benchmark/smoke.sh is not affected
# by a developer's personal sweep.
if [ -f "$here/config.local.env" ] && [ "${BENCH_IGNORE_LOCAL_CONFIG:-0}" != 1 ]; then
    . "$here/config.local.env"
fi

# Derive and validate the effective configuration only now: doing it in config.env
# would ignore a config.local.env override (for example BENCH_PK_COLUMNS=4).
bench_derive
bench_validate || exit 2

# Validate the sweep before doing any work, so an invalid bound cannot silently
# skip the loops and still report success with an empty CSV.
require_non_negative() {
    case "$2" in
        ''|*[!0-9]*)
            echo "$1 must be a non-negative integer: $2" >&2
            exit 2
            ;;
    esac
}
require_positive() {
    require_non_negative "$1" "$2"
    [ "$2" -gt 0 ] || { echo "$1 must be positive: $2" >&2; exit 2; }
}
require_non_negative BENCH_WARMUP_RUNS "$BENCH_WARMUP_RUNS"
require_positive BENCH_RUNS "$BENCH_RUNS"
require_positive BENCH_CHUNK_SIZE "$BENCH_CHUNK_SIZE"
case "$BENCH_SYNCHRONOUS_COMMIT" in
    0|1) ;;
    *)
        echo "BENCH_SYNCHRONOUS_COMMIT must be 0 or 1: $BENCH_SYNCHRONOUS_COMMIT" >&2
        exit 2
        ;;
esac
require_positive BENCH_THREADS_FROM "$BENCH_THREADS_FROM"
require_non_negative BENCH_THREADS_TO "$BENCH_THREADS_TO"
[ "$BENCH_THREADS_FROM" -le "$BENCH_THREADS_TO" ] || {
    echo "BENCH_THREADS_FROM ($BENCH_THREADS_FROM) must not exceed BENCH_THREADS_TO ($BENCH_THREADS_TO)" >&2
    exit 2
}
# PostgreSQL folds an unquoted schema name to lower case, so compare the folded
# value while the statements below quote the exact configured name.
_bench_schema_lower="$(printf '%s' "$BENCH_SCHEMA" | tr 'A-Z' 'a-z')"
case "$_bench_schema_lower" in
    ''|public|pg_catalog|information_schema)
        echo "refusing to benchmark schema '$BENCH_SCHEMA'" >&2
        exit 2
        ;;
esac
unset _bench_schema_lower
case "$BENCH_ORDERED_INDEX" in
    ''|*[!a-z0-9_]*)
        echo "BENCH_ORDERED_INDEX must be a plain lowercase identifier: $BENCH_ORDERED_INDEX" >&2
        exit 2
        ;;
esac
case "$BENCH_PARTITIONED_ORDERED_INDEX" in
    ''|*[!a-z0-9_]*)
        echo "BENCH_PARTITIONED_ORDERED_INDEX must be a plain lowercase identifier: $BENCH_PARTITIONED_ORDERED_INDEX" >&2
        exit 2
        ;;
esac

# The chunk-size unit and source/target/workload are determined by the strategy.
case "$BENCH_CHUNK_BY" in
    primary_key)
        chunk_unit="rows"
        run_table="$BENCH_SOURCE_TABLE"
        run_target="$BENCH_TARGET_TABLE"
        run_sql="$BENCH_SQL"
        boundary_clause=""
        ;;
    ordered_key)
        chunk_unit="rows"
        run_table="$BENCH_ORDERED_SOURCE_TABLE"
        run_target="$BENCH_ORDERED_TARGET_TABLE"
        run_sql="$BENCH_ORDERED_SQL"
        # psql substitutes this raw (not quoted), so an empty value leaves the
        # call unchanged and the ordered variant adds the index parameter.
        boundary_clause=", i_boundary_key_index => '$BENCH_ORDERED_INDEX'"
        ;;
    blocks)
        chunk_unit="blocks"
        run_table="$BENCH_SOURCE_TABLE"
        run_target="$BENCH_TARGET_TABLE"
        run_sql="$BENCH_SQL"
        boundary_clause=""
        ;;
    *)
        echo "BENCH_CHUNK_BY must be primary_key, ordered_key or blocks: $BENCH_CHUNK_BY" >&2
        exit 2
        ;;
esac

# The partition-wise modifier runs the configured strategy inside each leaf of a
# partitioned fixture. primary_key/blocks use the range-partitioned bigint copy;
# ordered_key uses the hash-partitioned UUID copy and its own ordered index.
partition_wise=0
case "$BENCH_PARTITION_WISE" in
    0|no|false) ;;
    1|yes|true) partition_wise=1 ;;
    *)
        echo "BENCH_PARTITION_WISE must be 0/1 (or yes/no): $BENCH_PARTITION_WISE" >&2
        exit 2
        ;;
esac
partition_clause=""
partition_flag="no"
if [ "$partition_wise" = 1 ]; then
    partition_clause=", i_partition_wise => true"
    partition_flag="yes"
    case "$BENCH_CHUNK_BY" in
        primary_key|blocks)
            run_table="$BENCH_PARTITIONED_SOURCE_TABLE"
            run_target="$BENCH_PARTITIONED_TARGET_TABLE"
            run_sql="$BENCH_PARTITIONED_SQL"
            ;;
        ordered_key)
            run_table="$BENCH_PARTITIONED_ORDERED_SOURCE_TABLE"
            run_target="$BENCH_PARTITIONED_ORDERED_TARGET_TABLE"
            run_sql="$BENCH_PARTITIONED_ORDERED_SQL"
            boundary_clause=", i_boundary_key_index => '$BENCH_PARTITIONED_ORDERED_INDEX'"
            ;;
    esac
fi

# A generic template override wins over the strategy-specific default INSERT
# templates (including the ordered and partition-wise ones).
if [ -n "$BENCH_SQL_TEMPLATE" ]; then
    run_sql="$BENCH_SQL_TEMPLATE"
fi

# Pattern used to select the chunk statements from pg_stat_statements. An
# explicit BENCH_CHUNK_QUERY_PATTERN override wins; otherwise the default
# INSERT templates name the throwaway target table, and the noop template has
# no target and is a SELECT against the driving source table (pg_stat_statements
# normalizes its literal `false` to a parameter, so match the SELECT and source
# table instead). Escape `_` because identifiers may contain it and `_` is a
# LIKE wildcard; warn when a custom template does not mention the table the
# derived pattern searches for, since its chunk stats would silently be zero.
escape_like_pattern() {
    printf '%s' "$1" | sed 's/_/\\_/g'
}
if [ -n "${BENCH_CHUNK_QUERY_PATTERN:-}" ]; then
    chunk_query_pattern="$BENCH_CHUNK_QUERY_PATTERN"
else
    if [ "$BENCH_WORKLOAD" = "noop" ]; then
        pattern_table="$run_table"
        chunk_query_pattern="SELECT %$(escape_like_pattern "$pattern_table")%"
    else
        pattern_table="$run_target"
        chunk_query_pattern="%$(escape_like_pattern "$pattern_table")%"
    fi
    if [ "$BENCH_WORKLOAD" != "noop" ]; then
        case "$run_sql" in
            *"$pattern_table"*) ;;
            *)
                echo "warning: effective workload SQL does not mention $pattern_table; the derived pg_stat_statements chunk pattern may match nothing (set BENCH_CHUNK_QUERY_PATTERN to override it)" >&2
                ;;
        esac
    fi
fi

# The key column names, joined by '+' so a report group key has no spaces.
if [ "$BENCH_CHUNK_BY" = ordered_key ]; then
    pk_columns_csv="created_at+id"
else
    pk_columns_csv=""
    _pk_i=0
    while [ "$_pk_i" -lt "$BENCH_PK_COLUMNS" ]; do
        _pk_i=$((_pk_i + 1))
        pk_columns_csv="${pk_columns_csv:+$pk_columns_csv+}k$_pk_i"
    done
fi

usage() {
    echo "usage: $0 [--reset]" >&2
    echo "  --reset starts a fresh results CSV; to recreate the benchmark" >&2
    echo "  database, run ./setup.sh [--refresh] instead." >&2
}

reset=0
for arg in "$@"; do
    case "$arg" in
        --reset) reset=1 ;;
        -h|--help) usage; exit 0 ;;
        *)
            echo "unknown argument: $arg" >&2
            echo "  to recreate the benchmark database, run ./setup.sh --refresh" >&2
            usage
            exit 2
            ;;
    esac
done

command -v docker >/dev/null 2>&1 || {
    echo "docker is required but was not found on PATH" >&2
    exit 1
}

if ! docker inspect "$BENCH_CONTAINER" >/dev/null 2>&1 \
    || [ "$(docker inspect -f '{{.State.Running}}' "$BENCH_CONTAINER" 2>/dev/null)" != "true" ]; then
    echo "benchmark container $BENCH_CONTAINER is not running; run benchmark/setup.sh first" >&2
    exit 1
fi

results_dir="$here/$BENCH_RESULTS_DIR"
csv="$results_dir/$BENCH_CSV"
stats_csv="$results_dir/$BENCH_STATS_CSV"
timing_header='strategy,chunk_unit,chunk_size,threads,run,chunks,range_seconds,chunk_seconds,total_seconds,pk_columns,partition_wise,workload'
stats_header='strategy,chunk_unit,chunk_size,threads,run,workload,partition_wise,pk_columns,total_plans,total_plan_time,total_calls,chunk_plans,chunk_plan_time,chunk_calls,wal_records,wal_bytes,wal_sync,max_xmin_age,max_worker_snapshot_ms,max_worker_lock_waiters,migration_run_lock_wait_samples,max_migration_run_lock_waiters'
mkdir -p "$results_dir"
if [ "$reset" = 1 ] || [ ! -s "$csv" ]; then
    printf '%s\n' "$timing_header" > "$csv"
else
    existing_csv_header="$(head -n 1 "$csv")"
    if [ "$existing_csv_header" != "$timing_header" ]; then
        echo "existing CSV $csv has an incompatible header; use --reset or a new BENCH_CSV" >&2
        exit 2
    fi
fi
if [ "$BENCH_COLLECT_STATS" = 1 ]; then
    if [ "$reset" = 1 ] || [ ! -s "$stats_csv" ]; then
        printf '%s\n' "$stats_header" > "$stats_csv"
    else
        existing_stats_header="$(head -n 1 "$stats_csv")"
        if [ "$existing_stats_header" != "$stats_header" ]; then
            echo "existing stats CSV $stats_csv has an incompatible header; use --reset or a new BENCH_STATS_CSV" >&2
            exit 2
        fi
    fi
elif [ "$reset" = 1 ]; then
    rm -f "$stats_csv"
fi

psql_run() {
    docker exec "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" "$@"
}
# psql -c does not interpolate :variables, so the parameterised statements are
# fed on stdin with -f -.
psql_stdin() {
    docker exec -i "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" "$@"
}
# The sampler reads cluster-wide pg_stat_activity/pg_locks from another database
# in the same container, so its plans/calls never enter the benchmark database's
# pg_stat_statements. psql does not interpolate :variables in -c strings, so
# callers stream SQL on stdin with -f -.
psql_sampler() {
    docker exec -i "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_SAMPLER_DB" "$@"
}

# A background migration CALL must never be left running when sampling fails or
# the script is interrupted: stop_active_run_call waits for the in-flight CALL
# before exiting, and the signal traps route INT/TERM through the same cleanup.
active_run_pid=""
stop_active_run_call() {
    if [ -n "$active_run_pid" ]; then
        _stop_run_pid="$active_run_pid"
        active_run_pid=""
        wait "$_stop_run_pid" 2>/dev/null || true
        unset _stop_run_pid
    fi
}
handle_signal() {
    trap - INT TERM EXIT
    stop_active_run_call
    exit "$1"
}
trap 'stop_active_run_call' EXIT
trap 'handle_signal 130' INT
trap 'handle_signal 143' TERM

migration_run_oid=""
if [ "$BENCH_COLLECT_STATS" = 1 ]; then
    if ! psql_sampler -At -v ON_ERROR_STOP=1 -c 'SELECT 1' >/dev/null; then
        echo "sampler database $BENCH_SAMPLER_DB is not reachable; set BENCH_SAMPLER_DB to an existing database other than $BENCH_DB" >&2
        exit 2
    fi
    # Resolve the target table OID once in the benchmark database so the sampler
    # in a different database can still match pg_locks rows for migration_run.
    migration_run_oid="$(psql_run -At -v ON_ERROR_STOP=1 \
        -c "SELECT 'dml_utils_data.migration_run'::pg_catalog.regclass::oid")"
    case "$migration_run_oid" in
        ''|*[!0-9]*)
            echo "could not resolve dml_utils_data.migration_run oid: '$migration_run_oid'" >&2
            exit 2
            ;;
    esac
fi

# A measurement is exactly four comma-separated numeric fields. A missing run
# row, a duplicate label (several rows) or a NULL timing must fail loudly rather
# than silently corrupting the CSV.
validate_numeric_row() {
    _v_nr_expected="$1"
    _v_nr_row="$2"
    case "$_v_nr_row" in
        *'
'*) return 1 ;;
    esac
    _v_nr_old_ifs=$IFS
    IFS=,
    # Disable globbing while splitting: a field such as * must stay a field.
    set -f
    # shellcheck disable=SC2086
    set -- $_v_nr_row
    set +f
    IFS=$_v_nr_old_ifs
    [ "$#" -eq "$_v_nr_expected" ] || return 1
    for _v_nr_field in "$@"; do
        # A plain decimal: digits with at most one dot, no exponent, sign or
        # whitespace. psql prints timings this way; anything else means the row
        # was not produced by the measurement query.
        case "$_v_nr_field" in
            ''|.*|*.|*[!0-9.]*|*.*.*) return 1 ;;
        esac
    done
}

# Runs the migration CALL for the current run_once invocation. It is a function
# so stats collection can start it in the background and sample the horizon
# while it is active.
run_migration_call() {
    psql_stdin -q -v ON_ERROR_STOP=1 \
        -v sql="$run_sql" \
        -v schema="$BENCH_SCHEMA" \
        -v table="$run_table" \
        -v label="$label" \
        -v chunk="$BENCH_CHUNK_SIZE" \
        -v threads="$threads" \
        -v chunk_by="$BENCH_CHUNK_BY" \
        -v boundary_clause="$boundary_clause" \
        -v partition_clause="$partition_clause" \
        -v synchronous_commit="$(if [ "$BENCH_SYNCHRONOUS_COMMIT" = 1 ]; then echo true; else echo false; fi)" \
        -f - >/dev/null <<'SQL'
SET pg_background.max_workers = :threads;
CALL dml_utils.run_migration_chunks(
    i_sql_text => :'sql',
    i_driving_table_schema_name => :'schema',
    i_driving_table_name => :'table',
    i_label => :'label',
    i_chunk_size => :'chunk',
    i_threads => :'threads',
    i_chunk_by => :'chunk_by' :boundary_clause :partition_clause,
    i_synchronous_commit => :'synchronous_commit'::boolean);
SQL
}

# One cheap side-loop sample of the active benchmark workers: maximum
# backend_xmin age, maximum active pg_background transaction wall-clock duration
# in milliseconds, total lock-waiting workers, and workers waiting specifically
# on the migration_run row (ungranted tuple lock or a transactionid wait whose
# blocker holds a migration_run row/relation lock).
sample_stats() {
    psql_sampler -At -F'|' -q -v ON_ERROR_STOP=1 \
        -v bench_db="$BENCH_DB" \
        -v migration_run_oid="$migration_run_oid" -f - <<'SQL'
        SELECT coalesce(max(pg_catalog.age(a.backend_xmin)), 0),
               coalesce(max(CASE
                                WHEN a.xact_start IS NOT NULL
                                    THEN pg_catalog.round(
                                            pg_catalog.date_part('epoch',
                                                pg_catalog.clock_timestamp() - a.xact_start)::numeric
                                                * 1000,
                                            3)
                            END), 0),
               (SELECT count(*)
                FROM pg_catalog.pg_stat_activity AS w
                WHERE w.backend_type = 'pg_background'
                  AND w.datname = :'bench_db'
                  AND w.application_name LIKE 'dml_utils run % worker %'
                  AND w.wait_event_type = 'Lock'),
               (SELECT count(*)
                FROM pg_catalog.pg_stat_activity AS w
                WHERE w.backend_type = 'pg_background'
                  AND w.datname = :'bench_db'
                  AND w.application_name LIKE 'dml_utils run % worker %'
                  AND w.wait_event_type = 'Lock'
                  AND (
                      EXISTS (SELECT 1
                              FROM pg_catalog.pg_locks AS l
                              WHERE l.pid = w.pid
                                AND NOT l.granted
                                AND l.locktype = 'tuple'
                                AND l.relation = :'migration_run_oid'::oid)
                      OR (w.wait_event = 'transactionid'
                          AND EXISTS (SELECT 1
                                      FROM pg_catalog.pg_locks AS bl
                                      WHERE bl.pid = ANY (pg_catalog.pg_blocking_pids(w.pid))
                                        AND bl.granted
                                        AND ((bl.locktype = 'relation'
                                              AND bl.relation = :'migration_run_oid'::oid
                                              AND bl.mode = 'RowExclusiveLock')
                                             OR (bl.locktype = 'tuple'
                                                 AND bl.relation = :'migration_run_oid'::oid))))
                  ))
        FROM pg_catalog.pg_stat_activity AS a
        WHERE a.backend_type = 'pg_background'
          AND a.datname = :'bench_db'
          AND a.application_name LIKE 'dml_utils run % worker %'
SQL
}

# run_once <threads> <kind> <run_no> <record:0|1>
run_once() {
    threads="$1"
    kind="$2"
    run_no="$3"
    record="$4"
    max_xmin_age=0
    max_worker_snapshot_ms=0
    max_worker_lock_waiters=0
    migration_run_lock_wait_samples=0
    max_migration_run_lock_waiters=0

    # date +%s is POSIX; %N is GNU-only and degenerates to a literal N on BSD,
    # which made repeated sweeps reuse labels. The PID separates invocations.
    label="bench-${threads}-${kind}-${run_no}-$(date +%s)-$$"

    if [ "$BENCH_TRUNCATE_TARGET" = 1 ]; then
        psql_run -q -v ON_ERROR_STOP=1 \
            -c "TRUNCATE \"${BENCH_SCHEMA}\".\"${run_target}\""
    fi

    collect_stats=0
    if [ "$BENCH_COLLECT_STATS" = 1 ] && [ "$record" = 1 ]; then
        collect_stats=1
        # Reset WAL first and pg_stat_statements last, so the reset statement
        # itself is not counted among the measured run's statements.
        psql_run -q -v ON_ERROR_STOP=1 \
            -c "SELECT pg_stat_reset_shared('wal'); SELECT pg_stat_statements_reset();" \
            >/dev/null
    fi

    # pg_background caps concurrent workers per session at
    # pg_background.max_workers (16 by default), independently of the server's
    # max_worker_processes, so raise it to this run's thread count before
    # launching the workers. It is a user-settable GUC, so this needs no server
    # change.
    if [ "$collect_stats" = 1 ]; then
        run_migration_call &
        run_pid=$!
        active_run_pid="$run_pid"
        while kill -0 "$run_pid" 2>/dev/null; do
            sample_status=0
            sample="$(sample_stats)" || sample_status=$?
            if [ "$sample_status" -ne 0 ]; then
                echo "stats sampler failed (exit $sample_status); see the diagnostic above" >&2
                stop_active_run_call
                exit 1
            fi
            old_ifs=$IFS
            IFS='|'
            set -f
            # shellcheck disable=SC2086
            set -- $sample
            set +f
            IFS=$old_ifs
            if [ "$#" -ne 4 ]; then
                echo "stats sample was not four pipe-separated fields: '$sample'" >&2
                stop_active_run_call
                exit 1
            fi
            sample_xmin="$1"
            sample_snapshot="$2"
            sample_lock_waiters="$3"
            sample_run_waiters="$4"
            for sample_count in "$sample_xmin" "$sample_lock_waiters" "$sample_run_waiters"; do
                case "$sample_count" in
                    ''|*[!0-9]*)
                        echo "stats sample counts were not non-negative integers: '$sample'" >&2
                        stop_active_run_call
                        exit 1
                        ;;
                esac
            done
            case "$sample_snapshot" in
                ''|.*|*.|*[!0-9.]*|*.*.*)
                    echo "worker snapshot sample was not a non-negative number: '$sample_snapshot'" >&2
                    stop_active_run_call
                    exit 1
                    ;;
            esac
            if [ "$sample_xmin" -gt "$max_xmin_age" ]; then
                max_xmin_age="$sample_xmin"
            fi
            if awk -v new="$sample_snapshot" -v current="$max_worker_snapshot_ms" \
                'BEGIN { exit !(new + 0 > current + 0) }'; then
                max_worker_snapshot_ms="$sample_snapshot"
            fi
            if [ "$sample_lock_waiters" -gt "$max_worker_lock_waiters" ]; then
                max_worker_lock_waiters="$sample_lock_waiters"
            fi
            if [ "$sample_run_waiters" -gt 0 ]; then
                migration_run_lock_wait_samples=$((migration_run_lock_wait_samples + 1))
                if [ "$sample_run_waiters" -gt "$max_migration_run_lock_waiters" ]; then
                    max_migration_run_lock_waiters="$sample_run_waiters"
                fi
            fi
            sleep 0.2
        done
        wait_status=0
        wait "$run_pid" || wait_status=$?
        active_run_pid=""
        if [ "$wait_status" -ne 0 ]; then
            exit "$wait_status"
        fi
    else
        run_migration_call
    fi

    # Snapshot pg_stat_statements before the timing measurement query, and
    # exclude control queries that mention pg_stat_statements themselves, so
    # the statistics totals describe the migration work rather than this
    # harness's own reads.
    if [ "$collect_stats" = 1 ]; then
        stats_row="$(psql_stdin -At -F, -v ON_ERROR_STOP=1 \
            -v chunk_pattern="$chunk_query_pattern" -f - <<'SQL'
WITH pss AS (
    SELECT coalesce(sum(s.plans), 0)::bigint AS total_plans,
           coalesce(round(sum(s.total_plan_time)::numeric, 3), 0) AS total_plan_time,
           coalesce(sum(s.calls), 0)::bigint AS total_calls,
           coalesce(sum(s.plans) FILTER (WHERE s.query LIKE :'chunk_pattern'), 0)::bigint AS chunk_plans,
           coalesce(round(sum(s.total_plan_time) FILTER (WHERE s.query LIKE :'chunk_pattern')::numeric, 3), 0) AS chunk_plan_time,
           coalesce(sum(s.calls) FILTER (WHERE s.query LIKE :'chunk_pattern'), 0)::bigint AS chunk_calls
    FROM public.pg_stat_statements AS s
    WHERE s.dbid = (SELECT d.oid
                    FROM pg_catalog.pg_database AS d
                    WHERE d.datname = pg_catalog.current_database())
      AND s.query NOT LIKE '%pg_stat_statements%'
)
SELECT p.total_plans,
       p.total_plan_time,
       p.total_calls,
       p.chunk_plans,
       p.chunk_plan_time,
       p.chunk_calls,
       w.wal_records,
       w.wal_bytes,
       w.wal_sync
FROM pss AS p
CROSS JOIN pg_catalog.pg_stat_wal AS w;
SQL
)"
        if ! validate_numeric_row 9 "$stats_row"; then
            echo "stats for label $label are not nine numeric fields: $stats_row" >&2
            exit 1
        fi
    fi

    # chunks, range_seconds, chunk_seconds, total_seconds. The chunk count is the
    # boundary count minus the terminal boundary.
    row="$(psql_stdin -At -F, -v ON_ERROR_STOP=1 -v label="$label" -f - <<'SQL'
SELECT (SELECT count(*) - 1
        FROM dml_utils_data.migration_boundary AS b
        JOIN dml_utils_data.migration_run AS r ON r.run_id = b.run_id
        WHERE r.label = :'label'),
       EXTRACT(EPOCH FROM (boundaries_calculated_at - started_at)),
       EXTRACT(EPOCH FROM (completed_at - boundaries_calculated_at)),
       EXTRACT(EPOCH FROM (completed_at - started_at))
FROM dml_utils_data.migration_run
WHERE label = :'label';
SQL
)"

    if ! validate_numeric_row 4 "$row"; then
        echo "measurement for label $label is not four numeric fields: $row" >&2
        exit 1
    fi

    if [ "$record" = 1 ]; then
        printf '%s,%s,%s,%s,%s,%s,%s,%s,%s\n' "$BENCH_CHUNK_BY" "$chunk_unit" "$BENCH_CHUNK_SIZE" "$threads" "$run_no" "$row" "$pk_columns_csv" "$partition_flag" "$BENCH_WORKLOAD" >> "$csv"
        if [ "$collect_stats" = 1 ]; then
            printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n' "$BENCH_CHUNK_BY" "$chunk_unit" "$BENCH_CHUNK_SIZE" "$threads" "$run_no" "$BENCH_WORKLOAD" "$partition_flag" "$pk_columns_csv" "$stats_row" "$max_xmin_age" "$max_worker_snapshot_ms" "$max_worker_lock_waiters" "$migration_run_lock_wait_samples" "$max_migration_run_lock_waiters" >> "$stats_csv"
        fi
        echo "strategy=$BENCH_CHUNK_BY workload=$BENCH_WORKLOAD partition_wise=$partition_flag threads=$threads run=$run_no chunks=$(printf '%s' "$row" | cut -d, -f1) range=$(printf '%s' "$row" | cut -d, -f2)s chunk=$(printf '%s' "$row" | cut -d, -f3)s total=$(printf '%s' "$row" | cut -d, -f4)s" >&2
    else
        echo "strategy=$BENCH_CHUNK_BY workload=$BENCH_WORKLOAD partition_wise=$partition_flag threads=$threads warmup=$run_no done" >&2
    fi
}

# Report the dataset the sweep runs against.
src_rows="$(psql_run -At -v ON_ERROR_STOP=1 \
    -c "SELECT count(*) FROM \"${BENCH_SCHEMA}\".\"${run_table}\"")"
if [ "$BENCH_CHUNK_BY" = ordered_key ]; then
    key_desc="ordered key ${pk_columns_csv}"
else
    key_desc="${BENCH_PK_COLUMNS} pk column(s)"
fi
echo "sweep: strategy=${BENCH_CHUNK_BY} (${chunk_unit}), workload=${BENCH_WORKLOAD}, partition_wise=${partition_flag}, ${key_desc}, ${src_rows} rows, threads ${BENCH_THREADS_FROM}..${BENCH_THREADS_TO}, ${BENCH_RUNS} measured + ${BENCH_WARMUP_RUNS} warm-up run(s) each" >&2
threads="$BENCH_THREADS_FROM"
while [ "$threads" -le "$BENCH_THREADS_TO" ]; do
    warmup=1
    while [ "$warmup" -le "$BENCH_WARMUP_RUNS" ]; do
        run_once "$threads" warmup "$warmup" 0
        warmup=$((warmup + 1))
    done
    run_no=1
    while [ "$run_no" -le "$BENCH_RUNS" ]; do
        run_once "$threads" run "$run_no" 1
        run_no=$((run_no + 1))
    done
    threads=$((threads + 1))
done

echo "results appended to $csv" >&2
if [ "$BENCH_COLLECT_STATS" = 1 ]; then
    echo "statistics appended to $stats_csv" >&2
fi
