CREATE OR REPLACE FUNCTION dml_utils_lib.resolve_explain_chunk_target(
    i_driving_table_schema_name dml_utils_data.non_null_text,
    i_driving_table_name dml_utils_data.non_null_text,
    i_chunk_by dml_utils_data.chunking_strategy,
    i_boundary_key_index name,
    i_partition_wise dml_utils_data.non_null_boolean,
    i_leaf_ordinal integer,
    i_reject_blocks dml_utils_data.non_null_boolean,
    OUT o_plan_schema_name text,
    OUT o_plan_table_name text,
    OUT o_leaf_schema_name text,
    OUT o_leaf_name text,
    OUT o_leaf_ordinal integer,
    OUT o_key_columns name[],
    OUT o_key_kinds text[]
)
    RETURNS record
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
AS
$$
DECLARE
    l_key record;
BEGIN
    -- Resolve and validate the explain target before any template is rendered
    -- or planned. The caller validates the template itself in explain_chunk_plan
    -- or explain_chunk_plans.
    PERFORM dml_utils_lib.assert_schema_exists(i_schema_name => i_driving_table_schema_name);
    PERFORM dml_utils_lib.assert_table_exists(
            i_schema_name => i_driving_table_schema_name,
            i_table_name => i_driving_table_name);

    -- explain_migration_chunk cannot express a block chunk (its explicit start
    -- and end values are key values, not block numbers). Reject blocks before
    -- the strategy/index check to preserve that caller's 0A000 precedence.
    IF i_reject_blocks::boolean AND i_chunk_by = 'blocks' THEN
        RAISE EXCEPTION 'explain_migration_chunk does not explain block chunks; use explain_migration_chunks'
            USING ERRCODE = '0A000';
    END IF;

    PERFORM dml_utils_lib.assert_boundary_key_index(
            i_chunk_by => i_chunk_by,
            i_boundary_key_index => i_boundary_key_index);

    o_plan_schema_name := i_driving_table_schema_name::text;
    o_plan_table_name := i_driving_table_name::text;

    IF i_partition_wise::boolean THEN
        -- leaf_partitions validates the parent, every leaf relation and the
        -- caller's SELECT on each leaf, and returns the deterministic manifest
        -- order. Resolve the requested ordinal (NULL means the first leaf).
        SELECT leaf.leaf_ordinal, leaf.leaf_schema_name, leaf.leaf_name
        INTO o_leaf_ordinal, o_leaf_schema_name, o_leaf_name
        FROM dml_utils_lib.leaf_partitions(
                     i_schema_name => i_driving_table_schema_name,
                     i_table_name => i_driving_table_name,
                     i_chunk_by => i_chunk_by) AS leaf
        WHERE i_leaf_ordinal IS NULL
           OR leaf.leaf_ordinal = i_leaf_ordinal
        ORDER BY leaf.leaf_ordinal
        LIMIT 1;

        IF NOT FOUND THEN
            IF i_leaf_ordinal IS NULL THEN
                RAISE EXCEPTION 'partitioned parent %.% has no storage leaves',
                    i_driving_table_schema_name, i_driving_table_name
                    USING ERRCODE = '22023';
            END IF;
            RAISE EXCEPTION 'partition leaf ordinal % does not exist for %.%',
                i_leaf_ordinal, i_driving_table_schema_name, i_driving_table_name
                USING ERRCODE = '22023';
        END IF;

        o_plan_schema_name := o_leaf_schema_name;
        o_plan_table_name := o_leaf_name;
    ELSIF i_leaf_ordinal IS NOT NULL THEN
        RAISE EXCEPTION 'i_leaf_ordinal requires i_partition_wise'
            USING ERRCODE = '22023';
    END IF;

    IF i_chunk_by = 'blocks' THEN
        -- The caller's reject-blocks flag was false, so a blocks explain is
        -- allowed here. The leaf, when partition-wise, must still be a plain
        -- heap because ctid ranges are per-relation.
        PERFORM dml_utils_lib.assert_plain_heap(
                i_schema_name => o_plan_schema_name::dml_utils_data.non_null_text,
                i_table_name => o_plan_table_name::dml_utils_data.non_null_text);
        -- The placeholder columns and kind are unused by the block renderer.
        o_key_columns := ARRAY ['ctid']::name[];
        o_key_kinds := ARRAY ['bigint'];
    ELSIF i_chunk_by = 'ordered_key' THEN
        IF i_partition_wise::boolean THEN
            SELECT pg_catalog.array_agg(a.column_name ORDER BY a.ordinality),
                   pg_catalog.array_agg(a.key_kind ORDER BY a.ordinality)
            INTO o_key_columns, o_key_kinds
            FROM dml_utils_lib.partitioned_ordered_key_attributes(
                         i_schema_name => i_driving_table_schema_name,
                         i_table_name => i_driving_table_name,
                         i_index_name => i_boundary_key_index) AS a;

            IF o_key_columns IS NULL OR o_key_kinds IS NULL THEN
                RAISE EXCEPTION 'partition-wise ordered key %.% resolved no key columns',
                    i_driving_table_schema_name, i_driving_table_name
                    USING ERRCODE = '55000';
            END IF;
        ELSE
            -- One traversal returns both arrays: ordered_key_attributes validates
            -- the index (the same checks assert_usable_ordered_key, ordered_key_
            -- columns and ordered_key_kinds would repeat) and yields one row per
            -- key column, so the aggregates are ordered and aligned.
            SELECT pg_catalog.array_agg(a.column_name ORDER BY a.ordinality),
                   pg_catalog.array_agg(a.key_kind ORDER BY a.ordinality)
            INTO o_key_columns, o_key_kinds
            FROM dml_utils_lib.ordered_key_attributes(
                         i_schema_name => i_driving_table_schema_name,
                         i_table_name => i_driving_table_name,
                         i_index_name => i_boundary_key_index) AS a;

            IF o_key_columns IS NULL OR o_key_kinds IS NULL THEN
                RAISE EXCEPTION 'ordered key %.% resolved no key columns',
                    i_driving_table_schema_name, i_driving_table_name
                    USING ERRCODE = '55000';
            END IF;
        END IF;
    ELSE
        -- One traversal returns both arrays so a concurrent key change cannot
        -- pair columns from one descriptor with kinds from another.
        o_key_columns := ARRAY []::name[];
        o_key_kinds := ARRAY []::text[];
        FOR l_key IN
            SELECT attr.column_name, attr.column_type, attr.key_kind
            FROM dml_utils_lib.primary_key_attributes(
                         i_schema_name => i_driving_table_schema_name,
                         i_table_name => i_driving_table_name) AS attr
            ORDER BY attr.ordinality
            LOOP
                IF l_key.key_kind IS NULL THEN
                    RAISE EXCEPTION 'primary key column %.%.% has unsupported type %',
                        i_driving_table_schema_name, i_driving_table_name,
                        l_key.column_name, l_key.column_type
                        USING ERRCODE = '22023';
                END IF;
                o_key_columns := o_key_columns || l_key.column_name;
                o_key_kinds := o_key_kinds || l_key.key_kind;
            END LOOP;
        PERFORM dml_utils_lib.assert_primary_key_arity_matches(
                i_schema_name => i_driving_table_schema_name,
                i_table_name => i_driving_table_name,
                i_column_count => pg_catalog.cardinality(o_key_columns));
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.resolve_explain_chunk_target IS
    'Resolves the target shared by dml_utils.explain_migration_chunk and '
        'explain_migration_chunks: validates the driving schema/table and '
        'strategy/index rule, resolves the leaf schema/table/ordinal for a '
        'partition-wise call (rejecting an unknown ordinal or a leaf selector on '
        'a non-partition-wise call with 22023), and returns the key columns and '
        'kinds for primary_key, ordered_key or blocks. With i_reject_blocks true '
        'a blocks strategy is rejected with 0A000 before the strategy/index '
        'check (explain_migration_chunk); with it false, blocks calls '
        'assert_plain_heap on the resolved relation and returns ctid/bigint '
        'placeholders.';
