SELECT ddl_utils.drop_column(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_column_name => 'synchronous_commit'
       );
