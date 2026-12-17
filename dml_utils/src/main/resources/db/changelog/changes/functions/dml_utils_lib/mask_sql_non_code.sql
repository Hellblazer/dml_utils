CREATE OR REPLACE FUNCTION dml_utils_lib.mask_sql_non_code(
    i_sql_text dml_utils_data.non_null_text
)
    RETURNS text
    LANGUAGE plpgsql
    IMMUTABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
    SET standard_conforming_strings = on
AS
$$
DECLARE
    l_scan record;
BEGIN
    -- One shared lexical scan with assert_single_statement, so a fresh session
    -- compiles one state machine instead of two copies. The scanner leaves
    -- unterminated constructs for this wrapper to reject in its historical
    -- diagnostic form.
    SELECT scan.o_mask, scan.o_state
    INTO l_scan
    FROM dml_utils_lib.scan_sql_lexical(i_sql_text => i_sql_text) AS scan;

    IF l_scan.o_state IN ('single_quote', 'double_quote', 'dollar_quote', 'block_comment') THEN
        RAISE EXCEPTION 'i_sql_text ends inside an unterminated %',
            CASE l_scan.o_state
                WHEN 'single_quote' THEN 'string literal'
                WHEN 'double_quote' THEN 'quoted identifier'
                WHEN 'dollar_quote' THEN 'dollar-quoted body'
                ELSE 'block comment'
                END
            USING ERRCODE = '22023',
                HINT = 'close the construct or remove it before calling the guard';
    END IF;

    RETURN l_scan.o_mask;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.mask_sql_non_code IS
    'Returns i_sql_text with every non-code character replaced by a space while '
        'preserving length and character positions: comments, single-quoted '
        'literals (including E''...''), quoted identifiers and dollar-quoted '
        'bodies are masked. Rejects text ending inside an unterminated literal, '
        'quoted identifier, dollar-quoted body or block comment with 22023. Scans '
        'with standard_conforming_strings = on semantics via the shared '
        'scan_sql_lexical state machine.';
