SELECT ddl_utils.drop_columns(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_column_names => ARRAY ['primary_key_collations', 'ordered_key_collations']::text[]
       );
