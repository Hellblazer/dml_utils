CREATE OR REPLACE FUNCTION dml_utils.migration_run_progress(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS TABLE
            (
                run_id                   bigint,
                label                    text,
                chunk_by                 text,
                partition_wise           boolean,
                status                   text,
                total_chunks             bigint,
                completed_chunks         bigint,
                remaining_chunks         bigint,
                percent_complete         double precision,
                total_rows_affected      bigint,
                elapsed_ms               bigint,
                chunks_per_second        double precision,
                rows_per_second          double precision,
                estimated_remaining_ms   bigint,
                estimated_completion_at  timestamptz,
                paused_at                timestamptz,
                max_retries              integer,
                retry_backoff_ms         integer,
                started_at               timestamptz,
                boundaries_calculated_at timestamptz,
                completed_at             timestamptz,
                cancelled_at             timestamptz,
                archived_at              timestamptz
            )
    LANGUAGE sql
    STABLE
    SECURITY INVOKER
AS
$$
WITH source AS (SELECT r.run_id,
                       r.label,
                       r.chunk_by::text AS chunk_by,
                       r.partition_wise,
                       CASE
                           WHEN r.archived_at IS NOT NULL THEN 'archived'
                           WHEN r.cancelled_at IS NOT NULL THEN 'cancelled'
                           WHEN r.completed_at IS NOT NULL THEN 'completed'
                           WHEN r.paused_at IS NOT NULL THEN 'paused'
                           WHEN r.boundaries_calculated_at IS NULL THEN 'calculating'
                           ELSE 'active'
                           END          AS status,
                       r.total_chunks,
                       r.total_chunks_completed,
                       r.total_rows_affected,
                       -- A reconciliation shard (worker_pid = 0) marks the
                       -- per-worker shards as a trustworthy cache maintained
                       -- atomically with boundary completion. A legacy or
                       -- unreconciled run has none and falls back to the
                       -- authoritative completed chunk-start boundaries. A
                       -- completed run additionally requires its finalized run
                       -- totals to agree with the shard sum, otherwise the
                       -- boundary-derived totals win.
                       CASE
                           WHEN coalesce(shard.has_reconciliation_shard, FALSE)
                               AND coalesce(shard.completed_chunks, 0)
                                    BETWEEN 0 AND r.total_chunks
                               AND (r.completed_at IS NULL
                                   OR (coalesce(shard.completed_chunks, 0)
                                           = r.total_chunks_completed
                                       AND coalesce(shard.rows_affected, 0)
                                           = r.total_rows_affected))
                               THEN TRUE
                           ELSE FALSE
                           END          AS trusts_shards,
                       coalesce(shard.completed_chunks, 0)::bigint
                                        AS shard_completed_chunks,
                       coalesce(shard.rows_affected, 0)::bigint
                                        AS shard_rows_affected,
                       r.paused_at,
                       r.max_retries,
                       r.retry_backoff_ms,
                       r.started_at,
                       r.boundaries_calculated_at,
                       r.completed_at,
                       r.cancelled_at,
                       r.archived_at
                FROM dml_utils_data.migration_run AS r
                         LEFT JOIN LATERAL (
                    SELECT pg_catalog.bool_or(progress.worker_pid = 0)       AS has_reconciliation_shard,
                           pg_catalog.sum(progress.completed_chunks)::bigint AS completed_chunks,
                           pg_catalog.sum(progress.rows_affected)::bigint    AS rows_affected
                    FROM dml_utils_data.migration_run_worker_progress AS progress
                    WHERE progress.run_id = r.run_id
                    ) AS shard ON TRUE
                WHERE r.run_id = i_run_id),
     base AS (SELECT r.run_id,
                     r.label,
                     r.chunk_by,
                     r.partition_wise,
                     r.status,
                     r.total_chunks,
                     CASE
                         WHEN r.trusts_shards THEN r.shard_completed_chunks
                         ELSE (SELECT pg_catalog.count(*)::bigint
                               FROM dml_utils_data.migration_boundary AS boundary
                               WHERE boundary.run_id = r.run_id
                                 AND boundary.completed_at IS NOT NULL
                                 AND EXISTS (SELECT 1
                                             FROM dml_utils_data.migration_boundary AS next
                                             WHERE next.run_id = boundary.run_id
                                               AND next.boundary_no = boundary.boundary_no + 1))
                         END AS completed_chunks,
                     CASE
                         WHEN r.trusts_shards THEN r.shard_rows_affected
                         ELSE (SELECT coalesce(
                                              pg_catalog.sum(boundary.rows_affected), 0)::bigint
                               FROM dml_utils_data.migration_boundary AS boundary
                               WHERE boundary.run_id = r.run_id
                                 AND boundary.completed_at IS NOT NULL
                                 AND EXISTS (SELECT 1
                                             FROM dml_utils_data.migration_boundary AS next
                                             WHERE next.run_id = boundary.run_id
                                               AND next.boundary_no = boundary.boundary_no + 1))
                         END AS rows_affected,
                     -- Wall-clock time since the start, up to the terminal
                     -- timestamp or now while the run is unfinished.
                     CASE
                         WHEN r.started_at IS NULL THEN NULL
                         ELSE (pg_catalog.date_part('epoch', COALESCE(r.completed_at,
                                                                      r.cancelled_at,
                                                                      pg_catalog.now())
                             - r.started_at) * 1000)::bigint
                         END AS elapsed_ms,
                     r.paused_at,
                     r.max_retries,
                     r.retry_backoff_ms,
                     r.started_at,
                     r.boundaries_calculated_at,
                     r.completed_at,
                     r.cancelled_at,
                     r.archived_at
              FROM source AS r),
     rates AS (SELECT b.run_id,
                      b.label,
                      b.chunk_by,
                      b.partition_wise,
                      b.status,
                      b.total_chunks,
                      b.completed_chunks,
                      b.total_chunks - b.completed_chunks AS remaining_chunks,
                      b.rows_affected,
                      b.elapsed_ms,
                      b.paused_at,
                      b.max_retries,
                      b.retry_backoff_ms,
                      b.started_at,
                      b.boundaries_calculated_at,
                      b.completed_at,
                      b.cancelled_at,
                      b.archived_at,
                      CASE
                          WHEN b.boundaries_calculated_at IS NOT NULL
                              AND b.completed_chunks > 0
                              AND b.elapsed_ms > 0
                              THEN b.completed_chunks::double precision
                              / (b.elapsed_ms / 1000.0)
                          END                             AS chunks_per_second,
                      CASE
                          WHEN b.boundaries_calculated_at IS NOT NULL
                              AND b.completed_chunks > 0
                              AND b.elapsed_ms > 0
                              THEN b.rows_affected::double precision
                              / (b.elapsed_ms / 1000.0)
                          END                             AS rows_per_second
               FROM base AS b),
     computed AS (SELECT r.run_id,
                         r.label,
                         r.chunk_by,
                         r.partition_wise,
                         r.status,
                         r.total_chunks,
                         r.completed_chunks,
                         r.remaining_chunks,
                         r.rows_affected,
                         r.elapsed_ms,
                         r.chunks_per_second,
                         r.rows_per_second,
                         r.paused_at,
                         r.max_retries,
                         r.retry_backoff_ms,
                         r.started_at,
                         r.boundaries_calculated_at,
                         r.completed_at,
                         r.cancelled_at,
                         r.archived_at,
                         CASE
                             WHEN r.total_chunks = 0
                                 THEN CASE
                                          WHEN r.boundaries_calculated_at IS NULL THEN 0.0
                                          ELSE 100.0
                                 END
                             ELSE pg_catalog.round(
                                     100.0 * r.completed_chunks / r.total_chunks,
                                     2)::double precision
                             END AS percent_complete,
                         CASE
                             WHEN r.boundaries_calculated_at IS NULL THEN NULL
                             WHEN r.remaining_chunks = 0 THEN 0::bigint
                             WHEN r.status = 'active' AND r.chunks_per_second > 0
                                 THEN pg_catalog.ceil(
                                     r.remaining_chunks * 1000.0 / r.chunks_per_second)::bigint
                             END AS estimated_remaining_ms
                  FROM rates AS r)
SELECT c.run_id,
       c.label,
       c.chunk_by,
       c.partition_wise,
       c.status,
       c.total_chunks,
       c.completed_chunks,
       c.remaining_chunks,
       c.percent_complete,
       c.rows_affected AS total_rows_affected,
       c.elapsed_ms,
       c.chunks_per_second,
       c.rows_per_second,
       c.estimated_remaining_ms,
       CASE
           WHEN c.estimated_remaining_ms IS NULL THEN NULL
           WHEN c.remaining_chunks = 0 THEN COALESCE(c.completed_at, c.cancelled_at, pg_catalog.now())
           WHEN c.estimated_remaining_ms > 8000000000000000 THEN NULL
           ELSE pg_catalog.now()
               + pg_catalog.make_interval(secs => c.estimated_remaining_ms / 1000.0)
           END         AS estimated_completion_at,
       c.paused_at,
       c.max_retries,
       c.retry_backoff_ms,
       c.started_at,
       c.boundaries_calculated_at,
       c.completed_at,
       c.cancelled_at,
       c.archived_at
FROM computed AS c;
$$;

COMMENT ON FUNCTION dml_utils.migration_run_progress IS
    'Returns one progress row for a run: derived status, chunk and row counts, '
        'percent complete, elapsed time, throughput rates and an estimated finish. '
        'Completed chunks and rows come from the summed per-worker progress shards '
        'when the run has its reconciliation/baseline shard and, once completed, '
        'the finalized run totals agree with them; otherwise (legacy runs, missing '
        'or stale shards, inconsistent finalized metadata) they are derived '
        'read-only from authoritative completed chunk-start migration_boundary '
        'rows (migration_run_summary mirrors this trust/fallback rule; keep them in '
        'lockstep). The rates are NULL until the boundaries are calculated and at least '
        'one chunk has completed; the estimate is NULL while work remains and the '
        'run is calculating, paused or cancelled, and is 0 with a terminal '
        'completion time when no chunks remain. An empty calculated run reports '
        '100%.';
