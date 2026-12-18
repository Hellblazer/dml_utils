-- Replace the array-domain checks with a CASE-based form so array_position on a
-- multidimensional array is never evaluated regardless of SQL boolean evaluation
-- order. Empty arrays remain accepted as the no-handles sentinel.
ALTER DOMAIN dml_utils_data.non_null_element_integer_array
    DROP CONSTRAINT non_null_element_integer_array_check;
ALTER DOMAIN dml_utils_data.non_null_element_integer_array
    ADD CONSTRAINT non_null_element_integer_array_check CHECK (
        value IS NULL
            OR pg_catalog.array_ndims(value) IS NULL
            OR (pg_catalog.array_ndims(value) = 1
            AND pg_catalog.array_lower(value, 1) = 1
            AND CASE
                    WHEN pg_catalog.array_ndims(value) = 1
                        THEN pg_catalog.array_position(value, NULL) IS NULL
                    ELSE FALSE
                    END)
        );
ALTER DOMAIN dml_utils_data.non_null_element_bigint_array
    DROP CONSTRAINT non_null_element_bigint_array_check;
ALTER DOMAIN dml_utils_data.non_null_element_bigint_array
    ADD CONSTRAINT non_null_element_bigint_array_check CHECK (
        value IS NULL
            OR pg_catalog.array_ndims(value) IS NULL
            OR (pg_catalog.array_ndims(value) = 1
            AND pg_catalog.array_lower(value, 1) = 1
            AND CASE
                    WHEN pg_catalog.array_ndims(value) = 1
                        THEN pg_catalog.array_position(value, NULL) IS NULL
                    ELSE FALSE
                    END)
        );
ALTER DOMAIN dml_utils_data.non_null_element_text_array
    DROP CONSTRAINT non_null_element_text_array_check;
ALTER DOMAIN dml_utils_data.non_null_element_text_array
    ADD CONSTRAINT non_null_element_text_array_check CHECK (
        value IS NULL
            OR pg_catalog.array_ndims(value) IS NULL
            OR (pg_catalog.array_ndims(value) = 1
            AND pg_catalog.array_lower(value, 1) = 1
            AND CASE
                    WHEN pg_catalog.array_ndims(value) = 1
                        THEN pg_catalog.array_position(value, NULL) IS NULL
                    ELSE FALSE
                    END)
        );
ALTER DOMAIN dml_utils_data.non_null_element_name_array
    DROP CONSTRAINT non_null_element_name_array_check;
ALTER DOMAIN dml_utils_data.non_null_element_name_array
    ADD CONSTRAINT non_null_element_name_array_check CHECK (
        value IS NULL
            OR pg_catalog.array_ndims(value) IS NULL
            OR (pg_catalog.array_ndims(value) = 1
            AND pg_catalog.array_lower(value, 1) = 1
            AND CASE
                    WHEN pg_catalog.array_ndims(value) = 1
                        THEN pg_catalog.array_position(value, NULL::name) IS NULL
                    ELSE FALSE
                    END)
        );
