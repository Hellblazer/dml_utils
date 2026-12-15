CREATE OR REPLACE FUNCTION dml_utils_lib.migration_run_coordinator_alive(
    i_run_id dml_utils_data.non_null_bigint,
    i_coordinator_pid dml_utils_data.positive_integer
)
    RETURNS boolean
    LANGUAGE sql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
WITH processing_lock_key AS (SELECT dml_utils_lib.migration_run_processing_lock_key(i_run_id => i_run_id)
                                        AS key_value)
SELECT EXISTS (SELECT 1
               FROM pg_catalog.pg_locks AS lock_row
                        CROSS JOIN processing_lock_key
               WHERE lock_row.locktype = 'advisory'
                 AND lock_row.granted
                 AND lock_row.pid = i_coordinator_pid::integer
                 AND lock_row.database = (SELECT db.oid
                                          FROM pg_catalog.pg_database AS db
                                          WHERE db.datname = pg_catalog.current_database())
                 -- A bigint advisory lock is classid = high 32 bits, objid = low 32 bits,
                 -- objsubid = 1. Split through bigint masks so signed keys keep both halves.
                 AND lock_row.classid = (((processing_lock_key.key_value >> 32)
                   & 4294967295::bigint)::oid)
                 AND lock_row.objid = ((processing_lock_key.key_value
                   & 4294967295::bigint)::oid)
                 AND lock_row.objsubid = 1);
$$;

COMMENT ON FUNCTION dml_utils_lib.migration_run_coordinator_alive IS
    'Returns true when pg_locks shows a granted advisory lock with the run''s '
        'processing key held by i_coordinator_pid in the current database. A bigint '
        'advisory key is split as classid = high 32 bits, objid = low 32 bits, '
        'objsubid = 1. Passing the coordinator pid (not just the key) ensures a new '
        'coordinator that took the lock after the old one died is not mistaken for '
        'the old one. STABLE: it reads pg_locks only and takes no lock.';
