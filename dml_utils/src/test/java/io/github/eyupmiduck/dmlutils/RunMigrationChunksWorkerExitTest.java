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

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * How the coordinator treats a chunk worker that ends without completing its
 * boundary, and what a cancel of the coordinator leaves behind: no handle in its
 * session, and chunk workers that go on to commit.
 */
class RunMigrationChunksWorkerExitTest extends PostgresTestBase {

    private static final String SLOW_TEMPLATE =
            "SELECT pg_sleep(30) FROM <driving_table> WHERE <chunking_clause>";

    /**
     * A chunk that sleeps a few seconds and then writes its rows.
     */
    private static final String SLOW_WRITE_TEMPLATE =
            "UPDATE <driving_table> SET payload = (SELECT 'x'::text FROM pg_sleep(4))"
                    + " WHERE <chunking_clause>";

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
     * A cancel of the coordinator's statement (57014) releases its handle and
     * leaves the chunk worker running: the chunk commits.
     */
    @Test
    void cancellingTheCoordinatorReleasesItsHandlesAndLeavesTheChunkToCommit() throws Exception {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("cancel-coordinator");

        try (Connection owner = openOwnerConnection();
             Connection holder = openOwnerConnection()) {
            CompletableFuture<Exception> call = start(owner, SLOW_WRITE_TEMPLATE, label, 5, 1);
            awaitWorkers(1);
            holdCoordinatorAtItsStateRead(owner, holder);

            cancel(owner, call);

            Exception failure = call.get(30, TimeUnit.SECONDS);
            assertNotNull(failure, "the cancelled call raises");
            assertEquals("57014", sqlState(failure), failure.getMessage());
            assertEquals(0, handles(owner), "handles left in the coordinator's session");
            holder.rollback();
            awaitWorkers(0);
        }
        assertEquals(1, completedBoundaries(), "the abandoned worker committed its chunk");
        assertEquals(3, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")));
    }

    /**
     * A launch that fails makes the coordinator wait for the workers already in
     * flight. A cancel that arrives during that wait releases every handle too.
     */
    @Test
    void cancellingTheCoordinatorWhileItDrainsReleasesEveryHandle() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        String label = uniqueLabel("cancel-drain");

        try (Connection owner = openOwnerConnection()) {
            try (Statement statement = owner.createStatement()) {
                // the third launch of a run with three threads then fails
                statement.execute("SET pg_background.max_workers = 2");
            }
            CompletableFuture<Exception> call = start(owner, SLOW_WRITE_TEMPLATE, label, 1, 3);
            awaitWorkers(2);
            Thread.sleep(500);
            assertFalse(call.isDone(), "the coordinator is waiting for its two workers");

            cancel(owner, call);

            Exception failure = call.get(30, TimeUnit.SECONDS);
            assertNotNull(failure, "the cancelled call raises");
            assertEquals("57014", sqlState(failure), failure.getMessage());
            assertEquals(0, handles(owner), "handles left in the coordinator's session");
            awaitWorkers(0);
        }
        assertEquals(2, completedBoundaries(), "both abandoned workers committed");
    }

    /**
     * A cancel that arrives while a chunk error is being recorded is raised: the
     * call does not go on waiting for the sibling chunks still in flight.
     */
    @Test
    void cancellingWhileAChunkErrorIsRecordedRaisesTheCancel() throws Exception {
        seedBigint(1, 2);
        String label = uniqueLabel("cancel-record");
        String failingFirst = "UPDATE <driving_table> SET payload = CASE WHEN t.id = 1"
                + " THEN (1 / (t.id - 1))::text ELSE (SELECT 'x'::text FROM pg_sleep(8)) END"
                + " WHERE <chunking_clause>";

        try (Connection owner = openOwnerConnection();
             Connection holder = openOwnerConnection()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("LOCK TABLE dml_utils_data.migration_error IN EXCLUSIVE MODE");
            }
            CompletableFuture<Exception> call = start(owner, failingFirst, label, 1, 2);
            awaitRecordingWorker();
            // past the launch, in the wait that leaves the handle in the session when it is cancelled
            awaitCount("SELECT count(*) FROM pg_catalog.pg_stat_activity WHERE pid = " + backend(owner)
                    + " AND wait_event = 'BgworkerShutdown'", 1, "coordinator waiting on the recording worker");

            cancel(owner, call);

            Exception failure = call.get(5, TimeUnit.SECONDS);
            assertNotNull(failure, "the cancelled call raises");
            assertEquals("57014", sqlState(failure), failure.getMessage());
            assertEquals(0, handles(owner), "handles left in the coordinator's session");
            holder.rollback();
            awaitWorkers(0);
        }
        assertEquals(1, completedBoundaries(), "the sibling chunk committed");
        assertEquals(1, dsl.fetchCount(MIGRATION_ERROR), "the recording worker was left to finish");
    }

    private CompletableFuture<Exception> start(Connection owner, String template, String label,
                                               int chunkSize, int threads) {
        DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
        return CompletableFuture.supplyAsync(() -> {
            try {
                Routines.runMigrationChunks(ownerDsl.configuration(), template,
                        schema(TEST_BIGINT), name(TEST_BIGINT), label, chunkSize, threads, "t",
                        ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);
                return null;
            } catch (Exception error) {
                return error;
            }
        });
    }

    /**
     * Cancels the statement running on the connection's backend.
     */
    private void cancel(Connection owner, CompletableFuture<Exception> call) throws Exception {
        assertFalse(call.isDone(), "the call is still running");
        executeAsOwner("SELECT pg_cancel_backend(" + backend(owner) + ")");
    }

    private static int backend(Connection owner) throws SQLException {
        return owner.unwrap(org.postgresql.PGConnection.class).getBackendPID();
    }

    /**
     * Holds the coordinator, its worker already launched, on the read of the
     * run's state it repeats while it waits. A cancel then lands in the block
     * that handles it: not inside {@code pg_background_launch}, which would
     * take the worker with it, and not in the {@code COMMIT} between passes,
     * which no handler covers.
     */
    private void holdCoordinatorAtItsStateRead(Connection owner, Connection holder) throws Exception {
        holder.setAutoCommit(false);
        try (Statement statement = holder.createStatement()) {
            statement.execute("LOCK TABLE dml_utils_data.migration_run IN ACCESS EXCLUSIVE MODE");
        }
        awaitCount("SELECT count(*) FROM pg_catalog.pg_stat_activity WHERE pid = " + backend(owner)
                + " AND wait_event_type = 'Lock'", 1, "coordinator held at its state read");
    }

    private int completedBoundaries() {
        return dsl.fetchCount(MIGRATION_BOUNDARY, MIGRATION_BOUNDARY.COMPLETED_AT.isNotNull());
    }

    /**
     * The pg_background handles the connection's session still holds.
     */
    private static int handles(Connection owner) throws SQLException {
        return queryInt(owner, "SELECT count(*) FROM public.pg_background_list");
    }

    /**
     * Waits for the number of pg_background workers in this database.
     */
    private void awaitWorkers(int expected) throws Exception {
        String count = "SELECT count(*) FROM pg_catalog.pg_stat_activity"
                + " WHERE backend_type = 'pg_background' AND datname = current_database()";
        awaitCount(count, expected, "pg_background workers running");
    }

    /**
     * Waits for the error-recording worker to be blocked.
     */
    private void awaitRecordingWorker() throws Exception {
        String count = "SELECT count(*) FROM pg_catalog.pg_stat_activity"
                + " WHERE backend_type = 'pg_background' AND datname = current_database()"
                + " AND wait_event_type = 'Lock' AND query LIKE '%record_migration_error%'";
        awaitCount(count, 1, "recording workers blocked");
    }

    private void awaitCount(String query, int expected, String what) throws Exception {
        try (Connection watcher = openOwnerConnection()) {
            int found = queryInt(watcher, query);
            for (int attempt = 0; attempt < 400 && found != expected; attempt++) {
                Thread.sleep(50);
                found = queryInt(watcher, query);
            }
            assertEquals(expected, found, what);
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
