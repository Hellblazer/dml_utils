CREATE OR REPLACE FUNCTION dml_utils_lib.assert_migration_run_key_collations(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS void
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_run  record;
    l_leaf record;
BEGIN
    SELECT run.chunk_by,
           run.partition_wise,
           run.driving_table_schema_name::text AS schema_name,
           run.driving_table_name::text        AS table_name
    INTO l_run
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration run % does not exist', i_run_id
            USING ERRCODE = 'P0002';
    END IF;

    IF l_run.chunk_by = 'blocks' THEN
        RETURN;
    END IF;

    PERFORM dml_utils_lib.assert_migration_leaf_key_collations(
            i_run_id => i_run_id,
            i_schema_name => l_run.schema_name::dml_utils_data.non_null_text,
            i_table_name => l_run.table_name::dml_utils_data.non_null_text);

    IF l_run.partition_wise THEN
        FOR l_leaf IN
            SELECT leaf.leaf_schema_name::text AS schema_name,
                   leaf.leaf_name::text        AS table_name
            FROM dml_utils_data.migration_run_leaf AS leaf
            WHERE leaf.run_id = i_run_id
            ORDER BY leaf.leaf_ordinal
            LOOP
                PERFORM dml_utils_lib.assert_migration_leaf_key_collations(
                        i_run_id => i_run_id,
                        i_schema_name => l_leaf.schema_name::dml_utils_data.non_null_text,
                        i_table_name => l_leaf.table_name::dml_utils_data.non_null_text);
            END LOOP;
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_migration_run_key_collations IS
    'Checks the stored key-collation snapshot of a run against the live parent '
        'table and, for a partition-wise run, every manifest leaf. Raises '
        'object_not_in_prerequisite_state (55000) when any key column''s collation '
        'differs; blocks runs and legacy rows without a snapshot are no-ops.';
