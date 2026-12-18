-- Restore the original domain checks from 005.
ALTER DOMAIN dml_utils_data.non_null_element_integer_array
    DROP CONSTRAINT non_null_element_integer_array_check;
ALTER DOMAIN dml_utils_data.non_null_element_integer_array
    ADD CONSTRAINT non_null_element_integer_array_check CHECK (
        value IS NULL
            OR (pg_catalog.array_ndims(value) = 1
            AND pg_catalog.array_lower(value, 1) = 1
            AND pg_catalog.array_position(value, NULL) IS NULL)
        );
ALTER DOMAIN dml_utils_data.non_null_element_bigint_array
    DROP CONSTRAINT non_null_element_bigint_array_check;
ALTER DOMAIN dml_utils_data.non_null_element_bigint_array
    ADD CONSTRAINT non_null_element_bigint_array_check CHECK (
        value IS NULL
            OR (pg_catalog.array_ndims(value) = 1
            AND pg_catalog.array_lower(value, 1) = 1
            AND pg_catalog.array_position(value, NULL) IS NULL)
        );
ALTER DOMAIN dml_utils_data.non_null_element_text_array
    DROP CONSTRAINT non_null_element_text_array_check;
ALTER DOMAIN dml_utils_data.non_null_element_text_array
    ADD CONSTRAINT non_null_element_text_array_check CHECK (
        value IS NULL
            OR (pg_catalog.array_ndims(value) = 1
            AND pg_catalog.array_lower(value, 1) = 1
            AND pg_catalog.array_position(value, NULL) IS NULL)
        );
ALTER DOMAIN dml_utils_data.non_null_element_name_array
    DROP CONSTRAINT non_null_element_name_array_check;
ALTER DOMAIN dml_utils_data.non_null_element_name_array
    ADD CONSTRAINT non_null_element_name_array_check CHECK (
        value IS NULL
            OR (pg_catalog.array_ndims(value) = 1
            AND pg_catalog.array_lower(value, 1) = 1
            AND pg_catalog.array_position(value, NULL::name) IS NULL)
        );
