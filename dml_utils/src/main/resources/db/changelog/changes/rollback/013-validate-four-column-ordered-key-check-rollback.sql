-- Undoes the validation: recreates the four-column check, NOT VALID, matching the state before this changeset.
DO
$$
    BEGIN
        PERFORM ddl_utils.drop_constraint(
                i_schema_name => 'dml_utils_data',
                i_table_name => 'migration_run',
                i_constraint_name => 'migration_run_ordered_key_shape_check'
                );
        PERFORM ddl_utils.add_check_constraint(
                i_schema_name => 'dml_utils_data',
                i_table_name => 'migration_run',
                i_constraint_name => 'migration_run_ordered_key_shape_check',
                i_check_expression => '${ordered_key_shape_check_expression_four_columns}'
                );
    END
$$;
