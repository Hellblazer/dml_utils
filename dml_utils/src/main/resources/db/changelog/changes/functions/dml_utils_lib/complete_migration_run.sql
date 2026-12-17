CREATE OR REPLACE FUNCTION dml_utils_lib.complete_migration_run(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_completed_chunks bigint;
    l_rows_affected    bigint;
BEGIN
    -- Derive the exact totals from the authoritative completed chunk starts:
    -- a boundary with a following boundary is a chunk start; the terminal
    -- high-water boundary has no successor and is not a chunk. A completed
    -- boundary is authoritative even if it also carries cancelled_at.
    SELECT pg_catalog.count(*)::bigint,
           coalesce(pg_catalog.sum(boundary.rows_affected), 0)::bigint
    INTO l_completed_chunks, l_rows_affected
    FROM dml_utils_data.migration_boundary AS boundary
    WHERE boundary.run_id = i_run_id
      AND boundary.completed_at IS NOT NULL
      AND EXISTS (SELECT 1
                  FROM dml_utils_data.migration_boundary AS next
                  WHERE next.run_id = boundary.run_id
                    AND next.boundary_no = boundary.boundary_no + 1);

    -- The coordinator calls this after every boundary is claimed. It is
    -- idempotent and leaves a cancelled run unchanged. The boundary calculation
    -- must be finished first: a partition-wise run is committed by phase 1 with
    -- started_at set, boundaries_calculated_at NULL and total_chunks 0, so
    -- without this guard 0 completed of 0 chunks would complete the run before
    -- a single boundary exists. The completed-chunk total must equal
    -- total_chunks (never trust the mutable legacy counters) and no pending
    -- chunk start may remain. The terminal high-water boundary has no following
    -- boundary and is not a chunk.
    UPDATE dml_utils_data.migration_run AS run
    SET total_chunks_completed = l_completed_chunks,
        total_rows_affected    = l_rows_affected,
        completed_at           = pg_catalog.clock_timestamp(),
        paused_at              = NULL
    WHERE run.run_id = i_run_id
      AND run.completed_at IS NULL
      AND run.cancelled_at IS NULL
      AND run.boundaries_calculated_at IS NOT NULL
      AND l_completed_chunks = run.total_chunks
      AND NOT EXISTS (SELECT 1
                      FROM dml_utils_data.migration_boundary AS b
                      WHERE b.run_id = run.run_id
                        AND b.completed_at IS NULL
                        AND b.cancelled_at IS NULL
                        AND EXISTS (SELECT 1
                                    FROM dml_utils_data.migration_boundary AS next
                                    WHERE next.run_id = b.run_id
                                      AND next.boundary_no = b.boundary_no + 1));

    IF NOT FOUND THEN
        RETURN;
    END IF;

    -- Replace any per-worker or stale shards with one exact reconciliation
    -- shard in the same transaction as the finalized run totals, so progress
    -- and summary reads agree with completed_at even if earlier shards were
    -- stale or missing. Deleting nonzero shards and upserting the baseline in
    -- one data-modifying CTE keeps this to one statement on the finalization
    -- path while preserving the single-row invariant.
    WITH removed AS (
        DELETE
            FROM dml_utils_data.migration_run_worker_progress AS progress
                WHERE progress.run_id = i_run_id
                    AND progress.worker_pid <> 0)
    INSERT
    INTO dml_utils_data.migration_run_worker_progress AS progress
        (run_id, worker_pid, completed_chunks, rows_affected)
    VALUES (i_run_id, 0, l_completed_chunks, l_rows_affected)
    ON CONFLICT (run_id, worker_pid) DO UPDATE
        SET completed_chunks = EXCLUDED.completed_chunks,
            rows_affected    = EXCLUDED.rows_affected;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.complete_migration_run IS
    'Marks a run complete only when its boundaries are calculated, the count of '
        'completed chunk-start boundaries equals total_chunks, and no pending '
        'chunk-start boundary remains, clearing any pause. It derives the exact '
        'completed-chunk and rows-affected totals from completed chunk-start '
        'migration_boundary rows, writes them to migration_run atomically with '
        'completed_at, and in one statement replaces every progress shard with one exact '
        'reconciliation shard (worker_pid = 0); the boundary calculation guard '
        'keeps an uncalculated partition-wise run from completing as 0 of 0. '
        'Idempotent, leaves a cancelled run unchanged. SECURITY DEFINER so the '
        'invoker-owned coordinator does not need metadata write privileges.';
