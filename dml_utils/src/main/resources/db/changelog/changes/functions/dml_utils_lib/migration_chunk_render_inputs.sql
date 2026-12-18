CREATE OR REPLACE FUNCTION dml_utils_lib.migration_chunk_render_inputs(
    i_run_id dml_utils_data.non_null_bigint,
    i_boundary_no dml_utils_data.non_negative_bigint,
    i_partition_wise dml_utils_data.non_null_boolean,
    i_key_kinds dml_utils_data.non_null_element_text_array,
    i_default_schema_name dml_utils_data.non_null_text,
    i_default_table_name dml_utils_data.non_null_text,
    OUT o_leaf_ordinal integer,
    OUT o_chunk_schema_name text,
    OUT o_chunk_table_name text,
    OUT o_start_values text[],
    OUT o_end_values text[],
    OUT o_is_final boolean
)
    RETURNS SETOF record
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_end_leaf_ordinal     integer;
    l_terminal_bigint      bigint[];
    l_terminal_text        text[];
    l_terminal_uuid        uuid[];
    l_terminal_timestamptz timestamptz[];
    l_terminal_bytea       bytea[];
    l_terminal_key         dml_utils_data.migration_key;
BEGIN
    -- Derive one chunk's render inputs from a boundary row that the caller has
    -- already selected (the advisory selector skips it in flight; the claim helper
    -- locks it FOR NO KEY UPDATE). The start and end key values come from
    -- migration_key_pair_values in one call; the leaf row rides along because it
    -- is immutable once the run is finalized.
    --
    -- Boundaries are contiguous 0..N, where N is the terminal high-water
    -- boundary; the next boundary is b + 1. The old max(boundary_no) test marked
    -- a chunk final exactly when next.boundary_no = N, i.e. b = N - 1. That is
    -- equivalent to NOT EXISTS(boundary_no = b + 2): for every b <= N - 2, b + 2
    -- is a boundary <= N, while b = N - 1 asks for N + 1, which cannot exist.
    -- The NOT EXISTS test avoids scanning the run's boundaries for a max on
    -- every chunk.
    SELECT b.leaf_ordinal,
           next.leaf_ordinal,
           leaf.leaf_schema_name::text,
           leaf.leaf_name::text,
           (leaf.terminal_boundary_id).bigint_values,
           (leaf.terminal_boundary_id).text_values,
           (leaf.terminal_boundary_id).uuid_values,
           (leaf.terminal_boundary_id).timestamptz_values,
           (leaf.terminal_boundary_id).bytea_values,
           pair.o_start_values,
           pair.o_end_values,
           NOT EXISTS (SELECT 1
                       FROM dml_utils_data.migration_boundary AS later
                       WHERE later.run_id = b.run_id
                         AND later.boundary_no = b.boundary_no + 2)
    INTO o_leaf_ordinal, l_end_leaf_ordinal, o_chunk_schema_name,
        o_chunk_table_name, l_terminal_bigint, l_terminal_text, l_terminal_uuid,
        l_terminal_timestamptz, l_terminal_bytea, o_start_values, o_end_values,
        o_is_final
    FROM dml_utils_data.migration_boundary AS b
             JOIN dml_utils_data.migration_boundary AS next
                  ON next.run_id = b.run_id
                      AND next.boundary_no = b.boundary_no + 1
             LEFT JOIN dml_utils_data.migration_run_leaf AS leaf
                       ON leaf.run_id = b.run_id
                           AND leaf.leaf_ordinal = b.leaf_ordinal
             CROSS JOIN LATERAL dml_utils_lib.migration_key_pair_values(
            i_start_key => b.boundary_id,
            i_end_key => next.boundary_id,
            i_key_kinds => i_key_kinds) AS pair
    WHERE b.run_id = i_run_id
      AND b.boundary_no = i_boundary_no;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    IF i_partition_wise::boolean THEN
        IF o_chunk_schema_name IS NULL THEN
            RAISE EXCEPTION 'partition tree changed for run %: leaf ordinal % is missing from the manifest',
                i_run_id, o_leaf_ordinal
                USING ERRCODE = '55000';
        END IF;

        -- The next boundary belongs to a different leaf, so this is the last
        -- chunk of this leaf and the next leaf's start is not a valid upper
        -- bound for it. End it at the leaf's calculation-time high-water
        -- snapshot and make the bound inclusive, so deletes since calculation
        -- cannot regress it.
        IF l_end_leaf_ordinal IS DISTINCT FROM o_leaf_ordinal THEN
            l_terminal_key := ROW (l_terminal_bigint, l_terminal_text,
                l_terminal_uuid,
                l_terminal_timestamptz, l_terminal_bytea)::dml_utils_data.migration_key;
            IF l_terminal_key IS NULL THEN
                RAISE EXCEPTION 'leaf ordinal % of run % has no terminal snapshot',
                    o_leaf_ordinal, i_run_id
                    USING ERRCODE = '55000';
            END IF;
            o_end_values := dml_utils_lib.migration_key_values(
                    i_key => l_terminal_key,
                    i_key_kinds => i_key_kinds);
            o_is_final := true;
        END IF;
    ELSE
        o_chunk_schema_name := i_default_schema_name;
        o_chunk_table_name := i_default_table_name;
    END IF;

    RETURN NEXT;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.migration_chunk_render_inputs IS
    'Derives one chunk''s render inputs (leaf ordinal, chunk schema/table, start '
        'and end key values, final flag) from an already selected start boundary '
        'and its following boundary. Used by claim_next_migration_boundary to '
        'return the render inputs for the boundary a worker claimed. '
        'For partition-wise runs the last chunk of each leaf is ended at the '
        'manifest terminal snapshot with an inclusive bound and marked final; a '
        'missing manifest leaf or terminal snapshot raises 55000. Returns no row '
        'when the boundary does not exist or has no following boundary. The final '
        'flag uses NOT EXISTS(boundary_no + 2) instead of a per-call max scan, '
        'equivalent to the old max test for contiguous boundaries 0..N.';
