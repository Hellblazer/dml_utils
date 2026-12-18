package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedTime.TEST_PARTITIONED_TIME;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTimestamptzPk.TEST_TIMESTAMPTZ_PK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the timestamptz boundary helpers and the render path are
 * independent of the caller session's DateStyle and TimeZone. Stored timestamptz
 * boundaries are converted to text and parsed back during rendering; without pinning
 * the conversion, a non-ISO DateStyle plus an abbreviation-colliding zone shifts
 * every predicate and silently skips rows.
 */
class TimestamptzSessionSettingsTest extends PostgresTestBase {

    private static final String SCHEMA = "dml_utils_fixtures";
    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";
    private static final String WRAPPER = "public.dml_test_render_run_chunk";
    private static final String HOSTILE_WRAPPER = "public.dml_test_render_hostile";
    private static final int HOSTILE_E2E_ROWS = 48;

    /**
     * Empties the timestamptz fixtures and migration metadata before each test.
     */
    @BeforeEach
    void resetFixtures() throws Exception {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_TIMESTAMPTZ_PK).execute();
        dsl.truncate(TEST_PARTITIONED_TIME).execute();
        executeAsOwner("DROP FUNCTION IF EXISTS " + HOSTILE_WRAPPER + "(bigint, bigint)");
        executeAsOwner("DROP FUNCTION IF EXISTS " + WRAPPER + "(bigint, bigint)");
    }

    /**
     * The routines that convert a timestamptz boundary to text or parse it back
     * pin both DateStyle and TimeZone in pg_proc.proconfig.
     */
    @Test
    void boundaryHelpersPinDateStyleAndTimeZone() {
        for (String function : List.of("migration_key_pair_values", "migration_key_values",
                "build_chunk_boundary_literals")) {
            var row = dsl.fetchOne("""
                            SELECT coalesce(pg_catalog.array_to_string(p.proconfig, ','), '')
                            FROM pg_catalog.pg_proc AS p
                            WHERE p.pronamespace = 'dml_utils_lib'::pg_catalog.regnamespace
                              AND p.proname = ?
                            """, function);
            assertNotNull(row, () -> function + " must exist in dml_utils_lib");
            String config = row.get(0, String.class)
                    .toLowerCase(java.util.Locale.ROOT);
            assertTrue(config.contains("datestyle=iso"), () -> function + " must pin DateStyle: " + config);
            assertTrue(config.contains("timezone=utc"), () -> function + " must pin TimeZone: " + config);
        }
    }

    /**
     * Rendering a single-relation timestamptz chunk through a wrapper declared
     * with hostile session settings produces exactly the same SQL as the normal
     * session, including the stored UTC literal.
     */
    @Test
    void rendersASingleRelationTimestamptzChunkUnderHostileSettings() throws Exception {
        for (int i = 1; i <= 5; i++) {
            dsl.insertInto(TEST_TIMESTAMPTZ_PK, TEST_TIMESTAMPTZ_PK.CREATED_AT)
                    .values(timestamp(i))
                    .execute();
        }
        long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                schema(TEST_TIMESTAMPTZ_PK), name(TEST_TIMESTAMPTZ_PK),
                uniqueLabel("ts-single"), TEMPLATE, 2, 1,
                ChunkingStrategy.primary_key, "t", 0, null, false, 3, 1000, true);
        installRenderWrappers();

        String normal = renderChunk(runId, 0L, false);
        String hostile = renderChunk(runId, 0L, true);

        assertEquals(normal, hostile, "hostile session settings must not change the rendered literal");
        assertTrue(hostile.contains("'2026-01-01 00:00:01+00'::timestamptz"), hostile);
        assertTrue(hostile.contains("'2026-01-01 00:00:03+00'::timestamptz"), hostile);
    }

    /**
     * A partition-wise leaf's last chunk renders its end from
     * migration_key_values under the same pinned settings, so the leaf's high-water
     * snapshot is the same literal under hostile session settings.
     */
    @Test
    void rendersAPartitionWiseLeafEndUnderHostileSettings() throws Exception {
        for (int i = 1; i <= 4; i++) {
            dsl.insertInto(TEST_PARTITIONED_TIME, TEST_PARTITIONED_TIME.CREATED_AT)
                    .values(timestamp(i))
                    .execute();
        }
        String index = "dml_test_part_time_ordered_key_idx";
        try {
            executeAsOwner("DROP INDEX IF EXISTS " + SCHEMA + "." + index);
            executeAsOwner("CREATE UNIQUE INDEX " + index + " ON " + SCHEMA
                    + ".test_partitioned_time (created_at)");
            long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                    SCHEMA, "test_partitioned_time", uniqueLabel("ts-part"),
                    TEMPLATE, 2, 1, ChunkingStrategy.ordered_key, "t", 0,
                    index, true, 3, 1000, true);
            Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId);
            installRenderWrappers();

            String normal = renderChunk(runId, 1L, false);
            String hostile = renderChunk(runId, 1L, true);

            assertEquals(normal, hostile,
                    "the leaf end must render identically under hostile session settings");
            assertTrue(hostile.contains("'2026-01-01 00:00:04+00'::timestamptz"), hostile);
        } finally {
            executeAsOwner("DROP INDEX IF EXISTS " + SCHEMA + "." + index);
        }
    }

    /**
     * A complete CALL made in a session with SQL DateStyle and a non-UTC zone
     * processes every timestamptz row; the coordinator and workers inherit the
     * hostile GUCs, so unpinned boundary text would shift the ranges.
     */
    @Test
    void endToEndTimestamptzRunProcessesEveryRowUnderHostileSessionSettings() throws Exception {
        dsl.execute("INSERT INTO " + SCHEMA + ".test_timestamptz_pk (created_at)"
                + " SELECT '2026-01-01 00:00:00+00'::timestamptz + g * interval '1 hour'"
                + " FROM generate_series(0, " + (HOSTILE_E2E_ROWS - 1) + ") AS g");
        String label = uniqueLabel("ts-hostile-e2e");

        // Run the CALL in a background worker launched from a function whose
        // function-level SET gives that session SQL DateStyle and an
        // abbreviation-colliding zone. Unlike a client SET, function-level SET is
        // restored on exit and sends no ParameterStatus change to pgJDBC.
        try {
            executeAsOwner("DROP FUNCTION IF EXISTS public.dml_test_hostile_run(text)");
            executeAsOwner("CREATE OR REPLACE FUNCTION public.dml_test_hostile_run(p_label text)"
                    + " RETURNS void LANGUAGE plpgsql"
                    + " SET datestyle = 'SQL, MDY'"
                    + " SET timezone = 'Asia/Shanghai'"
                    + " AS $wrap$ DECLARE l_outcome record; BEGIN"
                    + " SELECT outcome.completed, outcome.has_error, outcome.sqlstate,"
                    + " outcome.error_message INTO l_outcome"
                    + " FROM public.pg_background_run(pg_catalog.format("
                    + " 'CALL dml_utils.run_migration_chunks("
                    + " i_sql_text => %L, i_driving_table_schema_name => %L,"
                    + " i_driving_table_name => ''test_timestamptz_pk'', i_label => %L,"
                    + " i_chunk_size => 10, i_threads => 1)',"
                    + " " + DSL.inline(TEMPLATE) + ", " + DSL.inline(SCHEMA) + ", p_label)) AS outcome;"
                    + " IF NOT COALESCE(l_outcome.completed, false) OR COALESCE(l_outcome.has_error, false) THEN"
                    + " RAISE EXCEPTION 'hostile run failed: % (%)', l_outcome.error_message, l_outcome.sqlstate;"
                    + " END IF; END $wrap$");
            executeAsOwner("GRANT EXECUTE ON FUNCTION public.dml_test_hostile_run(text) TO "
                    + TEST_USER + ", dml_utils_caller");
            dsl.select(DSL.function(DSL.name("public", "dml_test_hostile_run"),
                            Object.class, DSL.val(label)))
                    .fetch();
        } finally {
            executeAsOwner("DROP FUNCTION IF EXISTS public.dml_test_hostile_run(text)");
        }

        assertEquals(HOSTILE_E2E_ROWS, dsl.fetchCount(TEST_TIMESTAMPTZ_PK,
                TEST_TIMESTAMPTZ_PK.PAYLOAD.eq("done")), "every row must be processed");
        assertTrue(runCompleted(label), "the run must complete");
    }

    /**
     * Installs the normal and hostile wrapper functions in the test database.
     */
    private void installRenderWrappers() throws Exception {
        String body = """
                SELECT l_run.driving_table_schema_name::text,
                       l_run.driving_table_name::text,
                       l_run.driving_table_alias::text,
                       l_run.sql_text,
                       l_run.partition_wise
                INTO l_run_row
                FROM dml_utils_data.migration_run AS l_run
                WHERE l_run.run_id = p_run_id;
                SELECT key.o_key_columns, key.o_key_kinds
                INTO l_key
                FROM dml_utils_lib.migration_run_boundary_key(p_run_id) AS key;
                SELECT inputs.o_chunk_schema_name,
                       inputs.o_chunk_table_name,
                       inputs.o_start_values,
                       inputs.o_end_values,
                       inputs.o_is_final
                INTO l_inputs
                FROM dml_utils_lib.migration_chunk_render_inputs(
                        i_run_id => p_run_id,
                        i_boundary_no => p_boundary_no,
                        i_partition_wise => l_run_row.partition_wise,
                        i_key_kinds => l_key.o_key_kinds,
                        i_default_schema_name => l_run_row.driving_table_schema_name::dml_utils_data.non_null_text,
                        i_default_table_name => l_run_row.driving_table_name::dml_utils_data.non_null_text) AS inputs;
                SELECT prepared.o_template,
                       prepared.o_column_names,
                       prepared.o_key_collations
                INTO l_prepared
                FROM dml_utils_lib.prepare_chunk_sql_render(
                        l_run_row.sql_text,
                        l_run_row.driving_table_schema_name::dml_utils_data.non_null_text,
                        l_run_row.driving_table_name::dml_utils_data.non_null_text,
                        l_run_row.driving_table_alias::dml_utils_data.non_null_text,
                        l_key.o_key_columns,
                        l_key.o_key_kinds) AS prepared;
                RETURN dml_utils_lib.render_prepared_chunk_sql(
                        l_prepared.o_template,
                        l_inputs.o_chunk_schema_name,
                        l_inputs.o_chunk_table_name,
                        l_run_row.driving_table_alias::dml_utils_data.non_null_text,
                        l_prepared.o_column_names,
                        l_key.o_key_kinds,
                        l_prepared.o_key_collations,
                        l_inputs.o_start_values,
                        l_inputs.o_end_values,
                        l_inputs.o_is_final);
                """;
        executeAsOwner("CREATE OR REPLACE FUNCTION " + WRAPPER
                + "(p_run_id bigint, p_boundary_no bigint) RETURNS text"
                + " LANGUAGE plpgsql AS $wrap$"
                + " DECLARE l_run_row record; l_key record; l_inputs record; l_prepared record;"
                + " BEGIN " + body + " END $wrap$");
        executeAsOwner("CREATE OR REPLACE FUNCTION " + HOSTILE_WRAPPER
                + "(p_run_id bigint, p_boundary_no bigint) RETURNS text"
                + " LANGUAGE plpgsql"
                + " SET datestyle = 'SQL, MDY'"
                + " SET timezone = 'Asia/Shanghai'"
                + " AS $wrap$ BEGIN"
                + " IF current_setting('DateStyle') <> 'SQL, MDY'"
                + " OR current_setting('TimeZone') <> 'Asia/Shanghai' THEN"
                + " RAISE EXCEPTION 'hostile wrapper GUCs not effective: % / %',"
                + " current_setting('DateStyle'), current_setting('TimeZone'); END IF;"
                + " RETURN " + WRAPPER + "(p_run_id, p_boundary_no); END $wrap$");
        executeAsOwner("GRANT EXECUTE ON FUNCTION " + WRAPPER
                + "(bigint, bigint) TO " + TEST_USER + ", dml_utils_caller");
        executeAsOwner("GRANT EXECUTE ON FUNCTION " + HOSTILE_WRAPPER
                + "(bigint, bigint) TO " + TEST_USER + ", dml_utils_caller");
    }

    /**
     * Renders one chunk through the normal or hostile wrapper.
     *
     * @param runId      the run id
     * @param boundaryNo the chunk start boundary number
     * @param hostile    whether to use the hostile-GUC wrapper
     * @return the rendered SQL
     */
    private String renderChunk(long runId, long boundaryNo, boolean hostile) {
        String function = hostile ? HOSTILE_WRAPPER : WRAPPER;
        String rendered = dsl.select(DSL.function(DSL.name(function.split("\\.")), String.class,
                        DSL.val(runId), DSL.val(boundaryNo)))
                .fetchOne(0, String.class);
        assertNotNull(rendered, () -> function + " must render a SQL string");
        return rendered;
    }
}
