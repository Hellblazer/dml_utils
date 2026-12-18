CREATE OR REPLACE FUNCTION dml_utils_lib.assert_table_exists(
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
    l_has_children boolean;
BEGIN
    -- Resolve existence and kind separately: reporting a view or foreign table as
    -- "does not exist" hides the real problem. Unknown the same way as
    -- assert_plain_heap / assert_partitioned_table: 42P01 when missing, 42809
    -- when the relation exists but is not a plain or partitioned table.
    SELECT c.relkind::text,
           c.relpersistence,
           EXISTS (SELECT 1
                   FROM pg_catalog.pg_inherits AS i
                   WHERE i.inhparent = c.oid)
    INTO l_relkind, l_relpersist, l_has_children
    FROM pg_catalog.pg_class AS c
             JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
    WHERE n.nspname = i_schema_name::name
      AND c.relname = i_table_name::name;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'table %.% does not exist', i_schema_name, i_table_name
            USING ERRCODE = '42P01';
    END IF;
    IF l_relpersist = 't' THEN
        RAISE EXCEPTION 'temporary relation %.% is not supported as a migration target',
            i_schema_name, i_table_name
            USING ERRCODE = '0A000';
    END IF;
    IF l_relkind NOT IN ('r', 'p') THEN
        RAISE EXCEPTION 'relation %.% is not a table (relkind %)',
            i_schema_name, i_table_name, l_relkind
            USING ERRCODE = '42809';
    END IF;
    -- Traditional INHERITS parents expose child rows through the parent scan,
    -- but a key unique on the parent is not unique across the children, so key
    -- strategies would process duplicate keys twice or fail with empty ranges.
    -- Declarative partitioned parents (relkind p) are handled leaf by leaf.
    IF l_relkind = 'r' AND l_has_children THEN
        RAISE EXCEPTION 'inheritance parent %.% is not supported; use a plain table or declarative partitioning',
            i_schema_name, i_table_name
            USING ERRCODE = '42809';
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_table_exists IS
    'Raises undefined_table (42P01) when the relation does not exist, '
        'feature_not_supported (0A000) for a temporary relation, and '
        'wrong_object_type (42809) when it exists but is not a plain or '
        'declarative partitioned table, or is a traditional INHERITS parent.';
