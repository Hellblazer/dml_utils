CREATE OR REPLACE FUNCTION dml_utils.explain_migration_chunk(
    i_sql_text dml_utils_data.non_null_text,
    i_driving_table_schema_name dml_utils_data.non_null_text,
    i_driving_table_name dml_utils_data.non_null_text,
    i_start_values text[],
    i_end_values text[],
    i_is_final dml_utils_data.non_null_boolean,
    i_driving_table_alias dml_utils_data.non_null_text DEFAULT 't',
    -- The strategy whose key the explicit values belong to. This single-chunk
    -- explain supports primary_key and ordered_key; use explain_migration_chunks
    -- for block plans.
    i_chunk_by dml_utils_data.chunking_strategy DEFAULT 'primary_key',
    -- The unique index whose order an ordered_key chunk uses. Required for
    -- ordered_key and rejected for the other strategies.
    i_boundary_key_index name DEFAULT NULL,
    -- When true, resolve a leaf of the declarative partitioned parent and render
    -- the explicit chunk against that leaf.
    i_partition_wise dml_utils_data.non_null_boolean DEFAULT FALSE,
    -- Deterministic manifest ordinal; NULL selects the first leaf. Rejected for a
    -- non-partition-wise call.
    i_leaf_ordinal integer DEFAULT NULL
)
    RETURNS TABLE
            (
                o_plan_kind        text,
                o_sql_text         text,
                o_plan             json,
                o_leaf_schema_name text,
                o_leaf_name        text,
                o_leaf_ordinal     integer
            )
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
AS
$$
DECLARE
    l_key_columns      name[];
    l_key_kinds        text[];
    l_leaf_schema_name text;
    l_leaf_name        text;
    l_leaf_ordinal     integer;
    l_plan_schema_name text;
    l_plan_table_name  text;
BEGIN
    -- Resolve and validate the driving table, partition leaf and key the same
    -- way the runner does, before any plan is produced. The template itself is
    -- validated by dml_utils_lib.explain_chunk_plan.
    SELECT target.o_plan_schema_name,
           target.o_plan_table_name,
           target.o_leaf_schema_name,
           target.o_leaf_name,
           target.o_leaf_ordinal,
           target.o_key_columns,
           target.o_key_kinds
    INTO l_plan_schema_name, l_plan_table_name, l_leaf_schema_name, l_leaf_name,
        l_leaf_ordinal, l_key_columns, l_key_kinds
    FROM dml_utils_lib.resolve_explain_chunk_target(
                 i_driving_table_schema_name => i_driving_table_schema_name,
                 i_driving_table_name => i_driving_table_name,
                 i_chunk_by => i_chunk_by,
                 i_boundary_key_index => i_boundary_key_index,
                 i_partition_wise => i_partition_wise,
                 i_leaf_ordinal => i_leaf_ordinal,
                 i_reject_blocks => true) AS target;

    RETURN QUERY
        SELECT p.o_plan_kind,
               p.o_sql_text,
               p.o_plan,
               l_leaf_schema_name,
               l_leaf_name,
               l_leaf_ordinal
        FROM dml_utils_lib.explain_chunk_plan(
                     i_sql_text => i_sql_text,
                     i_schema_name => l_plan_schema_name::dml_utils_data.non_null_text,
                     i_table_name => l_plan_table_name::dml_utils_data.non_null_text,
                     i_table_alias => i_driving_table_alias,
                     i_key_columns => l_key_columns,
                     i_key_kinds => l_key_kinds,
                     i_start_values => i_start_values,
                     i_end_values => i_end_values,
                     i_is_final => i_is_final) AS p;
END;
$$;

COMMENT ON FUNCTION dml_utils.explain_migration_chunk IS
    'Returns the EXPLAIN (FORMAT JSON) plan for one explicitly supplied chunk of '
        'the template, as a single chunk_non_final or chunk_final row. The start '
        'and end values are one text value per key column, in key order; they are '
        'validated and cast by their column''s kind. i_chunk_by selects the key: '
        'primary_key (the default) or ordered_key with i_boundary_key_index. With '
        'i_partition_wise the chunk is rendered against one leaf of the '
        'declarative partitioned parent, selected by i_leaf_ordinal (NULL means the '
        'first leaf); the returned leaf schema/name/ordinal identify it. A leaf '
        'selector on a non-partition-wise call is rejected. Use it to explain a '
        'real chunk (for example one read from dml_utils.migration_boundaries for a '
        'primary_key or ordered_key run) rather than only the synthetic '
        'representative ranges. Block chunks are not supported here: their '
        'boundaries are block numbers that render a ctid range, so use '
        'explain_migration_chunks for representative block-chunk plans. It resolves '
        'no run, reads no boundaries and writes nothing.';
