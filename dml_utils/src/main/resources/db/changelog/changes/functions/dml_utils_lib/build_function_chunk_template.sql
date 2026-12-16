CREATE OR REPLACE FUNCTION dml_utils_lib.build_function_chunk_template(
    i_table_schema_name dml_utils_data.non_null_text,
    i_table_name dml_utils_data.non_null_text,
    i_function_schema_name dml_utils_data.non_null_text,
    i_function_name dml_utils_data.non_null_text,
    -- Plain text, not non_null_text: an omitted filter is NULL and means no
    -- filter. non_null_text would reject the DEFAULT NULL before the body.
    i_filter text DEFAULT NULL
)
    RETURNS text
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
    SET standard_conforming_strings = on
AS
$$
DECLARE
    -- Keep these coupled to the renderer: the filter may not carry either token in
    -- executable SQL or either substitution sentinel anywhere (the same values
    -- prepare_chunk_sql_render and render_block_chunk_sql use).
    l_driving_table_token      constant text    := '<driving_table>';
    l_chunking_clause_token    constant text    := '<chunking_clause>';
    l_driving_table_sentinel   constant text    := pg_catalog.chr(1);
    l_chunking_clause_sentinel constant text    := pg_catalog.chr(2);
    l_filter_code                       text;
    l_filter_depth                      integer := 0;
    l_filter_character                  text;
    l_call_arguments                    text;
    l_function_chunk_template           text;
BEGIN
    IF i_filter IS NOT NULL
        AND pg_catalog.btrim(i_filter, E' \t\n\r\f\013') = ''
    THEN
        RAISE EXCEPTION 'i_filter must not be blank'
            USING ERRCODE = '22023';
    END IF;

    IF i_filter IS NOT NULL THEN
        -- The filter is spliced into an ANDed parenthesized predicate and later
        -- goes through the code-state token substitution. It must therefore be
        -- one lexical expression, must not contain a code-state semicolon, and
        -- must have balanced parentheses in executable SQL (comments and
        -- literals may contain anything, including parentheses and semicolons).
        l_filter_code := dml_utils_lib.mask_sql_non_code(i_sql_text => i_filter::text);

        IF pg_catalog.btrim(l_filter_code, E' \t\n\r\f\013') = '' THEN
            RAISE EXCEPTION 'i_filter must contain executable SQL'
                USING ERRCODE = '22023';
        END IF;

        IF pg_catalog.strpos(l_filter_code, l_driving_table_token) > 0
            OR pg_catalog.strpos(l_filter_code, l_chunking_clause_token) > 0
        THEN
            RAISE EXCEPTION 'i_filter must not contain the chunking template tokens'
                USING ERRCODE = '22023';
        END IF;

        IF pg_catalog.strpos(l_filter_code, ';') > 0 THEN
            RAISE EXCEPTION 'i_filter must be a single expression without a statement terminator'
                USING ERRCODE = '22023';
        END IF;

        FOR l_filter_position IN 1..pg_catalog.char_length(l_filter_code)
            LOOP
                l_filter_character := pg_catalog.substr(l_filter_code,
                                                        l_filter_position, 1);
                IF l_filter_character = '(' THEN
                    l_filter_depth := l_filter_depth + 1;
                ELSIF l_filter_character = ')' THEN
                    l_filter_depth := l_filter_depth - 1;
                    IF l_filter_depth < 0 THEN
                        RAISE EXCEPTION 'i_filter has unbalanced parentheses'
                            USING ERRCODE = '22023';
                    END IF;
                END IF;
            END LOOP;

        IF l_filter_depth <> 0 THEN
            RAISE EXCEPTION 'i_filter has unbalanced parentheses'
                USING ERRCODE = '22023';
        END IF;
    END IF;

    IF i_filter IS NOT NULL
        AND (pg_catalog.strpos(i_filter, l_driving_table_sentinel) > 0
            OR pg_catalog.strpos(i_filter, l_chunking_clause_sentinel) > 0)
    THEN
        RAISE EXCEPTION 'i_filter contains a reserved substitution character'
            USING ERRCODE = '22023';
    END IF;

    SELECT target.o_call_arguments
    INTO l_call_arguments
    FROM dml_utils_lib.resolve_function_chunk_target(
                 i_table_schema_name => i_table_schema_name,
                 i_table_name => i_table_name,
                 i_function_schema_name => i_function_schema_name,
                 i_function_name => i_function_name) AS target;

    -- The template calls the function once per row of the chunk's key range,
    -- passing the primary-key columns as arguments. <driving_table> and
    -- <chunking_clause> are filled in per chunk by render_chunk_sql. A non-NULL
    -- i_filter is appended as a further predicate, so each chunk's range is
    -- ANDed with the caller's filter; the filter references the driving table
    -- through the fixed alias t.
    l_function_chunk_template := pg_catalog.format(
            'SELECT %I.%I(%s) FROM <driving_table> WHERE <chunking_clause>',
            i_function_schema_name,
            i_function_name,
            l_call_arguments);

    IF i_filter IS NOT NULL THEN
        -- Newline before the closing paren: a filter ending in a -- line comment
        -- would otherwise comment out the paren and leave a broken template.
        l_function_chunk_template := l_function_chunk_template
                                         || ' AND (' || i_filter || E'\n)';
    END IF;

    RETURN l_function_chunk_template;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.build_function_chunk_template IS
    'Builds the <driving_table>/<chunking_clause> template that calls the given '
        'function once per row, passing the driving table''s primary-key columns; '
        'resolve_function_chunk_target validates the function and builds the call '
        'list. A non-NULL i_filter is validated as one executable expression with '
        'balanced code-state parentheses and no statement terminator, then appended '
        'as an extra ANDed predicate, so only the rows it matches are passed to the '
        'function.';
