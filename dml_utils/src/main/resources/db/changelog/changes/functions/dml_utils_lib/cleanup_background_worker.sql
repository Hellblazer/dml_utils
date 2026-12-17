CREATE OR REPLACE FUNCTION dml_utils_lib.cleanup_background_worker(
    i_pid dml_utils_data.positive_integer,
    i_cookie dml_utils_data.non_null_bigint,
    i_cancel dml_utils_data.non_null_boolean
)
    RETURNS void
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
AS
$$
BEGIN
    -- Best-effort cleanup for a failed wait or result read. QUERY_CANCELED is
    -- not caught by WHEN OTHERS, so name it explicitly; a cleanup failure must
    -- never replace the original error the caller re-raises afterwards.
    IF i_cancel::boolean THEN
        BEGIN
            PERFORM public.pg_background_cancel(
                    i_pid::integer, i_cookie::bigint, 1000);
        EXCEPTION
            WHEN QUERY_CANCELED OR OTHERS THEN
                NULL;
        END;
    END IF;

    BEGIN
        PERFORM public.pg_background_detach(i_pid::integer, i_cookie::bigint);
    EXCEPTION
        WHEN QUERY_CANCELED OR OTHERS THEN
            NULL;
    END;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.cleanup_background_worker IS
    'Best-effort pg_background_cancel (when i_cancel is true, 1000 ms timeout) '
        'and pg_background_detach for one worker handle, swallowing both ordinary '
        'cleanup failures and re-delivered QUERY_CANCELED so an original error can '
        'still be re-raised without leaking the handle.';
