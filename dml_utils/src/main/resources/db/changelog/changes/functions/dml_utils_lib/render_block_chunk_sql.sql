CREATE OR REPLACE FUNCTION dml_utils_lib.render_block_chunk_sql(
    i_sql_text dml_utils_data.non_null_text,
    i_schema_name dml_utils_data.non_null_text,
    i_table_name dml_utils_data.non_null_text,
    i_table_alias dml_utils_data.non_null_text,
    i_start_block dml_utils_data.non_negative_bigint,
    i_end_block dml_utils_data.non_negative_bigint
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
    -- Control-character sentinels that stand in for one token each while the
    -- other token is being replaced, so a substituted value can never be
    -- re-scanned or rewritten.
    l_driving_table_sentinel   constant text := pg_catalog.chr(1);
    l_chunking_clause_sentinel constant text := pg_catalog.chr(2);
    l_driving_table                     text;
    l_chunking_clause                   text;
    l_rendered                          text;
    l_parts                             text[];
    l_quoted                            text[];
    l_output                            text[];
    l_quoted_count                      integer;
BEGIN
    -- The caller validates the template once (the worker at start, explain_*
    -- before planning); this per-chunk renderer deliberately does not repeat
    -- assert_chunking_template.
    -- A reversed or empty range would render a predicate that matches no rows
    -- while the chunk is still marked complete. The end must also fit tid's block
    -- space: a tid's block number is a 32-bit unsigned value, so the highest
    -- addressable block is 4294967295 and (4294967296,0) is not a valid literal.
    -- A relation whose terminal one-past-end block is 2^32 (only reachable at the
    -- 32 TB / 8 kB block limit) therefore cannot be chunked by blocks; the error
    -- names the limit rather than failing later inside EXPLAIN/EXECUTE.
    IF i_start_block < 0 OR i_end_block <= i_start_block THEN
        RAISE EXCEPTION 'block range must satisfy 0 <= start < end'
            USING ERRCODE = '22023';
    END IF;

    IF i_end_block > 4294967295 THEN
        RAISE EXCEPTION 'block range end must not exceed 4294967295'
            USING ERRCODE = '22023';
    END IF;

    -- The driving table is referenced as "<schema>.<table> <alias>" so the
    -- template's column references can use the alias.
    l_driving_table := pg_catalog.format('%I.%I %I', i_schema_name, i_table_name, i_table_alias);

    -- A half-open ctid range over whole blocks. The tid literal is quoted (for
    -- example '(1000,0)'::tid) and the ',0' offset makes the range cover the
    -- whole block; the range is half-open for every chunk, including the
    -- terminal one, whose end is the one-past-end block count.
    l_chunking_clause := pg_catalog.format(
            '((%I.ctid) >= (%L::tid) AND (%I.ctid) < (%L::tid))',
            i_table_alias,
            pg_catalog.format('(%s,0)', i_start_block),
            i_table_alias,
            pg_catalog.format('(%s,0)', i_end_block));

    -- A quoted identifier, or the caller's template, could in principle contain a
    -- sentinel character; reject that so the substitution below stays unambiguous.
    IF pg_catalog.strpos(l_driving_table, l_driving_table_sentinel) > 0
        OR pg_catalog.strpos(l_driving_table, l_chunking_clause_sentinel) > 0
        OR pg_catalog.strpos(l_chunking_clause, l_driving_table_sentinel) > 0
        OR pg_catalog.strpos(l_chunking_clause, l_chunking_clause_sentinel) > 0
        OR pg_catalog.strpos(i_sql_text, l_driving_table_sentinel) > 0
        OR pg_catalog.strpos(i_sql_text, l_chunking_clause_sentinel) > 0
    THEN
        RAISE EXCEPTION 'template or identifier contains a reserved substitution character'
            USING ERRCODE = '22023';
    END IF;

    -- Replace each token in executable SQL with its sentinel first, then expand
    -- the sentinels. Tokens inside comments or literals stay data, and the
    -- substituted values are inserted last and are never re-scanned. Without
    -- single-quote, comment or dollar-quote syntax every position is executable
    -- SQL except ordinary double-quoted identifiers (including "" escapes):
    -- replace tokens in the code segments and copy the identifiers back
    -- verbatim. Doing the replacements here avoids compiling the scanner helper
    -- in every fresh blocks worker.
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
    l_rendered := pg_catalog.replace(l_rendered, l_driving_table_sentinel, l_driving_table);
    l_rendered := pg_catalog.replace(l_rendered, l_chunking_clause_sentinel, l_chunking_clause);

    RETURN l_rendered;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.render_block_chunk_sql IS
    'Returns the SQL template with <driving_table> replaced by the table and '
        '<chunking_clause> replaced by a half-open ctid range over the block range '
        '[i_start_block, i_end_block), for example ((t.ctid) >= (''(0,0)''::tid) '
        'AND (t.ctid) < (''(1000,0)''::tid)). Every chunk, including the terminal '
        'one, uses a half-open range; the terminal end is the one-past-end block '
        'count. Raises 22023 for a reversed or empty range, an end block above '
        '4294967295 (the largest tid block number), or a reserved substitution '
        'character; the caller validates the template itself with '
        'assert_chunking_template.';
