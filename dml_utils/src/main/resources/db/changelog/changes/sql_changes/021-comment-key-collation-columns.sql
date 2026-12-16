COMMENT ON COLUMN dml_utils_data.migration_run.primary_key_collations IS
    'For chunk_by = primary_key, the schema-qualified collation resolved for each '
        'primary_key_columns position at creation time (NULL for non-text kinds), '
        'used to fail closed with 55000 if a key column''s collation changes. NULL '
        'for a legacy row or another strategy.';

COMMENT ON COLUMN dml_utils_data.migration_run.ordered_key_collations IS
    'For chunk_by = ordered_key, the schema-qualified collation resolved for each '
        'ordered_key_columns position at creation time (NULL for non-text kinds), '
        'used to fail closed with 55000 if a key column''s collation changes. NULL '
        'for a legacy row or another strategy.';
