package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.Consumer;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.assert_read_committed()} and the runner entry
 * points that call it: READ COMMITTED passes, REPEATABLE READ and SERIALIZABLE
 * raise {@code 0A000} before any run work happens.
 */
class AssertReadCommittedTest extends PostgresTestBase {

    /**
     * The default READ COMMITTED transaction passes.
     */
    @Test
    void acceptsReadCommitted() {
        assertDoesNotThrow(() -> inIsolation("read committed", tx ->
                Routines.assertReadCommitted(tx.configuration())));
    }

    /**
     * A REPEATABLE READ transaction is rejected with {@code 0A000}, because its
     * fixed snapshot would never observe the workers' autonomous commits.
     */
    @Test
    void rejectsRepeatableRead() {
        assertSqlState("0A000", () -> inIsolation("repeatable read", tx ->
                Routines.assertReadCommitted(tx.configuration())));
    }

    /**
     * A SERIALIZABLE transaction is rejected with {@code 0A000} for the same
     * reason.
     */
    @Test
    void rejectsSerializable() {
        assertSqlState("0A000", () -> inIsolation("serializable", tx ->
                Routines.assertReadCommitted(tx.configuration())));
    }

    /**
     * The committing entry point fails before validating the template or creating
     * a run when the session's default isolation is not READ COMMITTED. The test
     * sets the session default and CALLs on an autocommit connection: an explicit
     * transaction block would fail earlier with 2D000, before the isolation check.
     */
    @Test
    void runMigrationChunksRejectsANonReadCommittedSession() throws Exception {
        String label = uniqueLabel("read-committed-run");
        assertEntryPointRejectedAtIsolation("repeatable read", label,
                "CALL dml_utils.run_migration_chunks("
                        + "'SELECT 1', 'public', 'no_such_table', '" + label + "')");
    }

    /**
     * The function-over-table wrapper fails at its entry point for the same
     * reason, before it resolves the user function.
     */
    @Test
    void runFunctionOverTableRejectsANonReadCommittedSession() throws Exception {
        String label = uniqueLabel("read-committed-function");
        assertEntryPointRejectedAtIsolation("serializable", label,
                "CALL dml_utils.run_function_over_table("
                        + "'public', 'no_such_table', 'public', 'no_such_function',"
                        + " i_label => '" + label + "')");
    }

    /**
     * A committing procedure cannot run in a transaction block: its first COMMIT
     * fails with {@code 2D000} before any run exists.
     */
    @Test
    void runMigrationChunksRejectsATransactionBlock() throws Exception {
        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(false);
            SQLException failure = assertThrows(SQLException.class, () -> {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("CALL dml_utils.run_migration_chunks("
                            + "'SELECT 1', 'public', 'no_such_table', 'probe-in-tx')");
                }
            });
            assertEquals("2D000", failure.getSQLState(),
                    "invalid_transaction_termination is the transaction-block failure");
            connection.rollback();
        }
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN,
                        MIGRATION_RUN.LABEL.eq("probe-in-tx")),
                "a misplaced CALL must not create a run");
    }

    /**
     * The internal supervisor procedure is directly callable and commits before
     * doing any work: a CALL inside a transaction block fails with {@code 2D000}
     * before resolving a run or acquiring the session processing lock.
     *
     * @throws Exception if opening the connection or reading the lock state fails
     */
    @Test
    void coordinateMigrationChunksRejectsATransactionBlockBeforeTakingTheLock()
            throws Exception {
        String label = uniqueLabel("coordinate-in-tx");
        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(false);
            int pid = backendPid(connection);
            SQLException failure = assertThrows(SQLException.class, () -> {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("CALL dml_utils_lib.coordinate_migration_chunks("
                            + "i_sql_text => 'SELECT 1',"
                            + " i_driving_table_schema_name => 'public',"
                            + " i_driving_table_name => 'no_such_table',"
                            + " i_label => '" + label + "',"
                            + " i_chunk_size => 1, i_threads => 1,"
                            + " i_driving_table_alias => 't',"
                            + " i_chunk_by => 'primary_key',"
                            + " i_poll_timeout_ms => 1, i_sleep_ms => 0,"
                            + " i_boundary_key_index => NULL,"
                            + " i_partition_wise => false,"
                            + " i_max_retries => 3, i_retry_backoff_ms => 1000)");
                }
            });
            assertEquals("2D000", failure.getSQLState(),
                    "invalid_transaction_termination is the transaction-block failure");
            connection.rollback();
            try (Statement statement = connection.createStatement();
                 java.sql.ResultSet rs = statement.executeQuery(
                         "SELECT count(*) FROM pg_catalog.pg_locks"
                                 + " WHERE locktype = 'advisory' AND pid = " + pid)) {
                rs.next();
                assertEquals(0L, rs.getLong(1),
                        "the rejected direct CALL acquired no session advisory lock");
            }
        }
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN,
                        MIGRATION_RUN.LABEL.eq(label)),
                "a misplaced direct CALL must not create a run");
    }

    /**
     * Run resolution fails before it looks up or creates a run.
     */
    @Test
    void resolveMigrationRunRejectsANonReadCommittedTransaction() {
        assertSqlState("0A000", () -> inIsolation("repeatable read", tx ->
                tx.execute("SELECT * FROM dml_utils_lib.resolve_migration_run("
                        + "i_sql_text => 'SELECT 1',"
                        + " i_driving_table_schema_name => 'public',"
                        + " i_driving_table_name => 'no_such_table',"
                        + " i_label => 'probe', i_chunk_size => 1, i_threads => 1,"
                        + " i_driving_table_alias => 't')")));
    }

    /**
     * The per-chunk sleep fails before its first slice, so it cannot silently
     * sleep through a pause or cancellation it cannot see.
     */
    @Test
    void sleepBetweenChunksRejectsANonReadCommittedTransaction() {
        assertSqlState("0A000", () -> inIsolation("repeatable read", tx ->
                Routines.sleepBetweenMigrationChunks(tx.configuration(), 1L, 100)));
    }

    /**
     * Partition-wise boundary calculation fails before reading the run row.
     */
    @Test
    void calculateBoundariesRejectsANonReadCommittedTransaction() {
        assertSqlState("0A000", () -> inIsolation("serializable", tx ->
                Routines.calculateMigrationRunBoundaries(tx.configuration(), 1L)));
    }

    /**
     * Runs the action in a transaction set to the given isolation level.
     *
     * @param level  the PostgreSQL isolation level name
     * @param action the statements to run in that transaction
     */
    private void inIsolation(String level, Consumer<DSLContext> action) {
        dsl.transaction(config -> {
            DSLContext tx = DSL.using(config);
            tx.execute("SET TRANSACTION ISOLATION LEVEL " + level);
            action.accept(tx);
        });
    }

    /**
     * Runs a top-level CALL on a session whose default isolation is the given
     * level, and asserts it fails with {@code 0A000} before creating a run.
     *
     * @param level the PostgreSQL isolation level name
     * @param label the run label the call would use
     * @param call  the top-level CALL statement
     * @throws SQLException if the setup or the assertion fails
     */
    private void assertEntryPointRejectedAtIsolation(String level, String label, String call)
            throws SQLException {
        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL " + level);
            }
            SQLException failure = assertThrows(SQLException.class, () -> {
                try (Statement statement = connection.createStatement()) {
                    statement.execute(call);
                }
            });
            assertEquals("0A000", failure.getSQLState(),
                    "feature_not_supported is the READ COMMITTED guard's SQLSTATE");
        }
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "the rejected call must not create a run");
    }
}
