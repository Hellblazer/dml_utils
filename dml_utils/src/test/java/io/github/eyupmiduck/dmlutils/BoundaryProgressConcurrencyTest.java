package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.MigrationRunProgressRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.MigrationRunSummaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRunWorkerProgress.MIGRATION_RUN_WORKER_PROGRESS;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies deterministic high-concurrency progress behavior: completing a chunk
 * never waits on the shared {@code migration_run} row, multi-worker shard rows
 * aggregate exactly to the authoritative completed boundaries before and after
 * finalization, paused runs stay consistent, and failed runs leave no orphan
 * shard state.
 */
class BoundaryProgressConcurrencyTest extends PostgresTestBase {

    private static final String DONE_TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";

    /**
     * Resets the migration metadata and bigint fixture between tests.
     */
    @BeforeEach
    void reset() {
        resetRunsAndBigint();
    }

    /**
     * A packed-looking server may cap background workers below 16; exercise the
     * requested thread count up to the live {@code max_worker_processes}, failing
     * loudly when the server cannot supply the required workers.
     *
     * @param requested the requested thread count
     * @param minimum   the minimum worker count the test needs
     * @return the usable thread count
     */
    private int threadsUpTo(int requested, int minimum) {
        int max = dsl.fetchOne("SELECT current_setting('max_worker_processes')::int")
                .get(0, Integer.class);
        assertTrue(max >= minimum,
                "the test server needs at least " + minimum + " background workers, has "
                        + max);
        int threads = Math.min(requested, max);
        assertTrue(threads >= minimum,
                "the test needs at least " + minimum + " threads, got " + threads);
        return threads;
    }

    /**
     * Holding the shared migration_run row {@code FOR UPDATE} does not stop an
     * existing worker shard from completing further boundaries: the boundary and
     * shard update under a short lock_timeout, the run row stays locked and
     * untouched, and finalization succeeds only after the lock is released.
     *
     * @throws Exception if a connection or assertion fails
     */
    @Test
    void boundaryCompletionDoesNotWaitOnALockedMigrationRunRow() throws Exception {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("lock-run-row");
        long runId = populateSingleRelation(label, DONE_TEMPLATE, 1);

        try (Connection worker = openTestConnection();
             Connection blocker = openTestConnection()) {
            worker.setAutoCommit(true);
            blocker.setAutoCommit(false);
            int workerPid = backendPid(worker);

            // Create this worker's own shard first (the first completion also
            // establishes the FK reference); subsequent per-chunk completions must
            // only touch that shard row, not the shared run row.
            completeBoundaryOn(worker, runId, 0L, 2L);
            OffsetDateTime runUpdatedAt = migrationRun(runId).getUpdatedAt();
            assertEquals(1L, shardCompletedChunks(runId, workerPid));

            DSL.using(blocker, SQLDialect.POSTGRES).selectOne()
                    .from(MIGRATION_RUN)
                    .where(MIGRATION_RUN.RUN_ID.eq(runId))
                    .forUpdate()
                    .execute();
            try (Connection probe = openTestConnection()) {
                // The blocker owns the row; a non-blocking FOR UPDATE NOWAIT from
                // another session must fail with lock_not_available, proving the
                // lock is still held.
                assertSqlState("55P03", () ->
                        DSL.using(probe, SQLDialect.POSTGRES).selectOne()
                                .from(MIGRATION_RUN)
                                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                                .forUpdate()
                                .noWait()
                                .execute());
            }

            try (Statement timeout = worker.createStatement()) {
                timeout.execute("SET lock_timeout = '250ms'");
                timeout.execute("SET statement_timeout = '2s'");
            }
            completeBoundaryOn(worker, runId, 1L, 3L);
            completeBoundaryOn(worker, runId, 2L, 4L);

            assertEquals(3L, shardCompletedChunks(runId, workerPid),
                    "the locked run row did not block the worker's second/third completions");
            assertEquals(9L, shardRowsAffected(runId, workerPid));
            assertTrue(boundaryCompleted(runId, 1L));
            assertTrue(boundaryCompleted(runId, 2L));
            MigrationRunRecord lockedRun = migrationRun(runId);
            assertEquals(runUpdatedAt, lockedRun.getUpdatedAt(),
                    "chunk completion did not update the shared run row");
            assertEquals(0L, lockedRun.getTotalChunksCompleted());
            assertEquals(0L, lockedRun.getTotalRowsAffected());

            blocker.rollback();
        }

        // Finalization legitimately needs the run row and completes after the lock
        // is released, deriving exact totals from all four chunk starts.
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationBoundary(dsl.configuration(), runId, 3L,
                        OffsetDateTime.now(), 5L);
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationRun(dsl.configuration(), runId);
        MigrationRunRecord run = migrationRun(runId);
        assertNotNull(run.getCompletedAt());
        assertEquals(4L, run.getTotalChunksCompleted());
        assertEquals(14L, run.getTotalRowsAffected());
        assertEquals(4L, runProgress(runId).getCompletedChunks());
        assertEquals(14L, runProgress(runId).getTotalRowsAffected());
    }

    /**
     * Multi-worker runs at 4 threads and at the highest available count up to 16
     * complete every boundary exactly once, collapse to one exact reconciliation
     * shard on finalization, and keep progress and summary consistent.
     *
     * @throws Exception if the run fails
     */
    @Test
    void highThreadRunAggregatesShardsAndCompletesExactlyOnce() throws Exception {
        int fourThreads = threadsUpTo(4, 2);
        int cappedThreads = threadsUpTo(16, 2);
        Set<Integer> threadCounts = new LinkedHashSet<>();
        threadCounts.add(fourThreads);
        if (cappedThreads != fourThreads) {
            threadCounts.add(cappedThreads);
        }
        assertFalse(threadCounts.isEmpty(),
                "the test must exercise at least one worker count; capped=" + cappedThreads);

        String template = "UPDATE <driving_table>"
                + " SET payload = (SELECT 'done' FROM pg_sleep(0.01))"
                + " WHERE <chunking_clause>";
        for (int threads : threadCounts) {
            dsl.deleteFrom(MIGRATION_RUN).execute();
            dsl.truncate(TEST_BIGINT).execute();
            dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                    + " SELECT g FROM generate_series(1, 64) AS g");
            String label = uniqueLabel("threads-" + threads);

            Routines.runMigrationChunks(dsl.configuration(), template,
                    TEST_BIGINT.getSchema().getName(), TEST_BIGINT.getName(), label,
                    1, threads, "t", ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

            long runId = runId(label);
            MigrationRunRecord run = migrationRun(runId);
            assertNotNull(run.getCompletedAt(), "the run completes at " + threads + " threads");
            assertEquals(64L, run.getTotalChunks(), "64 chunks for 64 rows at chunk size 1");
            assertEquals(64L, run.getTotalChunksCompleted(),
                    "every chunk is finalized exactly once at " + threads + " threads");
            assertEquals(64L, run.getTotalRowsAffected());
            BoundaryProgress boundary = boundaryProgress(runId);
            assertEquals(64L, boundary.completedChunkStarts(),
                    "all 64 chunk-start boundaries are completed");
            assertEquals(64L, boundary.completedRows());
            assertEquals(64, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("done")),
                    "every row was processed exactly once");

            ShardTotals shards = shardTotals(runId);
            assertTrue(shards.hasBaseline());
            assertEquals(1L, shards.shardCount(),
                    "finalization replaces per-worker shards with one exact baseline");
            assertEquals(64L, shards.completedChunks());
            assertEquals(64L, shards.rowsAffected());

            MigrationRunProgressRecord progress = runProgress(runId);
            assertEquals("completed", progress.getStatus());
            assertEquals(64L, progress.getCompletedChunks());
            assertEquals(64L, progress.getTotalRowsAffected());
            assertEquals(100.0, progress.getPercentComplete(), 0.001);
            MigrationRunSummaryRecord summary = runSummary(label);
            assertEquals(64L, summary.getTotalChunksCompleted());
            assertRunConsistent(runId);
        }
    }

    /**
     * During a paused multi-worker run the per-worker shard rows sum to the
     * authoritative completed chunk-start boundaries, pause leaves the run
     * resumable, and resuming completes and finalizes exactly.
     *
     * @throws Exception if the asynchronous run fails
     */
    @Test
    void pausedMultiWorkerRunShardsAggregateToCompletedBoundaries() throws Exception {
        int threads = threadsUpTo(4, 2);
        int lockKey = java.util.concurrent.ThreadLocalRandom.current()
                .nextInt(1, Integer.MAX_VALUE);
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, 24) AS g");
        // Chunks for ids 1..4 complete immediately; later chunks block on a
        // transaction advisory lock held by the blocker until the pause is
        // recorded, so the run cannot race to completion before the pause.
        String template = "UPDATE <driving_table> SET payload = 'done'"
                + " WHERE <chunking_clause>"
                + " AND CASE WHEN id <= 4 THEN TRUE"
                + " ELSE (SELECT TRUE FROM pg_advisory_xact_lock(" + lockKey + ", 4242)) END";
        String label = uniqueLabel("paused-shards");
        CompletableFuture<Void> run = null;
        long runId;
        try (Connection blocker = openTestConnection()) {
            blocker.setAutoCommit(false);
            try (Statement statement = blocker.createStatement()) {
                statement.execute("SELECT pg_advisory_xact_lock(" + lockKey + ", 4242)");
            }
            run = startCallAsync(context ->
                    Routines.runMigrationChunks(context.configuration(), template,
                            TEST_BIGINT.getSchema().getName(), TEST_BIGINT.getName(), label,
                            1, threads, "t", ChunkingStrategy.primary_key, 1, 0, null, false,
                            3, 1000, true));
            runId = awaitRun(label);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (completedChunkStarts(runId) < 4L && !run.isDone()
                    && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            assertEquals(4L, completedChunkStarts(runId),
                    "four short chunks complete before the worker chunks block");
            assertFalse(run.isDone(), "the blocked chunks keep the run in flight");
            assertEquals(runId, Routines.pauseMigrationRun(dsl.configuration(), label));
            blocker.rollback();
            run.get(30, TimeUnit.SECONDS);

            MigrationRunRecord paused = migrationRun(runId);
            assertNotNull(paused.getPausedAt(), "the run is paused");
            assertNull(paused.getCompletedAt(), "the paused run is incomplete");
            BoundaryProgress boundary = boundaryProgress(runId);
            long completed = boundary.completedChunkStarts();
            assertTrue(completed >= 4L, "at least the short chunks completed before the pause");
            assertTrue(completed < 24L, "the pause leaves later chunks pending");

            ShardTotals shards = shardTotals(runId);
            assertTrue(shards.hasBaseline());
            assertTrue(shards.shardCount() >= 2,
                    "worker shard rows coexist with the baseline during the run");
            assertEquals(completed, shards.completedChunks(),
                    "paused shard chunks sum to completed chunk-start boundaries");
            assertEquals(boundary.completedRows(), shards.rowsAffected(),
                    "paused shard rows sum to boundary rows_affected");
            MigrationRunProgressRecord progress = runProgress(runId);
            assertEquals("paused", progress.getStatus());
            assertEquals(completed, progress.getCompletedChunks());
            assertEquals(boundary.completedRows(), progress.getTotalRowsAffected());
            assertEquals(completed, runSummary(label).getTotalChunksCompleted());
        } finally {
            // Ensure a failed assertion cannot leave an asynchronous coordinator
            // running into the next test.
            cleanUpRunCall(label, run);
        }

        Routines.resumeMigrationRun(dsl.configuration(), label);
        Routines.runMigrationChunks(dsl.configuration(), template,
                TEST_BIGINT.getSchema().getName(), TEST_BIGINT.getName(), label,
                1, threads, "t", ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

        MigrationRunRecord completed = migrationRun(runId);
        assertNotNull(completed.getCompletedAt());
        assertEquals(24L, completed.getTotalChunksCompleted());
        assertEquals(24L, completed.getTotalRowsAffected());
        assertEquals(1L, shardTotals(runId).shardCount(),
                "finalization replaces the paused worker shards with one baseline");
        assertRunConsistent(runId);
    }

    /**
     * A failed multi-worker run keeps progress equal to its completed boundaries
     * and shard aggregate, records the error, and leaves no worker lock or shard
     * orphan behind after archive/delete cleanup.
     *
     * @throws Exception if setup or cleanup fails
     */
    @Test
    void failedRunLeavesConsistentProgressAndCleansUpShards() throws Exception {
        int threads = threadsUpTo(4, 2);
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, 16) AS g");
        String template = "UPDATE <driving_table> SET payload = CASE"
                + " WHEN id = 9 THEN (id / 0)::text ELSE 'done' END"
                + " WHERE <chunking_clause>";
        String label = uniqueLabel("failed-shards");

        assertSqlState("22012", () -> Routines.runMigrationChunks(dsl.configuration(),
                template, TEST_BIGINT.getSchema().getName(), TEST_BIGINT.getName(), label,
                1, threads, "t", ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));

        long runId = runId(label);
        MigrationRunRecord failed = migrationRun(runId);
        assertNull(failed.getCompletedAt(), "the failed run is incomplete");
        BoundaryProgress boundary = boundaryProgress(runId);
        long completed = boundary.completedChunkStarts();
        assertTrue(completed > 0 && completed < 16,
                "some chunks committed before the failure");
        ShardTotals shards = shardTotals(runId);
        assertTrue(shards.hasBaseline());
        assertEquals(completed, shards.completedChunks(),
                "failed run shard chunks equal completed chunk starts");
        assertEquals(boundary.completedRows(), shards.rowsAffected());
        MigrationRunProgressRecord progress = runProgress(runId);
        assertEquals(completed, progress.getCompletedChunks());
        assertEquals(boundary.completedRows(), progress.getTotalRowsAffected());
        assertEquals(completed, runSummary(label).getTotalChunksCompleted());
        assertEquals(0, dsl.fetchCount(TEST_BIGINT,
                        TEST_BIGINT.ID.eq(9L).and(TEST_BIGINT.PAYLOAD.eq("done"))),
                "the failing row was not processed");
        assertTrue(shards.shardCount() >= 2,
                "the failed run retains its baseline and worker shard rows until cleanup");

        Routines.cancelMigrationRun(dsl.configuration(), label);
        assertEquals("cancelled", runProgress(runId).getStatus());
        assertEquals(completed, runProgress(runId).getCompletedChunks());
        Routines.archiveMigrationRun(dsl.configuration(), label);
        assertEquals(1L, Routines.deleteArchivedMigrationRuns(
                dsl.configuration(), label, 1000));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN_WORKER_PROGRESS,
                        MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId)),
                "cleanup removes every shard row for the failed run");
    }

    /**
     * Reconciliation locks existing shard rows before taking its boundary
     * snapshot: a worker transaction that has already updated its shard but not
     * committed is waited out and included in the baseline, so replacing the
     * shards cannot lose that completion and undercount progress.
     *
     * @throws Exception if a connection or future fails
     */
    @Test
    void reconcileSerializesWithAConcurrentWorkerShardUpdate() throws Exception {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("reconcile-race");
        long runId = populateSingleRelation(label, DONE_TEMPLATE, 1);

        try (Connection worker = openTestConnection();
             Connection reconciler = openTestConnection()) {
            worker.setAutoCommit(true);
            reconciler.setAutoCommit(true);
            completeBoundaryOn(worker, runId, 0L, 2L);
            dsl.deleteFrom(MIGRATION_RUN_WORKER_PROGRESS)
                    .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                    .and(MIGRATION_RUN_WORKER_PROGRESS.WORKER_PID.eq(0))
                    .execute();
            assertFalse(shardTotals(runId).hasBaseline(),
                    "the simulated legacy run has no baseline shard");

            // Keep the second completion uncommitted so its shard row is locked
            // and its boundary is not yet visible to the reconciler's snapshot.
            worker.setAutoCommit(false);
            completeBoundaryOn(worker, runId, 1L, 3L);

            int reconcilerPid = backendPid(reconciler);
            CompletableFuture<Void> reconcile = null;
            Throwable failure = null;
            try {
                reconcile = CompletableFuture.runAsync(() ->
                        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                                .reconcileMigrationRunProgress(
                                        DSL.using(reconciler, SQLDialect.POSTGRES)
                                                .configuration(), runId));
                boolean blocked = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline) {
                    if (reconcile.isDone()) {
                        try {
                            reconcile.get();
                        } catch (ExecutionException failureCause) {
                            fail("reconciliation failed before the worker committed: "
                                    + failureCause.getCause(), failureCause.getCause());
                        }
                        fail("reconciliation finished before the worker committed");
                    }
                    Boolean waiting = dsl.fetchOne("""
                            SELECT EXISTS (SELECT 1
                                           FROM pg_catalog.pg_stat_activity
                                           WHERE pid = ?
                                             AND state = 'active'
                                             AND wait_event_type = 'Lock')
                            """, reconcilerPid).get(0, Boolean.class);
                    if (Boolean.TRUE.equals(waiting)) {
                        blocked = true;
                        break;
                    }
                    Thread.sleep(10);
                }
                assertTrue(blocked,
                        "reconciliation must wait for the in-flight worker shard lock");
                worker.commit();
                reconcile.get(30, TimeUnit.SECONDS);
            } catch (Exception | Error error) {
                failure = error;
                throw error;
            } finally {
                try {
                    if (!worker.getAutoCommit()) {
                        worker.rollback();
                    }
                } catch (Exception | Error rollbackError) {
                    if (failure != null) {
                        failure.addSuppressed(rollbackError);
                    } else {
                        throw rollbackError;
                    }
                } finally {
                    if (reconcile != null && !reconcile.isDone()) {
                        try {
                            reconcile.get(30, TimeUnit.SECONDS);
                        } catch (TimeoutException timeout) {
                            cancelBackend(reconcilerPid);
                            try {
                                reconcile.get(10, TimeUnit.SECONDS);
                            } catch (Exception | Error cleanupError) {
                                if (failure != null) {
                                    failure.addSuppressed(cleanupError);
                                } else {
                                    throw cleanupError;
                                }
                            }
                        } catch (Exception | Error cleanupError) {
                            if (failure != null) {
                                failure.addSuppressed(cleanupError);
                            } else {
                                throw cleanupError;
                            }
                        }
                    }
                }
            }
        }

        ShardTotals shards = shardTotals(runId);
        assertTrue(shards.hasBaseline(), "reconciliation restored the baseline shard");
        assertEquals(1L, shards.shardCount(),
                "reconciliation leaves one baseline shard");
        assertEquals(2L, shards.completedChunks(),
                "the committed in-flight completion is included exactly once");
        assertEquals(5L, shards.rowsAffected());
        assertEquals(2L, runProgress(runId).getCompletedChunks());
        assertEquals(5L, runProgress(runId).getTotalRowsAffected());
    }
}
