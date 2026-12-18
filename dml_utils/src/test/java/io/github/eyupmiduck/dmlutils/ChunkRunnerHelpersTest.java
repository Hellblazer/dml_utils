package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationErrorRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the remaining chunk-runner helpers: partition preparation,
 * autonomous failure recording, and the cancellation-aware sleep helper.
 */
class ChunkRunnerHelpersTest extends PartitionTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";

    /**
     * Clears fixtures and metadata between tests.
     */
    @BeforeEach
    void reset() {
        resetRunsBigintAndRange();
    }

    /**
     * A NULL run id is rejected by the non-null bigint domain instead of silently
     * matching no row.
     */
    @Test
    void rejectsANullRunIdWhenPreparing() {
        assertDomainViolation(() -> Routines.preparePartitionWiseExecution(
                dsl.configuration(), null, "prepare-null"));
    }

    /**
     * Preparing a partition-wise run calculates and finalizes its boundaries and
     * checks the tree; a cancelled run returns false.
     */
    @Test
    void preparesPartitionWiseExecution() {
        insertRangeRows(0L, 1L, 200L);
        long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                PARTITION_SCHEMA, "test_partitioned_range", uniqueLabel("prepare"),
                TEMPLATE, 1, 1, ChunkingStrategy.primary_key, "t", 0, null, true, 3, 1000, true);

        assertTrue(Routines.preparePartitionWiseExecution(dsl.configuration(), runId,
                "prepare"));
        assertNotNull(migrationRun(runId).getBoundariesCalculatedAt());

        long cancelled = Routines.populateMigrationBoundaries(dsl.configuration(),
                PARTITION_SCHEMA, "test_partitioned_range", uniqueLabel("prepare-cancel"),
                TEMPLATE, 1, 1, ChunkingStrategy.primary_key, "t", 0, null, true, 3, 1000, true);
        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.CANCELLED_AT, OffsetDateTime.now())
                .where(MIGRATION_RUN.RUN_ID.eq(cancelled))
                .execute();

        assertFalse(Routines.preparePartitionWiseExecution(dsl.configuration(), cancelled,
                "prepare-cancel"));

        long pausedBefore = Routines.populateMigrationBoundaries(dsl.configuration(),
                PARTITION_SCHEMA, "test_partitioned_range", uniqueLabel("prepare-paused"),
                TEMPLATE, 1, 1, ChunkingStrategy.primary_key, "t", 0, null, true, 3, 1000, true);
        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.PAUSED_AT, OffsetDateTime.now())
                .where(MIGRATION_RUN.RUN_ID.eq(pausedBefore))
                .execute();
        assertFalse(Routines.preparePartitionWiseExecution(dsl.configuration(), pausedBefore,
                "prepare-paused"));
        assertNull(migrationRun(pausedBefore).getBoundariesCalculatedAt(),
                "a paused calculation does not finalize");

        long pausedAfter = Routines.populateMigrationBoundaries(dsl.configuration(),
                PARTITION_SCHEMA, "test_partitioned_range", uniqueLabel("prepare-paused-after"),
                TEMPLATE, 1, 1, ChunkingStrategy.primary_key, "t", 0, null, true, 3, 1000, true);
        assertTrue(Routines.preparePartitionWiseExecution(dsl.configuration(), pausedAfter,
                "prepare-paused-after"));
        assertNotNull(migrationRun(pausedAfter).getBoundariesCalculatedAt());
        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.PAUSED_AT, OffsetDateTime.now())
                .where(MIGRATION_RUN.RUN_ID.eq(pausedAfter))
                .execute();
        assertFalse(Routines.preparePartitionWiseExecution(dsl.configuration(), pausedAfter,
                "prepare-paused-after"));
    }

    /**
     * A worker failure is recorded as a migration_error row with the given
     * boundary, SQLSTATE and message. The caller (the coordinator's worker) runs
     * in its own transaction; this routine itself runs in the caller's.
     */
    @Test
    void recordsAWorkerFailure() {
        seedBigint(1, 2);
        long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                schema(TEST_BIGINT), name(TEST_BIGINT), uniqueLabel("record-failure"),
                TEMPLATE, 1, 1, ChunkingStrategy.primary_key, "t", 0, null, false, 3, 1000, true);

        Routines.recordMigrationWorkerFailure(dsl.configuration(), runId, 0L,
                "55000", "boom");

        MigrationErrorRecord error = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId))
                .fetchOne();
        assertNotNull(error);
        assertEquals(0L, error.getBoundaryNo());
        assertEquals("55000", error.getSqlstate());
        assertEquals("boom", error.getMessage());
    }

    /**
     * The throttle returns immediately for zero and reports a cancellation while
     * sleeping. Pause interruption is covered by the runner pause test.
     */
    @Test
    void sleepsAndReportsCancellation() {
        seedBigint(1, 2);
        long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                schema(TEST_BIGINT), name(TEST_BIGINT), uniqueLabel("sleep"),
                TEMPLATE, 1, 1, ChunkingStrategy.primary_key, "t", 0, null, false, 3, 1000, true);

        assertNull(Routines.sleepBetweenMigrationChunks(dsl.configuration(), runId, 0));

        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.CANCELLED_AT, OffsetDateTime.now())
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .execute();
        assertNotNull(Routines.sleepBetweenMigrationChunks(dsl.configuration(), runId, 0),
                "zero delay must still report an already-cancelled run");
        assertNotNull(Routines.sleepBetweenMigrationChunks(dsl.configuration(), runId, 10));
    }

    /**
     * A negative or NULL delay is rejected by the non-negative domain before the
     * loop, so it cannot silently behave like a zero-delay no-op.
     */
    @Test
    void rejectsANegativeOrNullSleep() {
        assertDomainViolation(() -> Routines.sleepBetweenMigrationChunks(
                dsl.configuration(), 1L, -1));
        assertDomainViolation(() -> Routines.sleepBetweenMigrationChunks(
                dsl.configuration(), 1L, null));
    }

    /**
     * A run row deleted through the supported path (archive, then delete the
     * archived terminal run) ends the sleep at the next slice instead of making
     * it loop on a vanished run.
     */
    @Test
    void sleepEndsWhenTheRunRowDisappears() {
        seedBigint(1, 2);
        String label = uniqueLabel("sleep-deleted");
        long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                schema(TEST_BIGINT), name(TEST_BIGINT), label,
                TEMPLATE, 1, 1, ChunkingStrategy.primary_key, "t", 0, null, false, 3, 1000, true);
        io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                .archiveMigrationRun(dsl.configuration(), label);
        assertEquals(1, io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                        .deleteArchivedMigrationRuns(dsl.configuration(), label, 1000),
                "the archived terminal run is deleted");

        long startedAt = System.nanoTime();
        assertNull(Routines.sleepBetweenMigrationChunks(dsl.configuration(), runId, 10_000));

        long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;
        assertTrue(elapsedMillis < 2_000,
                () -> "the sleep should stop at the first slice, took " + elapsedMillis + "ms");
    }

}
