CREATE OR REPLACE FUNCTION dml_utils_lib.acquire_migration_run_processing_lock(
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
    l_lock_key   bigint;
    l_label      text;
    l_holder_pid integer;
BEGIN
    l_lock_key := dml_utils_lib.migration_run_processing_lock_key(i_run_id => i_run_id);

    -- Session-level, so the lock survives the coordinator's COMMITs between
    -- steps and is released automatically when the session ends or crashes.
    IF pg_catalog.pg_try_advisory_lock(l_lock_key) THEN
        RETURN;
    END IF;

    SELECT run.label
    INTO l_label
    FROM dml_utils_data.migration_run AS run
    WHERE run.run_id = i_run_id;

    -- PostgreSQL represents a bigint session advisory lock as classid = high 32
    -- bits, objid = low 32 bits, objsubid = 1, scoped to the current database.
    SELECT holder.pid
    INTO l_holder_pid
    FROM pg_catalog.pg_locks AS holder
    WHERE holder.locktype = 'advisory'
      AND holder.granted
      AND holder.database = (SELECT db.oid
                             FROM pg_catalog.pg_database AS db
                             WHERE db.datname = pg_catalog.current_database())
      AND holder.classid = (((l_lock_key >> 32) & 4294967295::bigint)::oid)
      AND holder.objid = ((l_lock_key & 4294967295::bigint)::oid)
      AND holder.objsubid = 1
    ORDER BY holder.pid
    LIMIT 1;

    RAISE EXCEPTION
        'migration run % for label % is already being processed by another session (pid %)',
        i_run_id, COALESCE(l_label, '<unknown>'), COALESCE(l_holder_pid::text, 'unknown')
        USING ERRCODE = '55006',
            HINT = pg_catalog.format(
                    'another session (pid %s) is processing this run; only one coordinator may process a run at a time',
                    COALESCE(l_holder_pid::text, 'unknown'));
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.acquire_migration_run_processing_lock IS
    'Takes the session-level advisory processing lock for a run, so only one '
        'coordinator can supervise it. Survives the coordinator''s COMMITs and is '
        'released automatically when the session ends. When another session holds '
        'the lock, raises object_in_use (55006) naming the run, its label and the '
        'holder pid, with a hint that another session is processing it. The label '
        'is read for the error message; the lock is keyed by run id.';
