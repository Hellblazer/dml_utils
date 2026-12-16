CREATE OR REPLACE FUNCTION dml_utils_lib.reconcile_migration_run_progress(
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
    -- A run created under this protocol already has its zero-valued baseline
    -- shard; its worker shards are maintained atomically by chunk completion,
    -- so there is nothing to reconcile.
    IF EXISTS (SELECT 1
               FROM dml_utils_data.migration_run_worker_progress AS progress
               WHERE progress.run_id = i_run_id
                 AND progress.worker_pid = 0)
    THEN
        RETURN;
    END IF;

    -- No baseline means a legacy run (or a run whose shards are missing or
    -- stale). Serialize concurrent reconciliations on the run row, then re-check
    -- the baseline under the lock: only one caller may replace the shards.
    PERFORM 1
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id
        FOR UPDATE;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    IF EXISTS (SELECT 1
               FROM dml_utils_data.migration_run_worker_progress AS progress
               WHERE progress.run_id = i_run_id
                 AND progress.worker_pid = 0)
    THEN
        RETURN;
    END IF;

    -- Derive the exact baseline from authoritative completed chunk-start
    -- boundaries (a chunk start has a following boundary; the terminal
    -- high-water boundary has none and is not a chunk). All earlier observed
    -- shard rows are discarded because their totals are already included in
    -- this snapshot; future completions add to the baseline from this point.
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

    DELETE
    FROM dml_utils_data.migration_run_worker_progress
    WHERE run_id = i_run_id;

    INSERT INTO dml_utils_data.migration_run_worker_progress
        (run_id, worker_pid, completed_chunks, rows_affected)
    VALUES (i_run_id, 0, l_completed_chunks, l_rows_affected);
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.reconcile_migration_run_progress IS
    'Backfills the reserved reconciliation/baseline shard (worker_pid = 0) of a '
        'run that has none with exact completed-chunk and rows-affected totals '
        'derived from completed chunk-start migration_boundary rows, discarding '
        'any stale or partial progress shards in the same transaction. A run '
        'created under the sharded protocol already has its baseline row, so '
        'this is a no-op; concurrent calls serialize on the migration_run row '
        'and only one writes. SECURITY DEFINER so the invoker-owned coordinator '
        'and resume paths do not need direct metadata write privileges.';
