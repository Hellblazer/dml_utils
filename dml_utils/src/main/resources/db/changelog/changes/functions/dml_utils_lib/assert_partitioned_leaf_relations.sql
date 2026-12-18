CREATE OR REPLACE FUNCTION dml_utils_lib.assert_partitioned_leaf_relations(
    i_parent dml_utils_data.non_null_oid
)
    RETURNS void
    LANGUAGE plpgsql
    VOLATILE
    SECURITY INVOKER
AS
$$
DECLARE
    l_leaf_schema  text;
    l_leaf_name    text;
    l_leaf_relkind text;
    l_leaf_persist "char";
    l_heap_am      oid;
BEGIN
    -- pg_partition_tree expands a sub-partitioned table to its storage leaves.
    -- A leaf that is not an ordinary table (typically a foreign table) has no
    -- heap, and a non-heap table access method has no heap ctid/block layout;
    -- neither can be chunked or addressed like an ordinary heap leaf.
    SELECT oid INTO l_heap_am FROM pg_catalog.pg_am WHERE amname = 'heap';
    SELECT n.nspname::text,
           c.relname::text,
           c.relkind::text,
           c.relpersistence
    INTO l_leaf_schema, l_leaf_name, l_leaf_relkind, l_leaf_persist
    FROM pg_catalog.pg_partition_tree(i_parent) AS tree
             JOIN pg_catalog.pg_class AS c ON c.oid = tree.relid
             JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
    WHERE tree.isleaf
      AND (c.relkind <> 'r' OR c.relpersistence = 't' OR c.relam IS DISTINCT FROM l_heap_am)
    ORDER BY n.nspname::text COLLATE pg_catalog."C",
             c.relname::text COLLATE pg_catalog."C",
             c.oid
    LIMIT 1;

    IF FOUND THEN
        IF l_leaf_persist = 't' THEN
            RAISE EXCEPTION 'leaf %.% is temporary, not a persistent ordinary table',
                l_leaf_schema, l_leaf_name
                USING ERRCODE = '0A000';
        END IF;
        IF l_leaf_relkind <> 'r' THEN
            RAISE EXCEPTION 'leaf %.% has relkind %, not an ordinary table',
                l_leaf_schema, l_leaf_name, l_leaf_relkind
                USING ERRCODE = '42809';
        END IF;
        RAISE EXCEPTION 'leaf %.% uses a non-heap table access method', l_leaf_schema,
            l_leaf_name USING ERRCODE = '42809';
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_partitioned_leaf_relations IS
    'Raises feature_not_supported (0A000) for a temporary leaf and '
        'wrong_object_type (42809) when any other storage leaf of the partitioned '
        'parent is not an ordinary table using the heap table access method '
        '(logged or unlogged); foreign-table, temporary and non-heap-AM leaves are '
        'rejected.';
