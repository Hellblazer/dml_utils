#!/bin/sh
# Compare two benchmark timing CSVs cell by cell using medians.
#
# Host timing at high thread counts is noisy, so a single mean can move without
# a code regression. This script groups both CSVs by (strategy, chunk unit,
# chunk size, threads, key columns, partition-wise, workload), computes the
# median of total_seconds and chunk_seconds for each cell, and prints the ratio
# (candidate / baseline). It accepts the current 12-column timing CSV and the
# older 11- and 10-column layouts without a workload/partition_wise column.
#
# For a reliable comparison, collect baseline and candidate runs in separate
# result directories, ideally alternating invocations (paired A/B) on the same
# host, with several measured runs per cell (BENCH_RUNS). Use
# --max-regression-pct to fail (exit 1) when any matched cell's candidate median
# total time exceeds the baseline median by more than the given percentage;
# missing cells are reported but do not by themselves count as regressions.
#
# Usage:
#   benchmark/compare.sh [--max-regression-pct PERCENT] BASELINE_CSV CANDIDATE_CSV

set -eu

usage() {
    echo "usage: $0 [--max-regression-pct PERCENT] BASELINE_CSV CANDIDATE_CSV" >&2
}

max_regression_pct=""
max_regression_pct_set=0
while [ "$#" -gt 0 ]; do
    case "$1" in
        --max-regression-pct)
            [ "$#" -ge 2 ] || { usage; exit 2; }
            max_regression_pct="$2"
            max_regression_pct_set=1
            shift 2
            ;;
        --max-regression-pct=*)
            max_regression_pct="${1#--max-regression-pct=}"
            max_regression_pct_set=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        --)
            shift
            break
            ;;
        -*)
            echo "unknown option: $1" >&2
            usage
            exit 2
            ;;
        *)
            break
            ;;
    esac
done

if [ "$max_regression_pct_set" = 1 ]; then
    case "$max_regression_pct" in
        ''|*[!0-9.]*|*.*.*|.*|*.)
            echo "max regression percentage must be a non-negative decimal: '$max_regression_pct'" >&2
            exit 2
            ;;
    esac
fi

[ "$#" -eq 2 ] || { usage; exit 2; }
baseline="$1"
candidate="$2"
for file in "$baseline" "$candidate"; do
    [ -f "$file" ] || {
        echo "no such timing CSV: $file" >&2
        exit 2
    }
    header="$(head -n 1 "$file")"
    case ",$header," in
        ,strategy,chunk_unit,chunk_size,threads,run,chunks,range_seconds,chunk_seconds,total_seconds,pk_columns,partition_wise,workload,|,strategy,chunk_unit,chunk_size,threads,run,chunks,range_seconds,chunk_seconds,total_seconds,pk_columns,partition_wise,|,strategy,chunk_unit,chunk_size,threads,run,chunks,range_seconds,chunk_seconds,total_seconds,pk_columns,) ;;
        *)
            echo "unexpected timing CSV header in $file" >&2
            exit 2
            ;;
    esac
done

awk -F, -v max_pct="$max_regression_pct" '
    function median(values,    n, arr, i, j, temp, middle) {
        n = split(values, arr, " ")
        for (i = 2; i <= n; i++) {
            temp = arr[i] + 0
            j = i - 1
            while (j > 0 && arr[j] + 0 > temp) {
                arr[j + 1] = arr[j]
                j--
            }
            arr[j + 1] = temp
        }
        if (n == 0) return 0
        middle = int((n + 1) / 2)
        if (n % 2 == 1) return arr[middle] + 0
        return (arr[n / 2] + arr[n / 2 + 1]) / 2
    }
    function add_cell(which, key, total, chunk) {
        if (!(key in seen)) {
            seen[key] = 1
            keys[++key_count] = key
        }
        if (which == 1) {
            n_baseline[key]++
            total_baseline[key] = total_baseline[key] " " (total + 0)
            chunk_baseline[key] = chunk_baseline[key] " " (chunk + 0)
        } else {
            n_candidate[key]++
            total_candidate[key] = total_candidate[key] " " (total + 0)
            chunk_candidate[key] = chunk_candidate[key] " " (chunk + 0)
        }
    }
    FNR == 1 {
        expected_fields[FILENAME] = NF
        next
    }
    {
        # Blank lines and repeated header lines (for example from concatenated
        # CSVs) are not samples. Reject ragged or non-numeric rows rather than
        # coercing missing timings to 0 and corrupting the cell median.
        if ($0 ~ /^[[:space:]]*$/ || $1 == "" || $1 == "strategy") next
        if (NF != expected_fields[FILENAME] || NF < 10) {
            printf "skipping malformed row %d in %s: expected %d fields, got %d\n", \
                FNR, FILENAME, expected_fields[FILENAME], NF > "/dev/stderr"
            next
        }
        if ($8 !~ /^[0-9]+(\.[0-9]+)?$/ || $9 !~ /^[0-9]+(\.[0-9]+)?$/) {
            printf "skipping malformed row %d in %s: non-numeric timing\n", \
                FNR, FILENAME > "/dev/stderr"
            next
        }
        # Older CSVs omit workload and/or partition_wise. Normalize the missing
        # fields the same way report.sh does so all three layouts compare.
        pwise = ($11 == "yes") ? "yes" : "no"
        workload = ($12 == "" ? "insert" : $12)
        key = $1 "|" $2 "|" $3 "|" $10 "|" pwise "|" workload "|" $4
        add_cell((NR == FNR) ? 1 : 2, key, $9, $8)
    }
    END {
        for (i = 1; i <= key_count; i++) {
            for (j = i + 1; j <= key_count; j++) {
                if (keys[i] > keys[j]) {
                    temp = keys[i]
                    keys[i] = keys[j]
                    keys[j] = temp
                }
            }
        }
        printf "| strategy | chunk unit | chunk size | key | partition-wise | workload | threads | baseline runs | candidate runs | baseline median total (s) | candidate median total (s) | total ratio | delta | baseline median chunk (s) | candidate median chunk (s) | chunk ratio |\n"
        printf "| --- | --- | ---: | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n"
        regressions = 0
        matched = 0
        for (i = 1; i <= key_count; i++) {
            key = keys[i]
            split(key, parts, "|")
            b = n_baseline[key] + 0
            c = n_candidate[key] + 0
            if (b == 0 || c == 0) {
                missing = missing sprintf("%s%s", (missing == "" ? "" : ", "), key)
                continue
            }
            matched++
            bm = median(total_baseline[key])
            cm = median(total_candidate[key])
            bc = median(chunk_baseline[key])
            cc = median(chunk_candidate[key])
            ratio = 0
            ratio_txt = "n/a"
            delta_txt = "n/a"
            if (bm > 0) {
                ratio = cm / bm
                ratio_txt = sprintf("%.3fx", ratio)
                delta_txt = sprintf("%+.1f%%", (ratio - 1) * 100)
            }
            chunk_ratio_txt = "n/a"
            if (bc > 0) {
                chunk_ratio = cc / bc
                chunk_ratio_txt = sprintf("%.3fx", chunk_ratio)
            }
            flag = ""
            if (max_pct != "") {
                if (bm > 0 && ratio > 1 + (max_pct + 0) / 100) {
                    flag = " **REGRESSION**"
                    regressions++
                } else if (bm == 0 && cm > 0) {
                    # A zero baseline cannot produce a ratio, but a positive
                    # candidate is slower than the baseline and must not pass.
                    flag = " **REGRESSION (zero baseline)**"
                    regressions++
                }
            }
            printf "| %s | %s | %s | %s | %s | %s | %s | %d | %d | %.6f | %.6f | %s | %s%s | %.6f | %.6f | %s |\n",
                parts[1], parts[2], parts[3], parts[4], parts[5], parts[6], parts[7],
                b, c, bm, cm, ratio_txt, delta_txt, flag, bc, cc, chunk_ratio_txt
        }
        if (missing != "") {
            printf "\nMissing from one CSV: %s\n", missing
        }
        if (matched == 0) {
            print "No matching cells; check that both CSVs use the same dataset and sweep settings." > "/dev/stderr"
            exit 1
        }
        if (max_pct != "") {
            printf "\nMaximum allowed total-time regression: %s%%; regressions: %d\n", max_pct, regressions
            if (regressions > 0) exit 1
        } else {
            print "\nNo regression threshold set; inspect the medians above."
        }
    }
' "$baseline" "$candidate"
