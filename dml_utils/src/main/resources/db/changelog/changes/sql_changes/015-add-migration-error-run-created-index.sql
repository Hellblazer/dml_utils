-- Supports the attempt-scoped failure latch: look up a run's errors created at
-- or after an attempt timestamp, ordered by created_at and error_id. Created
-- concurrently in its own non-transactional changeset so it does not block
-- writes to migration_error.
CREATE INDEX CONCURRENTLY migration_error_run_created_error_idx
    ON dml_utils_data.migration_error (run_id, created_at, error_id);
