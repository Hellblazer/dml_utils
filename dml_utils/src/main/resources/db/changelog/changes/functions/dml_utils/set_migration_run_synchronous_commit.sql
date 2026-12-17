CREATE OR REPLACE FUNCTION dml_utils.set_migration_run_synchronous_commit(
    i_label dml_utils_data.non_null_text,
    i_synchronous_commit dml_utils_data.non_null_boolean
)
    RETURNS void
    LANGUAGE plpgsql
    SECURITY DEFINER
    SET search_path = pg_catalog, pg_temp
AS
$$
BEGIN
    -- Only an unfinished run can have its commit mode adjusted. Workers
    -- already processing the run read the stored setting at their start, so
    -- this changes the next run_migration_chunks call (a restart/resume), not
    -- one in progress.
    UPDATE dml_utils_data.migration_run
    SET synchronous_commit = i_synchronous_commit::boolean
    WHERE label = i_label
      AND archived_at IS NULL
      AND completed_at IS NULL
      AND cancelled_at IS NULL;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'no unfinished migration run for label %', i_label
            USING ERRCODE = 'P0002';
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils.set_migration_run_synchronous_commit IS
    'Replaces the recorded synchronous_commit setting of the unfinished run for '
        'the label, for the next run_migration_chunks or run_function_over_table '
        'call. true (the default) keeps chunk transactions durable; false runs '
        'each worker session with synchronous_commit = off, so recently '
        'committed chunks can be lost whole on a crash and are redone on resume; '
        'external side effects can repeat and synchronous-standby waits are '
        'skipped. Workers already processing the run keep the value they read at '
        'start. Raises no_data_found (P0002) when no unfinished run exists.';
