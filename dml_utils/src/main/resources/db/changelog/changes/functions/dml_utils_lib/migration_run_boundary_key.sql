CREATE OR REPLACE FUNCTION dml_utils_lib.migration_run_boundary_key(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS TABLE
            (
                o_key_columns name[],
                o_key_kinds   text[]
            )
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
AS
$$
DECLARE
    l_chunk_by            dml_utils_data.chunking_strategy;
    l_schema_name         text;
    l_table_name          text;
    l_ordered_key_columns name[];
    l_ordered_key_kinds   text[];
    l_stored_key_columns  name[];
    l_stored_key_kinds    text[];
    l_key_columns         name[] := ARRAY []::name[];
    l_key_kinds           text[] := ARRAY []::text[];
    l_key                 record;
BEGIN
    SELECT run.chunk_by,
           run.driving_table_schema_name::text,
           run.driving_table_name::text,
           run.ordered_key_columns,
           run.ordered_key_kinds,
           run.primary_key_columns,
           run.primary_key_kinds
    INTO l_chunk_by,
        l_schema_name,
        l_table_name,
        l_ordered_key_columns,
        l_ordered_key_kinds,
        l_stored_key_columns,
        l_stored_key_kinds
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration run % does not exist', i_run_id
            USING ERRCODE = 'P0002';
    END IF;

    -- A blocks run chunks by ctid and has no key. A partition-wise blocks run
    -- still resolves to no key, even though it has leaves.
    IF l_chunk_by = 'blocks' THEN
        RETURN QUERY SELECT NULL::name[], NULL::text[];
        RETURN;
    END IF;

    -- An ordered-key run applied the descriptor resolved from the parent index
    -- when it started. The same descriptor must drive every leaf; a missing one
    -- is corrupt state, not something to recompute from a leaf.
    IF l_chunk_by = 'ordered_key' THEN
        -- The table constraints already require a 1..4 column, matching-length,
        -- NULL-free descriptor; check it again so a directly mutated row cannot
        -- return a short or mismatched key.
        IF l_ordered_key_columns IS NULL OR l_ordered_key_kinds IS NULL
            OR pg_catalog.cardinality(l_ordered_key_columns) NOT BETWEEN 1 AND 4
            OR pg_catalog.cardinality(l_ordered_key_kinds)
               <> pg_catalog.cardinality(l_ordered_key_columns)
            OR pg_catalog.array_ndims(l_ordered_key_columns) IS DISTINCT FROM 1
            OR pg_catalog.array_lower(l_ordered_key_columns, 1) IS DISTINCT FROM 1
            OR pg_catalog.array_ndims(l_ordered_key_kinds) IS DISTINCT FROM 1
            OR pg_catalog.array_lower(l_ordered_key_kinds, 1) IS DISTINCT FROM 1
            OR (CASE
                    WHEN pg_catalog.array_ndims(l_ordered_key_columns) = 1
                        THEN pg_catalog.array_position(l_ordered_key_columns, NULL::name) IS NOT NULL
                    ELSE TRUE
                    END)
            OR (CASE
                    WHEN pg_catalog.array_ndims(l_ordered_key_kinds) = 1
                        THEN pg_catalog.array_position(l_ordered_key_kinds, NULL::text) IS NOT NULL
                    ELSE TRUE
                    END)
            OR NOT (l_ordered_key_kinds
                    <@ ARRAY ['bigint', 'text', 'uuid', 'timestamptz', 'bytea']::text[])
        THEN
            RAISE EXCEPTION 'ordered-key run % has no valid stored key descriptor', i_run_id
                USING ERRCODE = '55000';
        END IF;
        PERFORM dml_utils_lib.assert_migration_run_key_collations(i_run_id => i_run_id);
        RETURN QUERY SELECT l_ordered_key_columns, l_ordered_key_kinds;
        RETURN;
    END IF;

    -- Primary key: re-read from the live parent on every call. The run snapshots
    -- the descriptor at creation (primary_key_columns/kinds); every caller must
    -- use that same descriptor or the stored boundary values are reinterpreted
    -- against a different key. The live read is still needed so the rendered
    -- chunk SQL is tied to the catalog the scan actually runs against, so this
    -- function compares the two and fails closed instead of returning a mixed
    -- descriptor. This matters between leaves of a partition-wise run: each leaf
    -- is a separate committed worker transaction, so DDL can commit between them.
    IF l_chunk_by = 'primary_key' THEN
        -- One traversal yields both arrays; reading the columns and the kinds
        -- through two helpers traversed primary_key_attributes twice and repeated
        -- its arity check.
        BEGIN
            FOR l_key IN
                SELECT attr.column_name, attr.column_type, attr.key_kind
                FROM dml_utils_lib.primary_key_attributes(
                             i_schema_name => l_schema_name,
                             i_table_name => l_table_name) AS attr
                ORDER BY attr.ordinality
                LOOP
                    IF l_key.key_kind IS NULL THEN
                        RAISE EXCEPTION 'primary key column %.%.% has unsupported type %',
                            l_schema_name, l_table_name, l_key.column_name, l_key.column_type
                            USING ERRCODE = '22023';
                    END IF;
                    l_key_columns := l_key_columns || l_key.column_name;
                    l_key_kinds := l_key_kinds || l_key.key_kind;
                END LOOP;

            -- The attributes read and this count share the snapshot, so a mismatch
            -- is a catalog inconsistency, not a concurrent change (55000).
            PERFORM dml_utils_lib.assert_primary_key_arity_matches(
                    i_schema_name => l_schema_name,
                    i_table_name => l_table_name,
                    i_column_count => pg_catalog.cardinality(l_key_columns));
        EXCEPTION
            WHEN undefined_table
                OR invalid_schema_name
                OR invalid_parameter_value
                OR wrong_object_type
                OR feature_not_supported THEN
                -- A dropped/renamed/replaced table or schema, or a key that became
                -- unusable (no primary key, too many columns, unsupported type),
                -- is the snapshotted key becoming unusable. Report it as the
                -- run-state failure rather than leaking the resolver's code. A
                -- hand-inserted run has no snapshot to protect, so keep the
                -- resolver's original error for it.
                IF l_stored_key_columns IS NOT NULL THEN
                    RAISE EXCEPTION 'the primary key of %.% is no longer usable for run %: %',
                        l_schema_name, l_table_name, i_run_id, SQLERRM
                        USING ERRCODE = '55000';
                END IF;
                RAISE;
        END;

        IF l_stored_key_columns IS NOT NULL
            AND (l_key_columns IS DISTINCT FROM l_stored_key_columns
                OR l_key_kinds IS DISTINCT FROM l_stored_key_kinds)
        THEN
            RAISE EXCEPTION
                'the primary key of %.% no longer matches the key run % was created with',
                l_schema_name, l_table_name, i_run_id
                USING ERRCODE = '55000';
        END IF;

        PERFORM dml_utils_lib.assert_migration_run_key_collations(i_run_id => i_run_id);

        RETURN QUERY SELECT l_key_columns, l_key_kinds;
        RETURN;
    END IF;

    -- The strategy enum has exactly the three values handled above; this is
    -- defensive so a future value cannot silently fall through to primary-key
    -- semantics.
    RAISE EXCEPTION 'unsupported chunking strategy %', l_chunk_by
        USING ERRCODE = '22023';
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.migration_run_boundary_key IS
    'Returns the boundary-key columns and kinds a run chunks by: NULL for blocks, '
        'the stored ordered-key descriptor for ordered_key, and the driving '
        'parent''s live primary key for primary_key (columns and kinds from one '
        'primary_key_attributes traversal, with the arity check). Every leaf of a '
        'run must use the same key order; a primary-key run snapshots its key at '
        'creation, and this routine fails closed with 55000 when the live key is '
        'dropped, unusable, different from that snapshot, or its key-column '
        'collations no longer match the stored collation snapshot. Resume applies '
        'the same guards. An unsupported strategy is rejected with 22023 rather '
        'than falling through.';
