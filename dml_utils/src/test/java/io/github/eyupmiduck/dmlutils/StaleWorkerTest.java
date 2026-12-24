package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.SQLException;

import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A lost worker handle must fail the coordinator without replaying committed chunks. */
class StaleWorkerTest extends PostgresTestBase {

    private static final String UPDATE_TEMPLATE = """
            UPDATE <driving_table> SET payload = CASE WHEN payload = 'stop'
             THEN (id / 0)::text ELSE coalesce(payload, '') || 'x' END WHERE <chunking_clause>
            """;

    private static final String INSTALL_WRAPPER = """
            ALTER FUNCTION public.pg_background_launch(text,integer,text) RENAME TO launch_real;
            CREATE FUNCTION public.pg_background_launch(sql text, queue_size integer, label text)
            RETURNS public.pg_background_handle LANGUAGE plpgsql AS $$
            DECLARE
                h public.pg_background_handle;
                fault text := coalesce(current_setting('test.worker_fault', true), '');
                fault_worker text := coalesce(current_setting('test.worker_fault_worker', true), '');
                dummy_worker text := coalesce(current_setting('test.worker_dummy_worker', true), '');
            BEGIN
                IF label LIKE 'run % worker %'
                   AND dummy_worker <> ''
                   AND label LIKE '% worker ' || dummy_worker
                THEN
                    PERFORM set_config('test.worker_dummy_worker', '', false);
                    h := public.launch_real('SELECT 1', queue_size, label);
                ELSE
                    h := public.launch_real(sql, queue_size, label);
                END IF;
                IF label LIKE 'run % worker %'
                   AND fault IN ('cookie', 'missing')
                   AND (fault_worker = '' OR label LIKE '% worker ' || fault_worker)
                THEN
                    PERFORM set_config('test.worker_fault', 'off', false);
                    IF NOT public.pg_background_wait(h.pid, h.cookie, 5000) THEN
                        RAISE EXCEPTION 'fixture worker timed out';
                    END IF;
                    IF fault = 'missing' THEN
                        PERFORM public.pg_background_detach(h.pid, h.cookie);
                    ELSE
                        h.cookie := h.cookie # 1;
                    END IF;
                END IF;
                RETURN h;
            END $$;
            """;

    private static final String RESTORE_LAUNCH = """
            DROP FUNCTION public.pg_background_launch(text,integer,text);
            ALTER FUNCTION public.launch_real(text,integer,text) RENAME TO pg_background_launch
            """;

    /**
     * Runs {@code dml_utils.run_migration_chunks} against the bigint fixture
     * through its generated jOOQ routine.
     *
     * @param context       the connection context for the coordinator session
     * @param template      the chunk SQL template
     * @param label         the run label
     * @param chunkSize     the chunk size
     * @param threads       the thread count
     * @param pollTimeoutMs the supervision pass timeout in milliseconds
     */
    private static void runMigrationChunks(DSLContext context, String template, String label,
                                           int chunkSize, int threads, int pollTimeoutMs) {
        Routines.runMigrationChunks(
                context.configuration(),
                template,
                TEST_BIGINT.getSchema().getName(),
                TEST_BIGINT.getName(),
                label,
                chunkSize,
                threads,
                "t",
                ChunkingStrategy.primary_key,
                pollTimeoutMs,
                0,
                null,
                false,
                3,
                1000,
                true);
    }

    /**
     * Pins the coordinator session's statement timeout so a regression fails the
     * test instead of waiting indefinitely.
     *
     * @param session the coordinator connection
     * @throws SQLException if the session setting cannot be applied
     */
    private static void setStatementTimeout(Connection session) throws SQLException {
        try (var stmt = session.createStatement()) {
            stmt.execute("SET statement_timeout = '10s'");
        }
    }

    /**
     * Builds a chunk template that sleeps for a fixed time inside each chunk.
     *
     * @param seconds the sleep duration per chunk
     * @return the chunk SQL template
     */
    private static String slowTemplate(double seconds) {
        return "SELECT pg_catalog.pg_sleep(" + seconds
                + ") FROM <driving_table> WHERE <chunking_clause>";
    }

    /**
     * Installs the fault-injection launch wrapper in the test database.
     *
     * @param admin the admin connection
     * @throws SQLException if the wrapper cannot be installed
     */
    private static void installLaunchWrapper(Connection admin) throws SQLException {
        try (var stmt = admin.createStatement()) {
            stmt.execute(INSTALL_WRAPPER);
        }
    }

    /**
     * Restores the extension's original launch function after a test fault.
     *
     * @param admin the admin connection
     * @throws SQLException if the launch function cannot be restored
     */
    private static void restoreLaunch(Connection admin) throws SQLException {
        try (var stmt = admin.createStatement()) {
            stmt.execute(RESTORE_LAUNCH);
        }
    }

    /**
     * Injects one bad handle after a real commit. A completed worker must not be
     * replayed on resume, and a non-default poll timeout must still propagate the
     * stale-handle SQLSTATE.
     *
     * @param fault         the injected fault kind
     * @param state         the expected SQLSTATE
     * @param pollTimeoutMs the supervision pass timeout in milliseconds
     */
    @ParameterizedTest
    @CsvSource({
            "cookie, 55000, 1",
            "missing, 42704, 1",
            "cookie, 55000, 1000",
            "missing, 42704, 1000"
    })
    void staleHandleFailsAndResumeProcessesOnlyPendingRows(
            String fault, String state, int pollTimeoutMs) throws Exception {
        dsl.truncate(TEST_BIGINT).execute();
        seedBigint(1, 2, 3, 4);
        // Stop the worker at row three, after two independently committed chunks.
        dsl.update(TEST_BIGINT).set(TEST_BIGINT.PAYLOAD, "stop").where(TEST_BIGINT.ID.eq(3L)).execute();
        String label = "stale-worker-" + fault + "-" + pollTimeoutMs;
        try (var admin = openAdminConnection(currentDatabase())) {
            installLaunchWrapper(admin);
            try (var session = openTestConnection()) {
                setStatementTimeout(session);
                try (var inject = session.prepareStatement(
                        "SELECT set_config('test.worker_fault', ?, false)")) {
                    inject.setString(1, fault);
                    inject.execute();
                }
                DSLContext context = DSL.using(session, SQLDialect.POSTGRES);
                assertSqlState(state, () -> runMigrationChunks(
                        context, UPDATE_TEMPLATE, label, 1, 1, pollTimeoutMs));
            } finally {
                restoreLaunch(admin);
            }
        }
        long id = runId(label);
        assertFalse(runCompleted(id));
        assertEquals(2, completedBoundaries(id));
        assertEquals(2, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")));
        dsl.update(TEST_BIGINT).set(TEST_BIGINT.PAYLOAD, "").where(TEST_BIGINT.ID.eq(3L)).execute();
        try (var session = openTestConnection()) {
            setStatementTimeout(session);
            DSLContext context = DSL.using(session, SQLDialect.POSTGRES);
            runMigrationChunks(context, UPDATE_TEMPLATE, label, 1, 1, pollTimeoutMs);
        }
        assertTrue(runCompleted(id));
        assertEquals(4L, totalChunksCompleted(id));
        assertEquals(4, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")));
    }

    /**
     * A lost handle must fail the pass even while a valid sibling is still busy,
     * and the exception cleanup must cancel that sibling without committing its
     * in-flight chunk.
     *
     * @param fault the injected fault kind
     * @param state the expected SQLSTATE
     */
    @ParameterizedTest
    @CsvSource({"cookie, 55000", "missing, 42704"})
    void staleHandleIsNotHiddenByBusySibling(String fault, String state) throws Exception {
        dsl.truncate(TEST_BIGINT).execute();
        seedBigint(1, 2);
        String label = "stale-worker-busy-" + fault;
        try (var admin = openAdminConnection(currentDatabase())) {
            installLaunchWrapper(admin);
            try (var session = openTestConnection()) {
                setStatementTimeout(session);
                try (var inject = session.prepareStatement(
                        "SELECT set_config('test.worker_fault', ?, false),"
                                + " set_config('test.worker_fault_worker', '2', false),"
                                + " set_config('test.worker_dummy_worker', '2', false)")) {
                    inject.setString(1, fault);
                    inject.execute();
                }
                DSLContext context = DSL.using(session, SQLDialect.POSTGRES);
                assertSqlState(state, () -> runMigrationChunks(
                        context, slowTemplate(2.0), label, 1, 2, 1000));
            } finally {
                restoreLaunch(admin);
            }
        }
        long id = runId(label);
        assertFalse(runCompleted(id));
        assertEquals(0L, completedBoundaries(id));
        assertEquals(0, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.isNotNull()));
    }

    /**
     * A timeout alone must not fail a slow worker, including when
     * {@code i_poll_timeout_ms} is larger than the default.
     *
     * @param pollTimeoutMs the supervision pass timeout in milliseconds
     */
    @ParameterizedTest
    @CsvSource({"1", "200"})
    void slowWorkerSurvivesPollTimeout(int pollTimeoutMs) throws Exception {
        dsl.truncate(TEST_BIGINT).execute();
        seedBigint(1, 2);
        String label = "stale-worker-slow-" + pollTimeoutMs;
        try (var session = openTestConnection()) {
            setStatementTimeout(session);
            DSLContext context = DSL.using(session, SQLDialect.POSTGRES);
            runMigrationChunks(context, slowTemplate(0.3), label, 2, 1, pollTimeoutMs);
        }
        long id = runId(label);
        assertTrue(runCompleted(id));
        assertEquals(1L, totalChunksCompleted(id));
    }
}
