CREATE OR REPLACE FUNCTION dml_utils_lib.mark_migration_run_cancelled_in_worker(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS void
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
AS
$$
DECLARE
    l_outcome record;
BEGIN
    -- Marking the run and its remaining boundaries cancelled must survive a
    -- caller rollback, so run mark_migration_run_cancelled in an autonomous
    -- pg_background worker. A failure is reported as a WARNING (best effort) so
    -- the coordinator can still finish its cancellation handling.
    BEGIN
        SELECT outcome.completed,
               outcome.has_error,
               outcome.sqlstate,
               outcome.error_message
        INTO l_outcome
        FROM public.pg_background_run(pg_catalog.format(
                'SELECT dml_utils_lib.mark_migration_run_cancelled(%L)',
                i_run_id)) AS outcome;

        -- A worker killed without an outcome reports completed=true and
        -- has_error=false, so verify the run was actually left cancelled (or
        -- already terminal) rather than trusting the outcome booleans alone.
        IF NOT COALESCE(l_outcome.completed, false)
            OR COALESCE(l_outcome.has_error, false)
            OR NOT EXISTS (SELECT 1
                           FROM dml_utils_data.migration_run AS run
                           WHERE run.run_id = i_run_id
                             AND (run.cancelled_at IS NOT NULL
                                  OR run.completed_at IS NOT NULL))
        THEN
            RAISE WARNING
                'could not mark the boundaries of cancelled run % cancelled: % (%)',
                i_run_id, l_outcome.error_message, l_outcome.sqlstate;
        END IF;
    EXCEPTION
        WHEN OTHERS THEN
            RAISE WARNING
                'could not mark the boundaries of cancelled run % cancelled: % (%)',
                i_run_id, SQLERRM, SQLSTATE;
    END;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.mark_migration_run_cancelled_in_worker IS
    'Marks the run and its remaining boundaries cancelled in an autonomous '
        'pg_background worker so the marks survive a caller rollback; an outcome '
        'failure, a no-outcome worker (completed=true/has_error=false without a '
        'cancelled/completed run) or launch error is reported as a WARNING '
        'instead of raising.';
