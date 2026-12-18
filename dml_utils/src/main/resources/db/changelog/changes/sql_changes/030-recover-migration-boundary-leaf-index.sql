-- Recover from a failed concurrent build of migration_boundary_leaf_idx.
DROP INDEX CONCURRENTLY IF EXISTS dml_utils_data.migration_boundary_leaf_idx;
