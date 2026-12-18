-- Before 033, the recreated functions had no caller grant; restore that state.
REVOKE EXECUTE ON FUNCTION dml_utils_lib.terminal_leaf_for_run(
    dml_utils_data.non_null_bigint
    ) FROM dml_utils_caller;
REVOKE EXECUTE ON FUNCTION dml_utils_lib.migration_chunk_render_inputs(
    dml_utils_data.non_null_bigint,
    dml_utils_data.non_negative_bigint,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_null_element_text_array,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text
    ) FROM dml_utils_caller;
