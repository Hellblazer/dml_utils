CREATE OR REPLACE FUNCTION dml_utils_lib.calculate_next_leaf_in_worker(
    i_run_id dml_utils_data.non_null_bigint
)
    RETURNS integer
    LANGUAGE plpgsql
    SECURITY INVOKER
AS
$$
DECLARE
    l_handle          public.pg_background_handle;
    l_ordinal         integer;
    l_leaf_ordinal    integer;
    l_info            public.pg_background_result_info;
    l_error_sqlstate  text;
    l_error_message   text;
    l_unknown_outcome boolean := false;
    l_record_outcome  record;
BEGIN
    -- One leaf per worker transaction: calculate_migration_leaf claims the first
    -- pending/failed leaf, appends its starts and marks it calculated. A NULL
    -- result means there is no leaf left to calculate. The launch itself is
    -- outside the handler: an infrastructure failure there did not attempt the
    -- leaf, so it must not mark that leaf failed.
    l_handle := public.pg_background_launch(pg_catalog.format(
            'SELECT dml_utils_lib.calculate_migration_leaf(%s) AS ordinal',
            i_run_id));

    BEGIN
        PERFORM public.pg_background_wait(l_handle.pid, l_handle.cookie);
    EXCEPTION
        -- QUERY_CANCELED (57014: statement_timeout or a cancel request) is not
        -- caught by WHEN OTHERS, so name it explicitly. The wait failed while
        -- the worker may still be running, so do not attribute the failure to a
        -- leaf; cancel/detach best-effort so the handle is not leaked, then
        -- re-raise.
        WHEN QUERY_CANCELED OR OTHERS THEN
            PERFORM dml_utils_lib.cleanup_background_worker(
                    i_pid => l_handle.pid::dml_utils_data.positive_integer,
                    i_cookie => l_handle.cookie::dml_utils_data.non_null_bigint,
                    i_cancel => true);
            RAISE;
    END;

    -- Inspect the worker's structured outcome before consuming the result. Only
    -- a worker-reported error is attributed to a leaf; a result-materialisation
    -- failure after a successful commit is not, and must not mark the next
    -- pending leaf failed.
    BEGIN
        l_info := public.pg_background_result_info(
                l_handle.pid, l_handle.cookie);
    EXCEPTION
        WHEN QUERY_CANCELED OR OTHERS THEN
            PERFORM dml_utils_lib.cleanup_background_worker(
                    i_pid => l_handle.pid::dml_utils_data.positive_integer,
                    i_cookie => l_handle.cookie::dml_utils_data.non_null_bigint,
                    i_cancel => false);
            RAISE;
    END;

    IF COALESCE(l_info.has_error, false) THEN
        BEGIN
            SELECT error.sqlstate, error.message
            INTO l_error_sqlstate, l_error_message
            FROM public.pg_background_error_info(
                         l_handle.pid, l_handle.cookie) AS error;
        EXCEPTION
            -- A cancel here must not replace the worker's own error, which is
            -- re-raised below; the fallbacks in the recording call still work.
            WHEN QUERY_CANCELED OR OTHERS THEN
                l_error_sqlstate := NULL;
                l_error_message := NULL;
        END;
        l_error_sqlstate := COALESCE(l_error_sqlstate, 'XX000');
        l_error_message := COALESCE(l_error_message, 'worker failed');
    ELSIF l_info.completed IS NOT TRUE OR l_info.finished_at IS NULL THEN
        -- A worker killed without redirecting a result (for example by
        -- transaction_timeout) reports completed = true, has_error = false and
        -- finished_at = NULL. It did not deliver a result, so treat it as a
        -- synthetic failure instead of falling through to pg_background_result.
        l_unknown_outcome := true;
        l_error_sqlstate := 'XX000';
        l_error_message := 'worker ended without an outcome';
    END IF;

    IF l_error_sqlstate IS NOT NULL THEN
        -- The failed leaf transaction rolled back its claim, so the first
        -- non-calculated leaf is the one it claimed. Record the error on the
        -- manifest in its own worker transaction before re-raising.
        SELECT leaf.leaf_ordinal
        INTO l_leaf_ordinal
        FROM dml_utils_data.migration_run_leaf AS leaf
        WHERE leaf.run_id = i_run_id
          AND leaf.state <> 'calculated'
        ORDER BY leaf.leaf_ordinal
        LIMIT 1;
        IF FOUND THEN
            BEGIN
                SELECT outcome.completed,
                       outcome.has_error,
                       outcome.sqlstate,
                       outcome.error_message
                INTO l_record_outcome
                FROM public.pg_background_run(pg_catalog.format(
                        'SELECT dml_utils_lib.record_migration_leaf_error(%L, %L, %L, %L)',
                        i_run_id, l_leaf_ordinal, l_error_sqlstate, l_error_message)
                     ) AS outcome;

                -- Do not raise: the original worker SQLSTATE is re-raised below.
                -- Verify the persisted effect too, because a worker that dies
                -- without an outcome still reports completed = true and no error.
                IF NOT COALESCE(l_record_outcome.completed, false)
                    OR COALESCE(l_record_outcome.has_error, false)
                    OR NOT EXISTS (SELECT 1
                                   FROM dml_utils_data.migration_run_leaf AS leaf
                                   WHERE leaf.run_id = i_run_id
                                     AND leaf.leaf_ordinal = l_leaf_ordinal
                                     AND leaf.state = 'failed'
                                     AND leaf.error_sqlstate = l_error_sqlstate
                                     AND leaf.error_message = l_error_message)
                THEN
                    RAISE WARNING
                        'could not record the failure of leaf % of run %: % (%)',
                        l_leaf_ordinal, i_run_id,
                        l_record_outcome.error_message, l_record_outcome.sqlstate;
                END IF;
            EXCEPTION
                -- Recording is best-effort; a cancel must not replace the
                -- original worker error re-raised below.
                WHEN QUERY_CANCELED OR OTHERS THEN
                    RAISE WARNING
                        'could not launch the failure-recording worker for leaf % of run %: % (%)',
                        l_leaf_ordinal, i_run_id, SQLERRM, SQLSTATE;
            END;
        END IF;
    END IF;

    IF l_unknown_outcome THEN
        PERFORM dml_utils_lib.cleanup_background_worker(
                i_pid => l_handle.pid::dml_utils_data.positive_integer,
                i_cookie => l_handle.cookie::dml_utils_data.non_null_bigint,
                i_cancel => false);
        RAISE EXCEPTION 'leaf calculation worker for run % ended without an outcome', i_run_id
            USING ERRCODE = 'XX000';
    END IF;

    -- Consume the result. On the error path this re-raises the worker's SQLSTATE;
    -- detach best-effort if it does.
    BEGIN
        SELECT ordinal
        INTO l_ordinal
        FROM public.pg_background_result(
                     l_handle.pid, l_handle.cookie) AS (ordinal integer);
    EXCEPTION
        -- A cancel during the result read is not caught by WHEN OTHERS; detach
        -- the finished worker's handle best-effort before re-raising.
        WHEN QUERY_CANCELED OR OTHERS THEN
            PERFORM dml_utils_lib.cleanup_background_worker(
                    i_pid => l_handle.pid::dml_utils_data.positive_integer,
                    i_cookie => l_handle.cookie::dml_utils_data.non_null_bigint,
                    i_cancel => false);
            RAISE;
    END;

    RETURN l_ordinal;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.calculate_next_leaf_in_worker IS
    'Runs one calculate_migration_leaf step in its own pg_background '
        'transaction and returns the calculated ordinal (NULL when no leaf is '
        'left). A worker-reported failure is recorded on the manifest in its own '
        'worker transaction before the worker error is re-raised; a wait or '
        'result-materialisation failure cancels/detaches the handle without '
        'blaming an unattempted leaf. A worker that ends without an outcome '
        '(finished_at IS NULL and no reported error) is recorded as a synthetic '
        'XX000 failure and detached before raising. QUERY_CANCELED is caught explicitly (WHEN '
        'OTHERS does not catch it) in the wait, result-info and result handlers '
        'and their cleanups, so a cancel still detaches the handle and cannot mask '
        'the worker''s error.';
