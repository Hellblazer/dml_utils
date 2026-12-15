CREATE OR REPLACE FUNCTION dml_utils_lib.first_migration_attempt_error(
    i_run_id dml_utils_data.non_null_bigint,
    i_attempt_started_at dml_utils_data.non_null_timestamptz,
    OUT o_boundary_no bigint,
    OUT o_sqlstate text,
    OUT o_message text
)
    RETURNS record
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
BEGIN
    SELECT error_row.boundary_no,
           error_row.sqlstate,
           error_row.message
    INTO o_boundary_no, o_sqlstate, o_message
    FROM dml_utils_data.migration_error AS error_row
    WHERE error_row.run_id = i_run_id
      AND error_row.created_at >= i_attempt_started_at
    ORDER BY error_row.created_at, error_row.error_id
    LIMIT 1;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.first_migration_attempt_error IS
    'Returns the earliest migration_error of the current attempt for a run '
        '(created_at at or after i_attempt_started_at), ordered by created_at '
        'then error_id, so the coordinator can re-raise the first failure with '
        'its original SQLSTATE and message. Returns NULL outputs when the attempt '
        'has no recorded error. STABLE, SECURITY INVOKER: the caller role has SELECT '
        'on migration_error, and migration_error_run_created_error_idx serves '
        'the lookup and ordering.';
