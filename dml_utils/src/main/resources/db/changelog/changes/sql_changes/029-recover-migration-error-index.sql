-- Recover from a failed concurrent build of migration_error_run_created_error_idx.
DROP INDEX CONCURRENTLY IF EXISTS dml_utils_data.migration_error_run_created_error_idx;
