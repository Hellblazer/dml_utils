package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationErrorRecord;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the worker-pool supervisor in
 * {@code dml_utils_lib.coordinate_migration_chunks}: the launched pool is
 * capped at {@code min(threads, pending)}, a second coordinator on the same run
 * is rejected with 55006 without disturbing the first, coordinator cancellation
 * and termination stop workers and release the processing lock, worker-slot
 * shortages degrade with a warning or fail cleanly, the attempt failure latch
 * stops new claims, and a worker that ends without an outcome is never treated
 * as success.
 */
class RunMigrationChunksWorkerPoolTest extends PostgresTestBase {

    private static final String MARK_TEMPLATE =
            "UPDATE <driving_table> SET payload = CASE WHEN payload IS NULL THEN 'x'"
                    + " ELSE payload || 'x' END WHERE <chunking_clause>";

    /**
     * A template that sleeps once per chunk, independent of the row count, so
     * several workers are observable at once without taking an advisory lock.
     *
     * @param seconds the sleep duration per chunk
     * @return the template
     */
    private static String slowChunkTemplate(double seconds) {
        return "SELECT pg_sleep(" + seconds + ")"
                + " FROM (SELECT 1 FROM <driving_table> WHERE <chunking_clause> LIMIT 1) AS s";
    }

    /**
     * A template that blocks each chunk on a transaction-level advisory lock the
     * test holds in another session.
     *
     * @param lockKey the advisory lock class id
     * @return the template
     */
    private static String blockingTemplate(int lockKey) {
        return "WITH updated AS (UPDATE <driving_table> SET payload ="
                + " CASE WHEN payload IS NULL THEN 'x' ELSE payload || 'x' END"
                + " WHERE <chunking_clause> RETURNING 1)"
                + " SELECT pg_advisory_xact_lock(" + lockKey + ", 4242), 1 FROM updated";
    }

    /**
     * A template that sleeps for a very long time inside a chunk, used for
     * cancellation and backend-termination tests.
     *
     * @return the template
     */
    private static String longSleepTemplate() {
        return slowChunkTemplate(30);
    }

    /**
     * Builds the top-level CALL for {@code dml_utils.run_migration_chunks}.
     *
     * @param template  the chunk SQL template
     * @param label     the run label
     * @param chunkSize the chunk size
     * @param threads   the requested thread count
     * @param sleepMs   the inter-chunk sleep
     * @return the CALL statement
     */
    private static String callSql(String template, String label, int chunkSize, int threads,
                                  int sleepMs) {
        return "CALL dml_utils.run_migration_chunks("
                + DSL.inline(template) + ", "
                + DSL.inline(schema(TEST_BIGINT)) + ", "
                + DSL.inline(name(TEST_BIGINT)) + ", "
                + DSL.inline(label) + ", "
                + chunkSize + ", " + threads + ", 't', 'primary_key', 1, "
                + sleepMs + ", NULL, false, 3, 1000)";
    }

    /**
     * Starts a coordinator asynchronously through the generated procedure call.
     *
     * @param template  the chunk SQL template
     * @param label     the run label
     * @param chunkSize the chunk size
     * @param threads   the requested thread count
     * @param sleepMs   the inter-chunk sleep
     * @return the asynchronous call
     */
    private CompletableFuture<Void> startRun(String template, String label, int chunkSize,
                                             int threads, int sleepMs) {
        return startCallAsync(context ->
                io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(
                        context.configuration(), template, schema(TEST_BIGINT),
                        name(TEST_BIGINT), label, chunkSize, threads, "t",
                        ChunkingStrategy.primary_key, 1, sleepMs, null, false, 3, 1000, true));
    }

    /**
     * Clears the fixture table and migration metadata and drops the latch probe.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.execute("DROP FUNCTION IF EXISTS public.pool_latch_probe(bigint)");
    }

    /**
     * Drops the latch probe even when a test fails.
     */
    @AfterEach
    void dropProbe() {
        dsl.execute("DROP FUNCTION IF EXISTS public.pool_latch_probe(bigint)");
    }

    /**
     * For threads = 3 over a run with more pending boundaries, at most three
     * workers for the run exist at once and the observed pool is exactly workers
     * 1, 2 and 3.
     *
     * @throws Exception if the asynchronous call or sampling fails
     */
    @Test
    void launchesMinThreadsPendingWorkersAndCapsThePool() throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6, 7, 8, 9);
        String label = uniqueLabel("pool-cap");
        PoolObservation observation = observeRun(label, slowChunkTemplate(0.2), 1, 3);
        long runId = runId(label);

        assertEquals(9L, migrationRun(runId).getTotalChunksCompleted(),
                "every chunk completed");
        assertEquals(Set.of("dml_utils run " + runId + " worker 1",
                        "dml_utils run " + runId + " worker 2",
                        "dml_utils run " + runId + " worker 3"),
                observation.workerNames(),
                "the pool is exactly min(threads, pending) workers 1..3");
        assertTrue(observation.maxConcurrent() <= 3,
                "at most threads workers existed at once: " + observation.maxConcurrent());
        assertTrue(observation.maxConcurrent() >= 2,
                "the workers ran concurrently: " + observation.maxConcurrent());
        assertNotNull(migrationRun(runId).getCompletedAt(), "the run completes");
    }

    /**
     * A run with two pending boundaries and threads = 8 launches only two
     * workers, numbered 1 and 2.
     *
     * @throws Exception if the asynchronous call or sampling fails
     */
    @Test
    void smallRunLaunchesOnlyOneWorkerPerPendingBoundary() throws Exception {
        seedBigint(1, 2);
        String label = uniqueLabel("pool-small");
        PoolObservation observation = observeRun(label, slowChunkTemplate(0.3), 1, 8);
        long runId = runId(label);

        assertEquals(Set.of("dml_utils run " + runId + " worker 1",
                        "dml_utils run " + runId + " worker 2"),
                observation.workerNames(),
                "two pending boundaries launch exactly workers 1 and 2");
        assertTrue(observation.maxConcurrent() <= 2,
                "never more than the two pending boundaries: " + observation.maxConcurrent());
        assertEquals(2L, migrationRun(runId).getTotalChunksCompleted(),
                "both chunks completed");
        assertNotNull(migrationRun(runId).getCompletedAt(), "the run completes");
    }

    /**
     * A second CALL on the same label while the first coordinator is running
     * fails with 55006 and leaves the first coordinator to finish undisturbed.
     *
     * @throws Exception if the asynchronous call fails
     */
    @Test
    void secondCoordinatorIsRejectedWithoutDisturbingTheFirst() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        String label = uniqueLabel("pool-second");
        CompletableFuture<Void> first = startRun(
                slowChunkTemplate(0.25), label, 2, 1, 0);
        try {
            long runId = awaitRun(label);
            awaitWorkerOfRun(runId);

            assertSqlState("55006", () -> Routines.runMigrationChunks(dsl.configuration(),
                    slowChunkTemplate(0.25), schema(TEST_BIGINT), name(TEST_BIGINT), label,
                    2, 1, "t", ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));

            first.get(30, TimeUnit.SECONDS);
            assertEquals(3L, migrationRun(runId).getTotalChunksCompleted(),
                    "the first coordinator completed every chunk");
            assertNotNull(migrationRun(runId).getCompletedAt(), "the first run completes");
            assertEquals(1, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                    "the rejected call did not create a second run");
        } finally {
            cleanUpRunCall(label, first);
        }
    }

    /**
     * Cancelling the coordinator backend makes it stop and detach its in-flight
     * workers, release the processing lock, and re-raise query_canceled; a fresh
     * CALL resumes and completes the run with every chunk processed exactly once.
     *
     * @throws Exception if the asynchronous call, cancellation or cleanup fails
     */
    @Test
    void cancellingTheCoordinatorStopsWorkersReleasesTheLockAndAllowsResume()
            throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        String label = uniqueLabel("pool-cancel-coordinator");
        CompletableFuture<Void> run = startRun(
                longSleepTemplate(), label, 5, 2, 0);
        try {
            long runId = awaitRun(label);
            awaitSleepingWorker(runId);

            assertTrue(cancelBackend(coordinatorPid(label)),
                    "the coordinator backend accepted cancellation");

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> run.get(30, TimeUnit.SECONDS));
            assertEquals("57014", sqlState(failure.getCause()),
                    "the coordinator re-raises query_canceled");
            awaitNoWorkers(runId, 5);
            assertFalse(processingLockHeld(runId),
                    "the cancelled coordinator released the processing lock");

            Routines.setMigrationRunSqlText(dsl.configuration(), label, MARK_TEMPLATE);
            Routines.runMigrationChunks(dsl.configuration(), MARK_TEMPLATE,
                    schema(TEST_BIGINT), name(TEST_BIGINT), label, 5, 2, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

            assertEquals(2L, migrationRun(runId).getTotalChunksCompleted(),
                    "both chunks complete on resume");
            assertNotNull(migrationRun(runId).getCompletedAt(), "the resumed run completes");
            assertEquals(10, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")),
                    "every row was processed exactly once");
            assertEquals(10L, sumRowsAffected(runId),
                    "the per-boundary rows_affected sum equals the table row count");
        } finally {
            cleanUpRunCall(label, run);
        }
    }

    /**
     * Terminating the coordinator backend releases its session lock and the
     * workers finish their current chunk but claim no new chunk; a fresh CALL
     * resumes and completes the run exactly once.
     *
     * @throws Exception if the asynchronous call, termination or cleanup fails
     */
    @Test
    void terminatingTheCoordinatorStopsNewClaimsAndAllowsResume() throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6);
        String label = uniqueLabel("pool-terminate-coordinator");
        int lockKey = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        try (Connection blocker = openTestConnection()) {
            blocker.setAutoCommit(false);
            DSLContext blockerDsl = DSL.using(blocker, SQLDialect.POSTGRES);
            blockerDsl.execute("SELECT pg_advisory_xact_lock(?, 4242)", lockKey);

            CompletableFuture<Void> run = startRun(
                    blockingTemplate(lockKey), label, 1, 2, 0);
            try {
                long runId = awaitRun(label);
                awaitAdvisoryWaiters(lockKey, 4242, 2);
                int coordinatorPid = coordinatorPid(label);
                OffsetDateTime terminatedAt = dbClock();
                assertTrue(terminateBackend(coordinatorPid),
                        "the coordinator backend accepted termination");
                assertThrows(ExecutionException.class, () -> run.get(30, TimeUnit.SECONDS));
                awaitProcessingLockReleased(runId);

                // Let the two in-flight chunks finish their current block; both workers
                // then observe the dead coordinator and exit without claiming more.
                blocker.rollback();
                awaitNoWorkers(runId, 10);

                List<MigrationBoundaryRecord> completed = boundaries(runId).stream()
                        .filter(boundary -> boundary.getCompletedAt() != null)
                        .toList();
                assertEquals(2, completed.size(),
                        "only the two in-flight chunks complete after termination");
                for (MigrationBoundaryRecord boundary : completed) {
                    assertFalse(boundary.getStartedAt().isAfter(terminatedAt),
                            "chunk " + boundary.getBoundaryNo()
                                    + " was claimed before coordinator termination");
                }
                assertTrue(completed.size() < migrationRun(runId).getTotalChunks(),
                        "no chunk was claimed after coordinator termination");

                Routines.setMigrationRunSqlText(dsl.configuration(), label, MARK_TEMPLATE);
                Routines.runMigrationChunks(dsl.configuration(), MARK_TEMPLATE,
                        schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 2, "t",
                        ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

                assertEquals(6L, migrationRun(runId).getTotalChunksCompleted(),
                        "every chunk completes on resume");
                assertNotNull(migrationRun(runId).getCompletedAt(), "the resumed run completes");
                assertEquals(6, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")),
                        "every row was processed exactly once");
                assertEquals(6L, sumRowsAffected(runId),
                        "rows_affected matches the table row count");
            } finally {
                cleanUpRunCall(label, run);
            }
        }
    }

    /**
     * With only one pg_background slot free, a threads = 4 run completes with a
     * single worker and raises a shortfall WARNING; with zero slots free, the CALL
     * fails with the launch error after taking the processing lock and leaves no
     * lock behind, and once slots are freed a fresh CALL resumes and completes the
     * run.
     *
     * @throws Exception if launching the slot holders or the run fails
     */
    @Test
    void workerSlotShortageWarnsForOneWorkerAndFailsCleanlyForZero() throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6);
        List<SlotHandle> holders = new ArrayList<>();
        try (Connection launcher = openTestConnection()) {
            launcher.setAutoCommit(true);
            DSLContext launcherDsl = DSL.using(launcher, SQLDialect.POSTGRES);
            try {
                fillWorkerSlots(launcherDsl, holders);
                assertFalse(holders.isEmpty(), "at least one sleeper holder was launched");

                // Free exactly one slot by cancelling and detaching the last holder.
                SlotHandle released = holders.removeLast();
                stopSlotHolder(launcherDsl, released);

                String oneLabel = uniqueLabel("pool-one-slot");
                List<String> warnings = new ArrayList<>();
                try (Connection caller = openTestConnection();
                     Statement statement = caller.createStatement()) {
                    statement.execute(callSql(MARK_TEMPLATE, oneLabel, 1, 4, 0));
                    for (SQLWarning warning = statement.getWarnings(); warning != null;
                         warning = warning.getNextWarning()) {
                        warnings.add(warning.getMessage());
                    }
                }

                long oneRunId = runId(oneLabel);
                assertNotNull(migrationRun(oneRunId).getCompletedAt(),
                        "the run completes with the one available worker");
                assertEquals(6L, migrationRun(oneRunId).getTotalChunksCompleted(),
                        "one worker completed every chunk sequentially");
                assertEquals(6, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")),
                        "every row processed exactly once");
                assertTrue(warnings.stream().anyMatch(message ->
                                message.contains("launched only 1 of 4 requested workers")),
                        "the shortfall is reported as a WARNING: " + warnings);

                // Create the zero-slot run while the single free slot exists, then
                // consume that slot so its CALL reaches launch after the lock and
                // fails there. Reset the fixture first so the resumed zero-slot run
                // processes fresh rows once.
                awaitNoWorkers(oneRunId, 10);
                dsl.truncate(TEST_BIGINT).execute();
                seedBigint(1, 2, 3, 4, 5, 6);
                String zeroLabel = uniqueLabel("pool-zero-slots");
                long zeroRunId = populateSingleRelation(zeroLabel, MARK_TEMPLATE, 1);
                launchSlotHolderWhenAvailable(launcherDsl, holders, 10_000);
                try (Connection caller = openTestConnection()) {
                    int callerPid = backendPid(caller);
                    DSLContext callerDsl = DSL.using(caller, SQLDialect.POSTGRES);
                    DataAccessException failure = assertThrows(DataAccessException.class,
                            () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                                    .runMigrationChunks(callerDsl.configuration(), MARK_TEMPLATE,
                                            schema(TEST_BIGINT), name(TEST_BIGINT), zeroLabel,
                                            1, 4, "t", ChunkingStrategy.primary_key, 1, 0,
                                            null, false, 3, 1000, true));
                    String failureState = sqlState(failure);
                    assertNotNull(failureState,
                            "the zero-slot CALL fails with the launch error: " + failure);
                    assertNotEquals("55006", failureState,
                            "the failure is the launch error, not a lock conflict: " + failure);
                    Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
                    assertTrue(cause.getMessage() != null
                                    && cause.getMessage().contains(
                                            "could not launch a migration worker"),
                            "the failure names the launch step: " + failure);
                    assertEquals(0L, dsl.fetchOne(
                                    "SELECT count(*) FROM pg_catalog.pg_locks"
                                            + " WHERE locktype = 'advisory' AND pid = ?",
                                    callerPid).get(0, Long.class),
                            "the failed launch leaves no session advisory lock on the caller");
                }
                assertFalse(processingLockHeld(zeroRunId),
                        "the failed launch released the processing lock");
                assertNull(migrationRun(zeroRunId).getCompletedAt(),
                        "the failed launch leaves the run incomplete");
                assertEquals(0, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")),
                        "no chunk ran before the launch failure");

                // Free every slot, then confirm a fresh CALL with the same label
                // succeeds now that the failure left no stale state behind.
                for (SlotHandle holder : holders) {
                    stopSlotHolder(launcherDsl, holder);
                }
                holders.clear();

                Routines.runMigrationChunks(dsl.configuration(), MARK_TEMPLATE,
                        schema(TEST_BIGINT), name(TEST_BIGINT), zeroLabel, 1, 4, "t",
                        ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);
                assertEquals(6L, migrationRun(zeroRunId).getTotalChunksCompleted(),
                        "a fresh CALL completes after slots are freed");
                assertNotNull(migrationRun(zeroRunId).getCompletedAt(),
                        "the fresh run completes");
                assertEquals(6, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")),
                        "every row processed exactly once");
            } finally {
                for (SlotHandle holder : holders) {
                    stopSlotHolder(launcherDsl, holder);
                }
                holders.clear();
            }
        }
    }

    /**
     * One boundary always fails non-retryably while threads = 4: the CALL raises
     * that boundary's SQLSTATE, the other in-flight chunks complete, no boundary
     * is claimed after the error row becomes visible, and exactly one error row
     * exists for the attempt.
     *
     * @throws Exception if the probe setup or asynchronous call fails
     */
    @Test
    void failureLatchCompletesInFlightChunksAndStopsNewClaims() throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6, 7, 8);
        installLatchProbe();
        String label = uniqueLabel("pool-failure-latch");
        CompletableFuture<Void> run = startRun(
                "SELECT public.pool_latch_probe(t.id) FROM <driving_table>"
                        + " WHERE <chunking_clause>", label, 1, 4, 0);
        try {
            long runId = awaitRun(label);

            OffsetDateTime errorVisibleAt = awaitVisibleError(runId, 1);
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> run.get(30, TimeUnit.SECONDS));
            assertEquals("22012", sqlState(failure.getCause()),
                    "the CALL raises the failing boundary's SQLSTATE");

            assertEquals(1, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                    "exactly one error row exists for the attempt");
            MigrationErrorRecord error = dsl.selectFrom(MIGRATION_ERROR)
                    .where(MIGRATION_ERROR.RUN_ID.eq(runId)).fetchOne();
            assertEquals("22012", error.getSqlstate(), "the error row records the SQLSTATE");
            assertEquals(0L, error.getBoundaryNo(), "the failing boundary is boundary 0");

            List<MigrationBoundaryRecord> completed = boundaries(runId).stream()
                    .filter(boundary -> boundary.getCompletedAt() != null)
                    .toList();
            assertEquals(3, completed.size(),
                    "the three in-flight chunks complete after the failure latch");
            for (MigrationBoundaryRecord boundary : completed) {
                assertFalse(boundary.getStartedAt().isAfter(errorVisibleAt),
                        "chunk " + boundary.getBoundaryNo()
                                + " was already claimed when the error became visible");
            }
            for (long boundaryNo : new long[]{4, 5, 6, 7}) {
                MigrationBoundaryRecord boundary = dsl.selectFrom(MIGRATION_BOUNDARY)
                        .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                        .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(boundaryNo))
                        .fetchOne();
                assertNull(boundary.getCompletedAt(),
                        "no chunk is claimed after the error latch for boundary " + boundaryNo);
                assertNull(boundary.getStartedAt(),
                        "boundary " + boundaryNo + " never started");
            }
            assertNull(migrationRun(runId).getCompletedAt(), "the failed run is incomplete");
        } finally {
            cleanUpRunCall(label, run);
        }
    }

    /**
     * Terminating a worker backend from another session mid-chunk yields an
     * unknown outcome: the coordinator records a synthetic XX000 worker failure
     * and fails the CALL instead of reporting success.
     *
     * @throws Exception if the asynchronous call or termination fails
     */
    @Test
    void terminatingAWorkerMidChunkRecordsAWorkerFailureAndFails() throws Exception {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("pool-terminate-worker");
        CompletableFuture<Void> run = startRun(
                longSleepTemplate(), label, 1, 1, 0);
        try {
            long runId = awaitRun(label);
            awaitSleepingWorker(runId);
            int workerPid = awaitWorkerPid(runId);

            assertTrue(terminateBackend(workerPid), "the worker backend accepted termination");

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> run.get(30, TimeUnit.SECONDS));
            String failureState = sqlState(failure.getCause());
            assertNotNull(failureState, "the terminated worker fails the CALL: "
                    + failure.getCause());
            assertNotEquals("00000", failureState,
                    "the terminated worker fails the CALL: " + failure.getCause());

            List<MigrationErrorRecord> errors = dsl.selectFrom(MIGRATION_ERROR)
                    .where(MIGRATION_ERROR.RUN_ID.eq(runId)).fetch();
            assertEquals(1, errors.size(), "exactly one worker failure row is recorded");
            MigrationErrorRecord recorded = errors.getFirst();
            assertEquals(0L, recorded.getBoundaryNo(),
                    "the worker failure is recorded against the first pending boundary");
            assertEquals(failureState, recorded.getSqlstate(),
                    "the recorded failure carries the worker outcome's SQLSTATE");
            assertFalse(recorded.getMessage().isBlank(),
                    "the recorded worker failure carries its message");
            assertNull(migrationRun(runId).getCompletedAt(),
                    "the coordinator never reports the run complete");

            Routines.setMigrationRunSqlText(dsl.configuration(), label, MARK_TEMPLATE);
            Routines.runMigrationChunks(dsl.configuration(), MARK_TEMPLATE,
                    schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 1, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);
            assertEquals(3, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("x")),
                    "a fresh attempt resumes and completes the run");
        } finally {
            cleanUpRunCall(label, run);
        }
    }

    /**
     * A worker killed by transaction_timeout produces no normal outcome; the
     * coordinator records a synthetic XX000 worker failure and fails the CALL.
     *
     * @throws Exception if the asynchronous call or cleanup fails
     */
    @Test
    void unknownOutcomeFromTransactionTimeoutIsRecordedAsSyntheticFailure()
            throws Exception {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("pool-unknown-outcome");
        try (Connection admin = openAdminConnection(currentDatabase());
             Statement statement = admin.createStatement()) {
            statement.execute("ALTER ROLE " + TEST_USER + " SET transaction_timeout = '1s'");
            CompletableFuture<Void> run = startRun(
                    slowChunkTemplate(2.0), label, 1, 1, 0);
            try {
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> run.get(30, TimeUnit.SECONDS));
                long runId = runId(label);
                List<MigrationErrorRecord> errors = dsl.selectFrom(MIGRATION_ERROR)
                        .where(MIGRATION_ERROR.RUN_ID.eq(runId)).fetch();
                assertTrue(errors.stream().anyMatch(error ->
                                "XX000".equals(error.getSqlstate())
                                        && error.getMessage().contains("worker ended without an outcome")),
                        "the unknown outcome is recorded as XX000: " + errors + " / " + failure);
                assertNull(migrationRun(runId).getCompletedAt(),
                        "the run is not completed");
            } finally {
                cleanUpRunCall(label, run);
                statement.execute("ALTER ROLE " + TEST_USER
                        + " RESET transaction_timeout");
            }
        }
    }

    /**
     * Starts a coordinator asynchronously, samples the run's workers from
     * pg_stat_activity until the CALL finishes, and returns the observed pool.
     *
     * @param label     the run label
     * @param template  the chunk SQL template
     * @param chunkSize the chunk size
     * @param threads   the requested thread count
     * @return the observed worker names and maximum concurrent count
     * @throws Exception if the call or polling fails
     */
    private PoolObservation observeRun(String label, String template, int chunkSize,
                                       int threads) throws Exception {
        CompletableFuture<Void> run = startRun(template, label, chunkSize, threads, 0);
        try {
            long runId = awaitRun(label);
            Set<String> names = new HashSet<>();
            int maxConcurrent = 0;
            boolean sampled = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!run.isDone()) {
                if (System.nanoTime() > deadline) {
                    fail("run " + runId + " did not finish while being observed");
                }
                List<String> active = dsl.fetch(
                                "SELECT application_name FROM pg_catalog.pg_stat_activity"
                                        + " WHERE backend_type = 'pg_background'"
                                        + " AND datname = pg_catalog.current_database()"
                                        + " AND application_name LIKE ?",
                                "dml_utils run " + runId + " worker %")
                        .map(row -> row.get(0, String.class));
                names.addAll(active);
                maxConcurrent = Math.max(maxConcurrent, active.size());
                sampled = true;
                Thread.sleep(10);
            }
            run.get(30, TimeUnit.SECONDS);
            if (!sampled) {
                fail("run " + runId + " finished before any worker could be sampled");
            }
            if (names.isEmpty()) {
                fail("no worker of run " + runId + " was observed");
            }
            return new PoolObservation(Set.copyOf(names), maxConcurrent);
        } finally {
            cleanUpRunCall(label, run);
        }
    }

    /**
     * Waits until a worker of the run is sleeping inside its chunk.
     *
     * @param runId the run id
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitSleepingWorker(long runId) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            Boolean sleeping = dsl.fetchOne(
                            "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_stat_activity"
                                    + " WHERE backend_type = 'pg_background'"
                                    + " AND datname = pg_catalog.current_database()"
                                    + " AND application_name LIKE ?"
                                    + " AND wait_event = 'PgSleep')",
                            "dml_utils run " + runId + " worker %")
                    .get(0, Boolean.class);
            if (Boolean.TRUE.equals(sleeping)) {
                return;
            }
            Thread.sleep(25);
        }
        fail("no worker of run " + runId + " entered the chunk sleep");
    }

    /**
     * Sums {@code rows_affected} across all completed boundaries of the run.
     *
     * @param runId the run id
     * @return the sum, or 0 when no boundary is completed
     */
    private long sumRowsAffected(long runId) {
        BigDecimal sum = dsl.select(DSL.sum(MIGRATION_BOUNDARY.ROWS_AFFECTED))
                .from(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .fetchOne(0, BigDecimal.class);
        return sum == null ? 0L : sum.longValue();
    }

    /**
     * Installs the latch probe used by the failure-latch test. Non-failing
     * boundaries hold a distinct transaction advisory lock and sleep; boundary 0
     * waits until the three other workers hold their locks and then fails with
     * 22012, making the in-flight set deterministic.
     */
    private void installLatchProbe() {
        dsl.execute("CREATE OR REPLACE FUNCTION public.pool_latch_probe(p_id bigint)"
                + " RETURNS void LANGUAGE plpgsql AS $$"
                + " DECLARE l_started integer;"
                + " BEGIN"
                + "   IF p_id = 1 THEN"
                + "     FOR l_attempt IN 1..100 LOOP"
                + "       SELECT count(*) INTO l_started FROM pg_catalog.pg_locks"
                + "        WHERE locktype = 'advisory' AND granted"
                + "          AND classid = 918273 AND objid IN (2, 3, 4)"
                + "          AND objsubid = 2;"
                + "       EXIT WHEN l_started = 3;"
                + "       PERFORM pg_catalog.pg_sleep(0.05);"
                + "     END LOOP;"
                + "     RAISE EXCEPTION 'latch failure' USING ERRCODE = '22012';"
                + "   ELSE"
                + "     PERFORM pg_catalog.pg_advisory_xact_lock(918273, p_id::integer);"
                + "     PERFORM pg_catalog.pg_sleep(1.0);"
                + "   END IF;"
                + " END $$");
        dsl.execute("GRANT EXECUTE ON FUNCTION public.pool_latch_probe(bigint)"
                + " TO dml_utils_test");
    }

    /**
     * Waits until the run has the expected number of committed error rows and
     * returns the time the row became visible.
     *
     * @param runId  the run id
     * @param errors the expected error count
     * @return the visibility timestamp
     * @throws InterruptedException if the wait is interrupted
     */
    private OffsetDateTime awaitVisibleError(long runId, int errors)
            throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            int count = dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId));
            if (count >= errors) {
                return dbClock();
            }
            Thread.sleep(25);
        }
        return fail("no committed error row appeared for run " + runId);
    }

    /**
     * Launches sleeping test workers until pg_background reports no free slot;
     * the handles that succeeded are added to the list.
     *
     * @param launcher the launcher session
     * @param holders  the collected handles
     */
    private void fillWorkerSlots(DSLContext launcher, List<SlotHandle> holders) {
        for (int attempt = 0; attempt < 64; attempt++) {
            try {
                launchSlotHolder(launcher, holders);
            } catch (DataAccessException noSlot) {
                return;
            }
        }
        fail("pg_background never ran out of worker slots");
    }

    /**
     * Launches one sleeper test worker and records its handle.
     *
     * @param launcher the launcher session
     * @param holders  the collected handles
     */
    private void launchSlotHolder(DSLContext launcher, List<SlotHandle> holders) {
        Record row = launcher.fetchOne(
                "SELECT (h).pid AS pid, (h).cookie AS cookie"
                        + " FROM public.pg_background_launch('SELECT pg_sleep(30)'::text,"
                        + " 0, 'pool-slot-holder') AS h");
        holders.add(new SlotHandle(row.get("pid", Integer.class),
                row.get("cookie", Long.class)));
    }

    /**
     * Launches one sleeper test worker, retrying briefly until the postmaster has
     * reclaimed the slot freed by a recently stopped worker.
     *
     * @param launcher  the launcher session
     * @param holders   the collected handles
     * @param timeoutMs maximum milliseconds to retry
     * @throws InterruptedException if the wait is interrupted
     */
    private void launchSlotHolderWhenAvailable(DSLContext launcher, List<SlotHandle> holders,
                                               long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            try {
                launchSlotHolder(launcher, holders);
                return;
            } catch (DataAccessException noSlot) {
                if (System.nanoTime() > deadline) {
                    fail("no pg_background slot became available within " + timeoutMs + "ms");
                }
                Thread.sleep(25);
            }
        }
    }

    /**
     * Cancels, waits for and detaches one sleeper test worker, ignoring a handle
     * that already stopped.
     *
     * @param launcher the launcher session
     * @param holder   the handle
     */
    private void stopSlotHolder(DSLContext launcher, SlotHandle holder)
            throws InterruptedException {
        try {
            launcher.execute("SELECT public.pg_background_cancel(?::int4, ?::int8, 1000)",
                    holder.pid(), holder.cookie());
        } catch (RuntimeException ignored) {
            // The holder may already have stopped.
        }
        try {
            launcher.execute("SELECT public.pg_background_wait(?::int4, ?::int8, 5000)",
                    holder.pid(), holder.cookie());
        } catch (RuntimeException ignored) {
            // Best effort cleanup.
        }
        try {
            launcher.execute("SELECT public.pg_background_detach(?::int4, ?::int8)",
                    holder.pid(), holder.cookie());
        } catch (RuntimeException ignored) {
            // Best effort cleanup.
        }
        awaitWorkerGone(holder.pid(), 10_000);
    }

    /**
     * A pg_background handle for a sleeping slot-holder worker.
     *
     * @param pid    the worker backend pid
     * @param cookie the handle cookie
     */
    private record SlotHandle(int pid, long cookie) {
    }

    /**
     * The observed worker pool of one run.
     *
     * @param workerNames   the distinct application names seen
     * @param maxConcurrent the maximum simultaneous worker count sampled
     */
    private record PoolObservation(Set<String> workerNames, int maxConcurrent) {
    }
}
