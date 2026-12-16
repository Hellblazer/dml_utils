CREATE OR REPLACE FUNCTION dml_utils_lib.assert_threads_within_max_worker_processes(
    i_threads dml_utils_data.positive_integer
)
    RETURNS void
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
AS
$$
DECLARE
    l_max        integer;
    l_pg_max     integer;
    l_pg_setting text;
BEGIN
    -- max_worker_processes is the cluster-wide ceiling for background workers,
    -- not the free capacity for one call (other workers may hold slots). The
    -- extension also caps per-session workers at pg_background.max_workers
    -- (default 16). Both the runner and the setter use this check so they cannot
    -- drift into different limits.
    PERFORM dml_utils_lib.assert_pg_background_available();
    l_max := pg_catalog.current_setting('max_worker_processes')::integer;
    IF i_threads::integer > l_max
    THEN
        RAISE EXCEPTION 'threads (%) exceeds max_worker_processes (%)',
            i_threads, l_max
            USING ERRCODE = '22023';
    END IF;

    l_pg_setting := pg_catalog.current_setting('pg_background.max_workers', true);
    IF l_pg_setting IS NOT NULL AND pg_catalog.btrim(l_pg_setting) <> '' THEN
        l_pg_max := l_pg_setting::integer;
        IF i_threads::integer > l_pg_max
        THEN
            RAISE EXCEPTION 'threads (%) exceeds pg_background.max_workers (%)',
                i_threads, l_pg_max
                USING ERRCODE = '22023';
        END IF;
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_threads_within_max_worker_processes IS
    'Raises feature_not_supported (0A000) when pg_background 2.0+ is not '
        'installed in schema public, and invalid_parameter_value (22023) when the '
        'requested worker count exceeds max_worker_processes or '
        'pg_background.max_workers. Shared by run_migration_chunks and '
        'set_migration_run_threads so the setter cannot accept a count the runner '
        'rejects.';
