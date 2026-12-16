-- Snapshot each key column's resolved collation (schema-qualified name, NULL for
-- a non-collatable column) at run creation. A text key's boundaries and its
-- chunk predicates must use the same ordering; comparing the stored snapshot
-- with the live column prevents a collation change from silently skipping rows.
-- The columns are nullable so legacy rows (created before this snapshot) remain
-- resumable; a NULL snapshot means "not recorded" rather than a mismatch.
SELECT ddl_utils.add_columns(
               i_schema_name => 'dml_utils_data',
               i_table_name => 'migration_run',
               i_column_names => ARRAY ['primary_key_collations', 'ordered_key_collations']::text[],
               i_column_types => ARRAY ['text[]', 'text[]']::text[],
               i_default_values => ARRAY [NULL::text, NULL::text]::text[],
               i_nullable => ARRAY [TRUE, TRUE]::boolean[]
       );
