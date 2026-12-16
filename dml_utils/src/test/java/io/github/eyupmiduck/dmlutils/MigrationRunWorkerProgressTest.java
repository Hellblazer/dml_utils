package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.MigrationRunProgressRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.MigrationRunSummaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRunWorkerProgress.MIGRATION_RUN_WORKER_PROGRESS;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the boundary-authoritative progress protocol: new runs get a
 * zero-valued reconciliation/baseline shard, chunk completions increment only
 * the current worker's shard without touching the shared {@code migration_run}
 * row, progress and summary aggregate shards or reconcile from authoritative
 * completed chunk-start boundaries, finalization writes exact boundary-derived
 * totals and replaces stale shards atomically, and archive/delete cleanup
 * removes shards by cascade.
 */
class MigrationRunWorkerProgressTest extends PostgresTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";

    /**
     * Resets the migration metadata and bigint fixture between tests.
     */
    @BeforeEach
    void reset() {
        resetRunsAndBigint();
    }

    /**
     * A new run starts with a zero baseline shard. Completions from two distinct
     * backends create and increment distinct worker shards, repeated completions
     * on one backend accumulate there, duplicates fail without double counting,
     * and the shared migration_run row is never updated per chunk.
     *
     * @throws SQLException if a test connection fails
     */
    @Test
    void completionUpdatesOnlyTheCurrentWorkerShardAndNeverTheRunRow() throws SQLException {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("shard-write");
        long runId = populateSingleRelation(label, TEMPLATE, 1);

        ShardTotals initial = shardTotals(runId);
        assertTrue(initial.hasBaseline(), "a new run has its baseline shard");
        assertEquals(1L, initial.shardCount(), "only the baseline shard exists initially");
        assertEquals(0L, initial.completedChunks());
        assertEquals(0L, initial.rowsAffected());
        MigrationRunRecord before = migrationRun(runId);
        assertEquals(0L, before.getTotalChunksCompleted());
        assertEquals(0L, before.getTotalRowsAffected());
        OffsetDateTime runUpdatedAt = before.getUpdatedAt();

        try (Connection firstConnection = openTestConnection();
             Connection secondConnection = openTestConnection()) {
            firstConnection.setAutoCommit(true);
            secondConnection.setAutoCommit(true);
            int firstPid = backendPid(firstConnection);
            int secondPid = backendPid(secondConnection);
            assertTrue(firstPid != secondPid,
                    "two live test connections must have distinct backend PIDs");

            completeBoundaryOn(firstConnection, runId, 0L, 2L);
            completeBoundaryOn(firstConnection, runId, 1L, 3L);
            ShardTotals afterFirst = shardTotals(runId);
            assertEquals(2L, afterFirst.completedChunks(),
                    "two completions accumulate in the first worker's shard");
            assertEquals(5L, afterFirst.rowsAffected());
            assertEquals(2L, afterFirst.shardCount(),
                    "the baseline plus one worker shard exist");
            assertEquals(2L, shardCompletedChunks(runId, firstPid));
            assertEquals(5L, shardRowsAffected(runId, firstPid));
            assertEquals(0L, shardCompletedChunks(runId, 0));

            completeBoundaryOn(secondConnection, runId, 2L, 4L);
            ShardTotals afterSecond = shardTotals(runId);
            assertEquals(3L, afterSecond.completedChunks());
            assertEquals(9L, afterSecond.rowsAffected());
            assertEquals(3L, afterSecond.shardCount(),
                    "a second worker PID gets its own shard");
            assertEquals(2L, shardCompletedChunks(runId, firstPid),
                    "the second worker must not change the first worker's shard");
            assertEquals(5L, shardRowsAffected(runId, firstPid));
            assertEquals(1L, shardCompletedChunks(runId, secondPid));
            assertEquals(4L, shardRowsAffected(runId, secondPid));
            assertEquals(0L, shardCompletedChunks(runId, 0),
                    "real completions never modify the baseline shard");

            MigrationRunRecord row = migrationRun(runId);
            assertEquals(0L, row.getTotalChunksCompleted(),
                    "chunk completion does not update the shared run counter");
            assertEquals(0L, row.getTotalRowsAffected(),
                    "chunk completion does not update the shared run row count");
            assertEquals(runUpdatedAt, row.getUpdatedAt(),
                    "chunk completion does not update the shared migration_run row");

            assertSqlState("P0C02", () -> completeBoundaryOn(firstConnection, runId, 0L, 7L));
            ShardTotals afterDuplicate = shardTotals(runId);
            assertEquals(3L, afterDuplicate.completedChunks(),
                    "a duplicate completion does not double count");
            assertEquals(9L, afterDuplicate.rowsAffected(),
                    "a duplicate completion does not change row totals");
            assertEquals(runUpdatedAt, migrationRun(runId).getUpdatedAt(),
                    "a failed duplicate completion leaves the run row untouched");
        }
    }

    /**
     * Progress and summary read the shard aggregate while a run has its baseline
     * shard, fall back to exact completed chunk-start boundaries when the shard
     * state is untrusted (legacy, missing or stale shards), and report the exact
     * totals after reconciliating a legacy run.
     *
     * @throws SQLException if a test connection fails
     */
    @Test
    void progressAndSummaryUseShardsAndReconcileUntrustedStateFromBoundaries()
            throws SQLException {
        seedBigint(1, 2, 3, 4, 5, 6);
        String label = uniqueLabel("progress-reconcile");
        long runId = populateSingleRelation(label, TEMPLATE, 2);

        try (Connection firstConnection = openTestConnection();
             Connection secondConnection = openTestConnection()) {
            firstConnection.setAutoCommit(true);
            secondConnection.setAutoCommit(true);
            completeBoundaryOn(firstConnection, runId, 0L, 2L);
            completeBoundaryOn(secondConnection, runId, 1L, 4L);
        }

        MigrationRunProgressRecord active = progress(runId);
        assertEquals("active", active.getStatus());
        assertEquals(2L, active.getCompletedChunks(),
                "progress sums the worker shards");
        assertEquals(1L, active.getRemainingChunks());
        assertEquals(6L, active.getTotalRowsAffected());
        assertEquals(2L, summary(label).getTotalChunksCompleted(),
                "summary sums the worker shards");

        // Remove the baseline and corrupt a worker shard: the run is now
        // untrusted (legacy/missing/stale state) and progress/summary must derive
        // exact totals from completed chunk-start boundaries instead.
        dsl.deleteFrom(MIGRATION_RUN_WORKER_PROGRESS)
                .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                .and(MIGRATION_RUN_WORKER_PROGRESS.WORKER_PID.eq(0))
                .execute();
        dsl.update(MIGRATION_RUN_WORKER_PROGRESS)
                .set(MIGRATION_RUN_WORKER_PROGRESS.COMPLETED_CHUNKS, 99L)
                .set(MIGRATION_RUN_WORKER_PROGRESS.ROWS_AFFECTED, 999L)
                .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                .and(MIGRATION_RUN_WORKER_PROGRESS.WORKER_PID.ne(0))
                .execute();
        ShardTotals untrusted = shardTotals(runId);
        assertEquals(false, untrusted.hasBaseline(),
                "the baseline shard is absent in the simulated legacy state");
        assertTrue(untrusted.completedChunks() > 2L,
                "the stale worker rows really disagree with the boundaries");

        MigrationRunProgressRecord reconciled = progress(runId);
        assertEquals(2L, reconciled.getCompletedChunks(),
                "progress ignores stale shards and derives from boundaries");
        assertEquals(6L, reconciled.getTotalRowsAffected(),
                "progress derives exact rows from boundaries");
        assertEquals(2L, summary(label).getTotalChunksCompleted(),
                "summary derives exact completed chunks from boundaries");

        // Reconcile: the baseline shard is backfilled from boundaries and every
        // stale/partial worker shard is replaced.
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .reconcileMigrationRunProgress(dsl.configuration(), runId);
        ShardTotals backfilled = shardTotals(runId);
        assertTrue(backfilled.hasBaseline());
        assertEquals(1L, backfilled.shardCount(),
                "reconciliation replaces stale shards with one exact baseline row");
        assertEquals(2L, backfilled.completedChunks());
        assertEquals(6L, backfilled.rowsAffected());
        assertEquals(2L, progress(runId).getCompletedChunks());

        // New completions add to the baseline without double counting.
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationBoundary(dsl.configuration(), runId, 2L,
                        OffsetDateTime.now(), 8L);
        ShardTotals resumed = shardTotals(runId);
        assertEquals(2L, resumed.shardCount());
        assertEquals(3L, resumed.completedChunks());
        assertEquals(14L, resumed.rowsAffected());
        MigrationRunProgressRecord completedProgress = progress(runId);
        assertEquals(3L, completedProgress.getCompletedChunks());
        assertEquals(14L, completedProgress.getTotalRowsAffected());
        assertEquals(3L, summary(label).getTotalChunksCompleted());

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationRun(dsl.configuration(), runId);
        MigrationRunRecord finalized = migrationRun(runId);
        assertEquals(3L, finalized.getTotalChunksCompleted());
        assertEquals(14L, finalized.getTotalRowsAffected());

        // Inconsistent finalized metadata falls back to the authoritative
        // boundaries rather than reporting a wrong row total.
        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.TOTAL_ROWS_AFFECTED, 0L)
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .execute();
        assertEquals(14L, progress(runId).getTotalRowsAffected(),
                "progress ignores a finalized metadata counter that disagrees with shards");
        assertEquals(3L, summary(label).getTotalChunksCompleted());
    }

    /**
     * Rolling back a transaction that completed a boundary rolls back the shard
     * increment and boundary completion together; a later completion succeeds
     * exactly once.
     */
    @Test
    void rollbackLeavesTheBoundaryPendingAndShardUnchanged() throws SQLException {
        seedBigint(1, 2);
        String label = uniqueLabel("complete-rollback");
        long runId = populateSingleRelation(label, TEMPLATE, 1);
        ShardTotals before = shardTotals(runId);

        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(false);
            DSLContext context = DSL.using(connection, SQLDialect.POSTGRES);
            io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                    .completeMigrationBoundary(context.configuration(), runId, 0L,
                            OffsetDateTime.now(), 3L);
            assertNotNull(context.select(MIGRATION_BOUNDARY.COMPLETED_AT)
                    .from(MIGRATION_BOUNDARY)
                    .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                    .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                    .fetchOne(MIGRATION_BOUNDARY.COMPLETED_AT),
                    "the boundary is completed inside the transaction");
            assertEquals(1, context.fetchCount(MIGRATION_RUN_WORKER_PROGRESS,
                            MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId)
                                    .and(MIGRATION_RUN_WORKER_PROGRESS.WORKER_PID.ne(0))),
                    "the worker shard increment is visible inside the transaction");
            connection.rollback();
        }

        assertFalse(boundaryCompleted(runId, 0L),
                "rolling back the chunk transaction leaves the boundary pending");
        ShardTotals afterRollback = shardTotals(runId);
        assertEquals(before.completedChunks(), afterRollback.completedChunks());
        assertEquals(before.rowsAffected(), afterRollback.rowsAffected());
        assertEquals(before.shardCount(), afterRollback.shardCount());

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationBoundary(dsl.configuration(), runId, 0L,
                        OffsetDateTime.now(), 3L);
        ShardTotals completed = shardTotals(runId);
        assertEquals(1L, completed.completedChunks());
        assertEquals(3L, completed.rowsAffected());
        assertTrue(boundaryCompleted(runId, 0L));
    }

    /**
     * Finalization derives exact totals from completed chunk-start boundaries
     * even when run counters and worker shards are stale, writes them atomically
     * with {@code completed_at}, replaces every shard with one exact baseline
     * row, and is idempotent.
     */
    @Test
    void finalizationWritesExactBoundaryTotalsAndReplacesStaleShards() {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("finalize-exact");
        long runId = populateSingleRelation(label, TEMPLATE, 1);
        for (long boundaryNo = 0L; boundaryNo < 4L; boundaryNo++) {
            io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                    .completeMigrationBoundary(dsl.configuration(), runId, boundaryNo,
                            OffsetDateTime.now(), boundaryNo + 2L);
        }
        assertEquals(4L, completedChunkStarts(runId));
        assertEquals(14L, completedChunkStartRows(runId),
                "the boundaries record rows 2, 3, 4 and 5");

        // Make both the legacy counters and the shards stale while staying inside
        // the table constraints.
        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED, 2L)
                .set(MIGRATION_RUN.TOTAL_ROWS_AFFECTED, 1L)
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .execute();
        dsl.update(MIGRATION_RUN_WORKER_PROGRESS)
                .set(MIGRATION_RUN_WORKER_PROGRESS.COMPLETED_CHUNKS, 1L)
                .set(MIGRATION_RUN_WORKER_PROGRESS.ROWS_AFFECTED, 1L)
                .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                .and(MIGRATION_RUN_WORKER_PROGRESS.WORKER_PID.ne(0))
                .execute();

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationRun(dsl.configuration(), runId);

        MigrationRunRecord run = migrationRun(runId);
        assertNotNull(run.getCompletedAt(), "the run completes");
        assertEquals(4L, run.getTotalChunksCompleted(),
                "finalization writes the exact completed-chunk total");
        assertEquals(14L, run.getTotalRowsAffected(),
                "finalization writes the exact rows-affected total");
        OffsetDateTime completedAt = run.getCompletedAt();

        ShardTotals shards = shardTotals(runId);
        assertTrue(shards.hasBaseline());
        assertEquals(1L, shards.shardCount(),
                "finalization replaces all worker shards with one reconciliation shard");
        assertEquals(4L, shards.completedChunks());
        assertEquals(14L, shards.rowsAffected());
        assertEquals(4L, progress(runId).getCompletedChunks());
        assertEquals(14L, progress(runId).getTotalRowsAffected());
        assertEquals(4L, summary(label).getTotalChunksCompleted());

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationRun(dsl.configuration(), runId);
        MigrationRunRecord again = migrationRun(runId);
        assertEquals(completedAt, again.getCompletedAt(),
                "a second finalization is idempotent");
        assertEquals(4L, shardTotals(runId).completedChunks());
        assertEquals(14L, shardTotals(runId).rowsAffected());
    }

    /**
     * Archive and delete cascades remove progress shards, while archived
     * cancelled runs keep exact progress readable until deletion.
     */
    @Test
    void archiveAndDeleteRemoveShardsWithoutChangingCancelledProgress() throws SQLException {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("shard-cleanup");
        long runId = populateSingleRelation(label, TEMPLATE, 1);

        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(true);
            completeBoundaryOn(connection, runId, 0L, 3L);
        }
        assertEquals(runId, Routines.cancelMigrationRun(dsl.configuration(), label));
        MigrationRunProgressRecord cancelled = progress(runId);
        assertEquals("cancelled", cancelled.getStatus());
        assertEquals(1L, cancelled.getCompletedChunks());
        assertEquals(3L, cancelled.getTotalRowsAffected());
        assertEquals(1L, summary(label).getTotalChunksCompleted());

        assertEquals(runId, Routines.archiveMigrationRun(dsl.configuration(), label));
        assertEquals("archived", progress(runId).getStatus());
        assertEquals(1L, progress(runId).getCompletedChunks());
        assertTrue(shardTotals(runId).shardCount() > 0,
                "archiving keeps the shards readable");

        assertEquals(1L, Routines.deleteArchivedMigrationRuns(
                dsl.configuration(), label, 1000));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN_WORKER_PROGRESS,
                        MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId)),
                "deleting the archived run cascades to its progress shards");
    }

    /**
     * Resuming a simulated legacy run backfills its baseline shard from
     * completed boundaries; subsequent completions add without double counting
     * and finalization writes exact totals.
     */
    @Test
    void resumeBackfillsALegacyRunAndFinalizationIsExact() {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("legacy-resume");
        long runId = populateSingleRelation(label, TEMPLATE, 2);
        // Simulate a run created and partly processed by the previous release:
        // boundary 0 completed, run counters advanced, no shard rows exist.
        dsl.update(MIGRATION_BOUNDARY)
                .set(MIGRATION_BOUNDARY.STARTED_AT, OffsetDateTime.now().minusMinutes(1))
                .set(MIGRATION_BOUNDARY.COMPLETED_AT, OffsetDateTime.now().minusSeconds(30))
                .set(MIGRATION_BOUNDARY.ROWS_AFFECTED, 2L)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                .execute();
        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED, 1L)
                .set(MIGRATION_RUN.TOTAL_ROWS_AFFECTED, 2L)
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .execute();
        dsl.deleteFrom(MIGRATION_RUN_WORKER_PROGRESS)
                .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                .execute();
        assertEquals(false, shardTotals(runId).hasBaseline(),
                "the simulated legacy run has no progress baseline");

        assertEquals(1L, progress(runId).getCompletedChunks(),
                "legacy progress derives from completed boundaries");
        assertEquals(2L, progress(runId).getTotalRowsAffected());
        assertEquals(1L, summary(label).getTotalChunksCompleted());

        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.PAUSED_AT, OffsetDateTime.now())
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .execute();
        assertEquals(runId, Routines.resumeMigrationRun(dsl.configuration(), label));
        ShardTotals reconciled = shardTotals(runId);
        assertTrue(reconciled.hasBaseline(),
                "resume backfills the legacy baseline shard");
        assertEquals(1L, reconciled.shardCount());
        assertEquals(1L, reconciled.completedChunks());
        assertEquals(2L, reconciled.rowsAffected());

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationBoundary(dsl.configuration(), runId, 1L,
                        OffsetDateTime.now(), 2L);
        ShardTotals afterNext = shardTotals(runId);
        assertEquals(2L, afterNext.shardCount());
        assertEquals(2L, afterNext.completedChunks(),
                "the new completion adds to the backfilled baseline once");
        assertEquals(4L, afterNext.rowsAffected());

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationRun(dsl.configuration(), runId);
        MigrationRunRecord finalized = migrationRun(runId);
        assertNotNull(finalized.getCompletedAt());
        assertEquals(2L, finalized.getTotalChunksCompleted());
        assertEquals(4L, finalized.getTotalRowsAffected());
        assertEquals(1L, shardTotals(runId).shardCount(),
                "finalization collapses the shards to one exact baseline row");
        assertEquals(2L, progress(runId).getCompletedChunks());
        assertEquals(4L, progress(runId).getTotalRowsAffected());
        assertRunConsistent(runId);
    }

    /**
     * The coordinator reconciles a legacy run before launching workers, then
     * completes and finalizes it with exact boundary-derived totals.
     */
    @Test
    void coordinatorReconcilesALegacyRunBeforeProcessing() {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("legacy-coordinator");
        long runId = populateSingleRelation(label, TEMPLATE, 2);
        dsl.update(MIGRATION_BOUNDARY)
                .set(MIGRATION_BOUNDARY.STARTED_AT, OffsetDateTime.now().minusMinutes(1))
                .set(MIGRATION_BOUNDARY.COMPLETED_AT, OffsetDateTime.now().minusSeconds(30))
                .set(MIGRATION_BOUNDARY.ROWS_AFFECTED, 2L)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                .execute();
        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED, 1L)
                .set(MIGRATION_RUN.TOTAL_ROWS_AFFECTED, 2L)
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .execute();
        dsl.deleteFrom(MIGRATION_RUN_WORKER_PROGRESS)
                .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                .execute();

        Routines.runMigrationChunks(dsl.configuration(), TEMPLATE,
                TEST_BIGINT.getSchema().getName(), TEST_BIGINT.getName(), label,
                2, 1, "t", ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);

        MigrationRunRecord finalized = migrationRun(runId);
        assertNotNull(finalized.getCompletedAt(), "the coordinator completes the run");
        assertEquals(2L, finalized.getTotalChunksCompleted());
        assertEquals(4L, finalized.getTotalRowsAffected());
        ShardTotals shards = shardTotals(runId);
        assertEquals(1L, shards.shardCount(),
                "the finalized run has one exact reconciliation shard");
        assertEquals(2L, shards.completedChunks());
        assertEquals(4L, shards.rowsAffected());
        assertNull(progress(runId).getPausedAt());
        assertEquals(2L, progress(runId).getCompletedChunks());
        assertRunConsistent(runId);
    }

    private MigrationRunProgressRecord progress(long runId) {
        return io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                .migrationRunProgress(dsl.configuration(), runId).getFirst();
    }

    private MigrationRunSummaryRecord summary(String label) {
        return Routines.migrationRunSummary(dsl.configuration(), label).getFirst();
    }

    private void completeBoundaryOn(Connection connection, long runId,
                                    long boundaryNo, long rowsAffected) {
        DSLContext context = DSL.using(connection, SQLDialect.POSTGRES);
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .completeMigrationBoundary(context.configuration(), runId, boundaryNo,
                        OffsetDateTime.now(), rowsAffected);
    }

    private long shardCompletedChunks(long runId, int workerPid) {
        return shardValue(runId, workerPid, true);
    }

    private long shardRowsAffected(long runId, int workerPid) {
        return shardValue(runId, workerPid, false);
    }

    private long shardValue(long runId, int workerPid, boolean completedChunks) {
        var field = completedChunks
                ? MIGRATION_RUN_WORKER_PROGRESS.COMPLETED_CHUNKS
                : MIGRATION_RUN_WORKER_PROGRESS.ROWS_AFFECTED;
        Long value = dsl.select(field)
                .from(MIGRATION_RUN_WORKER_PROGRESS)
                .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                .and(MIGRATION_RUN_WORKER_PROGRESS.WORKER_PID.eq(workerPid))
                .fetchOne(field);
        return value == null ? 0L : value;
    }
}
