CREATE OR REPLACE FUNCTION dml_utils_lib.assert_migration_leaf_key_collations(
    i_run_id dml_utils_data.non_null_bigint,
    i_schema_name dml_utils_data.non_null_text,
    i_table_name dml_utils_data.non_null_text
)
    RETURNS void
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_columns    name[];
    l_kinds      text[];
    l_collations text[];
    l_live       text[];
BEGIN
    SELECT CASE
               WHEN run.chunk_by = 'primary_key' THEN run.primary_key_columns
               WHEN run.chunk_by = 'ordered_key' THEN run.ordered_key_columns
               END,
           CASE
               WHEN run.chunk_by = 'primary_key' THEN run.primary_key_kinds
               WHEN run.chunk_by = 'ordered_key' THEN run.ordered_key_kinds
               END,
           CASE
               WHEN run.chunk_by = 'primary_key' THEN run.primary_key_collations
               WHEN run.chunk_by = 'ordered_key' THEN run.ordered_key_collations
               END
    INTO l_columns, l_kinds, l_collations
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'migration run % does not exist', i_run_id
            USING ERRCODE = 'P0002';
    END IF;

    -- A blocks run has no key. A legacy run (created before the collation
    -- columns existed) has a NULL snapshot; keep it resumable instead of
    -- inventing a mismatch. New runs always store the position-aligned array.
    IF l_columns IS NULL OR l_kinds IS NULL OR l_collations IS NULL THEN
        RETURN;
    END IF;

    SELECT columns.o_key_collations
    INTO l_live
    FROM dml_utils_lib.build_key_render_columns(
                 i_table_alias => 't',
                 i_schema_name => i_schema_name,
                 i_table_name => i_table_name,
                 i_key_columns => l_columns,
                 i_key_kinds => l_kinds) AS columns;

    IF l_live IS DISTINCT FROM l_collations THEN
        RAISE EXCEPTION
            'key collations of %.% no longer match run % (stored %, live %)',
            i_schema_name, i_table_name, i_run_id,
            l_collations, l_live
            USING ERRCODE = '55000';
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_migration_leaf_key_collations IS
    'Compares the live schema-qualified collations of a table''s or leaf''s key '
        'columns with the snapshot stored on migration_run, raising '
        'object_not_in_prerequisite_state (55000) on a difference. A NULL stored '
        'snapshot (legacy rows or blocks) is a no-op; an unknown run is P0002.';
