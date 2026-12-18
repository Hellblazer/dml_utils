package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.complete_migration_run}: it completes a run only
 * once its boundaries are calculated and every chunk is complete, clears a pause
 * in the same update, is idempotent, leaves a cancelled run unchanged, and
 * rejects a NULL run id.
 */
class CompleteMigrationRunTest extends PartitionTestBase {

    /**
     * Empties the migration metadata and both driving fixtures between tests.
     */
    @BeforeEach
    void reset() {
        resetRunsBigintAndRange();
    }

    /**
     * A single-relation run whose boundaries are calculated completes once every
     * chunk has completed, and a completed run keeps its original timestamp on a
     * second call.
     */
    @Test
    void completesACalculatedRunAndIsIdempotent() {
        seedBigint(1, 2, 3);
        long runId = populateSingleRelationWithLabelPrefix("complete-run", 1);
        completeEveryChunk(runId);

        Routines.completeMigrationRun(dsl.configuration(), runId);

        MigrationRunRecord run = migrationRun(runId);
        assertNotNull(run.getCompletedAt(), "every chunk is complete, so the run completes");
        OffsetDateTime completedAt = run.getCompletedAt();

        Routines.completeMigrationRun(dsl.configuration(), runId);

        assertEquals(completedAt, migrationRun(runId).getCompletedAt(),
                "a second call must not move the completion timestamp");
    }

    /**
     * A partition-wise run is committed by phase 1 with total_chunks = 0 and no
     * boundaries_calculated_at milestone, so completion must wait for the boundary
     * calculation instead of treating 0 completed of 0 chunks as done.
     */
    @Test
    void doesNotCompleteARunBeforeItsBoundariesAreCalculated() {
        long runId = populatePartitionWise(uniqueLabel("complete-calculating"),
                PARTITIONED_RANGE, "SELECT 1", ChunkingStrategy.primary_key, 2, null);

        Routines.completeMigrationRun(dsl.configuration(), runId);

        MigrationRunRecord run = migrationRun(runId);
        assertNull(run.getCompletedAt(), "a still-calculating run must not complete");
        assertNull(run.getBoundariesCalculatedAt(), "the manifest-only phase has no milestone");
        assertEquals(0L, run.getTotalChunks(), "no boundaries are calculated yet");
    }

    /**
     * A cancelled run is terminal and is left untouched by completion.
     */
    @Test
    void leavesACancelledRunUnchanged() {
        seedBigint(1, 2, 3);
        long runId = populateSingleRelationWithLabelPrefix("complete-run", 1);
        completeEveryChunk(runId);
        Routines.markMigrationRunCancelled(dsl.configuration(), runId);

        Routines.completeMigrationRun(dsl.configuration(), runId);

        MigrationRunRecord run = migrationRun(runId);
        assertNull(run.getCompletedAt(), "a cancelled run must not complete");
        assertNotNull(run.getCancelledAt(), "the cancellation is kept");
    }

    /**
     * Completion clears a pause in the same update, so a paused-but-finished run
     * ends up terminal with no pause flag.
     */
    @Test
    void clearsAPauseOnCompletion() {
        seedBigint(1, 2, 3);
        long runId = populateSingleRelationWithLabelPrefix("complete-run", 1);
        completeEveryChunk(runId);
        assertEquals(1, dsl.update(MIGRATION_RUN)
                        .set(MIGRATION_RUN.PAUSED_AT, OffsetDateTime.now())
                        .where(MIGRATION_RUN.RUN_ID.eq(runId))
                        .execute(),
                "the fixture must record a pause before completion");

        Routines.completeMigrationRun(dsl.configuration(), runId);

        MigrationRunRecord run = migrationRun(runId);
        assertNotNull(run.getCompletedAt(), "the finished run completes");
        assertNull(run.getPausedAt(), "completion clears the pause flag");
    }

    /**
     * A NULL run id is a caller argument error, not a silent no-op.
     */
    @Test
    void rejectsANullRunId() {
        assertDomainViolation(
                () -> Routines.completeMigrationRun(dsl.configuration(), null));
    }

    /**
     * A fabricated completed counter covering total_chunks cannot substitute for
     * completed chunk boundaries: completion is rejected and the run stays open.
     */
    @Test
    void fabricatedCompletedCounterDoesNotSubstituteForChunkBoundaries() {
        seedBigint(1, 2, 3);
        long runId = populateSingleRelationWithLabelPrefix("complete-pending", 1);
        assertEquals(1, dsl.update(MIGRATION_RUN)
                        .set(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED, MIGRATION_RUN.TOTAL_CHUNKS)
                        .where(MIGRATION_RUN.RUN_ID.eq(runId))
                        .execute(),
                "the fixture must write the fabricated counter");

        Routines.completeMigrationRun(dsl.configuration(), runId);

        MigrationRunRecord run = migrationRun(runId);
        assertNull(run.getCompletedAt(),
                "the fabricated counter cannot complete a run with no completed chunk boundaries");
        assertEquals(0L, dsl.fetchCount(
                        io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY,
                        io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY
                                .RUN_ID.eq(runId)
                                .and(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY
                                        .COMPLETED_AT.isNotNull())),
                "the fixture still has no completed chunk boundaries");
    }


    private void completeEveryChunk(long runId) {
        assertTrue(totalChunks(runId) > 0, "the fixture should produce at least one chunk");
        int starts = (int) totalChunks(runId);
        var rows = boundaries(runId);
        for (int i = 0; i < starts; i++) {
            Routines.completeMigrationBoundary(dsl.configuration(), runId,
                    rows.get(i).getBoundaryNo(), OffsetDateTime.now(), 0L);
        }
        assertFalse(runCompleted(runId), "completing the boundaries alone must not complete the run");
    }

}
