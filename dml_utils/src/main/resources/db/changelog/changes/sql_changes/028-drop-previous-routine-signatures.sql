-- This changeset upgrades a database that still holds the previous release's
-- old routine definitions: input signatures that gained the trailing
-- i_synchronous_commit argument, and the old terminal_leaf_for_run result row
-- from before the bytea attribute was added. PostgreSQL CREATE OR REPLACE only
-- replaces an identical signature (and cannot change a result row), so these
-- drops run immediately before the functions include recreates them.
-- Bound each lock wait so a concurrent caller cannot hang the migration.
SET LOCAL lock_timeout = '5s';

-- On a fresh database every DROP is a no-op.
DROP FUNCTION IF EXISTS dml_utils_lib.resolve_migration_run(
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.positive_integer,
    dml_utils_data.positive_integer,
    dml_utils_data.non_null_text,
    dml_utils_data.chunking_strategy,
    dml_utils_data.non_negative_integer,
    name,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_negative_integer,
    dml_utils_data.non_negative_integer
);

DROP FUNCTION IF EXISTS dml_utils_lib.populate_migration_boundaries(
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.positive_integer,
    dml_utils_data.positive_integer,
    dml_utils_data.chunking_strategy,
    dml_utils_data.non_null_text,
    dml_utils_data.non_negative_integer,
    name,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_negative_integer,
    dml_utils_data.non_negative_integer
);

DROP FUNCTION IF EXISTS dml_utils_lib.create_migration_run(
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.positive_integer,
    dml_utils_data.positive_integer,
    dml_utils_data.chunking_strategy,
    dml_utils_data.non_null_text,
    dml_utils_data.non_negative_integer,
    name,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_negative_integer,
    dml_utils_data.non_negative_integer
);

DROP FUNCTION IF EXISTS dml_utils_lib.resume_migration_run(
    dml_utils_data.migration_run,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.positive_integer,
    dml_utils_data.positive_integer,
    dml_utils_data.non_null_text,
    dml_utils_data.chunking_strategy,
    dml_utils_data.non_negative_integer,
    name,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_negative_integer,
    dml_utils_data.non_negative_integer
);

DROP PROCEDURE IF EXISTS dml_utils_lib.coordinate_migration_chunks(
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.positive_integer,
    dml_utils_data.positive_integer,
    dml_utils_data.non_null_text,
    dml_utils_data.chunking_strategy,
    dml_utils_data.positive_integer,
    dml_utils_data.non_negative_integer,
    name,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_negative_integer,
    dml_utils_data.non_negative_integer
);

DROP PROCEDURE IF EXISTS dml_utils.run_migration_chunks(
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.positive_integer,
    dml_utils_data.positive_integer,
    dml_utils_data.non_null_text,
    dml_utils_data.chunking_strategy,
    dml_utils_data.positive_integer,
    dml_utils_data.non_negative_integer,
    name,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_negative_integer,
    dml_utils_data.non_negative_integer
);

DROP PROCEDURE IF EXISTS dml_utils.run_function_over_table(
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.non_null_text,
    dml_utils_data.positive_integer,
    dml_utils_data.positive_integer,
    text,
    text,
    dml_utils_data.chunking_strategy,
    dml_utils_data.positive_integer,
    dml_utils_data.non_negative_integer,
    name,
    dml_utils_data.non_null_boolean,
    dml_utils_data.non_negative_integer,
    dml_utils_data.non_negative_integer
);

-- terminal_leaf_for_run gained an OUT column for bytea_values; it is recreated
-- by functions.xml immediately after this changeset.
DROP FUNCTION IF EXISTS dml_utils_lib.terminal_leaf_for_run(
    dml_utils_data.non_null_bigint
);
