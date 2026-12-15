-- Restores the validated three-column bytea-aware checks that existed before
-- 012. Re-adding and validating them makes a run with a four-column key fail
-- the validation and abort the rollback rather than silently losing enforcement.
SELECT ddl_utils.drop_constraint(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_constraint_name => 'migration_run_ordered_key_shape_check'
       );

SELECT ddl_utils.add_check_constraint(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_constraint_name => 'migration_run_ordered_key_shape_check',
               i_check_expression => '${ordered_key_shape_check_expression}'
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
               i_check_expression => '${primary_key_shape_check_expression}'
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
