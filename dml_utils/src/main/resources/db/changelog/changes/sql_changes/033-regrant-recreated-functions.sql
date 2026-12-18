-- Dropping and recreating terminal_leaf_for_run and migration_chunk_render_inputs
-- discards their previous release ACLs; restore the caller-facing grants that
-- 999-grant-privileges established for the existing database.
REVOKE EXECUTE ON FUNCTION dml_utils_lib.terminal_leaf_for_run(
    dml_utils_data.non_null_bigint
    ) FROM public;
GRANT EXECUTE ON FUNCTION dml_utils_lib.terminal_leaf_for_run(
    dml_utils_data.non_null_bigint
    ) TO dml_utils_caller;
REVOKE EXECUTE ON FUNCTION dml_utils_lib.migration_chunk_render_inputs(
    dml_utils_data.non_null_bigint,
    dml_utils_data.non_negative_bigint,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_null_element_text_array,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text
    ) FROM public;
GRANT EXECUTE ON FUNCTION dml_utils_lib.migration_chunk_render_inputs(
    dml_utils_data.non_null_bigint,
    dml_utils_data.non_negative_bigint,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_null_element_text_array,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text
    ) TO dml_utils_caller;
