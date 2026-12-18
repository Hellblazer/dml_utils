CREATE OR REPLACE FUNCTION dml_utils_lib.calculate_migration_leaf(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS integer
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_leaf             record;
    l_boundary_count   bigint;
    l_terminal_key     dml_utils_data.migration_key;
    l_last_start_key   dml_utils_data.migration_key;
    l_key_columns      name[];
    l_key_kinds        text[];
    l_key_collations   text[];
    l_start_values     text[];
    l_end_values       text[];
    l_first_difference integer;
    l_block_terminal   bigint;
    l_block_last_start bigint;
    l_cancelled_at     timestamptz;
BEGIN
    -- The post-claim cancellation and terminal-snapshot checks rely on each
    -- statement taking a fresh READ COMMITTED snapshot.
    PERFORM dml_utils_lib.assert_read_committed();

    SELECT o_leaf_ordinal,
           o_leaf_schema_name,
           o_leaf_name,
           o_chunk_by,
           o_chunk_size
    INTO l_leaf
    FROM dml_utils_lib.claim_next_migration_leaf(i_run_id => i_run_id);

    IF NOT FOUND THEN
        RETURN NULL;
    END IF;

    -- Re-check after the claim for a cancellation that committed while the
    -- claim was in progress. Releasing the claim leaves the manifest unchanged
    -- for the cancelled run rather than inserting boundaries after cancellation.
    SELECT run.cancelled_at
    INTO l_cancelled_at
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id;

    IF l_cancelled_at IS NOT NULL THEN
        UPDATE dml_utils_data.migration_run_leaf
        SET state                = 'pending',
            boundary_count       = 0,
            terminal_boundary_id = NULL,
            calculated_at        = NULL,
            error_sqlstate       = NULL,
            error_message        = NULL
        WHERE run_id = i_run_id
          AND leaf_ordinal = l_leaf.o_leaf_ordinal;
        RETURN NULL;
    END IF;

    EXECUTE dml_utils_lib.leaf_boundary_population_sql(
            i_chunk_by => l_leaf.o_chunk_by,
            i_chunk_size => l_leaf.o_chunk_size,
            i_leaf_schema_name => l_leaf.o_leaf_schema_name,
            i_leaf_name => l_leaf.o_leaf_name,
            i_run_id => i_run_id,
            i_leaf_ordinal => l_leaf.o_leaf_ordinal);

    SELECT pg_catalog.count(*)::bigint
    INTO l_boundary_count
    FROM dml_utils_data.migration_boundary AS boundary
    WHERE boundary.run_id = i_run_id
      AND boundary.leaf_ordinal = l_leaf.o_leaf_ordinal;

    -- Snapshot the leaf's high-water key now, while its rows are the ones the
    -- starts were built from. The runner bounds the leaf's last chunk here, so a
    -- later delete or insert cannot regress or extend it.
    l_terminal_key := dml_utils_lib.leaf_terminal_boundary_id(
            i_run_id => i_run_id,
            i_leaf_ordinal => l_leaf.o_leaf_ordinal);

    -- The population and the terminal snapshot are separate statements, so under
    -- READ COMMITTED they do not share a snapshot. A concurrent delete/truncate
    -- can leave starts without a terminal; a concurrent insert can leave a
    -- terminal without starts, which would otherwise be discarded silently (the
    -- leaf recorded as empty, its rows never migrated). Reject both directions
    -- with a descriptive error instead of a bare constraint violation.
    -- Compare against IS NULL, not IS NOT NULL: for a composite value
    -- `x IS NOT NULL` is true only when *every* field is non-null, and a
    -- migration_key always has NULL arrays for the unused kinds.
    IF (l_boundary_count > 0) = (l_terminal_key IS NULL) THEN
        RAISE EXCEPTION
            'leaf % of run % has % boundaries but %terminal snapshot; retry the calculation',
            l_leaf.o_leaf_ordinal, i_run_id, l_boundary_count,
            CASE WHEN l_terminal_key IS NULL THEN 'no ' ELSE 'a ' END
            USING ERRCODE = '55000';
    END IF;

    -- A delete from the tail of the leaf between the population statement and
    -- the terminal snapshot can leave a terminal below the last start. That
    -- leaf would later render a reversed range and fail with 22023 on every
    -- attempt, so reject it now as a retryable calculation failure.
    IF l_boundary_count > 0 THEN
        -- Assign from a scalar subquery: a composite SELECT ... INTO variable
        -- goes through the text I/O path and fails on the nested arrays.
        l_last_start_key := (SELECT boundary.boundary_id
                             FROM dml_utils_data.migration_boundary AS boundary
                             WHERE boundary.run_id = i_run_id
                               AND boundary.leaf_ordinal = l_leaf.o_leaf_ordinal
                             ORDER BY boundary.boundary_no DESC
                             LIMIT 1);

        IF l_leaf.o_chunk_by = 'blocks' THEN
            l_block_terminal := (l_terminal_key).bigint_values[1];
            l_block_last_start := (l_last_start_key).bigint_values[1];
            IF l_block_terminal <= l_block_last_start THEN
                RAISE EXCEPTION
                    'leaf % of run % terminal block % is not after its last start block %; retry the calculation',
                    l_leaf.o_leaf_ordinal, i_run_id, l_block_terminal,
                    l_block_last_start
                    USING ERRCODE = '55000';
            END IF;
        ELSE
            SELECT key.o_key_columns, key.o_key_kinds
            INTO l_key_columns, l_key_kinds
            FROM dml_utils_lib.migration_run_boundary_key(i_run_id => i_run_id) AS key;

            SELECT columns.o_key_collations
            INTO l_key_collations
            FROM dml_utils_lib.build_key_render_columns(
                         i_table_alias => 't',
                         i_schema_name => l_leaf.o_leaf_schema_name,
                         i_table_name => l_leaf.o_leaf_name,
                         i_key_columns => l_key_columns,
                         i_key_kinds => l_key_kinds) AS columns;

            SELECT pair.o_start_values, pair.o_end_values
            INTO l_start_values, l_end_values
            FROM dml_utils_lib.migration_key_pair_values(
                         i_start_key => l_last_start_key,
                         i_end_key => l_terminal_key,
                         i_key_kinds => l_key_kinds) AS pair;

            SELECT literals.o_first_difference
            INTO l_first_difference
            FROM dml_utils_lib.build_chunk_boundary_literals(
                         i_column_names => l_key_columns::text[],
                         i_key_kinds => l_key_kinds,
                         i_key_collations => l_key_collations,
                         i_start_values => l_start_values,
                         i_end_values => l_end_values) AS literals;

            IF l_first_difference > 0 THEN
                RAISE EXCEPTION
                    'leaf % of run % terminal snapshot is below its last start key; retry the calculation',
                    l_leaf.o_leaf_ordinal, i_run_id
                    USING ERRCODE = '55000';
            END IF;
        END IF;
    END IF;

    UPDATE dml_utils_data.migration_run_leaf
    SET state                = 'calculated',
        boundary_count       = l_boundary_count,
        -- CASE, not a bare assignment: an empty leaf must store SQL NULL, not an
        -- all-NULL composite (which the terminal constraint would see as a value).
        terminal_boundary_id = CASE WHEN l_boundary_count > 0 THEN l_terminal_key END,
        calculated_at        = pg_catalog.clock_timestamp(),
        error_sqlstate       = NULL,
        error_message        = NULL
    WHERE run_id = i_run_id
      AND leaf_ordinal = l_leaf.o_leaf_ordinal;

    RETURN l_leaf.o_leaf_ordinal;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.calculate_migration_leaf IS
    'Calculates one partition-wise leaf in the caller''s transaction: '
        'claim_next_migration_leaf claims and authorizes the first pending/failed/'
        'stale-calculating leaf, leaf_boundary_population_sql appends its chunk '
        'starts, and this routine records the boundary count, high-water snapshot '
        'and calculated state. Returns the ordinal, or NULL when the run is '
        'finalized, cancelled or fully calculated. If the population and the '
        'terminal snapshot disagree (either direction, for example a concurrent '
        'insert, delete or truncate on the leaf), or the terminal falls below the '
        'last start (blocks: at or below it), it raises 55000 and the leaf can be '
        'retried.';
