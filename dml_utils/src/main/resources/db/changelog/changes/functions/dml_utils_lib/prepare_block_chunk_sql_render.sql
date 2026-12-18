CREATE OR REPLACE FUNCTION dml_utils_lib.prepare_block_chunk_sql_render(
    i_sql_text dml_utils_data.non_null_text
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
    -- The same control-character sentinels render_block_chunk_sql uses.
    l_driving_table_sentinel   constant text := pg_catalog.chr(1);
    l_chunking_clause_sentinel constant text := pg_catalog.chr(2);
    l_parts                             text[];
    l_quoted                            text[];
    l_output                            text[];
    l_quoted_count                      integer;
    l_rendered                          text;
BEGIN
    -- The template's tokens are replaced once per worker. A sentinel in the
    -- template would make the per-chunk expansion ambiguous, so reject it here
    -- rather than on every chunk.
    IF pg_catalog.strpos(i_sql_text, l_driving_table_sentinel) > 0
        OR pg_catalog.strpos(i_sql_text, l_chunking_clause_sentinel) > 0
    THEN
        RAISE EXCEPTION 'template or identifier contains a reserved substitution character'
            USING ERRCODE = '22023';
    END IF;

    -- Fast paths avoid the lexical scanner for simple templates and templates
    -- whose only lexical constructs are ordinary double-quoted identifiers;
    -- everything else runs replace_sql_code_tokens (and mask_sql_non_code) once
    -- here instead of once per chunk.
    IF pg_catalog.strpos(i_sql_text, '''') = 0
        AND pg_catalog.strpos(i_sql_text, '$') = 0
        AND pg_catalog.strpos(i_sql_text, '--') = 0
        AND pg_catalog.strpos(i_sql_text, '/*') = 0
    THEN
        IF pg_catalog.strpos(i_sql_text, '"') = 0 THEN
            l_rendered := pg_catalog.replace(i_sql_text, '<driving_table>', l_driving_table_sentinel);
            l_rendered := pg_catalog.replace(l_rendered, '<chunking_clause>', l_chunking_clause_sentinel);
        ELSIF pg_catalog.strpos(i_sql_text, ';') = 0 THEN
            l_parts := pg_catalog.regexp_split_to_array(
                    i_sql_text, '"(?:[^"]|"")*"');
            l_rendered := NULL;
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
                                                l_driving_table_sentinel),
                                        '<chunking_clause>',
                                        l_chunking_clause_sentinel));
                        IF l_index <= l_quoted_count THEN
                            l_output := pg_catalog.array_append(
                                    l_output, l_quoted[l_index]);
                        END IF;
                    END LOOP;
                l_rendered := pg_catalog.array_to_string(l_output, '');
            END IF;
        END IF;
    END IF;
    IF l_rendered IS NULL THEN
        l_rendered := dml_utils_lib.replace_sql_code_tokens(
                i_sql_text => i_sql_text,
                i_driving_table_replacement => l_driving_table_sentinel,
                i_chunking_clause_replacement => l_chunking_clause_sentinel);
    END IF;

    RETURN l_rendered;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.prepare_block_chunk_sql_render IS
    'Replaces <driving_table> and <chunking_clause> in a blocks template with '
        'the same control-character sentinels render_block_chunk_sql expands, once '
        'per worker, preserving tokens inside comments, literals, quoted '
        'identifiers and dollar-quoted bodies. Rejects a reserved substitution '
        'character in the template with 22023. The caller validates the template '
        '(including placeholder presence) with assert_chunking_template; '
        'render_prepared_block_chunk_sql expands '
        'the sentinels per chunk against a concrete table and ctid range.';
