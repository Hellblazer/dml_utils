CREATE OR REPLACE FUNCTION dml_utils_lib.assert_plain_heap(
    i_schema_name dml_utils_data.non_null_text,
    i_table_name dml_utils_data.non_null_text
)
    RETURNS void
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_relkind      text;
    l_relpersist   "char";
    l_relam        oid;
    l_has_children boolean;
BEGIN
    -- Resolve the relation with the schema qualified explicitly, so the result
    -- does not depend on the caller's search_path.
    SELECT c.relkind::text,
           c.relpersistence,
           c.relam,
           EXISTS (SELECT 1
                   FROM pg_catalog.pg_inherits AS i
                   WHERE i.inhparent = c.oid)
    INTO l_relkind, l_relpersist, l_relam, l_has_children
    FROM pg_catalog.pg_class AS c
             JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
    WHERE n.nspname = i_schema_name::name
      AND c.relname = i_table_name::name;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'relation %.% does not exist', i_schema_name, i_table_name
            USING ERRCODE = '42P01';
    END IF;

    -- A temporary table exists only in its creating session, while chunks run in
    -- worker backends; reject it up front instead of failing mid-run.
    IF l_relpersist = 't' THEN
        RAISE EXCEPTION 'temporary relation %.% is not supported as a migration target',
            i_schema_name, i_table_name
            USING ERRCODE = '0A000';
    END IF;

    -- Block chunking needs a single physical heap: relkind 'r' is an ordinary
    -- table. 'p' is a partitioned table (no storage of its own, so ctid is
    -- per-partition) and 'f' is a foreign table; neither has a heap whose blocks
    -- could be chunked. 'm' (matview) and 'v' (view) are likewise unsupported.
    IF l_relkind <> 'r' THEN
        RAISE EXCEPTION 'block chunking requires a plain table, but %.% has relkind %',
            i_schema_name, i_table_name, l_relkind
            USING ERRCODE = '42809';
    END IF;

    -- A traditional INHERITS parent is also relkind 'r', but it is not one
    -- physical heap: pg_relation_size(parent) covers only the parent's own
    -- blocks, while the rendered chunk scans the parent and every child
    -- (inheritance). Child rows would be selected by several parent block
    -- ranges and rows beyond the parent's block count would never be selected.
    IF l_has_children THEN
        RAISE EXCEPTION 'block chunking requires a single physical heap, but %.% is an inheritance parent',
            i_schema_name, i_table_name
            USING ERRCODE = '42809';
    END IF;

    -- relkind 'r' also includes tables backed by non-heap table access methods
    -- (extension AMs). Their ctid and block layout is not the heap layout the
    -- block strategy assumes.
    IF l_relam IS DISTINCT FROM (SELECT oid FROM pg_catalog.pg_am WHERE amname = 'heap') THEN
        RAISE EXCEPTION 'block chunking requires a heap table, but %.% uses another table access method',
            i_schema_name, i_table_name
            USING ERRCODE = '42809';
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_plain_heap IS
    'Raises undefined_table (42P01) when the relation does not exist, '
        'feature_not_supported (0A000) for a temporary relation, or '
        'wrong_object_type (42809) when it is not a plain heap table (relkind r, '
        'heap table access method, not an INHERITS parent). Block chunking is '
        'therefore rejected for partitioned, foreign, view, matview, '
        'inheritance-parent and non-heap-AM relations.';
