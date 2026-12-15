COMMENT ON INDEX dml_utils_data.migration_error_run_created_error_idx IS
    'Supports dml_utils_lib.migration_run_attempt_failed and '
        'dml_utils_lib.first_migration_attempt_error: locates a run''s errors '
        'created at or after an attempt timestamp in created_at, error_id order.';
