DROP PROCEDURE IF EXISTS dml_utils_lib.run_migration_worker(
    dml_utils_data.non_null_bigint,
    dml_utils_data.positive_integer,
    dml_utils_data.non_null_timestamptz,
    dml_utils_data.positive_integer
);
