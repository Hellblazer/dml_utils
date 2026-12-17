-- Supports partition-wise leaf boundary reads and the referencing side of
-- migration_boundary_leaf_fk: the leading (run_id, leaf_ordinal) columns let a
-- deleted migration_run_leaf find its boundaries without scanning every boundary
-- of the run through the primary key, and boundary_no serves the leaf's ordered
-- boundary count and last-start lookups. Partial because single-relation
-- boundaries carry NULL leaf_ordinal and never reference a manifest leaf.
-- Created concurrently in its own non-transactional changeset so it does not
-- block writes to migration_boundary.
CREATE INDEX CONCURRENTLY migration_boundary_leaf_idx
    ON dml_utils_data.migration_boundary (run_id, leaf_ordinal, boundary_no)
    WHERE leaf_ordinal IS NOT NULL;
