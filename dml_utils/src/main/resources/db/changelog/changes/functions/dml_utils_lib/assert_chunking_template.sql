CREATE OR REPLACE FUNCTION dml_utils_lib.assert_chunking_template(
    i_sql_text dml_utils_data.non_null_text
)
    RETURNS void
    LANGUAGE plpgsql
    IMMUTABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
    SET standard_conforming_strings = on
AS
$$
DECLARE
    l_driving_table_token   constant text := '<driving_table>';
    l_chunking_clause_token constant text := '<chunking_clause>';
    l_driving_table_count            integer;
    l_chunking_clause_count          integer;
    l_code                           text;
    l_probe                          text;
BEGIN
    -- The render path substitutes control-character sentinels for the tokens; a
    -- template that already contains one cannot be rendered unambiguously. This
    -- is the shared validator, so rejecting it here also covers
    -- set_migration_run_sql_text, which stores a template before a run uses it.
    IF pg_catalog.strpos(i_sql_text, pg_catalog.chr(1)) > 0
        OR pg_catalog.strpos(i_sql_text, pg_catalog.chr(2)) > 0
    THEN
        RAISE EXCEPTION 'i_sql_text contains a reserved substitution character'
            USING ERRCODE = '22023';
    END IF;

    -- Fast path: without single quotes, dollar quotes, comments, semicolons or
    -- reserved sentinels, the only non-code constructs can be ordinary
    -- double-quoted identifiers (including "" escapes). Blank them to spaces for
    -- token counting. Avoiding the lexical scanner helpers on the common hot path
    -- keeps their PL/pgSQL compilation off every fresh run session.
    IF pg_catalog.btrim(i_sql_text, E' \t\n\r\f\v') <> ''
        AND pg_catalog.strpos(i_sql_text, '''') = 0
        AND pg_catalog.strpos(i_sql_text, '$') = 0
        AND pg_catalog.strpos(i_sql_text, ';') = 0
        AND pg_catalog.strpos(i_sql_text, '--') = 0
        AND pg_catalog.strpos(i_sql_text, '/*') = 0
    THEN
        IF pg_catalog.strpos(i_sql_text, '"') = 0 THEN
            l_code := i_sql_text;
        ELSE
            l_code := pg_catalog.regexp_replace(
                    i_sql_text, '"(?:[^"]|"")*"', ' ', 'g');
            -- Any quote the regex did not consume belongs to an invalid or
            -- unterminated identifier; fall back to the lexical validator.
            IF pg_catalog.strpos(l_code, '"') > 0 THEN
                l_code := NULL;
            END IF;
        END IF;
    END IF;

    IF l_code IS NULL THEN
        -- The run path executes the template with dynamic SQL, which runs every
        -- statement in a multi-statement string. Reject anything other than one
        -- statement before the tokens or the run are considered.
        PERFORM dml_utils_lib.assert_single_statement(i_sql_text => i_sql_text);

        -- Count the tokens only in executable SQL. mask_sql_non_code preserves
        -- character positions and replaces comments, literals, quoted
        -- identifiers and dollar-quoted bodies with spaces, so a token
        -- mentioned in a comment or data cannot satisfy the contract or be
        -- rewritten by the renderer.
        l_code := dml_utils_lib.mask_sql_non_code(i_sql_text => i_sql_text);
    END IF;

    l_probe := pg_catalog.replace(l_code, l_driving_table_token, '');
    l_driving_table_count :=
            (pg_catalog.length(l_code) - pg_catalog.length(l_probe))
                / pg_catalog.length(l_driving_table_token);

    l_probe := pg_catalog.replace(l_code, l_chunking_clause_token, '');
    l_chunking_clause_count :=
            (pg_catalog.length(l_code) - pg_catalog.length(l_probe))
                / pg_catalog.length(l_chunking_clause_token);

    IF l_driving_table_count <> 1 THEN
        RAISE EXCEPTION 'i_sql_text must contain <driving_table> exactly once'
            USING ERRCODE = '22023',
                HINT =
                        'the token must appear exactly once in executable SQL, not only inside a comment, string literal, quoted identifier or dollar-quoted body';
    END IF;

    IF l_chunking_clause_count <> 1 THEN
        RAISE EXCEPTION 'i_sql_text must contain <chunking_clause> exactly once'
            USING ERRCODE = '22023',
                HINT =
                        'the token must appear exactly once in executable SQL, not only inside a comment, string literal, quoted identifier or dollar-quoted body';
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_chunking_template IS
    'Raises invalid_parameter_value (22023) unless i_sql_text is one statement '
        '(assert_single_statement) and contains <driving_table> and '
        '<chunking_clause> exactly once each in executable SQL. Occurrences inside '
        'comments, string literals, quoted identifiers or dollar-quoted bodies do '
        'not count as tokens and are preserved by the renderers. Pins '
        'standard_conforming_strings = on so the lexical scan and the executed SQL '
        'agree.';
