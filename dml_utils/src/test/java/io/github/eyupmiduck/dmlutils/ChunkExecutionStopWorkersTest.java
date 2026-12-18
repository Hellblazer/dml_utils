package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.stop_migration_workers} against live workers
 * stuck in a long chunk: cancelling stops and detaches a worker sleeping in its
 * template well within the requested wait, leaving the boundary pending; a
 * worker that does not stop within the wait is reported with a warning instead
 * of hanging the caller.
 */
class ChunkExecutionStopWorkersTest extends PostgresTestBase {

    private static final String LONG_TEMPLATE =
            "SELECT pg_sleep(30) FROM <driving_table> WHERE <chunking_clause>";
    private static final int WORKER_NO = 1;

    /**
     * Resets the fixture and migration metadata before each test.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
    }

    /**
     * A worker sleeping in a 30-second chunk template is cancelled and detached
     * by {@code stop_migration_workers} within its wait budget: the call returns
     * promptly without a "did not stop" warning, the worker backend disappears,
     * and the boundary stays pending.
     *
     * @throws Exception if launching or stopping the worker fails
     */
    @Test
    void cancelsAWorkerStuckInALongChunkWithinTheWait() throws Exception {
        seedBigint(1);
        long runId = createLongRun();
        OffsetDateTime attempt = dbClock();
        try (Connection coordinator = openTestConnection();
             Connection launcher = openTestConnection()) {
            int coordinatorPid = acquireProcessingLock(coordinator, runId);
            Throwable failure = null;
            try {
                launcher.setAutoCommit(true);
                DSLContext launcherDsl = DSL.using(launcher, SQLDialect.POSTGRES);
                launcherDsl.execute("SET statement_timeout = '0'");
                WorkerHandle handle = launchWorker(launcherDsl, runId, coordinatorPid,
                        attempt, WORKER_NO);
                awaitWorkerSleeping(runId, handle.pid(), WORKER_NO);

                OffsetDateTime before = dbClock();
                List<String> warnings = stopWorkers(launcher, handle, true, 2000);
                OffsetDateTime after = dbClock();

                awaitWorkerGone(handle.pid(), 5_000);
                assertTrue(Duration.between(before, after).toMillis() < 2_000 + 3_000,
                        "stop_migration_workers returned within its 2000 ms wait budget, not"
                                + " after the 30s chunk: " + Duration.between(before, after));
                assertFalse(warnings.stream().anyMatch(message ->
                                message.contains("did not stop in time")),
                        "no worker timed out: " + warnings);
                assertEquals(0, dsl.fetchCount(MIGRATION_ERROR,
                                MIGRATION_ERROR.RUN_ID.eq(runId)),
                        "cancelling the worker records no error row");
                assertNull(boundary(runId).getCompletedAt(),
                        "the cancelled chunk's boundary stays pending");
                assertNull(migrationRun(runId).getCompletedAt(),
                        "the run stays incomplete");
            } catch (Exception | Error error) {
                failure = error;
                throw error;
            } finally {
                try {
                    releaseProcessingLock(coordinator, runId);
                } catch (Exception | Error cleanup) {
                    if (failure != null) {
                        failure.addSuppressed(cleanup);
                    } else {
                        throw cleanup;
                    }
                }
            }
        }
    }

    /**
     * A live worker that is not cancelled and does not finish within the wait is
     * reported with a "did not stop in time" warning, and remains alive until
     * cleaned up; the detached handle does not hang the caller.
     *
     * @throws Exception if launching, stopping or cleaning up the worker fails
     */
    @Test
    void reportsAWorkerThatDoesNotStopWithinTheWait() throws Exception {
        seedBigint(1);
        long runId = createLongRun();
        OffsetDateTime attempt = dbClock();
        try (Connection coordinator = openTestConnection();
             Connection launcher = openTestConnection()) {
            int coordinatorPid = acquireProcessingLock(coordinator, runId);
            WorkerHandle handle = null;
            Throwable failure = null;
            try {
                launcher.setAutoCommit(true);
                DSLContext launcherDsl = DSL.using(launcher, SQLDialect.POSTGRES);
                launcherDsl.execute("SET statement_timeout = '0'");
                handle = launchWorker(launcherDsl, runId, coordinatorPid, attempt, WORKER_NO);
                awaitWorkerSleeping(runId, handle.pid(), WORKER_NO);

                List<String> warnings = stopWorkers(launcher, handle, false, 100);

                assertTrue(warnings.stream().anyMatch(message ->
                                message.contains("did not stop in time")),
                        "the non-stopping worker is reported as a warning: " + warnings);
                assertEquals(1, activeWorkerCount(handle.pid()),
                        "the uncancelled worker is still running after the bounded wait");
                assertNull(boundary(runId).getCompletedAt(),
                        "the still-running chunk boundary remains pending");
                assertNull(migrationRun(runId).getCompletedAt(),
                        "the run remains incomplete");
            } catch (Exception | Error error) {
                failure = error;
                throw error;
            } finally {
                try {
                    if (handle != null) {
                        cleanUpWorker(handle.pid());
                    }
                } catch (Exception | Error cleanup) {
                    if (failure != null) {
                        failure.addSuppressed(cleanup);
                    } else {
                        throw cleanup;
                    }
                } finally {
                    try {
                        releaseProcessingLock(coordinator, runId);
                    } catch (Exception | Error cleanup) {
                        if (failure != null) {
                            failure.addSuppressed(cleanup);
                        } else {
                            throw cleanup;
                        }
                    }
                }
            }
        }
    }

    /**
     * Creates a single-chunk run whose template sleeps for 30 seconds.
     *
     * @return the run id
     */
    private long createLongRun() {
        return Routines.populateMigrationBoundaries(dsl.configuration(),
                schema(TEST_BIGINT), name(TEST_BIGINT), uniqueLabel("stop-workers"),
                LONG_TEMPLATE, 1, 1,
                io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy.primary_key,
                "t", 0, null, false, 3, 1000, true);
    }

    /**
     * Acquires the run's session processing lock on the coordinator connection
     * and returns its backend pid.
     *
     * @param coordinator the coordinator connection
     * @param runId       the run id
     * @return the coordinator backend pid
     * @throws SQLException if the lock call fails
     */
    private int acquireProcessingLock(Connection coordinator, long runId) throws SQLException {
        coordinator.setAutoCommit(true);
        DSLContext context = DSL.using(coordinator, SQLDialect.POSTGRES);
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .acquireMigrationRunProcessingLock(context.configuration(), runId);
        return backendPid(coordinator);
    }

    /**
     * Releases the run's session processing lock.
     *
     * @param coordinator the coordinator connection
     * @param runId       the run id
     * @throws SQLException if the unlock call fails
     */
    private void releaseProcessingLock(Connection coordinator, long runId) throws SQLException {
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .releaseMigrationRunProcessingLock(
                        DSL.using(coordinator, SQLDialect.POSTGRES).configuration(), runId);
    }

    /**
     * Launches one worker for the run and returns its pg_background handle.
     *
     * @param launcher       the launcher session
     * @param runId          the run id
     * @param coordinatorPid the coordinator backend pid
     * @param attempt        the attempt start timestamp
     * @param workerNo       the worker number
     * @return the handle
     */
    private WorkerHandle launchWorker(DSLContext launcher, long runId, int coordinatorPid,
                                      OffsetDateTime attempt, int workerNo) {
        String call = "CALL dml_utils_lib.run_migration_worker("
                + "i_run_id => " + runId
                + ", i_coordinator_pid => " + coordinatorPid
                + ", i_attempt_started_at => '"
                + attempt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                + "'::timestamptz"
                + ", i_worker_no => " + workerNo + ")";
        Record row = launcher.fetchOne(
                "SELECT (h).pid AS pid, (h).cookie AS cookie"
                        + " FROM public.pg_background_launch(?::text) AS h",
                call);
        return new WorkerHandle(row.get("pid", Integer.class),
                row.get("cookie", Long.class));
    }

    /**
     * Waits until the given worker backend is sleeping inside its long chunk.
     *
     * @param runId     the run id
     * @param workerPid the expected worker pid
     * @param workerNo  the worker number encoded in its application name
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitWorkerSleeping(long runId, int workerPid, int workerNo)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            Boolean sleeping = dsl.fetchOne(
                            "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_stat_activity"
                                    + " WHERE pid = ?"
                                    + " AND backend_type = 'pg_background'"
                                    + " AND application_name = ?"
                                    + " AND wait_event = 'PgSleep')",
                            workerPid, "dml_utils run " + runId + " worker " + workerNo)
                    .get(0, Boolean.class);
            if (Boolean.TRUE.equals(sleeping)) {
                return;
            }
            Thread.sleep(25);
        }
        fail("worker " + workerPid + " of run " + runId + " never entered pg_sleep");
    }

    /**
     * Calls {@code stop_migration_workers} over JDBC and collects the server
     * WARNING messages from the statement and connection warning chains.
     *
     * @param connection the launcher connection
     * @param handle     the worker handle
     * @param cancel     whether to cancel before waiting
     * @param waitMs     the wait timeout
     * @return the warning messages
     * @throws SQLException if the call fails
     */
    private List<String> stopWorkers(Connection connection, WorkerHandle handle,
                                     boolean cancel, int waitMs) throws SQLException {
        List<String> warnings = new ArrayList<>();
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT dml_utils_lib.stop_migration_workers("
                    + "ARRAY[" + handle.pid() + "]::integer[],"
                    + " ARRAY[" + handle.cookie() + "]::bigint[], "
                    + cancel + ", " + waitMs + ")");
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
        return warnings;
    }

    /**
     * Cancels or terminates a lingering worker and waits for its backend to exit.
     *
     * @param pid the worker pid
     * @throws InterruptedException if cleanup waiting is interrupted
     */
    private void cleanUpWorker(int pid) throws InterruptedException {
        dsl.execute("SELECT pg_catalog.pg_cancel_backend(?)", pid);
        for (int attempt = 0; attempt < 200; attempt++) {
            if (activeWorkerCount(pid) == 0) {
                return;
            }
            Thread.sleep(25);
        }
        dsl.execute("SELECT pg_catalog.pg_terminate_backend(?)", pid);
        for (int attempt = 0; attempt < 200; attempt++) {
            if (activeWorkerCount(pid) == 0) {
                return;
            }
            Thread.sleep(25);
        }
        fail("worker " + pid + " did not stop during cleanup");
    }

    /**
     * Returns one boundary row of the run.
     *
     * @param runId the run id
     * @return the boundary row
     */
    private io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord
    boundary(long runId) {
        return dsl.selectFrom(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary
                        .MIGRATION_BOUNDARY)
                .where(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary
                        .MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary
                        .MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                .fetchOne();
    }

    /**
     * A pg_background worker handle.
     *
     * @param pid    the worker backend pid
     * @param cookie the handle cookie
     */
    private record WorkerHandle(int pid, long cookie) {
    }
}
