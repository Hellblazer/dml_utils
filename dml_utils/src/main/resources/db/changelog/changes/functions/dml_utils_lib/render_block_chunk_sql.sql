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
    l_template text;
BEGIN
    -- Reject a reversed or empty range and an end outside tid's block space
    -- first, preserving this one-shot renderer's diagnostic order. The same
    -- guards are repeated by render_prepared_block_chunk_sql for direct callers.
    IF i_start_block < 0 OR i_end_block <= i_start_block THEN
        RAISE EXCEPTION 'block range must satisfy 0 <= start < end'
            USING ERRCODE = '22023';
    END IF;

    IF i_end_block > 4294967295 THEN
        RAISE EXCEPTION 'block range end must not exceed 4294967295'
            USING ERRCODE = '22023';
    END IF;

    -- One-shot wrapper over the worker's prepared pair: prepare the template
    -- (sentinel check, fast path or lexical scanner) once, then expand it with
    -- this call's table and block range. Avoids duplicating the template
    -- replacement and clause-formatting logic in this routine.
    l_template := dml_utils_lib.prepare_block_chunk_sql_render(
            i_sql_text => i_sql_text);
    RETURN dml_utils_lib.render_prepared_block_chunk_sql(
            i_template => l_template,
            i_schema_name => i_schema_name,
            i_table_name => i_table_name,
            i_table_alias => i_table_alias,
            i_start_block => i_start_block,
            i_end_block => i_end_block);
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
        'assert_chunking_template. Delegates to prepare_block_chunk_sql_render and '
        'render_prepared_block_chunk_sql, the worker''s prepared pair.';
