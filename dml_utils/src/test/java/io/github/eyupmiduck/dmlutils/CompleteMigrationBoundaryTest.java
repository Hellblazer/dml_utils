package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.complete_migration_boundary}: it validates the
 * start timestamp and row count, records the boundary completion and increments
 * the current worker's progress shard, leaves the shared migration_run row
 * untouched per chunk, and clamps a caller-supplied future timestamp so it
 * cannot violate the boundary's time-order check and roll back an
 * already-executed chunk.
 */
class CompleteMigrationBoundaryTest extends PostgresTestBase {

    /**
     * Empties the fixture and the migration metadata between tests.
     */
    @BeforeEach
    void reset() {
        resetRunsAndBigint();
    }

    /**
     * A NULL started_at is rejected before the update, with a parameter error
     * rather than a bare check-constraint violation.
     */
    @Test
    void rejectsANullStartedAt() {
        seedBigint(1, 2, 3);
        long runId = populate();

        assertDomainViolation(() -> Routines.completeMigrationBoundary(
                dsl.configuration(), runId, 0L, null, 0L));
    }

    /**
     * A NULL row count is rejected before the update.
     */
    @Test
    void rejectsANullRowsAffected() {
        seedBigint(1, 2, 3);
        long runId = populate();

        assertDomainViolation(() -> Routines.completeMigrationBoundary(
                dsl.configuration(), runId, 0L, OffsetDateTime.now(), null));
    }

    /**
     * A negative row count is rejected before the update.
     */
    @Test
    void rejectsANegativeRowsAffected() {
        seedBigint(1, 2, 3);
        long runId = populate();

        assertDomainViolation(() -> Routines.completeMigrationBoundary(
                dsl.configuration(), runId, 0L, OffsetDateTime.now(), -1L));
    }

    /**
     * A NULL run id or boundary number is rejected by its domain before the
     * completion protocol runs, so a caller argument bug is not reported as the
     * P0C02 protocol failure.
     */
    @Test
    void rejectsNullRunIdAndBoundaryNo() {
        seedBigint(1, 2, 3);
        long runId = populate();

        assertDomainViolation(() -> Routines.completeMigrationBoundary(
                dsl.configuration(), null, 0L, OffsetDateTime.now(), 0L));
        assertDomainViolation(() -> Routines.completeMigrationBoundary(
                dsl.configuration(), runId, null, OffsetDateTime.now(), 0L));
    }

    /**
     * Completing a boundary that was cancelled is the same completion-protocol
     * failure as completing one twice, and does not change any progress shard.
     */
    @Test
    void rejectsACompletedCancelledBoundary() {
        seedBigint(1, 2, 3);
        long runId = populate();
        dsl.update(MIGRATION_BOUNDARY)
                .set(MIGRATION_BOUNDARY.CANCELLED_AT, OffsetDateTime.now())
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                .execute();

        assertSqlState("P0C02", () -> Routines.completeMigrationBoundary(
                dsl.configuration(), runId, 0L, OffsetDateTime.now(), 0L));

        ShardTotals shards = shardTotals(runId);
        assertTrue(shards.hasBaseline(), "the run keeps its baseline shard");
        assertEquals(1L, shards.shardCount(),
                "a cancelled boundary does not create a worker shard");
        assertEquals(0L, shards.completedChunks(),
                "a cancelled boundary does not increment a progress shard");
        assertEquals(0L, shards.rowsAffected(),
                "a cancelled boundary does not record rows in a progress shard");
    }

    /**
     * A second completion of the same boundary raises P0C02 and leaves both the
     * recorded row count and the worker shard unchanged, so the combined
     * boundary/shard statement never double-counts.
     */
    @Test
    void rejectsASecondCompletionWithoutChangingTheShard() {
        seedBigint(1, 2, 3);
        long runId = populate();
        Routines.completeMigrationBoundary(dsl.configuration(), runId, 0L,
                OffsetDateTime.now(), 3L);

        assertSqlState("P0C02", () -> Routines.completeMigrationBoundary(
                dsl.configuration(), runId, 0L, OffsetDateTime.now(), 7L));

        ShardTotals shards = shardTotals(runId);
        assertEquals(1L, shards.completedChunks(), "the shard increments once");
        assertEquals(3L, shards.rowsAffected(), "the second call must not add rows");
        assertEquals(3L, dsl.select(MIGRATION_BOUNDARY.ROWS_AFFECTED)
                        .from(MIGRATION_BOUNDARY)
                        .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                        .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                        .fetchOne(MIGRATION_BOUNDARY.ROWS_AFFECTED),
                "the boundary keeps the first recorded count");
    }

    /**
     * A future started_at is clamped to the completion timestamp, so the
     * boundary completes, only the worker's own progress shard advances, and the
     * shared migration_run counters stay untouched until finalization.
     */
    @Test
    void clampsAFutureStartedAtToTheCompletionTime() {
        seedBigint(1, 2, 3);
        long runId = populate();
        ShardTotals before = shardTotals(runId);
        assertTrue(before.hasBaseline(), "a new run starts with its baseline shard");
        assertEquals(0L, before.rowsAffected());

        Routines.completeMigrationBoundary(dsl.configuration(), runId, 0L,
                OffsetDateTime.now().plusHours(1), 3L);

        MigrationBoundaryRecord boundary = dsl.selectFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                .fetchOne();
        assertNotNull(boundary, "the completed boundary must exist");
        assertNotNull(boundary.getCompletedAt(), "the boundary should be completed");
        assertEquals(boundary.getCompletedAt(), boundary.getStartedAt(),
                "a future started_at is clamped to the completion time");
        assertEquals(3L, boundary.getRowsAffected(), "the row count is recorded");

        ShardTotals shards = shardTotals(runId);
        assertTrue(shards.hasBaseline(), "the baseline shard stays");
        assertEquals(1L, shards.completedChunks(),
                "the completion increments the current worker's shard");
        assertEquals(3L, shards.rowsAffected(),
                "the shard records the completed chunk's rows");

        assertEquals(0L, dsl.select(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED)
                        .from(MIGRATION_RUN)
                        .where(MIGRATION_RUN.RUN_ID.eq(runId))
                        .fetchOne(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED),
                "chunk completion must not update the shared run counter");
        assertEquals(0L, dsl.select(MIGRATION_RUN.TOTAL_ROWS_AFFECTED)
                        .from(MIGRATION_RUN)
                        .where(MIGRATION_RUN.RUN_ID.eq(runId))
                        .fetchOne(MIGRATION_RUN.TOTAL_ROWS_AFFECTED),
                "chunk completion must not update the shared run row count");
    }

    private long populate() {
        return Routines.populateMigrationBoundaries(dsl.configuration(),
                TEST_BIGINT.getSchema().getName(), TEST_BIGINT.getName(),
                uniqueLabel("complete-boundary"), "SELECT 1", 2, 1,
                ChunkingStrategy.primary_key, "t", 0, null, false, 3, 1000, true);
    }
}
