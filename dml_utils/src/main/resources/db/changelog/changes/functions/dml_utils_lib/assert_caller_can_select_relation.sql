CREATE OR REPLACE FUNCTION dml_utils_lib.assert_caller_can_select_relation(
    i_schema_name dml_utils_data.non_null_text,
    i_table_name dml_utils_data.non_null_text
)
    RETURNS void
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
AS
$$
DECLARE
    l_caller name;
    l_rls    boolean;
BEGIN
    -- A SECURITY DEFINER routine must still authorize the driving-table scan with
    -- the effective caller. Recover it from SET ROLE (or the session user) and
    -- check the same privileges a direct SELECT would need before the table is
    -- read.
    l_caller := COALESCE(NULLIF(pg_catalog.current_setting('role', true), 'none'),
                         session_user)::name;

    -- A relation's SELECT privilege is not enough on its own: the caller also
    -- needs USAGE on the schema. Without it the caller cannot read the relation
    -- directly, yet the definer-backed scan would.
    IF NOT pg_catalog.has_schema_privilege(l_caller, i_schema_name, 'USAGE')
    THEN
        RAISE EXCEPTION 'caller lacks USAGE privilege on schema %', i_schema_name
            USING ERRCODE = '42501';
    END IF;

    IF NOT pg_catalog.has_table_privilege(
            l_caller,
            pg_catalog.format('%I.%I', i_schema_name, i_table_name),
            'SELECT')
    THEN
        RAISE EXCEPTION 'caller lacks SELECT privilege on table %.%',
            i_schema_name, i_table_name
            USING ERRCODE = '42501';
    END IF;

    -- has_table_privilege ignores row-level security. A definer-backed scan runs
    -- policies as the definer (current_user), not as the effective caller; even
    -- with FORCE ROW LEVEL SECURITY, role-targeted or current_user-based policies
    -- can expose a different row set. Fail closed whenever the relation has RLS
    -- and the definer differs from the caller; when they are the same role the
    -- scan is equivalent to a direct SELECT.
    SELECT c.relrowsecurity
    INTO l_rls
    FROM pg_catalog.pg_class AS c
             JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
    WHERE n.nspname = i_schema_name
      AND c.relname = i_table_name;

    IF l_rls
        AND l_caller <> current_user
    THEN
        RAISE EXCEPTION 'relation %.% has row-level security; a definer-backed scan would use % policies instead of caller %',
            i_schema_name, i_table_name, current_user, l_caller
            USING ERRCODE = '55000';
    END IF;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.assert_caller_can_select_relation IS
    'Raises insufficient_privilege (42501) when the effective caller lacks USAGE '
        'on the schema or SELECT on the named relation, and '
        'object_not_in_prerequisite_state (55000) when the relation has row-level '
        'security and the effective caller differs from the executing definer '
        '(policies would be evaluated for the wrong role). Used before a '
        'definer-backed scan.';
