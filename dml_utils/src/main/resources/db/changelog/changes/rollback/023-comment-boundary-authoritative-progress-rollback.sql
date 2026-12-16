COMMENT ON COLUMN dml_utils_data.migration_run.total_chunks_completed IS
    'Number of chunks whose worker recorded a completion; advanced in the same '
        'transaction as the boundary completion, so it cannot drift from '
        'migration_boundary.';
COMMENT ON COLUMN dml_utils_data.migration_run.total_rows_affected IS
    'Sum of rows_affected over completed chunks; advanced in the same transaction '
        'as the boundary completion, so it cannot drift from migration_boundary.';
