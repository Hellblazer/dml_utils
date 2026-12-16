-- Guard the table: a partial or manual rollback may already have dropped it, and
-- DROP TRIGGER resolves the relation even with IF EXISTS.
DO
$$
    BEGIN
        IF pg_catalog.to_regclass('dml_utils_data.migration_run_worker_progress') IS NOT NULL THEN
            DROP TRIGGER IF EXISTS migration_run_worker_progress_set_updated_at ON dml_utils_data.migration_run_worker_progress;
        END IF;
    END;
$$;
