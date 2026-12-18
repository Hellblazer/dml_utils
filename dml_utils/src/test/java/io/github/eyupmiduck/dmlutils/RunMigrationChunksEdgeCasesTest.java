package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.udt.records.MigrationKeyRecord;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises coordinator edge cases that the ordinary happy/failure path tests
 * do not reach: a failure to record a chunk error, and an unexpected render
 * error while another worker is in flight.
 */
class RunMigrationChunksEdgeCasesTest extends PostgresTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";
    private static final String FAILING_TEMPLATE =
            "SELECT 1 / 0 FROM <driving_table> WHERE <chunking_clause>";
    private static final String SLOW_TEMPLATE =
            "SELECT pg_sleep(0.5) FROM <driving_table> WHERE <chunking_clause>";

    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
    }

    /**
     * If recording a chunk failure itself fails, the best-effort handler must
     * swallow the recording error and re-raise the original chunk SQLSTATE. The
     * test installs a trigger that fails every insert into migration_error so the
     * recording worker cannot record anything.
     */
    @Test
    void failureRecordingFailureDoesNotReplaceTheChunkError() throws Exception {
        seedBigint(1, 2, 3);
        List<String> warnings = new ArrayList<>();
        try {
            installFailingErrorTrigger();
            String label = uniqueLabel("error-record-failure");
            String call = "CALL dml_utils.run_migration_chunks("
                    + "i_sql_text => " + DSL.inline(FAILING_TEMPLATE) + ", "
                    + "i_driving_table_schema_name => " + DSL.inline(schema()) + ", "
                    + "i_driving_table_name => " + DSL.inline(name()) + ", "
                    + "i_label => " + DSL.inline(label) + ", i_chunk_size => 2, i_threads => 1)";
            try (Connection connection = openTestConnection();
                 Statement statement = connection.createStatement()) {
                SQLException failure = assertThrows(SQLException.class,
                        () -> statement.execute(call));
                assertEquals("22012", failure.getSQLState(),
                        "the original chunk SQLSTATE must survive the recording failure");
                for (SQLWarning warning = statement.getWarnings(); warning != null;
                     warning = warning.getNextWarning()) {
                    warnings.add(warning.getMessage());
                }
                for (SQLWarning warning = connection.getWarnings(); warning != null;
                     warning = warning.getNextWarning()) {
                    warnings.add(warning.getMessage());
                }
                connection.clearWarnings();
            }

            long failedRunId = runId(label);
            assertEquals(0, dsl.fetchCount(MIGRATION_ERROR,
                            MIGRATION_ERROR.RUN_ID.eq(failedRunId)),
                    "the failed recording attempt must not leave an error row for this run");
            assertTrue(warnings.stream().anyMatch(message ->
                            message.contains("recording the failure of run " + failedRunId)
                                    || message.contains("failure-recording")),
                    "the failed best-effort recording must be reported as a WARNING: " + warnings);
        } finally {
            dropFailingErrorTrigger();
        }
    }

    /**
     * An unexpected render failure in one worker must not leave the other worker
     * half-way: the coordinator drains the worker that is already in flight and
     * then re-raises the failing worker's 22023. The run's first chunk
     * (boundary 0 -> 1) is valid and slow; the second chunk (boundary 1 -> 2) is
     * reversed, so rendering its range raises 22023 while the first worker is
     * still running.
     */
    @Test
    void unexpectedRenderFailureDrainsTheInFlightWorker() throws Exception {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("render-drain");
        long runId = insertReversedRun(label);
        insertBoundary(runId, 0, 1L);
        insertBoundary(runId, 1, 5L);
        insertBoundary(runId, 2, 4L);

        assertSqlState("22023", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(
                dsl.configuration(), SLOW_TEMPLATE, schema(), name(), label, 4, 2, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));

        assertTrue(boundaryCompleted(runId, 0),
                "the in-flight worker should finish and commit before the original error is re-raised");
        assertFalse(runCompleted(runId), "the coordinator-side failure must leave the run incomplete");
    }

    private long insertReversedRun(String label) {
        OffsetDateTime now = OffsetDateTime.now();
        return dsl.insertInto(MIGRATION_RUN)
                .columns(MIGRATION_RUN.LABEL, MIGRATION_RUN.SQL_TEXT, MIGRATION_RUN.CHUNK_SIZE,
                        MIGRATION_RUN.CHUNK_BY, MIGRATION_RUN.THREADS, MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME,
                        MIGRATION_RUN.DRIVING_TABLE_NAME, MIGRATION_RUN.DRIVING_TABLE_ALIAS,
                        MIGRATION_RUN.STARTED_AT, MIGRATION_RUN.BOUNDARIES_CALCULATED_AT,
                        MIGRATION_RUN.TOTAL_CHUNKS)
                .values(label, SLOW_TEMPLATE, 4, ChunkingStrategy.primary_key, 2, schema(), name(), "t",
                        now, now, 2L)
                .returningResult(MIGRATION_RUN.RUN_ID)
                .fetchOne(MIGRATION_RUN.RUN_ID);
    }

    private void insertBoundary(long runId, long boundaryNo, long id) {
        dsl.insertInto(MIGRATION_BOUNDARY)
                .columns(MIGRATION_BOUNDARY.RUN_ID, MIGRATION_BOUNDARY.BOUNDARY_NO,
                        MIGRATION_BOUNDARY.BOUNDARY_ID)
                .values(runId, boundaryNo,
                        new MigrationKeyRecord(new Long[]{id}, null, null, null, null))
                .execute();
    }

    private void installFailingErrorTrigger() throws Exception {
        try (Connection owner = openOwnerConnection(); Statement statement = owner.createStatement()) {
            statement.execute("CREATE OR REPLACE FUNCTION public.fail_error_record_for_test()"
                    + " RETURNS trigger LANGUAGE plpgsql AS $$"
                    + " BEGIN RAISE EXCEPTION 'forced error-recording failure' USING ERRCODE = 'P0001';"
                    + " END; $$");
            statement.execute("DROP TRIGGER IF EXISTS fail_error_record_for_test"
                    + " ON dml_utils_data.migration_error");
            statement.execute("CREATE TRIGGER fail_error_record_for_test"
                    + " BEFORE INSERT ON dml_utils_data.migration_error"
                    + " FOR EACH ROW EXECUTE FUNCTION public.fail_error_record_for_test()");
        }
    }

    private void dropFailingErrorTrigger() throws Exception {
        try (Connection owner = openOwnerConnection(); Statement statement = owner.createStatement()) {
            statement.execute("DROP TRIGGER IF EXISTS fail_error_record_for_test"
                    + " ON dml_utils_data.migration_error");
            statement.execute("DROP FUNCTION IF EXISTS public.fail_error_record_for_test()");
        }
    }
}
