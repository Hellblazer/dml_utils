package io.github.eyupmiduck.dmlutils;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.SQLException;

import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A lost worker handle must fail the coordinator without replaying committed chunks. */
class StaleWorkerTest extends PostgresTestBase {

    private static final String CALL = """
            CALL dml_utils.run_migration_chunks(
                'UPDATE <driving_table> SET payload = coalesce(payload, '''') || ''x'' WHERE <chunking_clause>',
                'dml_utils_fixtures', 'test_bigint', 'stale-worker-%s', 1, 2)
            """;

    /** Inject one bad handle after a real commit. The blocked sibling must stop before resume. */
    @ParameterizedTest
    @CsvSource({"cookie, 55000", "missing, 42704"})
    void staleHandleFailsAndResumeProcessesOnlyPendingRows(String fault, String state) throws Exception {
        dsl.truncate(TEST_BIGINT).execute();
        seedBigint(1, 2, 3, 4);
        try (var admin = openAdminConnection(currentDatabase()); var setup = admin.createStatement()) {
            setup.execute("""
                    ALTER FUNCTION public.pg_background_launch(text,integer,text) RENAME TO launch_real;
                    CREATE FUNCTION public.pg_background_launch(sql text, queue_size integer, label text)
                    RETURNS public.pg_background_handle LANGUAGE plpgsql AS $$
                    DECLARE
                        h public.pg_background_handle;
                        fault text := current_setting('test.worker_fault', true);
                    BEGIN
                        h := public.launch_real(sql, queue_size, label);
                        IF label LIKE 'run % chunk %' AND fault IN ('cookie', 'missing') THEN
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
                    """);
            try (var blocker = openTestConnection(); var lock = blocker.createStatement();
                 var session = openTestConnection(); var stmt = session.createStatement()) {
                // Keep the second chunk blocked until the coordinator cancels it.
                blocker.setAutoCommit(false);
                lock.execute("SELECT id FROM dml_utils_fixtures.test_bigint WHERE id = 2 FOR UPDATE");
                stmt.execute("SET statement_timeout = '10s'");
                try (var inject = session.prepareStatement("SELECT set_config('test.worker_fault', ?, false)")) {
                    inject.setString(1, fault);
                    inject.execute();
                }
                SQLException failure = assertThrows(SQLException.class, () -> stmt.execute(CALL.formatted(fault)));
                assertEquals(state, failure.getSQLState(), failure::getMessage);
            } finally {
                setup.execute("""
                        DROP FUNCTION public.pg_background_launch(text,integer,text);
                        ALTER FUNCTION public.launch_real(text,integer,text) RENAME TO pg_background_launch
                        """);
            }
        }
        assertEquals(1, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")));
        try (var session = openTestConnection(); var stmt = session.createStatement()) {
            stmt.execute("SET statement_timeout = '10s'");
            stmt.execute(CALL.formatted(fault));
        }
        assertEquals(4, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")));
    }
}
