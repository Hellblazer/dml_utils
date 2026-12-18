-- migration_chunk_render_inputs now returns SETOF record (zero rows when the
-- boundary is absent or has no successor), which CREATE OR REPLACE cannot do to
-- the previous scalar-record form. Drop the old signature immediately before the
-- routine include recreates it; a fresh database has none.
DROP FUNCTION IF EXISTS dml_utils_lib.migration_chunk_render_inputs(
    dml_utils_data.non_null_bigint,
    dml_utils_data.non_negative_bigint,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_null_element_text_array,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text
);
