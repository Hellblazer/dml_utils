CREATE OR REPLACE FUNCTION dml_utils_lib.record_migration_boundary_retry(
    i_run_id dml_utils_data.non_null_bigint,
    i_boundary_no dml_utils_data.non_negative_bigint,
    i_attempt_started_at dml_utils_data.non_null_timestamptz,
    i_retry_backoff_ms dml_utils_data.non_negative_integer
)
    RETURNS integer
    LANGUAGE plpgsql
    VOLATILE
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_retry_count      integer;
    l_previous_attempt timestamptz;
BEGIN
    -- Lock the pending boundary and read its current retry state. A boundary
    -- completed or cancelled by another worker while this worker was failing
    -- cannot be retried; nor can one currently locked by another worker's claim.
    -- SKIP LOCKED makes that case non-blocking (so an inherited lock_timeout
    -- cannot abort the failure handler), and returning 0 lets the caller skip
    -- the retry instead of failing the run over a boundary another worker now
    -- owns.
    SELECT boundary.retry_count::integer,
           boundary.retry_attempt_started_at
    INTO l_retry_count, l_previous_attempt
    FROM dml_utils_data.migration_boundary AS boundary
    WHERE boundary.run_id = i_run_id
      AND boundary.boundary_no = i_boundary_no
      AND boundary.completed_at IS NULL
      AND boundary.cancelled_at IS NULL
        FOR NO KEY UPDATE SKIP LOCKED;

    IF NOT FOUND THEN
        RETURN 0;
    END IF;

    -- A new processing attempt resets the per-boundary retry budget lazily; the
    -- first failure of the new attempt is attempt 1 even if a previous attempt
    -- left a count and retry_after behind.
    IF l_previous_attempt IS DISTINCT FROM i_attempt_started_at THEN
        l_retry_count := 0;
    END IF;
    l_retry_count := l_retry_count + 1;

    UPDATE dml_utils_data.migration_boundary
    SET retry_count              = l_retry_count::dml_utils_data.non_negative_integer,
        retry_attempt_started_at = i_attempt_started_at,
        retry_after              = CASE
                                       WHEN i_retry_backoff_ms = 0 THEN NULL
                                       ELSE pg_catalog.clock_timestamp()
                                           + pg_catalog.make_interval(
                                                    secs => i_retry_backoff_ms::double precision
                                                        / 1000.0)
            END
    WHERE run_id = i_run_id
      AND boundary_no = i_boundary_no;

    RETURN l_retry_count;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.record_migration_boundary_retry IS
    'Atomically records one retryable failure for a pending boundary in the '
        'current attempt: locks the pending row FOR NO KEY UPDATE SKIP LOCKED, resets the '
        'count when the stored attempt timestamp differs from '
        'i_attempt_started_at, increments retry_count, and sets retry_after to '
        'clock_timestamp() + i_retry_backoff_ms (NULL when the backoff is 0 so '
        'the boundary is immediately claimable). Returns the new retry count; the '
        'worker compares it with max_retries. Locks with SKIP LOCKED: returns 0 '
        'when the boundary is missing, completed, cancelled, or locked by another '
        'worker''s claim (for example another worker took it after this worker''s '
        'claim rolled back), so the caller can skip the retry without blocking or '
        'overwriting terminal state. SECURITY DEFINER with pinned search_path so '
        'the invoker-owned worker can update metadata without write grants.';
