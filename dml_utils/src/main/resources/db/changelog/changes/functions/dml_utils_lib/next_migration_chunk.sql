CREATE OR REPLACE FUNCTION dml_utils_lib.next_migration_chunk(
    i_run_id dml_utils_data.non_null_bigint,
    i_partition_wise dml_utils_data.non_null_boolean,
    i_key_kinds dml_utils_data.non_null_element_text_array,
    i_in_flight_boundaries dml_utils_data.non_null_element_bigint_array,
    i_default_schema_name dml_utils_data.non_null_text,
    i_default_table_name dml_utils_data.non_null_text,
    OUT o_boundary_no bigint,
    OUT o_chunk_schema_name text,
    OUT o_chunk_table_name text,
    OUT o_start_values text[],
    OUT o_end_values text[],
    OUT o_is_final boolean
)
    RETURNS record
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
    SET search_path = pg_catalog, pg_temp
AS
$$
DECLARE
    l_boundary_no bigint;
BEGIN
    SELECT b.boundary_no
    INTO l_boundary_no
    FROM dml_utils_data.migration_boundary AS b
             JOIN dml_utils_data.migration_boundary AS next
                  ON next.run_id = b.run_id
                      AND next.boundary_no = b.boundary_no + 1
    WHERE b.run_id = i_run_id
      AND b.completed_at IS NULL
      AND b.cancelled_at IS NULL
      AND b.boundary_no <> ALL (i_in_flight_boundaries)
    ORDER BY b.boundary_no
    LIMIT 1;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    SELECT info.o_chunk_schema_name,
           info.o_chunk_table_name,
           info.o_start_values,
           info.o_end_values,
           info.o_is_final
    INTO o_chunk_schema_name, o_chunk_table_name, o_start_values,
        o_end_values, o_is_final
    FROM dml_utils_lib.migration_chunk_render_inputs(
                 i_run_id => i_run_id,
                 i_boundary_no => l_boundary_no::dml_utils_data.non_negative_bigint,
                 i_partition_wise => i_partition_wise,
                 i_key_kinds => i_key_kinds,
                 i_default_schema_name => i_default_schema_name,
                 i_default_table_name => i_default_table_name) AS info;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    o_boundary_no := l_boundary_no;
END;
$$;

COMMENT ON FUNCTION dml_utils_lib.next_migration_chunk IS
    'Selects the next unclaimed boundary for a run (not in flight) and returns '
        'its render inputs from the shared migration_chunk_render_inputs helper: '
        'start and end keys and, for a partition-wise run, the last chunk of each '
        'leaf ended at the manifest high-water snapshot with an inclusive bound. '
        'Returns no boundary number when nothing is left to launch. Selection is '
        'advisory: the coordinator claims the boundary atomically before running '
        'it, so two coordinators can select the same boundary and the claim '
        'decides. A missing leaf or terminal snapshot raises 55000.';
