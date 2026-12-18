CREATE OR REPLACE FUNCTION dml_utils_lib.assert_pg_background_available()
    RETURNS void
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_version text;
BEGIN
    -- The routines call the public.pg_background_* 2.x API directly, so the
    -- extension must be installed in schema public at a 2.x version. Check the
    -- catalog before a run row exists to give a clear precondition error on a
    -- server without the extension (including most managed services).
    SELECT e.extversion
    INTO l_version
    FROM pg_catalog.pg_extension AS e
             JOIN pg_catalog.pg_namespace AS n ON n.oid = e.extnamespace
    WHERE e.extname = 'pg_background'
      AND n.nspname = 'public';

    IF NOT FOUND THEN
        RAISE EXCEPTION 'pg_background 2.0 or later in schema public is required'
            USING ERRCODE = '0A000',
                HINT =
                        'install the pg_background extension in schema public; the routines call public.pg_background_* directly';
    END IF;

    -- Check the major version in separate steps; PostgreSQL does not guarantee
    -- OR short-circuit order, so a malformed version must not be cast before the
    -- shape check has accepted it.
    IF pg_catalog.split_part(l_version, '.', 1) !~ '^[0-9]+$' THEN
        RAISE EXCEPTION 'pg_background 2.0 or later is required, found %', l_version
            USING ERRCODE = '0A000';
    END IF;
    IF pg_catalog.split_part(l_version, '.', 1)::numeric < 2 THEN
        RAISE EXCEPTION 'pg_background 2.0 or later is required, found %', l_version
            USING ERRCODE = '0A000';
    END IF;

    -- Loading the extension registers its GUC defaults (for example
    -- pg_background.max_workers, default 16). The stats function is read-only
    -- and callable with pgbackground_role; this makes the GUC visible in a
    -- session that has not called a pg_background function yet.
    IF pg_catalog.current_setting('pg_background.max_workers', true) IS NULL THEN
        PERFORM 1 FROM public.pg_background_stats() LIMIT 1;
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_pg_background_available IS
    'Raises feature_not_supported (0A000) unless pg_background 2.0 or later is '
        'installed in schema public, and loads its default GUCs so '
        'pg_background.max_workers is visible to the thread validator. Called '
        'before a run row is created so a server without the extension fails '
        'with a clear precondition error.';
