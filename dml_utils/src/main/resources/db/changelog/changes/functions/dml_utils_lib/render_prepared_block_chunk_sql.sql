CREATE OR REPLACE FUNCTION dml_utils_lib.render_prepared_block_chunk_sql(
    i_template dml_utils_data.non_null_text,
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
    l_driving_table_sentinel   constant text := pg_catalog.chr(1);
    l_chunking_clause_sentinel constant text := pg_catalog.chr(2);
    l_driving_table                     text;
    l_chunking_clause                   text;
    l_rendered                          text;
BEGIN
    -- Reject a reversed or empty range and an end outside tid's block space;
    -- these are the same guards and diagnostics as render_block_chunk_sql.
    IF i_start_block < 0 OR i_end_block <= i_start_block THEN
        RAISE EXCEPTION 'block range must satisfy 0 <= start < end'
            USING ERRCODE = '22023';
    END IF;

    IF i_end_block > 4294967295 THEN
        RAISE EXCEPTION 'block range end must not exceed 4294967295'
            USING ERRCODE = '22023';
    END IF;

    -- The prepared template must carry both sentinels. Without the checks a
    -- tokenless template renders as predicate-less SQL (signalling the full
    -- table once per chunk), and a missing table sentinel leaves any hard-coded
    -- table in place. Match the key-strategy renderer's fail-closed contract.
    IF pg_catalog.strpos(i_template, l_chunking_clause_sentinel) = 0 THEN
        RAISE EXCEPTION 'prepared template is missing the chunking-clause placeholder'
            USING ERRCODE = '22023';
    END IF;
    IF pg_catalog.strpos(i_template, l_driving_table_sentinel) = 0 THEN
        RAISE EXCEPTION 'prepared template is missing the driving-table placeholder'
            USING ERRCODE = '22023';
    END IF;

    l_driving_table := pg_catalog.format('%I.%I %I', i_schema_name, i_table_name, i_table_alias);
    l_chunking_clause := pg_catalog.format(
            '((%I.ctid) >= (%L::tid) AND (%I.ctid) < (%L::tid))',
            i_table_alias,
            pg_catalog.format('(%s,0)', i_start_block),
            i_table_alias,
            pg_catalog.format('(%s,0)', i_end_block));

    -- A substituted value containing a sentinel would make the expansion
    -- ambiguous. The prepared template's original text was checked once by
    -- prepare_block_chunk_sql_render; only the per-chunk values remain.
    IF pg_catalog.strpos(l_driving_table, l_driving_table_sentinel) > 0
        OR pg_catalog.strpos(l_driving_table, l_chunking_clause_sentinel) > 0
        OR pg_catalog.strpos(l_chunking_clause, l_driving_table_sentinel) > 0
        OR pg_catalog.strpos(l_chunking_clause, l_chunking_clause_sentinel) > 0
    THEN
        RAISE EXCEPTION 'template or identifier contains a reserved substitution character'
            USING ERRCODE = '22023';
    END IF;

    l_rendered := pg_catalog.replace(i_template, l_driving_table_sentinel, l_driving_table);
    l_rendered := pg_catalog.replace(l_rendered, l_chunking_clause_sentinel, l_chunking_clause);
    RETURN l_rendered;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.render_prepared_block_chunk_sql IS
    'Expands the control-character sentinels of a prepared blocks template into '
        'the quoted table/alias and the half-open ctid range [i_start_block, '
        'i_end_block), without re-scanning the template or compiling the lexical '
        'scanner per chunk. Raises 22023 for a reversed or empty range, an end '
        'block above 4294967295 (the largest tid block number), a template missing '
        'either placeholder, or a substituted value containing a reserved '
        'substitution character. The caller prepares the template once with '
        'prepare_block_chunk_sql_render.';
