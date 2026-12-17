CREATE OR REPLACE FUNCTION dml_utils_lib.release_migration_run_processing_lock(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS void
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_lock_key bigint;
BEGIN
    l_lock_key := dml_utils_lib.migration_run_processing_lock_key(i_run_id => i_run_id);
    IF NOT pg_catalog.pg_advisory_unlock(l_lock_key) THEN
        RAISE WARNING 'processing lock for migration run % was not held by this session',
            i_run_id;
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.release_migration_run_processing_lock IS
    'Releases the session-level advisory processing lock for a run. The '
        'coordinator calls this on every exit path; session termination releases '
        'the lock anyway, so a crashed coordinator cannot leave it held. Reports '
        'a WARNING when this session did not hold the lock, so protocol mistakes '
        'are visible instead of silently succeeding.';
