CREATE OR REPLACE FUNCTION dml_utils_lib.replace_sql_code_tokens(
    i_sql_text dml_utils_data.non_null_text,
    i_driving_table_replacement dml_utils_data.non_null_text,
    i_chunking_clause_replacement dml_utils_data.non_null_text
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
    l_driving_table_token   constant text    := '<driving_table>';
    l_chunking_clause_token constant text    := '<chunking_clause>';
    l_mask                           text;
    l_length                         integer;
    l_from                           integer := 1;
    l_table_position                 integer;
    l_clause_position                integer;
    l_match_position                 integer;
    l_table_length                   integer;
    l_clause_length                  integer;
    l_rendered                       text    := '';
    l_output                         text[];
    l_parts                          text[];
    l_quoted                         text[];
    l_quoted_count                   integer;
BEGIN
    -- Fast path: with no single quote, dollar-quote or comment syntax the only
    -- non-code constructs can be ordinary double-quoted identifiers (including
    -- "" escapes). Plain replacements cover the no-quote case, and the quoted
    -- case replaces tokens only between identifiers and copies the identifiers
    -- back verbatim. Both avoid compiling the lexical scanner in a fresh worker
    -- session. Guard the replacements too, so inserting one replacement cannot
    -- feed the other token replacement (the slow path walks the original
    -- positions once).
    IF pg_catalog.strpos(i_sql_text, '''') = 0
        AND pg_catalog.strpos(i_sql_text, '$') = 0
        AND pg_catalog.strpos(i_sql_text, '--') = 0
        AND pg_catalog.strpos(i_sql_text, '/*') = 0
        AND pg_catalog.strpos(i_driving_table_replacement, '<driving_table>') = 0
        AND pg_catalog.strpos(i_driving_table_replacement, '<chunking_clause>') = 0
        AND pg_catalog.strpos(i_chunking_clause_replacement, '<driving_table>') = 0
        AND pg_catalog.strpos(i_chunking_clause_replacement, '<chunking_clause>') = 0
    THEN
        IF pg_catalog.strpos(i_sql_text, '"') = 0 THEN
            RETURN pg_catalog.replace(
                    pg_catalog.replace(i_sql_text,
                                       '<driving_table>',
                                       i_driving_table_replacement),
                    '<chunking_clause>',
                    i_chunking_clause_replacement);
        ELSIF pg_catalog.strpos(i_sql_text, ';') = 0 THEN
            l_parts := pg_catalog.regexp_split_to_array(
                    i_sql_text, '"(?:[^"]|"")*"');
            -- An unmatched or unterminated quote remains in a code segment; let
            -- the lexical path reject it with its usual 22023 diagnostic unless
            -- every quote is part of a valid double-quoted identifier.
            IF pg_catalog.strpos(
                       pg_catalog.array_to_string(l_parts, ''), '"') = 0
            THEN
                SELECT pg_catalog.array_agg(match[1])
                INTO l_quoted
                FROM pg_catalog.regexp_matches(
                             i_sql_text, '("(?:[^"]|"")*")', 'g') AS m(match);
                l_quoted_count := coalesce(
                        pg_catalog.array_length(l_quoted, 1), 0);
                l_output := ARRAY []::text[];
                FOR l_index IN 1..pg_catalog.array_length(l_parts, 1)
                    LOOP
                        l_output := pg_catalog.array_append(
                                l_output,
                                pg_catalog.replace(
                                        pg_catalog.replace(
                                                l_parts[l_index],
                                                '<driving_table>',
                                                i_driving_table_replacement),
                                        '<chunking_clause>',
                                        i_chunking_clause_replacement));
                        IF l_index <= l_quoted_count THEN
                            l_output := pg_catalog.array_append(
                                    l_output, l_quoted[l_index]);
                        END IF;
                    END LOOP;
                RETURN pg_catalog.array_to_string(l_output, '');
            END IF;
        END IF;
    END IF;

    -- Replace the template tokens only where they occur in executable SQL.
    -- A token inside a comment or literal is data and must stay untouched;
    -- mask_sql_non_code marks which positions are code, and the other positions
    -- are copied from the original text unchanged.
    l_mask := dml_utils_lib.mask_sql_non_code(i_sql_text => i_sql_text);
    l_length := pg_catalog.char_length(i_sql_text);
    l_table_length := pg_catalog.length(l_driving_table_token);
    l_clause_length := pg_catalog.length(l_chunking_clause_token);

    -- Find the next token occurrence in the mask and copy the intervening text
    -- in whole spans. This avoids one substr probe and one array append per
    -- character, which is quadratic for a normal several-kilobyte template.
    WHILE l_from <= l_length
        LOOP
            l_table_position := pg_catalog.strpos(
                    pg_catalog.substr(l_mask, l_from), l_driving_table_token);
            l_clause_position := pg_catalog.strpos(
                    pg_catalog.substr(l_mask, l_from), l_chunking_clause_token);
            IF l_table_position = 0 AND l_clause_position = 0 THEN
                EXIT;
            END IF;

            IF l_table_position > 0
                AND (l_clause_position = 0 OR l_table_position <= l_clause_position)
            THEN
                l_match_position := l_from + l_table_position - 1;
                l_rendered := l_rendered
                                  || pg_catalog.substr(i_sql_text, l_from, l_match_position - l_from)
                    || i_driving_table_replacement;
                l_from := l_match_position + l_table_length;
            ELSE
                l_match_position := l_from + l_clause_position - 1;
                l_rendered := l_rendered
                                  || pg_catalog.substr(i_sql_text, l_from, l_match_position - l_from)
                    || i_chunking_clause_replacement;
                l_from := l_match_position + l_clause_length;
            END IF;
        END LOOP;

    RETURN l_rendered || pg_catalog.substr(i_sql_text, l_from, l_length - l_from + 1);
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.replace_sql_code_tokens IS
    'Replaces the <driving_table> and <chunking_clause> tokens in executable '
        'SQL only, leaving occurrences inside comments, string literals, quoted '
        'identifiers and dollar-quoted bodies untouched. The masks are produced '
        'by mask_sql_non_code, so the two validators and both renderers apply one '
        'lexical definition of code.';
