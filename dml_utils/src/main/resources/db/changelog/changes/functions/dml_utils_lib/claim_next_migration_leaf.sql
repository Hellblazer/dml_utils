CREATE OR REPLACE FUNCTION dml_utils_lib.claim_next_migration_leaf(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS TABLE
            (
                o_leaf_ordinal     integer,
                o_leaf_schema_name text,
                o_leaf_name        text,
                o_chunk_by         dml_utils_data.chunking_strategy,
                o_chunk_size       integer
            )
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_run          record;
    l_leaf         record;
    l_finalized_at timestamptz;
    l_cancelled_at timestamptz;
BEGIN
    -- The re-read after acquiring the leaf lock relies on a fresh READ COMMITTED
    -- snapshot to see a finalize or cancellation that committed while waiting.
    PERFORM dml_utils_lib.assert_read_committed();

    -- Read the run without locking its row: pause, resume, thread/sleep setters
    -- and cancellation all update this row, and the leaf scan can be long. The
    -- leaf row below is the claim lock; the run row is re-read after that lock
    -- is acquired so a concurrent finalize or cancellation is noticed before any
    -- boundary is inserted.
    SELECT run.partition_wise,
           run.boundaries_calculated_at,
           run.cancelled_at,
           run.chunk_by,
           run.chunk_size
    INTO l_run
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration run % does not exist', i_run_id
            USING ERRCODE = 'P0002';
    END IF;

    IF NOT l_run.partition_wise THEN
        RAISE EXCEPTION 'run % is not partition-wise', i_run_id
            USING ERRCODE = '22023';
    END IF;

    -- A finalized run has nothing left to calculate, and a cancelled run stops
    -- launching leaves. Both are a no-op so a resume can call this safely.
    IF l_run.boundaries_calculated_at IS NOT NULL OR l_run.cancelled_at IS NOT NULL THEN
        RETURN;
    END IF;

    -- The first leaf that is not calculated, in manifest order, locked FOR NO KEY
    -- UPDATE. This is the claim serialization: the lock is held for the leaf's
    -- transaction, while the run row stays free for pause/resume/setters/cancel.
    SELECT leaf.leaf_ordinal,
           leaf.leaf_schema_name,
           leaf.leaf_name
    INTO l_leaf
    FROM dml_utils_data.migration_run_leaf AS leaf
    WHERE leaf.run_id = i_run_id
      AND leaf.state <> 'calculated'
    ORDER BY leaf.leaf_ordinal
        FOR NO KEY UPDATE;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    -- Re-read the run state under a fresh READ COMMITTED snapshot after waiting
    -- for the leaf lock; a finalize or cancel that committed while we waited
    -- must not be followed by a new claim or boundary insert.
    SELECT run.boundaries_calculated_at, run.cancelled_at
    INTO l_finalized_at, l_cancelled_at
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration run % does not exist', i_run_id
            USING ERRCODE = 'P0002';
    END IF;
    IF l_finalized_at IS NOT NULL OR l_cancelled_at IS NOT NULL THEN
        RETURN;
    END IF;

    -- The stored range is only valid for the relation it was built from; fail
    -- closed on any change before appending more boundaries.
    PERFORM dml_utils_lib.assert_migration_leaf_unchanged(
            i_run_id => i_run_id,
            i_leaf_ordinal => l_leaf.leaf_ordinal);

    PERFORM dml_utils_lib.assert_migration_leaf_key_collations(
            i_run_id => i_run_id,
            i_schema_name => l_leaf.leaf_schema_name::dml_utils_data.non_null_text,
            i_table_name => l_leaf.leaf_name::dml_utils_data.non_null_text);

    -- This function is SECURITY DEFINER so the metadata writes and the leaf scan
    -- run as the owner. The scan must still be authorized by the caller; the
    -- shared helper recovers the effective caller from SET ROLE and checks the
    -- leaf, so the rule lives in one place.
    PERFORM dml_utils_lib.assert_caller_can_select_relation(
            i_schema_name => l_leaf.leaf_schema_name::dml_utils_data.non_null_text,
            i_table_name => l_leaf.leaf_name::dml_utils_data.non_null_text);

    -- Claim and calculation share the caller's transaction, so a crash leaves
    -- the leaf pending/failed rather than calculation without boundaries. A
    -- retried failed or stale-calculating leaf starts from an empty count.
    UPDATE dml_utils_data.migration_run_leaf AS leaf
    SET state          = 'calculating',
        boundary_count = 0,
        calculated_at  = NULL,
        error_sqlstate = NULL,
        error_message  = NULL
    WHERE leaf.run_id = i_run_id
      AND leaf.leaf_ordinal = l_leaf.leaf_ordinal;

    RETURN QUERY
        SELECT l_leaf.leaf_ordinal,
               l_leaf.leaf_schema_name::text,
               l_leaf.leaf_name::text,
               l_run.chunk_by,
               l_run.chunk_size::integer;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.claim_next_migration_leaf IS
    'Claims the first pending/failed/stale-calculating leaf in manifest order by '
        'locking its manifest row FOR NO KEY UPDATE (not the run row, so pause, '
        'resume, cancellation and setters do not block on a leaf scan), re-reads '
        'the run state after acquiring the lock, verifies the leaf still matches '
        'the manifest and its stored key-collation snapshot, checks the effective '
        'caller can SELECT it (assert_caller_can_select_relation) and marks it '
        'calculating. Returns the leaf identity plus the run''s chunk strategy and '
        'size, or no row when the run is finalized, cancelled or fully calculated. '
        'Requires READ COMMITTED (assert_read_committed raises 0A000) because the '
        'post-lock state re-read needs a fresh snapshot.';
