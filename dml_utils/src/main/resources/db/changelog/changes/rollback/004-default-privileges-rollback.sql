-- The installed ddl_utils baseline already revokes the same database-wide
-- default EXECUTE/USAGE for the migration role, and dml_utils requires that
-- dependency. Restoring PUBLIC here would widen privileges beyond the state
-- before 004 and break the rollback symmetry, so this rollback keeps the
-- default-privilege hardening in place.
SELECT 1;
