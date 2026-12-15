COMMENT ON COLUMN dml_utils_data.migration_boundary.retry_count IS
    'Number of retryable failures of this boundary in the current processing '
        'attempt; 0 until a retryable failure records one.';
COMMENT ON COLUMN dml_utils_data.migration_boundary.retry_attempt_started_at IS
    'Attempt start timestamp (coordinator clock_timestamp) that retry_count and '
        'retry_after belong to; a different attempt treats the retry state as 0 '
        'and resets it on first claim.';
COMMENT ON COLUMN dml_utils_data.migration_boundary.retry_after IS
    'Earliest time another worker may claim the boundary after a retryable '
        'failure; NULL means immediately eligible.';
