# Per-run synchronous_commit benchmark

Measurements for the opt-in `synchronous_commit = off` run setting (`dml-azl.10`) on the standard 100,000-row,
one-bigint-key benchmark dataset on
the local benchmark container (`dml-utils-postgres:17-alpine`, PostgreSQL
17.11, `fsync = on`, server `synchronous_commit = on`, 5 measured runs plus 1
warm-up per cell). The benchmark harness selects it with
`BENCH_SYNCHRONOUS_COMMIT=0` (default `1`, durable).

| cell                                        | sync | median total s | median chunk s | median plans | median calls | median wal_sync |
|---------------------------------------------|-----:|---------------:|---------------:|-------------:|-------------:|----------------:|
| primary_key / noop / 1000 rows / 1 thread   |   on |       0.427286 |       0.394569 |         1344 |         2255 |             102 |
| primary_key / noop / 1000 rows / 1 thread   |  off |       0.236888 |       0.203963 |         1342 |         2253 |               3 |
| primary_key / insert / 1000 rows / 1 thread |   on |       0.601050 |       0.568846 |         1359 |         2258 |             104 |
| primary_key / insert / 1000 rows / 1 thread |  off |       0.284528 |       0.252896 |         1356 |         2255 |              11 |
| blocks / insert / 100 blocks / 1 thread     |   on |       0.139693 |       0.133746 |          533 |          273 |              13 |
| blocks / insert / 100 blocks / 1 thread     |  off |       0.097071 |       0.090565 |          532 |          272 |               7 |
| primary_key / noop / 1000 rows / 16 threads |   on |       0.152610 |       0.118535 |         5616 |         2807 |              30 |
| primary_key / noop / 1000 rows / 16 threads |  off |       0.139540 |       0.107287 |         5511 |         2807 |               2 |

As expected, the gain is largest when a single worker commits each chunk and
the WAL flush dominates the fixed per-chunk cost: one-thread `noop` and `insert`
medians fall by about 45-53%, and `blocks/insert` by about 31%. At 16 threads
concurrent commits already benefit from group commit, so the remaining gain is
about 9%. Plan and call counts are unchanged, and the counter deltas are only
the expected shift from per-chunk WAL flushes to background group flushes.

The default remains `synchronous_commit = true` (on). With `false`, each chunk's
DML and its completion mark still commit atomically, but a crash can lose the
most recent committed chunks whole (up to roughly `3 * wal_writer_delay`), and
resume redoes them; external side effects in chunk SQL can repeat and
synchronous-standby waits are skipped. `benchmark/smoke.sh` exercises
`BENCH_SYNCHRONOUS_COMMIT=0` and asserts the completed runs stored false.
