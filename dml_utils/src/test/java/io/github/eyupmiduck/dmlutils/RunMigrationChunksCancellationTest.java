package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that a cancellation reaches a run whose coordinator is already
 * processing chunks: the coordinator stops launching, cancels the in-flight
 * workers, records the cancellation and returns.
 */
class RunMigrationChunksCancellationTest extends PostgresTestBase {

    private static final String FAST_TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";

    /**
     * The chunk blocks on a transaction-level advisory lock the test holds. The
     * test waits until a worker is visibly waiting for that lock, then cancels;
     * this removes the wall-clock race with a short chunk sleep.
     */
    private static String lockBlockingTemplate(int lockKey) {
        return "SELECT pg_advisory_xact_lock(" + lockKey + ", 4242)"
                + " FROM <driving_table> WHERE <chunking_clause>";
    }

    /**
     * Clears the fixture table and the migration metadata so each test starts
     * clean.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
    }

    /**
     * A cancellation from another session stops the run, cancels the in-flight
     * chunks (so no further chunk commits) and leaves the run unfinished.
     */
    @Test
    void cancelsAnInFlightRunAndStopsItsWorkers() throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        String label = uniqueLabel("cancel-in-flight");

        int lockKey = java.util.concurrent.ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        try (Connection blocker = openTestConnection();
             Statement blockerStatement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            blockerStatement.execute("SELECT pg_advisory_xact_lock(" + lockKey + ", 4242)");
            CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
                try (Connection owner = openOwnerConnection()) {
                    DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
                    Routines.runMigrationChunks(ownerDsl.configuration(),
                            lockBlockingTemplate(lockKey),
                            schema(TEST_BIGINT), name(TEST_BIGINT), label, 5, 2, "t",
                            ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);
                } catch (SQLException error) {
                    throw new CompletionException(error);
                }
            });

            long runId = awaitRun(label);
            awaitWorkerWaitingForAdvisoryLock(runId, lockKey, run);
            Long cancelled = Routines.cancelMigrationRun(dsl.configuration(), label);
            assertEquals(runId, cancelled, "the active run is cancelled");

            // The coordinator cancels the blocked worker and returns while the
            // blocker still holds the lock; the blocker is released afterwards.
            run.get(30, TimeUnit.SECONDS);

            MigrationRunRecord record = dsl.selectFrom(MIGRATION_RUN)
                    .where(MIGRATION_RUN.RUN_ID.eq(runId))
                    .fetchOne();
            assertNotNull(record.getCancelledAt(), "the run is cancelled");
            assertNull(record.getCompletedAt(), "the cancelled run did not complete");
            List<MigrationBoundaryRecord> boundaries = boundaries(runId);
            assertEquals(3, boundaries.size(),
                    "the run has two chunk starts plus its terminal boundary");
            for (MigrationBoundaryRecord boundary : boundaries) {
                assertNull(boundary.getCompletedAt(),
                        "boundary " + boundary.getBoundaryNo() + " is cancelled, not completed");
                assertNotNull(boundary.getCancelledAt(),
                        "boundary " + boundary.getBoundaryNo() + " is marked cancelled");
            }
            blocker.rollback();
        }
    }

    /**
     * The caller role can cancel an in-flight run even though it has only
     * SELECT on the metadata tables; the owner-owned cancellation helper writes
     * the marks.
     */
    @Test
    void callerCanCancelAnInFlightRun() throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6);
        String label = uniqueLabel("cancel-caller");

        int lockKey = java.util.concurrent.ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        try (Connection blocker = openTestConnection();
             Statement blockerStatement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            blockerStatement.execute("SELECT pg_advisory_xact_lock(" + lockKey + ", 4242)");
            CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
                try (Connection connection = openTestConnection()) {
                    setRole(connection, "dml_utils_caller");
                    DSLContext caller = DSL.using(connection, SQLDialect.POSTGRES);
                    Routines.runMigrationChunks(caller.configuration(),
                            lockBlockingTemplate(lockKey),
                            schema(TEST_BIGINT), name(TEST_BIGINT), label, 2, 1, "t",
                            ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);
                } catch (Exception error) {
                    throw new CompletionException(error);
                }
            });

            long runId = awaitRun(label);
            awaitWorkerWaitingForAdvisoryLock(runId, lockKey, run);
            try (Connection connection = openTestConnection()) {
                setRole(connection, "dml_utils_caller");
                DSLContext caller = DSL.using(connection, SQLDialect.POSTGRES);
                assertEquals(runId, Routines.cancelMigrationRun(caller.configuration(), label));
            }

            run.get(30, TimeUnit.SECONDS);

            MigrationRunRecord record = dsl.selectFrom(MIGRATION_RUN)
                    .where(MIGRATION_RUN.RUN_ID.eq(runId))
                    .fetchOne();
            assertNotNull(record.getCancelledAt(), "the run is cancelled");
            assertEquals(0, dsl.fetchCount(MIGRATION_BOUNDARY,
                            MIGRATION_BOUNDARY.RUN_ID.eq(runId)
                                    .and(MIGRATION_BOUNDARY.CANCELLED_AT.isNull())),
                    "the remaining boundaries are marked cancelled");
            blocker.rollback();
        }
    }

    /**
     * A long per-chunk sleep is interrupted by cancellation instead of delaying
     * the cancellation for the full sleep.
     */
    @Test
    void cancellationInterruptsAThrottleSleep() throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6);
        String label = uniqueLabel("cancel-sleep");

        CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
            try (Connection owner = openOwnerConnection()) {
                DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
                Routines.runMigrationChunks(ownerDsl.configuration(), FAST_TEMPLATE,
                        schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 1, "t",
                        ChunkingStrategy.primary_key, 1, 30_000, null, false, 3, 1000, true);
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        });

        long runId = awaitThrottleSleep(label);
        Long cancelled = Routines.cancelMigrationRun(dsl.configuration(), label);
        assertEquals(runId, cancelled, "the active run is cancelled");

        // A cancelled run wakes from the 30s throttle at its next 100ms slice;
        // 10s is a wide margin against a broken sleep that waits the full 30s.
        run.get(10, TimeUnit.SECONDS);

        MigrationRunRecord record = dsl.selectFrom(MIGRATION_RUN)
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .fetchOne();
        assertNotNull(record.getCancelledAt(), "the sleeping run is cancelled");
        assertNull(record.getCompletedAt(), "the cancelled run did not complete");
    }

    /**
     * Waits until the run has completed at least one chunk and its worker is
     * visibly inside the throttle's {@code pg_sleep}, so the cancel genuinely
     * interrupts the sleep rather than a later launch gate.
     *
     * @param label the run label
     * @return the run id
     * @throws Exception if the wait is interrupted or the probe connection fails
     */
    private long awaitThrottleSleep(String label) throws Exception {
        // Probe as the owner: the coordinator runs on an owner connection, and
        // another role cannot read its worker state from pg_stat_activity.
        try (Connection probeConnection = openOwnerConnection()) {
            DSLContext probe = DSL.using(probeConnection, SQLDialect.POSTGRES);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                Long runId = probe.fetchValue(MIGRATION_RUN.RUN_ID,
                        MIGRATION_RUN.LABEL.eq(label)
                                .and(MIGRATION_RUN.COMPLETED_AT.isNull()));
                if (runId != null && completedChunkStarts(runId) > 0L
                        && Boolean.TRUE.equals(probe.fetchOne(
                                "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_stat_activity AS a"
                                        + " WHERE a.datname = pg_catalog.current_database()"
                                        + " AND a.application_name = ?"
                                        + " AND a.wait_event = 'PgSleep')",
                                "dml_utils run " + runId + " worker 1")
                        .get(0, Boolean.class))) {
                    return runId;
                }
                Thread.sleep(25);
            }
        }
        return fail("the worker never entered the throttle sleep for " + label);
    }

    /**
     * Waits until a worker of the run is waiting for the test's advisory lock,
     * proving a chunk was claimed and is blocked before cancellation.
     *
     * @param runId   the run id
     * @param lockKey the advisory lock key held by the test
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitWorkerWaitingForAdvisoryLock(long runId, int lockKey,
                                                   CompletableFuture<Void> run)
            throws Exception {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (run.isDone()) {
                run.get();
                fail("the run finished before a chunk blocked on the advisory lock");
            }
            Boolean waiting = dsl.fetchOne("""
                            SELECT EXISTS (SELECT 1
                                           FROM pg_catalog.pg_locks AS l
                                           WHERE l.locktype = 'advisory'
                                             AND l.classid = ?
                                             AND l.objid = 4242
                                             AND l.granted = false)
                            """, lockKey)
                    .get(0, Boolean.class);
            if (Boolean.TRUE.equals(waiting)) {
                return;
            }
            Thread.sleep(25);
        }
        fail("no chunk worker waited for advisory lock " + lockKey + " of run " + runId);
    }
}
