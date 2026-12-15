CREATE OR REPLACE FUNCTION dml_utils_lib.migration_run_attempt_failed(
    i_run_id dml_utils_data.non_null_bigint,
    i_attempt_started_at dml_utils_data.non_null_timestamptz
)
    RETURNS boolean
    LANGUAGE sql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
SELECT EXISTS (SELECT 1
               FROM dml_utils_data.migration_error AS error_row
               WHERE error_row.run_id = i_run_id
                 AND error_row.created_at >= i_attempt_started_at);
$$;

COMMENT ON FUNCTION dml_utils_lib.migration_run_attempt_failed IS
    'Returns true when the run has a migration_error row whose created_at is at '
        'or after i_attempt_started_at. The coordinator takes the attempt '
        'timestamp with clock_timestamp() after acquiring the processing lock; '
        'workers record failures in transactions that begin after it, while '
        'errors from an earlier CALL are older and ignored. STABLE, SECURITY '
        'INVOKER: the caller role has SELECT on migration_error, and the lookup '
        'is served by migration_error_run_created_error_idx.';
