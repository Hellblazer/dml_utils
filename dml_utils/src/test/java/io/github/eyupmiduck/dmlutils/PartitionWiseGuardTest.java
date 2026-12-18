package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunLeafRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the partition-wise boundary guards and calculation entry point: the
 * live-tree comparison for a renamed leaf, a rewritten blocks heap, a
 * single-relation run and a missing run, plus the calculation's rejection and
 * idempotence behaviour and the run lock key.
 */
class PartitionWiseGuardTest extends PartitionTestBase {

    private static final String SCHEMA = "dml_utils_fixtures";
    private static final String TABLE = "test_partitioned_range";
    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";

    /**
     * Empties the range fixture between tests.
     */
    @BeforeEach
    void reset() {
        dsl.truncate(TEST_PARTITIONED_RANGE).execute();
    }

    /**
     * A same-count identity change (a renamed leaf) is detected by the per-leaf
     * comparison, not only by a leaf-count change.
     */
    @Test
    void treeGuardRejectsARenamedLeaf() throws Exception {
        long runId = populate(TABLE, uniqueLabel("guard-rename"), 2,
                ChunkingStrategy.primary_key, true);

        executeAsOwner("ALTER TABLE " + SCHEMA + ".test_partitioned_range_mid"
                + " RENAME TO test_partitioned_range_mid_renamed");
        try {
            assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.assertMigrationTreeUnchanged(
                    dsl.configuration(), runId));
        } finally {
            if (relationExists("test_partitioned_range_mid_renamed")) {
                executeAsOwner("ALTER TABLE " + SCHEMA + ".test_partitioned_range_mid_renamed"
                        + " RENAME TO test_partitioned_range_mid");
            }
        }
    }

    /**
     * A leaf reattached with a different partition bound is detected by the
     * per-leaf bound comparison.
     */
    @Test
    void treeGuardRejectsAChangedBound() throws Exception {
        long runId = populate(TABLE, uniqueLabel("guard-bound"), 2,
                ChunkingStrategy.primary_key, true);

        try {
            executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE
                    + " DETACH PARTITION " + SCHEMA + ".test_partitioned_range_mid");
            executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE
                    + " ATTACH PARTITION " + SCHEMA + ".test_partitioned_range_mid"
                    + " FOR VALUES FROM (101) TO (200)");

            assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib
                    .Routines.assertMigrationTreeUnchanged(dsl.configuration(), runId));
        } finally {
            restoreMidPartition();
        }
    }

    /**
     * A leaf dropped and recreated with the same name and bound is detected by the
     * recorded OID.
     */
    @Test
    void treeGuardRejectsAReplacedLeaf() throws Exception {
        long runId = populate(TABLE, uniqueLabel("guard-replaced"), 2,
                ChunkingStrategy.primary_key, true);

        try {
            executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE
                    + " DETACH PARTITION " + SCHEMA + ".test_partitioned_range_mid");
            executeAsOwner("DROP TABLE " + SCHEMA + ".test_partitioned_range_mid");
            executeAsOwner("CREATE TABLE " + SCHEMA + ".test_partitioned_range_mid"
                    + " PARTITION OF " + SCHEMA + "." + TABLE
                    + " FOR VALUES FROM (100) TO (200)");
            // A recreated relation starts with no grants; the guard must then reach
            // the OID comparison rather than stopping at a missing privilege.
            executeAsOwner("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                    + SCHEMA + ".test_partitioned_range_mid TO "
                    + TEST_USER + ", dml_utils_caller");

            assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib
                    .Routines.assertMigrationTreeUnchanged(dsl.configuration(), runId));
        } finally {
            restoreMidPartition();
        }
    }

    /**
     * Recording an error never downgrades a calculated leaf, and an unknown ordinal
     * is a no-op.
     */
    @Test
    void leafErrorRecordingDoesNotDowngradeACalculatedLeaf() {
        dsl.insertInto(TEST_PARTITIONED_RANGE,
                        TEST_PARTITIONED_RANGE.ID, TEST_PARTITIONED_RANGE.PAYLOAD)
                .values(0L, "pending")
                .execute();
        long runId = populate(TABLE, uniqueLabel("guard-record-error"), 2,
                ChunkingStrategy.primary_key, true);
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .calculateMigrationRunBoundaries(dsl.configuration(), runId);

        MigrationRunLeafRecord before = firstLeaf(runId);
        assertEquals("calculated", before.getState());
        long boundaryCount = before.getBoundaryCount();

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.recordMigrationLeafError(
                dsl.configuration(), runId, before.getLeafOrdinal(), "XX000", "boom");
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.recordMigrationLeafError(
                dsl.configuration(), runId, 99, "XX000", "boom");

        MigrationRunLeafRecord after = firstLeaf(runId);
        assertEquals("calculated", after.getState());
        assertEquals(boundaryCount, after.getBoundaryCount());
        assertNull(after.getErrorSqlstate());
        assertNull(after.getErrorMessage());
    }

    /**
     * A failing leaf worker is recorded on the manifest with its SQLSTATE and
     * message, and the calculation re-raises the error without finalizing. A
     * dropped primary key is a change to the run's snapshotted key, so the leaf
     * fails closed with {@code 55000} rather than the resolver's {@code 22023}.
     */
    @Test
    void failingLeafIsRecordedOnTheManifest() throws Exception {
        dsl.insertInto(TEST_PARTITIONED_RANGE,
                        TEST_PARTITIONED_RANGE.ID, TEST_PARTITIONED_RANGE.PAYLOAD)
                .values(0L, "pending")
                .execute();
        long runId = populate(TABLE, uniqueLabel("guard-failed-leaf"), 1,
                ChunkingStrategy.primary_key, true);

        // The run exists, but without a parent primary key the leaf calculation
        // cannot re-read the snapshotted key and fails before appending a boundary.
        executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE
                + " DROP CONSTRAINT test_partitioned_range_pkey");
        try {
            assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib
                    .Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId));
        } finally {
            restoreRangePrimaryKey();
        }

        MigrationRunLeafRecord failed = firstLeaf(runId);
        assertEquals("failed", failed.getState());
        assertEquals("55000", failed.getErrorSqlstate());
        assertNotNull(failed.getErrorMessage());
        assertNull(failed.getCalculatedAt());
        assertEquals(0L, failed.getBoundaryCount());
        assertNull(migrationRun(runId).getBoundariesCalculatedAt());
        assertTrue(boundaries(runId).isEmpty());
    }

    /**
     * A primary key recreated with different columns between run creation and leaf
     * calculation no longer matches the run's snapshot, so the leaf fails closed
     * with {@code 55000} instead of packing starts against a different key.
     *
     * @throws Exception if the fixture key cannot be changed or restored
     */
    @Test
    void changedPrimaryKeyOrderFailsTheLeafClosed() throws Exception {
        dsl.insertInto(TEST_PARTITIONED_RANGE,
                        TEST_PARTITIONED_RANGE.ID, TEST_PARTITIONED_RANGE.PAYLOAD)
                .values(0L, "pending")
                .execute();
        long runId = populate(TABLE, uniqueLabel("guard-pk-order"), 2,
                ChunkingStrategy.primary_key, true);

        executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE
                + " DROP CONSTRAINT test_partitioned_range_pkey");
        try {
            executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE
                    + " ADD PRIMARY KEY (payload, id)");

            assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib
                    .Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId));
        } finally {
            restoreRangePrimaryKey();
        }

        MigrationRunLeafRecord failed = firstLeaf(runId);
        assertEquals("failed", failed.getState());
        assertEquals("55000", failed.getErrorSqlstate());
        assertNotNull(failed.getErrorMessage());
        assertNull(failed.getCalculatedAt());
        assertEquals(0L, failed.getBoundaryCount());
        assertNull(migrationRun(runId).getBoundariesCalculatedAt());
        assertTrue(boundaries(runId).isEmpty());
    }

    /**
     * The calculation stops without finalizing when the run is already cancelled.
     */
    @Test
    void calculationStopsForACancelledRun() {
        long runId = populate(TABLE, uniqueLabel("guard-cancelled"), 2,
                ChunkingStrategy.primary_key, true);
        io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.cancelMigrationRun(
                dsl.configuration(), migrationRun(runId).getLabel());

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .calculateMigrationRunBoundaries(dsl.configuration(), runId);

        assertNotNull(migrationRun(runId).getCancelledAt());
        assertNull(migrationRun(runId).getBoundariesCalculatedAt());
        assertTrue(boundaries(runId).isEmpty());
        for (MigrationRunLeafRecord leaf : leaves(runId)) {
            assertEquals("pending", leaf.getState());
        }
    }

    /**
     * A blocks leaf rewritten on disk is detected by the per-leaf filepath
     * comparison.
     */
    @Test
    void treeGuardRejectsAChangedBlocksFilepath() throws Exception {
        dsl.insertInto(TEST_PARTITIONED_RANGE,
                        TEST_PARTITIONED_RANGE.ID, TEST_PARTITIONED_RANGE.PAYLOAD)
                .values(0L, "pending")
                .execute();
        long runId = populate(TABLE, uniqueLabel("guard-filepath"), 1,
                ChunkingStrategy.blocks, true);

        MigrationRunLeafRecord leaf = firstLeaf(runId);
        assertEquals(leaf.getRelationFilepath(), liveFilepath(leaf.getLeafName()),
                "the manifest should record the leaf's current filepath");

        executeAsOwner("VACUUM FULL " + SCHEMA + ".test_partitioned_range_low");

        assertNotEquals(leaf.getRelationFilepath(), liveFilepath(leaf.getLeafName()),
                "VACUUM FULL should rewrite the heap");
        assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.assertMigrationTreeUnchanged(
                dsl.configuration(), runId));
    }

    /**
     * A single-relation run has no manifest, so the tree guard is a no-op; a
     * missing run is rejected.
     */
    @Test
    void treeGuardIsANoOpForASingleRelationRunAndRejectsAMissingRun() {
        long runId = populate("test_bigint", uniqueLabel("guard-plain"), 2,
                ChunkingStrategy.primary_key, false);

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.assertMigrationTreeUnchanged(dsl.configuration(), runId);
        assertSqlState("P0002", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.assertMigrationTreeUnchanged(
                dsl.configuration(), -1L));
    }

    /**
     * The calculation entry point rejects a missing run and a single-relation run.
     */
    @Test
    void calculationRejectsAMissingOrPlainRun() {
        assertSqlState("P0002", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.calculateMigrationRunBoundaries(
                dsl.configuration(), -1L));

        long plainRun = populate("test_bigint", uniqueLabel("calc-plain"), 2,
                ChunkingStrategy.primary_key, false);
        assertSqlState("22023", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.calculateMigrationRunBoundaries(
                dsl.configuration(), plainRun));
    }

    /**
     * Finalizing twice keeps one terminal boundary and the same total; the second
     * calculation call is a no-op.
     */
    @Test
    void calculationIsIdempotentAfterFinalization() {
        dsl.insertInto(TEST_PARTITIONED_RANGE,
                        TEST_PARTITIONED_RANGE.ID, TEST_PARTITIONED_RANGE.PAYLOAD)
                .values(0L, "pending")
                .execute();
        long runId = populate(TABLE, uniqueLabel("calc-idempotent"), 2,
                ChunkingStrategy.primary_key, true);

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId);
        List<String> before = boundarySnapshot(runId);
        long total = migrationRun(runId).getTotalChunks();
        assertFalse(before.isEmpty(), "the first calculation stores boundaries");

        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId);

        assertEquals(before, boundarySnapshot(runId),
                "a second calculation must not rewrite any boundary row");
        assertEquals(total, migrationRun(runId).getTotalChunks());
        assertNotNull(migrationRun(runId).getBoundariesCalculatedAt());
    }

    /**
     * The advisory-lock key is stable for a run and distinct between runs.
     */
    @Test
    void lockKeyIsStableAndRunSpecific() {
        long first = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.migrationRunCalculationLockKey(dsl.configuration(), 1L);
        long again = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.migrationRunCalculationLockKey(dsl.configuration(), 1L);
        long other = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.migrationRunCalculationLockKey(dsl.configuration(), 2L);

        assertEquals(first, again);
        assertNotEquals(first, other);
    }

    private long populate(String table, String label, int chunkSize, ChunkingStrategy chunkBy,
                          boolean partitionWise) {
        return io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .populateMigrationBoundaries(dsl.configuration(), SCHEMA, table, label, TEMPLATE,
                        chunkSize, 1, chunkBy, "t", 0, null, partitionWise, 3, 1000, true);
    }

    /**
     * Restores the range fixture's single-column primary key and payload
     * nullability after a test changed or dropped it.
     *
     * @throws Exception if the owner-side DDL fails
     */
    private void restoreRangePrimaryKey() throws Exception {
        executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE
                + " DROP CONSTRAINT IF EXISTS test_partitioned_range_pkey");
        executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE + " ADD PRIMARY KEY (id)");
        executeAsOwner("ALTER TABLE " + SCHEMA + "." + TABLE
                + " ALTER COLUMN payload DROP NOT NULL");
    }

    private String liveFilepath(String leafName) {
        return dsl.fetchOne("SELECT pg_catalog.pg_relation_filepath(?::regclass)",
                        SCHEMA + "." + leafName)
                .get(0, String.class);
    }


    /**
     * The first manifest leaf, with a descriptive failure if the manifest is
     * unexpectedly empty.
     *
     * @param runId the run id
     * @return the first leaf row
     */
    private MigrationRunLeafRecord firstLeaf(long runId) {
        List<MigrationRunLeafRecord> rows = leaves(runId);
        assertFalse(rows.isEmpty(), () -> "run " + runId + " has no manifest leaves");
        return rows.getFirst();
    }

    /**
     * A stable representation of every boundary row, so idempotence is compared
     * by content and not only by count.
     *
     * @param runId the run id
     * @return one string per boundary, in boundary order
     */
    private List<String> boundarySnapshot(long runId) {
        return boundaries(runId).stream()
                .map(boundary -> boundary.getBoundaryNo() + "|"
                        + java.util.Arrays.toString(boundary.getBoundaryId().getBigintValues()) + "|"
                        + boundary.getCompletedAt() + "|" + boundary.getCancelledAt())
                .toList();
    }
}
