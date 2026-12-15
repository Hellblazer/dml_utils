DROP FUNCTION IF EXISTS dml_utils_lib.record_migration_boundary_retry(
    dml_utils_data.non_null_bigint,
    dml_utils_data.non_negative_bigint,
    dml_utils_data.non_null_timestamptz,
    dml_utils_data.non_negative_integer
);
