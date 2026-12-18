-- Restores the validated three-column checks that existed before 009. The
-- checks are re-created and validated so a non-archived run whose key uses bytea
-- fails the validation and aborts the rollback instead of leaving a narrower
-- check silently unvalidated.
REVOKE EXECUTE ON FUNCTION dml_utils_lib.terminal_leaf_for_run(
    dml_utils_data.non_null_bigint
    ) FROM dml_utils_caller;
-- 033-regrant-recreated-functions already granted this caller EXECUTE before 009 ran.
GRANT EXECUTE ON FUNCTION dml_utils_lib.terminal_leaf_for_run(
    dml_utils_data.non_null_bigint
    ) TO dml_utils_caller;

SELECT ddl_utils.drop_constraint(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_constraint_name => 'migration_run_ordered_key_shape_check'
       );

SELECT ddl_utils.add_check_constraint(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_constraint_name => 'migration_run_ordered_key_shape_check',
               i_check_expression => '${ordered_key_shape_check_expression_before_bytea}'
       );

SELECT ddl_utils_lib.validate_constraint(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_constraint_name => 'migration_run_ordered_key_shape_check',
               i_ddl_lock_timeout => s.ddl_lock_timeout,
               i_sleep_time => s.sleep_time,
               i_statement_duration => s.statement_duration
       )
FROM ddl_utils.get_lock_settings(
             i_schema_name => 'dml_utils_data',
             i_table_name => 'migration_run') AS s;

SELECT ddl_utils.drop_constraint(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_constraint_name => 'migration_run_primary_key_shape_check'
       );

SELECT ddl_utils.add_check_constraint(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_constraint_name => 'migration_run_primary_key_shape_check',
               i_check_expression => '${primary_key_shape_check_expression_before_bytea}'
       );

SELECT ddl_utils_lib.validate_constraint(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_constraint_name => 'migration_run_primary_key_shape_check',
               i_ddl_lock_timeout => s.ddl_lock_timeout,
               i_sleep_time => s.sleep_time,
               i_statement_duration => s.statement_duration
       )
FROM ddl_utils.get_lock_settings(
             i_schema_name => 'dml_utils_data',
             i_table_name => 'migration_run') AS s;

COMMENT ON COLUMN dml_utils_data.migration_run.primary_key_kinds IS
    'Boundary kinds matching primary_key_columns position by position (bigint, '
        'text, uuid or timestamptz); NULL exactly when primary_key_columns is NULL.';

COMMENT ON COLUMN dml_utils_data.migration_run.ordered_key_kinds IS
    'For chunk_by = ordered_key, the boundary kind of each key column in '
        'ordered_key_columns order (bigint, text, uuid or timestamptz); NULL for '
        'the other strategies. Immutable.';
