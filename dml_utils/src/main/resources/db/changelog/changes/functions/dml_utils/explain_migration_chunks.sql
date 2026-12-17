CREATE OR REPLACE FUNCTION dml_utils.explain_migration_chunks(
    i_sql_text dml_utils_data.non_null_text,
    i_driving_table_schema_name dml_utils_data.non_null_text,
    i_driving_table_name dml_utils_data.non_null_text,
    i_chunk_size dml_utils_data.positive_integer DEFAULT 1000,
    i_driving_table_alias dml_utils_data.non_null_text DEFAULT 't',
    i_chunk_by dml_utils_data.chunking_strategy DEFAULT 'primary_key',
    -- The unique index whose order an ordered_key run uses. Required for
    -- ordered_key and rejected for the other strategies.
    i_boundary_key_index name DEFAULT NULL,
    -- When true, resolve a leaf of the declarative partitioned parent and render
    -- the synthetic plans against that leaf.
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
    -- validated by dml_utils_lib.explain_chunk_plans.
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
                 i_reject_blocks => false) AS target;

    RETURN QUERY
        SELECT p.o_plan_kind,
               p.o_sql_text,
               p.o_plan,
               l_leaf_schema_name,
               l_leaf_name,
               l_leaf_ordinal
        FROM dml_utils_lib.explain_chunk_plans(
                     i_sql_text => i_sql_text,
                     i_schema_name => l_plan_schema_name::dml_utils_data.non_null_text,
                     i_table_name => l_plan_table_name::dml_utils_data.non_null_text,
                     i_table_alias => i_driving_table_alias,
                     i_key_columns => l_key_columns,
                     i_key_kinds => l_key_kinds,
                     i_chunk_size => i_chunk_size::bigint,
                     i_chunk_by => i_chunk_by) AS p;
END;
$$;

COMMENT ON FUNCTION dml_utils.explain_migration_chunks IS
    'Returns the EXPLAIN (FORMAT JSON) plans for the SQL a chunked run of the '
        'template would generate: the boundary-population insert, a non-final '
        'chunk and the final chunk, as rows boundary_population, chunk_non_final '
        'and chunk_final, for the given chunking strategy (primary_key, ordered_key '
        'or blocks; for blocks both chunk plans are half-open ctid ranges). An '
        'ordered_key run requires i_boundary_key_index. With i_partition_wise the '
        'plans are rendered against one leaf of the declarative partitioned parent, '
        'selected by i_leaf_ordinal (NULL means the first leaf); the returned leaf '
        'schema/name/ordinal identify it. A leaf selector on a non-partition-wise '
        'call is rejected. It resolves no run, reads no boundaries and writes '
        'nothing; the chunk ranges are synthetic, so their estimates may differ '
        'from a real chunk. Use it to inspect the plans before running '
        'dml_utils.run_migration_chunks.';
