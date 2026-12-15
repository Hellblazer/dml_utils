-- Undoes the validation from 011: recreates the primary-key check as the
-- three-column bytea-aware check, NOT VALID, matching the state before 011.
DO
$$
    BEGIN
        PERFORM ddl_utils.drop_constraint(
                i_schema_name => 'dml_utils_data',
                i_table_name => 'migration_run',
                i_constraint_name => 'migration_run_primary_key_shape_check'
                );
        PERFORM ddl_utils.add_check_constraint(
                i_schema_name => 'dml_utils_data',
                i_table_name => 'migration_run',
                i_constraint_name => 'migration_run_primary_key_shape_check',
                i_check_expression => '${primary_key_shape_check_expression}'
                );
    END
$$;
