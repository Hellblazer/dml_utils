package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * How the coordinator treats a chunk worker that ends without completing its
 * boundary, and what a cancel of the coordinator does to the workers in flight.
 */
class RunMigrationChunksWorkerExitTest extends PostgresTestBase {

    private static final String SLOW_TEMPLATE =
            "SELECT pg_sleep(30) FROM <driving_table> WHERE <chunking_clause>";

    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
    }

    /**
     * {@code pg_background_outcome} reports only an ERROR exit, so a worker that
     * exits FATAL reads as finished without error. Its result carries the real
     * error, which must fail the run and be recorded.
     */
    @Test
    void aWorkerThatExitsFatalFailsTheRunWithItsOwnSqlstate() throws Exception {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("fatal-worker");

        try (Connection owner = openOwnerConnection()) {
            assumeTrue(owner.getMetaData().getDatabaseMajorVersion() >= 17,
                    "transaction_timeout arrived in PostgreSQL 17");
            try (Statement statement = owner.createStatement()) {
                statement.execute("SET transaction_timeout = '2s'");
            }
            DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);

            Exception failure = assertThrows(Exception.class,
                    () -> Routines.runMigrationChunks(ownerDsl.configuration(), SLOW_TEMPLATE,
                            schema(TEST_BIGINT), name(TEST_BIGINT), label, 5, 1, "t",
                            ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000));

            assertEquals("25P04", sqlState(failure), failure.getMessage());
        }
        assertEquals(1, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.SQLSTATE.eq("25P04")),
                "the chunk's own error is recorded");
    }

    /**
     * A cancel of the coordinator's statement (57014) is forwarded to the
     * workers in flight: none keeps running after the call has returned.
     */
    @Test
    void cancellingTheCoordinatorStopsItsWorkers() throws Exception {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("cancel-coordinator");

        try (Connection owner = openOwnerConnection()) {
            int coordinator = queryInt(owner, "SELECT pg_backend_pid()");
            DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
            CompletableFuture<Exception> call = CompletableFuture.supplyAsync(() -> {
                try {
                    Routines.runMigrationChunks(ownerDsl.configuration(), SLOW_TEMPLATE,
                            schema(TEST_BIGINT), name(TEST_BIGINT), label, 5, 1, "t",
                            ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);
                    return null;
                } catch (Exception error) {
                    return error;
                }
            });
            awaitWorkers(1);

            executeAsOwner("SELECT pg_cancel_backend(" + coordinator + ")");

            Exception failure = call.get(30, TimeUnit.SECONDS);
            assertNotNull(failure, "the cancelled call raises");
            assertEquals("57014", sqlState(failure), failure.getMessage());
            awaitWorkers(0);
        }
    }

    /**
     * Waits for the number of pg_background workers in this database.
     */
    private void awaitWorkers(int expected) throws Exception {
        String count = "SELECT count(*) FROM pg_catalog.pg_stat_activity"
                + " WHERE backend_type = 'pg_background' AND datname = current_database()";
        try (Connection watcher = openOwnerConnection()) {
            int workers = queryInt(watcher, count);
            for (int attempt = 0; attempt < 200 && workers != expected; attempt++) {
                Thread.sleep(50);
                workers = queryInt(watcher, count);
            }
            assertEquals(expected, workers, "pg_background workers running");
        }
    }

    private static int queryInt(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }
}
