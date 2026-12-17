COMMENT ON INDEX dml_utils_data.migration_boundary_leaf_idx IS
    'Supports partition-wise leaf boundary reads (calculate_migration_leaf''s '
        'leaf-scoped count and last-start lookup) and the referencing side of '
        'migration_boundary_leaf_fk so deleting a migration_run_leaf does not scan '
        'the run''s boundaries through the primary key. Partial: single-relation '
        'boundaries have NULL leaf_ordinal.';
