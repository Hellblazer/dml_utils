-- Recreates the three per-chunk-path routines dropped by 019 when rolling back a
-- database that was upgraded from a release which still had those changesets
-- (its Liquibase history still records the old function changesets). A fresh
-- database built from the current changelog never had the routines, so each
-- block is a no-op there and the pre-019 catalog is restored.
DO
$guard$
    BEGIN

        IF EXISTS (SELECT 1
                   FROM liquibase.dml_utils_databasechangelog
                   WHERE id = 'function-dml_utils_lib.claim_migration_boundary')
        THEN
            EXECUTE $function_claimmigrationboundary$
CREATE OR REPLACE FUNCTION dml_utils_lib.claim_migration_boundary(
    i_run_id dml_utils_data.non_null_bigint,
    i_boundary_no dml_utils_data.non_negative_bigint
)
    RETURNS timestamptz
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_boundary_no bigint;
BEGIN
    -- Lock the boundary row for the rest of the caller's transaction. The lock
    -- is retained after this SECURITY DEFINER function returns, so a concurrent
    -- worker blocks here and then re-checks completed_at under READ COMMITTED.
    SELECT b.boundary_no
    INTO l_boundary_no
    FROM dml_utils_data.migration_boundary AS b
    WHERE b.run_id = i_run_id
      AND b.boundary_no = i_boundary_no
      AND b.completed_at IS NULL
      AND b.cancelled_at IS NULL
        FOR UPDATE;

    IF l_boundary_no IS NULL THEN
        -- P0C01 is the claim protocol's dedicated no-row code. It must not be
        -- P0002: a P0002 raised by the user's chunk SQL would otherwise be
        -- mistaken by run_migration_chunks for a benign concurrent claim and
        -- retried forever.
        RAISE EXCEPTION 'migration boundary % for run % was not found, is already completed or was cancelled',
            i_boundary_no, i_run_id
            USING ERRCODE = 'P0C01';
    END IF;

    -- The coordinator records this as started_at only after the chunk succeeds.
    RETURN pg_catalog.clock_timestamp();
END;
$$;
$function_claimmigrationboundary$;
            EXECUTE $comment_claimmigrationboundary$
COMMENT ON FUNCTION dml_utils_lib.claim_migration_boundary IS
    'Locks one pending migration_boundary row for the caller''s transaction and '
        'returns the claim timestamp. SECURITY DEFINER so the invoker-owned '
        'process_migration_chunk does not need metadata write privileges. The row '
        'lock is retained until the caller''s transaction ends.';
$comment_claimmigrationboundary$;
            EXECUTE 'REVOKE EXECUTE ON FUNCTION dml_utils_lib.claim_migration_boundary('
                || 'dml_utils_data.non_null_bigint, dml_utils_data.non_negative_bigint) FROM public';
            EXECUTE 'GRANT EXECUTE ON FUNCTION dml_utils_lib.claim_migration_boundary('
                || 'dml_utils_data.non_null_bigint, dml_utils_data.non_negative_bigint) TO dml_utils_caller';
        END IF;

        IF EXISTS (SELECT 1
                   FROM liquibase.dml_utils_databasechangelog
                   WHERE id = 'function-dml_utils_lib.process_migration_chunk')
        THEN
            EXECUTE $function_processmigrationchunk$
CREATE OR REPLACE FUNCTION dml_utils_lib.process_migration_chunk(
    i_run_id dml_utils_data.non_null_bigint,
    i_boundary_no dml_utils_data.non_negative_bigint,
    i_sql_text dml_utils_data.non_null_text
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_started_at    timestamptz;
    l_rows_affected bigint;
BEGIN
    -- Claim the boundary through the owner-owned helper. The helper locks the
    -- row with SELECT ... FOR UPDATE and retains that lock until this caller's
    -- transaction ends; a concurrent worker blocks and then finds completed_at
    -- set under READ COMMITTED. This routine stays SECURITY INVOKER so the chunk
    -- SQL below runs as the caller; the helper is the only metadata writer.
    l_started_at := dml_utils_lib.claim_migration_boundary(
            i_run_id => i_run_id,
            i_boundary_no => i_boundary_no);

    -- The chunk SQL is fully formed by dml_utils_lib.render_chunk_sql from
    -- validated identifiers and literal ids; this is the intended dynamic-SQL
    -- boundary for running one chunk. Because this function is SECURITY INVOKER,
    -- the statement runs with the caller's privileges and can do nothing the
    -- caller could not do by running it directly. If it fails, the worker
    -- transaction aborts and the claim rolls back, leaving the boundary
    -- unclaimed for a retry.
    EXECUTE i_sql_text;
    GET DIAGNOSTICS l_rows_affected = ROW_COUNT;

    -- Complete the boundary through the owner-owned helper. The row lock from
    -- claim_migration_boundary is still held, so no other transaction can
    -- interleave; the helper writes both timestamps, the affected-row count and
    -- advances the run counters in this same transaction. ROW_COUNT is the
    -- affected-row count for DML and the returned-row count for the
    -- run_function_over_table SELECT template.
    PERFORM dml_utils_lib.complete_migration_boundary(
            i_run_id => i_run_id,
            i_boundary_no => i_boundary_no,
            i_started_at => l_started_at,
            i_rows_affected => l_rows_affected);
END;
$$;
$function_processmigrationchunk$;
            EXECUTE $comment_processmigrationchunk$
COMMENT ON FUNCTION dml_utils_lib.process_migration_chunk IS
    'Claims one migration boundary through the owner-owned claim helper, runs its '
        'chunk SQL as the caller, captures ROW_COUNT, then completes the boundary '
        'through the owner-owned completion helper; raises P0C01 when the boundary '
        'is missing, already completed or cancelled. ROW_COUNT is the affected-row '
        'count for DML and the returned-row count for the run_function_over_table '
        'SELECT template. The routine is SECURITY INVOKER so the chunk SQL runs with '
        'the invoker''s privileges; metadata writes are delegated to SECURITY '
        'DEFINER helpers.';
$comment_processmigrationchunk$;
            EXECUTE 'REVOKE EXECUTE ON FUNCTION dml_utils_lib.process_migration_chunk('
                ||
                    'dml_utils_data.non_null_bigint, dml_utils_data.non_negative_bigint, dml_utils_data.non_null_text) FROM public';
            EXECUTE 'GRANT EXECUTE ON FUNCTION dml_utils_lib.process_migration_chunk('
                ||
                    'dml_utils_data.non_null_bigint, dml_utils_data.non_negative_bigint, dml_utils_data.non_null_text) TO dml_utils_caller';
        END IF;

        IF EXISTS (SELECT 1
                   FROM liquibase.dml_utils_databasechangelog
                   WHERE id = 'function-dml_utils_lib.next_migration_chunk')
        THEN
            EXECUTE $function_nextmigrationchunk$
CREATE OR REPLACE FUNCTION dml_utils_lib.next_migration_chunk(
    i_run_id dml_utils_data.non_null_bigint,
    i_partition_wise dml_utils_data.non_null_boolean,
    i_key_kinds dml_utils_data.non_null_element_text_array,
    i_in_flight_boundaries dml_utils_data.non_null_element_bigint_array,
    i_default_schema_name dml_utils_data.non_null_text,
    i_default_table_name dml_utils_data.non_null_text,
    OUT o_boundary_no bigint,
    OUT o_chunk_schema_name text,
    OUT o_chunk_table_name text,
    OUT o_start_values text[],
    OUT o_end_values text[],
    OUT o_is_final boolean
)
    RETURNS record
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_boundary_no bigint;
BEGIN
    SELECT b.boundary_no
    INTO l_boundary_no
    FROM dml_utils_data.migration_boundary AS b
             JOIN dml_utils_data.migration_boundary AS next
                  ON next.run_id = b.run_id
                      AND next.boundary_no = b.boundary_no + 1
    WHERE b.run_id = i_run_id
      AND b.completed_at IS NULL
      AND b.cancelled_at IS NULL
      AND b.boundary_no <> ALL (i_in_flight_boundaries)
    ORDER BY b.boundary_no
    LIMIT 1;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    SELECT info.o_chunk_schema_name,
           info.o_chunk_table_name,
           info.o_start_values,
           info.o_end_values,
           info.o_is_final
    INTO o_chunk_schema_name, o_chunk_table_name, o_start_values,
        o_end_values, o_is_final
    FROM dml_utils_lib.migration_chunk_render_inputs(
                 i_run_id => i_run_id,
                 i_boundary_no => l_boundary_no::dml_utils_data.non_negative_bigint,
                 i_partition_wise => i_partition_wise,
                 i_key_kinds => i_key_kinds,
                 i_default_schema_name => i_default_schema_name,
                 i_default_table_name => i_default_table_name) AS info;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    o_boundary_no := l_boundary_no;
END;
$$;
$function_nextmigrationchunk$;
            EXECUTE $comment_nextmigrationchunk$
COMMENT ON FUNCTION dml_utils_lib.next_migration_chunk IS
    'Selects the next unclaimed boundary for a run (not in flight) and returns '
        'its render inputs from the shared migration_chunk_render_inputs helper: '
        'start and end keys and, for a partition-wise run, the last chunk of each '
        'leaf ended at the manifest high-water snapshot with an inclusive bound. '
        'Returns no boundary number when nothing is left to launch. Selection is '
        'advisory: the coordinator claims the boundary atomically before running '
        'it, so two coordinators can select the same boundary and the claim '
        'decides. A missing leaf or terminal snapshot raises 55000.';
$comment_nextmigrationchunk$;
            EXECUTE 'REVOKE EXECUTE ON FUNCTION dml_utils_lib.next_migration_chunk('
                ||
                    'dml_utils_data.non_null_bigint, dml_utils_data.non_null_boolean, dml_utils_data.non_null_element_text_array, dml_utils_data.non_null_element_bigint_array, dml_utils_data.non_null_text, dml_utils_data.non_null_text) FROM public';
            EXECUTE 'GRANT EXECUTE ON FUNCTION dml_utils_lib.next_migration_chunk('
                ||
                    'dml_utils_data.non_null_bigint, dml_utils_data.non_null_boolean, dml_utils_data.non_null_element_text_array, dml_utils_data.non_null_element_bigint_array, dml_utils_data.non_null_text, dml_utils_data.non_null_text) TO dml_utils_caller';
        END IF;

    END;
$guard$;
