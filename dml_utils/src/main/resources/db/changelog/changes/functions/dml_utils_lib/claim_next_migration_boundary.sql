CREATE OR REPLACE FUNCTION dml_utils_lib.claim_next_migration_boundary(
    i_run_id dml_utils_data.non_null_bigint,
    i_partition_wise dml_utils_data.non_null_boolean,
    i_key_kinds dml_utils_data.non_null_element_text_array,
    i_default_schema_name dml_utils_data.non_null_text,
    i_default_table_name dml_utils_data.non_null_text,
    i_attempt_started_at dml_utils_data.non_null_timestamptz,
    OUT o_boundary_no bigint,
    OUT o_leaf_ordinal integer,
    OUT o_chunk_schema_name text,
    OUT o_chunk_table_name text,
    OUT o_start_values text[],
    OUT o_end_values text[],
    OUT o_is_final boolean,
    OUT o_claimed_at timestamptz,
    OUT o_has_more boolean
)
    RETURNS record
    LANGUAGE plpgsql
    VOLATILE
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_new_attempt boolean;
BEGIN
    -- Atomically claim the lowest pending chunk-start boundary. The join with
    -- the next boundary excludes the terminal high-water boundary, which has no
    -- following boundary. FOR NO KEY UPDATE locks only the claimed row b (not
    -- next, so adjacent claims do not skip each other) and is enough because a
    -- claimed boundary's key never changes; unlike FOR UPDATE it does not block
    -- the FOR KEY SHARE check a migration_error foreign-key insert takes
    -- (dml-aw7.18). SKIP LOCKED lets another worker take the next pending row
    -- immediately instead of waiting for this claim.
    --
    -- A boundary whose retry_after is in the future is skipped by workers during
    -- the global backoff; a boundary carrying retry state from a different
    -- processing attempt is immediately eligible and its stale retry state is
    -- reset below. A fresh boundary (NULL attempt timestamp, zero count, NULL
    -- retry_after) needs no reset or stamp, avoiding a per-chunk UPDATE on the
    -- normal success path.
    SELECT b.boundary_no,
           b.retry_attempt_started_at IS DISTINCT FROM i_attempt_started_at
               AND (b.retry_attempt_started_at IS NOT NULL
                   OR b.retry_count::integer <> 0
                   OR b.retry_after IS NOT NULL)
    INTO o_boundary_no, l_new_attempt
    FROM dml_utils_data.migration_boundary AS b
             JOIN dml_utils_data.migration_boundary AS next
                  ON next.run_id = b.run_id
                      AND next.boundary_no = b.boundary_no + 1
    WHERE b.run_id = i_run_id
      AND b.completed_at IS NULL
      AND b.cancelled_at IS NULL
      AND (b.retry_attempt_started_at IS DISTINCT FROM i_attempt_started_at
        OR b.retry_after IS NULL
        OR b.retry_after <= pg_catalog.clock_timestamp())
    ORDER BY b.boundary_no
    LIMIT 1 FOR NO KEY UPDATE OF b SKIP LOCKED;

    IF NOT FOUND THEN
        -- All outputs stay NULL when nothing is claimable: either the run is
        -- done or every remaining pending boundary is locked by another worker
        -- or waiting out a retry_after backoff.
        RETURN;
    END IF;

    -- Lazily reset the persisted retry budget only when a new processing attempt
    -- claims a boundary that still carries stale retry state. The row lock just
    -- acquired covers the update.
    IF l_new_attempt THEN
        UPDATE dml_utils_data.migration_boundary
        SET retry_attempt_started_at = i_attempt_started_at,
            retry_count              = 0,
            retry_after              = NULL
        WHERE run_id = i_run_id
          AND boundary_no = o_boundary_no;
    END IF;

    SELECT info.o_leaf_ordinal,
           info.o_chunk_schema_name,
           info.o_chunk_table_name,
           info.o_start_values,
           info.o_end_values,
           info.o_is_final
    INTO o_leaf_ordinal, o_chunk_schema_name, o_chunk_table_name,
        o_start_values, o_end_values, o_is_final
    FROM dml_utils_lib.migration_chunk_render_inputs(
                 i_run_id => i_run_id,
                 i_boundary_no => o_boundary_no::dml_utils_data.non_negative_bigint,
                 i_partition_wise => i_partition_wise,
                 i_key_kinds => i_key_kinds,
                 i_default_schema_name => i_default_schema_name,
                 i_default_table_name => i_default_table_name) AS info;

    o_claimed_at := pg_catalog.clock_timestamp();

    -- o_has_more reports another pending chunk-start boundary for this run,
    -- using the same join+next shape as the claim query so the terminal boundary
    -- is not mistaken for pending work. It can include boundaries currently
    -- claimed by other workers or waiting out a retry backoff; the caller uses
    -- it only to decide whether to throttle after a successful chunk.
    o_has_more := EXISTS (SELECT 1
                          FROM dml_utils_data.migration_boundary AS later
                                   JOIN dml_utils_data.migration_boundary AS later_next
                                        ON later_next.run_id = later.run_id
                                            AND later_next.boundary_no = later.boundary_no + 1
                          WHERE later.run_id = i_run_id
                            AND later.boundary_no <> o_boundary_no
                            AND later.completed_at IS NULL
                            AND later.cancelled_at IS NULL);
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.claim_next_migration_boundary IS
    'Atomically claims the lowest eligible pending chunk-start boundary for a run '
        'with FOR NO KEY UPDATE OF b SKIP LOCKED in boundary_no order and returns '
        'the start/end key values, leaf, chunk schema/table, final flag, claim '
        'timestamp (clock_timestamp() for complete_migration_boundary), and '
        'whether another pending chunk-start boundary remains (o_has_more, for '
        'worker throttling). A boundary with retry_after in the future is skipped '
        'during the global backoff; a new i_attempt_started_at lazily resets the '
        'persisted retry_count/retry_attempt_started_at/retry_after state only when '
        'the claimed boundary still carries retry state (a fresh boundary needs no '
        'reset update). The row lock is held until the caller''s transaction ends, '
        'so the claim, chunk SQL and completion commit atomically and a failed '
        'chunk leaves the boundary pending. Returns all NULLs when nothing is '
        'claimable. SECURITY DEFINER with search_path = pg_catalog, pg_temp so '
        'the invoker-owned worker can lock the metadata row without write grants; '
        'returns 55000 for a missing manifest leaf or terminal snapshot.';
