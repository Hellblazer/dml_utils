-- Update the stored column comments now that chunk completion advances the
-- per-worker shard instead of the shared migration_run row.
COMMENT ON COLUMN dml_utils_data.migration_run.total_chunks_completed IS
    'Finalized number of completed chunk-start boundaries in the run, counted as '
        'boundaries with a successor (the terminal high-water boundary is not a '
        'chunk). Chunk completions advance per-worker rows in '
        'migration_run_worker_progress instead; complete_migration_run derives '
        'and writes this exact total atomically with completed_at.';
COMMENT ON COLUMN dml_utils_data.migration_run.total_rows_affected IS
    'Finalized sum of rows_affected over completed chunk-start boundaries, '
        'derived from migration_boundary and written atomically by '
        'complete_migration_run with completed_at; progress reads aggregate the '
        'per-worker progress shards with a boundary-derived fallback.';
