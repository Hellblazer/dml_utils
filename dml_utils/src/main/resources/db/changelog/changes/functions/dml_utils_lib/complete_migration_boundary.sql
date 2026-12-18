CREATE OR REPLACE FUNCTION dml_utils_lib.complete_migration_boundary(
    i_run_id dml_utils_data.non_null_bigint,
    i_boundary_no dml_utils_data.non_negative_bigint,
    i_started_at dml_utils_data.non_null_timestamptz,
    i_rows_affected dml_utils_data.non_negative_bigint
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_updated      integer;
    l_completed_at timestamptz;
    l_state        text;
BEGIN
    -- Use one timestamp for both columns and clamp a caller-supplied future
    -- start, so a clock-skewed caller cannot violate
    -- migration_boundary_time_order_check and abort an already-executed chunk.
    l_completed_at := pg_catalog.clock_timestamp();

    -- Complete the boundary and increment this worker's progress shard in one
    -- data-modifying CTE statement. The shard insert consumes the updated row, so
    -- a miss on the pending/cancelled guard produces no shard write and ROW_COUNT
    -- stays 0; a second completion never double-increments. Keeping this in one
    -- statement avoids a separate UPDATE + INSERT round trip in every chunk
    -- transaction while preserving the boundary guard and shard atomicity.
    WITH completed AS (
        UPDATE dml_utils_data.migration_boundary AS boundary
            SET started_at = LEAST(i_started_at, l_completed_at),
                completed_at = l_completed_at,
                rows_affected = i_rows_affected
            WHERE boundary.run_id = i_run_id
                AND boundary.boundary_no = i_boundary_no
                AND boundary.completed_at IS NULL
                AND boundary.cancelled_at IS NULL
                AND EXISTS (SELECT 1
                            FROM dml_utils_data.migration_boundary AS next
                            WHERE next.run_id = boundary.run_id
                              AND next.boundary_no = boundary.boundary_no + 1)
            RETURNING boundary.run_id, boundary.boundary_no)
    INSERT
    INTO dml_utils_data.migration_run_worker_progress AS progress
        (run_id, worker_pid, completed_chunks, rows_affected)
    SELECT i_run_id, pg_catalog.pg_backend_pid(), 1, i_rows_affected
    FROM completed
    ON CONFLICT (run_id, worker_pid) DO UPDATE
        SET completed_chunks = progress.completed_chunks + 1,
            rows_affected    = progress.rows_affected + EXCLUDED.rows_affected;

    GET DIAGNOSTICS l_updated = ROW_COUNT;
    IF l_updated = 0 THEN
        -- P0C02 is a completion-protocol failure, distinct from P0C01 (claim)
        -- and from P0002 raised inside user chunk SQL. The conditional update can
        -- miss because the boundary does not exist, is already completed (a direct
        -- second call) or was cancelled, so name the actual state.
        SELECT CASE
                   WHEN boundary.completed_at IS NOT NULL THEN 'is already completed'
                   WHEN boundary.cancelled_at IS NOT NULL THEN 'is cancelled'
                   WHEN boundary.run_id IS NOT NULL
                       AND NOT EXISTS (SELECT 1
                                       FROM dml_utils_data.migration_boundary AS next
                                       WHERE next.run_id = boundary.run_id
                                         AND next.boundary_no = boundary.boundary_no + 1)
                       THEN 'is the terminal high-water boundary'
                   ELSE 'could not be completed'
                   END
        INTO l_state
        FROM dml_utils_data.migration_boundary AS boundary
        WHERE boundary.run_id = i_run_id
          AND boundary.boundary_no = i_boundary_no;

        RAISE EXCEPTION 'migration boundary % for run % % while completing it',
            i_boundary_no, i_run_id, COALESCE(l_state, 'does not exist')
            USING ERRCODE = 'P0C02';
    END IF;

    -- The shard key is this backend's PID: live workers cannot share it, and a
    -- later backend that reuses a finished PID updates the same row cumulatively
    -- because a completed chunk is never un-completed. The ON CONFLICT update is
    -- safe even for consecutive completions from the same worker (each sees its
    -- committed row) and never loses an increment.
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.complete_migration_boundary IS
    'Records started_at/completed_at and rows_affected for one pending boundary '
        'and atomically increments the current worker''s progress shard in the same single statement '
        '(migration_run_worker_progress keyed by pg_backend_pid()) in the same '
        'transaction; the shared migration_run row is never updated per chunk. '
        'The pending/cancelled and successor guards make a second call or a '
        'terminal-boundary call a P0C02 error without double-incrementing the '
        'shard. SECURITY DEFINER because the caller-owned '
        'chunk worker intentionally has no metadata write privileges.';
