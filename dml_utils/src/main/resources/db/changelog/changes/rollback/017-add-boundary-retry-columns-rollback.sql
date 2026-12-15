SELECT ddl_utils.drop_columns(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_boundary',
               i_column_names => ARRAY ['retry_count', 'retry_attempt_started_at', 'retry_after']::text[]
       );
