-- Persisted attempt-scoped retry state for the worker failure/retry latch.
-- Added through the ddl_utils lock-aware helper (AGENTS.md: no raw ALTER TABLE
-- on dml_utils_data). retry_count counts retries after the initial attempt for
-- the current processing attempt; retry_attempt_started_at identifies which
-- attempt the count and retry_after belong to (a new attempt lazily resets the
-- state when its first claim locks the boundary); retry_after holds the earliest
-- time another worker may claim the boundary after a retryable failure.
SELECT ddl_utils.add_columns(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_boundary',
               i_column_names => ARRAY ['retry_count', 'retry_attempt_started_at', 'retry_after']::text[],
               i_column_types => ARRAY ['dml_utils_data.non_negative_integer', 'timestamptz', 'timestamptz']::text[],
               i_default_values => ARRAY ['0'::text, NULL::text, NULL::text]::text[],
               i_nullable => ARRAY [FALSE, TRUE, TRUE]::boolean[]
       );
