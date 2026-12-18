#!/bin/sh
# Format the accumulated benchmark results into a readable Markdown page.
#
# Reads results/<BENCH_CSV> (written by run.sh), captures the hardware and the
# PostgreSQL settings used, and writes results/<BENCH_REPORT>. The results are
# grouped by the chunking strategy, chunk unit, key, chunk size, partition-wise
# flag and workload recorded in each row, with one table and one SVG chart per
# group. Older CSVs without the workload column are treated as workload=insert.
# Re-runnable: it only reads the CSV, so the report can be regenerated at any
# time.
#
# Usage: benchmark/report.sh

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

results_dir="$here/$BENCH_RESULTS_DIR"
csv="$results_dir/$BENCH_CSV"
report="$results_dir/$BENCH_REPORT"

if [ ! -f "$csv" ]; then
    echo "no results at $csv; run benchmark/run.sh first" >&2
    exit 1
fi

# The report reads the CSV positionally, so a header that is not the shape this
# version writes would silently shift every field. Accept the current 12-column
# header (with workload), the 11-column one without workload, and the older
# 10-column one (no partition_wise); a missing workload is treated as insert.
# Reject anything else instead of producing a plausible-looking wrong report.
csv_header="$(head -n 1 "$csv")"
expected_fields=""
case "$csv_header" in
    'strategy,chunk_unit,chunk_size,threads,run,chunks,range_seconds,chunk_seconds,total_seconds,pk_columns,partition_wise,workload')
        expected_fields=12
        ;;
    'strategy,chunk_unit,chunk_size,threads,run,chunks,range_seconds,chunk_seconds,total_seconds,pk_columns,partition_wise')
        expected_fields=11
        ;;
    'strategy,chunk_unit,chunk_size,threads,run,chunks,range_seconds,chunk_seconds,total_seconds,pk_columns')
        expected_fields=10
        ;;
    *)
        echo "unexpected CSV header in $csv; regenerate it with benchmark/run.sh --reset" >&2
        exit 2
        ;;
esac
# Every data row is also read positionally, so a ragged or non-numeric row must
# fail instead of shifting columns or coalescing a thread count to 0.
bad_row="$(awk -F, -v n="$expected_fields" '
    NR == 1 { next }
    /^[[:space:]]*$/ { next }
    {
        if (NF != n || $0 ~ /\r/) {
            print NR ": wrong field count or CR" > "/dev/stderr"
            print NR
            exit
        }
        for (i = 3; i <= 9; i++) {
            if ($i !~ /^[0-9]+(\.[0-9]+)?$/) {
                print NR ": non-numeric field " i > "/dev/stderr"
                print NR
                exit
            }
        }
        if ($1 == "" || $2 == "" || $10 == "") {
            print NR ": empty key field" > "/dev/stderr"
            print NR
            exit
        }
    }' "$csv")"
[ -z "$bad_row" ] || {
    echo "malformed CSV row $bad_row in $csv" >&2
    exit 2
}

mkdir -p "$results_dir"

# --- Hardware and software --------------------------------------------------
hardware_file="$results_dir/hardware.txt"
{
    echo "captured: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "host: $(hostname 2>/dev/null || echo unknown)"
    echo
    uname -a
    echo
    if command -v lscpu >/dev/null 2>&1; then lscpu; fi
    echo
    echo "nproc: $(nproc 2>/dev/null || echo unknown)"
    echo
    if command -v free >/dev/null 2>&1; then free -h; fi
    echo
    if command -v df >/dev/null 2>&1; then df -h "$here"; fi
    echo
    if command -v docker >/dev/null 2>&1; then
        docker version --format 'docker client {{.Client.Version}} / server {{.Server.Version}}' 2>/dev/null || true
    fi
} > "$hardware_file" 2>&1

# --- PostgreSQL settings ----------------------------------------------------
settings_file="$results_dir/postgres-settings.txt"
if command -v docker >/dev/null 2>&1 \
    && [ "$(docker inspect -f '{{.State.Running}}' "$BENCH_CONTAINER" 2>/dev/null)" = "true" ]; then
    settings_err="$results_dir/.settings.err"
    if ! docker exec "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" -P pager=off -c "
        SELECT name, setting, coalesce(unit, '') AS unit
        FROM pg_settings
        WHERE name IN ('server_version', 'max_worker_processes', 'shared_buffers',
                       'max_connections', 'work_mem', 'maintenance_work_mem',
                       'effective_cache_size', 'wal_level', 'fsync',
                       'synchronous_commit', 'full_page_writes', 'autovacuum',
                       'checkpoint_timeout', 'random_page_cost', 'seq_page_cost')
        ORDER BY name" > "$settings_file" 2>"$settings_err"; then
        echo "(settings capture failed; settings unavailable)" > "$settings_file"
        cat "$settings_err" >&2 || true
    fi
    rm -f "$settings_err"
else
    echo "(benchmark container not running; settings unavailable)" > "$settings_file"
fi

# --- Dataset ----------------------------------------------------------------
# Rows and blocks of the source table, if the container is running.
dataset_file="$results_dir/dataset.txt"
if command -v docker >/dev/null 2>&1 \
    && [ "$(docker inspect -f '{{.State.Running}}' "$BENCH_CONTAINER" 2>/dev/null)" = "true" ]; then
    q_source="\"$BENCH_SCHEMA\".\"$BENCH_SOURCE_TABLE\""
    q_ordered="\"$BENCH_SCHEMA\".\"$BENCH_ORDERED_SOURCE_TABLE\""
    q_partitioned="\"$BENCH_SCHEMA\".\"$BENCH_PARTITIONED_SOURCE_TABLE\""
    q_partitioned_ordered="\"$BENCH_SCHEMA\".\"$BENCH_PARTITIONED_ORDERED_SOURCE_TABLE\""
    reg_source="'\"$BENCH_SCHEMA\".\"$BENCH_SOURCE_TABLE\"'::regclass"
    reg_partitioned="'\"$BENCH_SCHEMA\".\"$BENCH_PARTITIONED_SOURCE_TABLE\"'::regclass"
    dataset_err="$results_dir/.dataset.err"
    if ! docker exec "$BENCH_CONTAINER" psql -U "$BENCH_DB_USER" -d "$BENCH_DB" -At -F' | ' -c "
        SELECT 'rows', count(*)::text FROM $q_source
        UNION ALL
        SELECT 'blocks', (pg_relation_size($reg_source)
                          / current_setting('block_size')::bigint)::text
        UNION ALL
        SELECT 'ordered_rows', count(*)::text FROM $q_ordered
        UNION ALL
        SELECT 'partitioned_rows', count(*)::text FROM $q_partitioned
        UNION ALL
        SELECT 'partitioned_ordered_rows', count(*)::text FROM $q_partitioned_ordered
        UNION ALL
        SELECT 'partitioned_blocks',
               ((SELECT coalesce(sum(pg_relation_size(leaf.relid)), 0)::bigint
                 FROM pg_partition_tree($reg_partitioned) AS leaf
                 WHERE leaf.isleaf) / current_setting('block_size')::bigint)::text
        UNION ALL
        SELECT 'partitioned_leaves', count(*)::text
        FROM pg_partition_tree($reg_partitioned)
        WHERE isleaf
        ORDER BY 1" > "$dataset_file" 2>"$dataset_err"; then
        echo "(dataset capture failed; dataset unavailable)" > "$dataset_file"
        cat "$dataset_err" >&2 || true
    fi
    rm -f "$dataset_err"
else
    echo "(benchmark container not running; dataset unavailable)" > "$dataset_file"
fi

# Source rows/blocks, for the per-chunk averages (empty when unavailable).
src_rows="$(awk -F'|' '{ gsub(/ /, "", $1); if ($1 == "rows") { gsub(/ /, "", $2); print $2 } }' \
    "$dataset_file" 2>/dev/null || true)"
src_blocks="$(awk -F'|' '{ gsub(/ /, "", $1); if ($1 == "blocks") { gsub(/ /, "", $2); print $2 } }' \
    "$dataset_file" 2>/dev/null || true)"
ordered_rows="$(awk -F'|' '{ gsub(/ /, "", $1); if ($1 == "ordered_rows") { gsub(/ /, "", $2); print $2 } }' \
    "$dataset_file" 2>/dev/null || true)"
partitioned_rows="$(awk -F'|' '{ gsub(/ /, "", $1); if ($1 == "partitioned_rows") { gsub(/ /, "", $2); print $2 } }' \
    "$dataset_file" 2>/dev/null || true)"
partitioned_ordered_rows="$(awk -F'|' '{ gsub(/ /, "", $1); if ($1 == "partitioned_ordered_rows") { gsub(/ /, "", $2); print $2 } }' \
    "$dataset_file" 2>/dev/null || true)"
partitioned_blocks="$(awk -F'|' '{ gsub(/ /, "", $1); if ($1 == "partitioned_blocks") { gsub(/ /, "", $2); print $2 } }' \
    "$dataset_file" 2>/dev/null || true)"

# --- Group validation and filenames -----------------------------------------
# One group per (strategy, chunk unit, chunk size, key columns, partition-wise,
# workload). Older CSVs have no partition_wise or workload column, so an absent
# partition_wise counts as "no" and an absent workload as "insert".
# Tab-separated, so a field cannot be split or glob-expanded. The CSV is an
# input file that can be edited or come from an older version, so validate the
# extracted fields before they become a filename. Strategy, unit and key exclude
# "-" so the separator in the SVG filename is unambiguous; the workload keeps
# its allowed "-" after the fixed -workload- marker.
report_group_svg() {
    _rg_s="$1"
    _rg_unit="$2"
    _rg_cs="$3"
    _rg_pk="$4"
    _rg_pw="$5"
    _rg_w="$6"
    group_svg_basename=""
    case "$_rg_s" in ''|*[!A-Za-z0-9_]*) return 1 ;; esac
    case "$_rg_unit" in ''|*[!A-Za-z0-9_]*) return 1 ;; esac
    case "$_rg_cs" in ''|*[!0-9]*) return 1 ;; esac
    case "$_rg_pk" in ''|*[!A-Za-z0-9_+]*) return 1 ;; esac
    case "$_rg_pw" in yes|no) ;; *) return 1 ;; esac
    case "$_rg_w" in ''|*[!A-Za-z0-9_-]*) return 1 ;; esac
    _rg_suffix=""
    if [ "$_rg_pw" = yes ]; then
        _rg_suffix="-partitioned"
    fi
    _rg_workload_suffix=""
    if [ "$_rg_w" != insert ]; then
        _rg_workload_suffix="-workload-${_rg_w}"
    fi
    group_svg_basename="report-${_rg_s}${_rg_suffix}-${_rg_unit}-${_rg_cs}-${_rg_pk}${_rg_workload_suffix}.svg"
    unset _rg_s _rg_unit _rg_cs _rg_pk _rg_pw _rg_w _rg_suffix _rg_workload_suffix
    return 0
}

# --- Per-strategy charts ----------------------------------------------------
groups="$(awk -F, 'NR > 1 && $1 != "" { pw = ($11 == "yes") ? "yes" : "no"; w = ($12 == "" ? "insert" : $12); print $1 "\t" $2 "\t" $3 "\t" $10 "\t" pw "\t" w }' "$csv" | sort -u)"
printf '%s\n' "$groups" | while IFS="$(printf '\t')" read -r s unit cs pk pw w; do
    [ -n "$s" ] && [ -n "$unit" ] && [ -n "$cs" ] && [ -n "$pk" ] && [ -n "$pw" ] && [ -n "$w" ] || continue
    if ! report_group_svg "$s" "$unit" "$cs" "$pk" "$pw" "$w"; then
        echo "skipping malformed result group: $s/$unit/$cs/$pk/$pw/$w" >&2
        continue
    fi
    svg="$results_dir/$group_svg_basename"
    tmp_svg="$svg.tmp.$$"
    if ! awk -v strategy="$s" -v chunk_unit="$unit" -v chunk_size="$cs" -v pk_columns="$pk" -v partition_wise="$pw" -v workload="$w" \
        -f "$here/chart.awk" "$csv" > "$tmp_svg"; then
        rm -f "$tmp_svg"
        echo "failed to render chart for $s/$unit/$cs/$pk/$pw/$w" >&2
        exit 1
    fi
    mv "$tmp_svg" "$svg"
done

# --- Report -----------------------------------------------------------------
# Generate into a temporary file and move it into place, so a failure part-way
# through generation leaves the previous report intact instead of truncating it.
report_tmp="$report.tmp.$$"
trap 'rm -f "$report_tmp"' EXIT
{
    echo "# Chunked migration thread-scaling benchmark"
    echo
    echo "Generated: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo
    echo "This page is generated by \`benchmark/report.sh\` from"
    echo "\`$BENCH_RESULTS_DIR/$BENCH_CSV\`. Re-run it after more runs to refresh"
    echo "the means; the CSV accumulates across invocations of \`run.sh\`. The"
    echo "results are grouped by the chunking strategy, chunk unit, key, chunk size,"
    echo "partition-wise flag and workload recorded in each row."
    echo
    echo "## Configuration"
    echo
    echo "| parameter | value |"
    echo "| --- | --- |"
    echo "| image | \`$BENCH_IMAGE\` |"
    echo "| source table | \`$BENCH_SCHEMA.$BENCH_SOURCE_TABLE\` |"
    echo "| target table | \`$BENCH_SCHEMA.$BENCH_TARGET_TABLE\` |"
    echo "| ordered source table | \`$BENCH_SCHEMA.$BENCH_ORDERED_SOURCE_TABLE\` |"
    echo "| ordered target table | \`$BENCH_SCHEMA.$BENCH_ORDERED_TARGET_TABLE\` |"
    echo "| ordered key index | \`$BENCH_ORDERED_INDEX\` |"
    echo "| partitioned source table | \`$BENCH_SCHEMA.$BENCH_PARTITIONED_SOURCE_TABLE\` |"
    echo "| partitioned target table | \`$BENCH_SCHEMA.$BENCH_PARTITIONED_TARGET_TABLE\` |"
    echo "| partitioned ordered source table | \`$BENCH_SCHEMA.$BENCH_PARTITIONED_ORDERED_SOURCE_TABLE\` |"
    echo "| partitioned ordered target table | \`$BENCH_SCHEMA.$BENCH_PARTITIONED_ORDERED_TARGET_TABLE\` |"
    echo "| partitioned ordered key index | \`$BENCH_PARTITIONED_ORDERED_INDEX\` |"
    echo "| partitioned leaves | $BENCH_PARTITIONED_LEAVES |"
    echo "| rows | $BENCH_ROWS |"
    echo "| chunk_by (current config) | \`$BENCH_CHUNK_BY\` |"
    echo "| partition_wise (current config) | \`$BENCH_PARTITION_WISE\` |"
    echo "| synchronous_commit (current config) | $(if [ "$BENCH_SYNCHRONOUS_COMMIT" = 1 ]; then echo on; else echo off; fi) (BENCH_SYNCHRONOUS_COMMIT=$BENCH_SYNCHRONOUS_COMMIT) |"
    echo "| chunk size | $BENCH_CHUNK_SIZE (rows for primary_key and ordered_key, blocks for blocks) |"
    echo "| threads | $BENCH_THREADS_FROM .. $BENCH_THREADS_TO |"
    echo "| measured runs per thread | $BENCH_RUNS |"
    echo "| warm-up runs per thread | $BENCH_WARMUP_RUNS |"
    echo "| truncate target each run | $BENCH_TRUNCATE_TARGET |"
    echo "| max_worker_processes | $BENCH_MAX_WORKER_PROCESSES |"
    echo "| shared_buffers | $BENCH_SHARED_BUFFERS |"
    echo
    echo "Dataset (live):"
    echo
    echo '```'
    cat "$dataset_file"
    echo '```'
    echo
    echo "Workload SQL (run once per chunk, \`<driving_table>\` aliased \`t\`):"
    echo
    echo '```sql'
    echo "$BENCH_SQL"
    echo '```'
    echo
    echo "Partition-wise workload SQL (the same copy into its own target):"
    echo
    echo '```sql'
    echo "$BENCH_PARTITIONED_SQL"
    echo '```'
    echo
    echo "Ordered-key workload SQL (the same copy into its own target):"
    echo
    echo '```sql'
    echo "$BENCH_ORDERED_SQL"
    echo '```'
    echo
    echo "Partition-wise ordered-key workload SQL (the same copy into its own target):"
    echo
    echo '```sql'
    echo "$BENCH_PARTITIONED_ORDERED_SQL"
    echo '```'
    echo
    echo "## Hardware and software"
    echo
    echo '```'
    cat "$hardware_file"
    echo '```'
    echo
    echo "## PostgreSQL settings"
    echo
    echo '```'
    cat "$settings_file"
    echo '```'
    echo
    echo "## Results (mean over the measured runs)"
    echo
    if [ -z "$groups" ]; then
        echo "_no results yet_"
    fi
    while IFS="$(printf '\t')" read -r s unit cs pk pw w; do
        [ -n "$s" ] && [ -n "$unit" ] && [ -n "$cs" ] && [ -n "$pk" ] && [ -n "$pw" ] && [ -n "$w" ] || continue
        # The chart loop already warned about malformed groups; skip silently
        # here so a bad group is reported once per run.
        report_group_svg "$s" "$unit" "$cs" "$pk" "$pw" "$w" || continue
        svg_name="$group_svg_basename"
        label_suffix=""
        if [ "$pw" = yes ]; then
            label_suffix="partition-wise"
        fi
        if [ "$w" != insert ]; then
            if [ -n "$label_suffix" ]; then
                label_suffix="$label_suffix, workload \`$w\`"
            else
                label_suffix="workload \`$w\`"
            fi
        fi
        if [ -n "$label_suffix" ]; then
            label_suffix=" ($label_suffix)"
        fi
        echo "### strategy \`$s\`, key $pk, chunk_size $cs $unit$label_suffix"
        echo
        echo "| threads | runs | chunks | rows/chunk | blocks/chunk | mean range calc (s) | mean chunk run (s) | mean total (s) | speedup vs first |"
        echo "| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"
        awk -F, -v s="$s" -v unit="$unit" -v c="$cs" -v key="$pk" -v pw="$pw" -v w="$w" \
            -v src_rows="$src_rows" -v src_blocks="$src_blocks" -v ordered_rows="$ordered_rows" \
            -v partitioned_rows="$partitioned_rows" -v partitioned_blocks="$partitioned_blocks" \
            -v partitioned_ordered_rows="$partitioned_ordered_rows" '
            NR == 1 { next }
            $1 != s || $2 != unit || $3 != c || $10 != key { next }
            {
                row_pw = ($11 == "yes") ? "yes" : "no"
                row_w = ($12 == "" ? "insert" : $12)
                if (row_pw != pw || row_w != w) { next }
                t = $4
                n[t]++
                ch[t] += $6
                r[t] += $7
                cs2[t] += $8
                tt[t] += $9
                if (!(t in seen)) { seen[t] = 1; order[++cnt] = t }
            }
            END {
                if (cnt == 0) { print "| _no results_ | | | | | | | | |"; exit }
                for (i = 1; i <= cnt; i++)
                    for (j = i + 1; j <= cnt; j++)
                        if (order[i] + 0 > order[j] + 0) {
                            tmp = order[i]; order[i] = order[j]; order[j] = tmp
                        }
                base = tt[order[1]] / n[order[1]]
                for (i = 1; i <= cnt; i++) {
                    t = order[i]
                    mc = ch[t] / n[t]
                    rows_for_chunk = (pw == "yes") \
                        ? ((s == "ordered_key") ? partitioned_ordered_rows : partitioned_rows) \
                        : ((s == "ordered_key") ? ordered_rows : src_rows)
                    blocks_for_chunk = (pw == "yes") ? partitioned_blocks : src_blocks
                    rpc = (rows_for_chunk + 0 > 0 && mc > 0) ? sprintf("%.0f", rows_for_chunk / mc) : "-"
                    bpc = (s == "blocks" && blocks_for_chunk + 0 > 0 && mc > 0) ? sprintf("%.0f", blocks_for_chunk / mc) : "-"
                    ms = tt[t] / n[t]
                    sp_txt = (base > 0 && ms > 0) ? sprintf("%.2fx", base / ms) : "-"
                    printf "| %s | %d | %.0f | %s | %s | %.3f | %.3f | %.3f | %s |\n",
                        t, n[t], mc, rpc, bpc, r[t] / n[t], cs2[t] / n[t], ms, sp_txt
                }
            }' "$csv"
        echo
        chart_label="$s"
        if [ "$pw" = yes ]; then
            chart_label="$chart_label, partition-wise"
        fi
        if [ "$w" != insert ]; then
            chart_label="$chart_label, workload $w"
        fi
        echo "![run_migration_chunks ($chart_label, key $pk, chunk_size $cs): mean total time vs threads]($svg_name)"
        echo
    done <<EOF
$groups
EOF
    echo "## How the times are measured"
    echo
    echo "- **range calc** = \`boundaries_calculated_at - started_at\`: the"
    echo "  chunk-boundary calculation (a primary-key index scan for \`primary_key\`,"
    echo "  the ordered-index scan for \`ordered_key\`, an O(1) block count for"
    echo "  \`blocks\`). A partition-wise calculation runs inside the leaves and"
    echo "  commits one transaction per leaf, so its range-calc time includes that"
    echo "  per-leaf work."
    echo "- **chunk run** = \`completed_at - boundaries_calculated_at\`: the workload SQL"
    echo "  run over every chunk, up to the thread count at a time."
    echo "- **total** = \`completed_at - started_at\`."
    echo "- **rows/chunk** and **blocks/chunk** are the live source counts (see the"
    echo "  Dataset section) divided by the mean chunk count. A block holds a variable"
    echo "  number of rows, so for \`blocks\` these are averages and the final chunk is"
    echo "  usually smaller than the rest."
    echo "- The live counts and the Configuration block describe the dataset/config as"
    echo "  they are now, while the CSV accumulates runs across invocations. A"
    echo "  historical row keeps its recorded timings but is divided by the current"
    echo "  size, so re-run the sweep after changing BENCH_ROWS or the fixtures rather"
    echo "  than appending to an old CSV."
    echo "- Warm-up runs are not recorded. The mean is over the measured runs only, and"
    echo "  the CSV accumulates across invocations, so the mean covers every run recorded"
    echo "  for that strategy and thread value."
    echo "- Speedup is relative to the lowest thread value for that strategy."
    echo
    echo "## Caveats"
    echo
    echo "- The source data is synthetic and deterministic; a refresh reproduces it"
    echo "  exactly. Only the columns the workload reads are present."
    echo "- The default workload INSERTs into a throwaway target, so the source is never"
    echo "  modified and each run starts from the same state. This makes the source"
    echo "  quiescent, which is required for the \`blocks\` strategy."
    echo "- \`primary_key\` and \`blocks\` are not directly comparable at the same numeric"
    echo "  chunk size: \`primary_key\` chunks a fixed number of rows, \`blocks\` a fixed"
    echo "  number of heap blocks, and a block holds a variable number of rows."
    echo "- The partition-wise variant uses a partitioned copy of the same synthetic"
    echo "  data: the range-partitioned bigint copy for \`primary_key\`/\`blocks\`, so"
    echo "  compare each partition-wise row with the non-partitioned row of the same"
    echo "  strategy, key and chunk size. \`ordered_key\` uses the hash-partitioned UUID"
    echo "  copy. Partition-aware plans prune to the leaf, but a run pays one boundary"
    echo "  calculation and transaction per leaf."
    echo "- \`ordered_key\` chunks a fixed number of rows like \`primary_key\`, so compare"
    echo "  those two by \`rows/chunk\`; it uses its own UUID-keyed source and target, so"
    echo "  its absolute times also include that table's shape. The partition-wise"
    echo "  ordered run hashes on the UUID key, so its leaves do not partition by"
    echo "  \`created_at\`."
    echo "- Autovacuum, checkpoints and other background activity can add noise; run more"
    echo "  measured runs (increase \`BENCH_RUNS\`) to tighten the mean."
    echo "- Each thread is one \`pg_background\` worker; the count is capped by"
    echo "  \`max_worker_processes\`, which is why the benchmark uses its own container."
} > "$report_tmp"

mv "$report_tmp" "$report"
trap - EXIT

echo "wrote $report" >&2
