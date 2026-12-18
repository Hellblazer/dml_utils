CREATE OR REPLACE FUNCTION dml_utils_lib.assert_single_statement(
    i_sql_text dml_utils_data.non_null_text
)
    RETURNS void
    LANGUAGE plpgsql
    IMMUTABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_scan record;
BEGIN
    -- One shared lexical scan with mask_sql_non_code. The scanner reports the
    -- first statement-protocol error in its historical scan order; the wrapper
    -- preserves the exact 22023 messages, hints and precedence (statement errors
    -- before missing statement before unterminated construct).
    SELECT scan.o_state,
           scan.o_has_statement,
           scan.o_statement_error
    INTO l_scan
    FROM dml_utils_lib.scan_sql_lexical(i_sql_text => i_sql_text) AS scan;

    IF l_scan.o_statement_error = 'second_terminator' THEN
        RAISE EXCEPTION 'i_sql_text must contain exactly one statement'
            USING ERRCODE = '22023',
                HINT = 'the first statement ends at the terminator; remove the text after it';
    ELSIF l_scan.o_statement_error = 'trailing_code' THEN
        RAISE EXCEPTION 'i_sql_text must contain exactly one statement'
            USING ERRCODE = '22023',
                HINT = 'only whitespace or comments may follow the statement terminator';
    ELSIF l_scan.o_statement_error IS NOT NULL THEN
        RAISE EXCEPTION 'i_sql_text must contain exactly one statement'
            USING ERRCODE = '22023';
    END IF;

    IF NOT l_scan.o_has_statement THEN
        RAISE EXCEPTION 'i_sql_text must contain one statement'
            USING ERRCODE = '22023',
                HINT = 'the text holds no statement (it is only whitespace, comments or terminators)';
    END IF;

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
    ELSIF l_scan.o_state IS DISTINCT FROM 'code'
        AND l_scan.o_state IS DISTINCT FROM 'line_comment'
    THEN
        RAISE EXCEPTION 'i_sql_text ended in unsupported lexical state %',
            l_scan.o_state
            USING ERRCODE = '22023';
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_single_statement IS
    'Raises invalid_parameter_value (22023) unless i_sql_text is exactly one '
        'statement. A semicolon separates statements only outside a quoted '
        'literal, a quoted identifier, a dollar-quoted body or a comment; a '
        'terminator followed by only whitespace and comments is accepted, so a '
        'trailing semicolon is allowed. Also rejects text that contains no '
        'statement and text that ends inside an unterminated literal, quoted '
        'identifier, dollar-quoted body or block comment. Scans with '
        'standard_conforming_strings = on semantics via the shared '
        'scan_sql_lexical state machine; explain_query_plan pins that setting so '
        'the guard and the EXECUTE it protects agree.';
