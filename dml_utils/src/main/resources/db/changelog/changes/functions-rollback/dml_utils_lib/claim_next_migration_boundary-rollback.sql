DROP FUNCTION IF EXISTS dml_utils_lib.claim_next_migration_boundary(
    dml_utils_data.non_null_bigint,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_null_element_text_array,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_timestamptz
);
