-- Per-run synchronous_commit setting for the worker chunk transactions. The
-- default stays durable (on); a run can opt into asynchronous commits with
-- i_synchronous_commit => false. Added through the ddl_utils lock-aware helper
-- (AGENTS.md: no raw ALTER TABLE on dml_utils_data).
SELECT ddl_utils.add_column(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_column_name => 'synchronous_commit',
               i_column_type => 'dml_utils_data.non_null_boolean',
               i_nullable => FALSE,
               i_default_value => 'TRUE'
       );
