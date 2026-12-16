CREATE OR REPLACE FUNCTION dml_utils_lib.complete_migration_run(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
BEGIN
    -- The coordinator calls this after every boundary is claimed. It is
    -- idempotent and leaves a cancelled run unchanged. The boundary calculation
    -- must be finished first: a partition-wise run is committed by phase 1 with
    -- started_at set, boundaries_calculated_at NULL and total_chunks 0, so
    -- without this guard total_chunks_completed >= total_chunks is 0 >= 0 and
    -- the run would be completed before a single boundary exists.
    UPDATE dml_utils_data.migration_run AS run
    SET completed_at = pg_catalog.clock_timestamp(),
        paused_at    = NULL
    WHERE run.run_id = i_run_id
      AND run.completed_at IS NULL
      AND run.cancelled_at IS NULL
      AND run.boundaries_calculated_at IS NOT NULL
      AND run.total_chunks_completed >= run.total_chunks
      -- Counters are not authoritative on their own: a drift or a fabricated
      -- update must not complete a run that still has an unprocessed chunk-start
      -- boundary (a boundary with a following boundary that is neither completed
      -- nor cancelled). The terminal high-water boundary has no following
      -- boundary and is not a chunk.
      AND NOT EXISTS (SELECT 1
                      FROM dml_utils_data.migration_boundary AS b
                      WHERE b.run_id = run.run_id
                        AND b.completed_at IS NULL
                        AND b.cancelled_at IS NULL
                        AND EXISTS (SELECT 1
                                    FROM dml_utils_data.migration_boundary AS next
                                    WHERE next.run_id = b.run_id
                                      AND next.boundary_no = b.boundary_no + 1));
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.complete_migration_run IS
    'Marks a run complete only when its boundaries are calculated, completed '
        'chunks cover total_chunks, and no chunk-start boundary (a pending '
        'boundary with a following boundary) remains incomplete, clearing any '
        'pause in the same update. The run id parameter is a non-null domain. '
        'SECURITY DEFINER so the invoker-owned coordinator does not need metadata '
        'write privileges.';
