package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.TerminalLeafForRun;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRunLeaf.MIGRATION_RUN_LEAF;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the terminal-boundary helpers: the last non-empty leaf and its
 * high-water arrays are returned, an all-empty run has none, and appending the
 * terminal checks the leaf identity, privilege and snapshot.
 */
class TerminalBoundaryHelpersTest extends PartitionTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";
    private static final String TABLE = "test_partitioned_range";

    /**
     * Empties the fixture and migration metadata between tests.
     */
    @BeforeEach
    void reset() {
        resetRunsAndRange();
    }

    /**
     * Appending the terminal writes one boundary after the starts and returns its
     * boundary number.
     */
    @Test
    void appendsTheTerminalBoundary() {
        insertRangeRows(0L, 1L, 2L, 200L, 201L, 202L);
        long runId = populatePartitionWise("terminal-helpers", TABLE, TEMPLATE, ChunkingStrategy.primary_key, 2, null);
        calculateAll(runId);
        TerminalLeafForRun terminal = Routines.terminalLeafForRun(
                dsl.configuration(), runId);

        long boundaryNo = Routines.appendTerminalBoundary(dsl.configuration(), runId,
                terminal.getOLeafOrdinal());

        assertEquals(4L, boundaryNo);
        MigrationBoundaryRecord boundary = dsl.selectFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(boundaryNo))
                .fetchOne();
        assertNotNull(boundary, () -> "no boundary " + boundaryNo + " for run " + runId);
        assertEquals(terminal.getOLeafOrdinal(), boundary.getLeafOrdinal());
        assertEquals(202L, boundary.getBoundaryId().getBigintValues()[0]);
    }

    /**
     * A missing snapshot, a leaf ordinal that is not in the manifest and a leaf
     * the caller cannot read are rejected.
     */
    @Test
    void rejectsMissingSnapshotLeafAndPrivilege() throws Exception {
        insertRangeRows(0L, 200L);
        long runId = populatePartitionWise("terminal-helpers", TABLE, TEMPLATE, ChunkingStrategy.primary_key, 1, null);
        calculateAll(runId);
        TerminalLeafForRun terminal = Routines.terminalLeafForRun(
                dsl.configuration(), runId);

        // The middle leaf is calculated but empty, so it is not the last
        // non-empty leaf and cannot carry the terminal boundary.
        assertSqlState("55000", () -> Routines.appendTerminalBoundary(
                dsl.configuration(), runId,
                leafOrdinal(runId, PARTITIONED_RANGE_MID)));
        assertSqlState("55000", () -> Routines.appendTerminalBoundary(
                dsl.configuration(), runId, 999));

        executeAsOwner("REVOKE SELECT ON " + PARTITION_SCHEMA
                + ".test_partitioned_range_high FROM " + TEST_USER + ", dml_utils_caller");
        try {
            assertSqlState("42501", () -> Routines.appendTerminalBoundary(
                    dsl.configuration(), runId, terminal.getOLeafOrdinal()));
        } finally {
            executeAsOwner("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                    + PARTITION_SCHEMA + ".test_partitioned_range_high TO "
                    + TEST_USER + ", dml_utils_caller");
        }

        // Null out the calculated terminal snapshot to exercise the snapshot guard
        // distinctly from the not-the-terminal-leaf guard. The table check couples
        // a calculated non-empty leaf to its snapshot and the trigger freezes the
        // snapshot, so temporarily lift both around the fixture update.
        var originalSnapshot = leaf(runId, terminal.getOLeafOrdinal()).getTerminalBoundaryId();
        executeAsOwner("ALTER TABLE dml_utils_data.migration_run_leaf"
                + " DISABLE TRIGGER migration_run_leaf_check");
        executeAsOwner("ALTER TABLE dml_utils_data.migration_run_leaf"
                + " DROP CONSTRAINT migration_run_leaf_terminal_check");
        try {
            assertEquals(1, dsl.update(MIGRATION_RUN_LEAF)
                            .set(MIGRATION_RUN_LEAF.TERMINAL_BOUNDARY_ID,
                                    (io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.udt.records.MigrationKeyRecord) null)
                            .where(MIGRATION_RUN_LEAF.RUN_ID.eq(runId))
                            .and(MIGRATION_RUN_LEAF.LEAF_ORDINAL.eq(terminal.getOLeafOrdinal()))
                            .execute());
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.appendTerminalBoundary(dsl.configuration(), runId,
                            terminal.getOLeafOrdinal()));
            assertEquals("55000", sqlState(failure));
            assertTrue(failure.getMessage().contains("has no terminal snapshot"),
                    () -> "the snapshot guard must reject the missing snapshot: "
                            + failure.getMessage());
        } finally {
            dsl.update(MIGRATION_RUN_LEAF)
                    .set(MIGRATION_RUN_LEAF.TERMINAL_BOUNDARY_ID, originalSnapshot)
                    .where(MIGRATION_RUN_LEAF.RUN_ID.eq(runId))
                    .and(MIGRATION_RUN_LEAF.LEAF_ORDINAL.eq(terminal.getOLeafOrdinal()))
                    .execute();
            executeAsOwner("ALTER TABLE dml_utils_data.migration_run_leaf"
                    + " ENABLE TRIGGER migration_run_leaf_check");
            executeAsOwner("ALTER TABLE dml_utils_data.migration_run_leaf"
                    + " ADD CONSTRAINT migration_run_leaf_terminal_check CHECK ("
                    + " (state = 'calculated' AND boundary_count > 0)"
                    + " = (terminal_boundary_id IS DISTINCT FROM NULL))");
        }
    }

    /**
     * A NULL run id or a NULL/non-positive ordinal is a caller argument error
     * ({@code 22023}), while an unknown run is {@code P0002}.
     */
    @Test
    void rejectsBadRunIdOrOrdinal() {
        assertDomainViolation(() -> Routines.appendTerminalBoundary(
                dsl.configuration(), null, 1));
        assertDomainViolation(() -> Routines.appendTerminalBoundary(
                dsl.configuration(), 1L, null));
        assertDomainViolation(() -> Routines.appendTerminalBoundary(
                dsl.configuration(), 1L, 0));
        assertSqlState("P0002", () -> Routines.appendTerminalBoundary(
                dsl.configuration(), -1L, 1));
    }

    /**
     * The terminal boundary is partition-wise only: a single-relation run is
     * rejected with {@code 22023} instead of the misleading "not the terminal
     * leaf" its empty manifest would produce.
     */
    @Test
    void rejectsASingleRelationRun() {
        long runId = dsl.insertInto(MIGRATION_RUN)
                .columns(MIGRATION_RUN.LABEL, MIGRATION_RUN.SQL_TEXT,
                        MIGRATION_RUN.CHUNK_SIZE, MIGRATION_RUN.CHUNK_BY,
                        MIGRATION_RUN.PARTITION_WISE, MIGRATION_RUN.THREADS,
                        MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME,
                        MIGRATION_RUN.DRIVING_TABLE_NAME, MIGRATION_RUN.STARTED_AT)
                .values(uniqueLabel("terminal-single"), TEMPLATE, 2,
                        ChunkingStrategy.primary_key, false, 1, PARTITION_SCHEMA, TABLE,
                        OffsetDateTime.now())
                .returningResult(MIGRATION_RUN.RUN_ID)
                .fetchOne(MIGRATION_RUN.RUN_ID);

        assertSqlState("22023", () -> Routines.appendTerminalBoundary(
                dsl.configuration(), runId, 1));
    }

    /**
     * A run with uncalculated leaves cannot be finalized by a direct call: the
     * milestone would freeze a short total_chunks and the remaining leaves would
     * never be calculated.
     */
    @Test
    void rejectsARunWithUncalculatedLeaves() {
        insertRangeRows(0L, 200L);
        long runId = populatePartitionWise("terminal-helpers", TABLE, TEMPLATE,
                ChunkingStrategy.primary_key, 1, null);

        DataAccessException failure = assertThrows(DataAccessException.class,
                () -> Routines.appendTerminalBoundary(dsl.configuration(), runId, 1));
        assertEquals("55000", sqlState(failure));
        assertTrue(failure.getMessage().contains("still has uncalculated leaves"),
                () -> "the uncalculated-leaf guard must fire: " + failure.getMessage());
    }

    /**
     * Only the run's last non-empty leaf can carry the terminal boundary; an
     * earlier leaf would leave the later leaves unprocessed behind a finalized
     * run.
     */
    @Test
    void rejectsANonTerminalOrdinal() {
        insertRangeRows(0L, 200L);
        long runId = populatePartitionWise("terminal-helpers", TABLE, TEMPLATE,
                ChunkingStrategy.primary_key, 1, null);
        calculateAll(runId);

        assertSqlState("55000", () -> Routines.appendTerminalBoundary(
                dsl.configuration(), runId, leafOrdinal(runId, "test_partitioned_range_low")));
    }

    /**
     * The function is the single-terminal gate: a repeat call is rejected, and a
     * cancelled run cannot gain a terminal boundary.
     */
    @Test
    void rejectsARepeatAppendAndACancelledRun() {
        insertRangeRows(0L, 200L);
        long runId = populatePartitionWise("terminal-helpers", TABLE, TEMPLATE, ChunkingStrategy.primary_key, 1, null);
        calculateAll(runId);
        TerminalLeafForRun terminal = Routines.terminalLeafForRun(
                dsl.configuration(), runId);

        Routines.appendTerminalBoundary(dsl.configuration(), runId,
                terminal.getOLeafOrdinal());
        assertNotNull(dsl.select(MIGRATION_RUN.BOUNDARIES_CALCULATED_AT)
                        .from(MIGRATION_RUN)
                        .where(MIGRATION_RUN.RUN_ID.eq(runId))
                        .fetchOne(MIGRATION_RUN.BOUNDARIES_CALCULATED_AT),
                "the append records the milestone itself");
        assertEquals(boundaryNo(runId), totalChunks(runId),
                "the terminal boundary number is the chunk count");

        assertSqlState("55000", () -> Routines.appendTerminalBoundary(
                dsl.configuration(), runId, terminal.getOLeafOrdinal()));

        long cancelledRun = populatePartitionWise("terminal-helpers", TABLE, TEMPLATE,
                ChunkingStrategy.primary_key, 1, null);
        calculateAll(cancelledRun);
        TerminalLeafForRun cancelledTerminal = Routines.terminalLeafForRun(
                dsl.configuration(), cancelledRun);
        Routines.markMigrationRunCancelled(dsl.configuration(), cancelledRun);
        assertSqlState("55000", () -> Routines.appendTerminalBoundary(
                dsl.configuration(), cancelledRun, cancelledTerminal.getOLeafOrdinal()));
    }

    private long boundaryNo(long runId) {
        Long max = dsl.fetchValue(dsl.select(DSL.max(MIGRATION_BOUNDARY.BOUNDARY_NO))
                .from(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId)));
        if (max == null) {
            throw new IllegalStateException("no boundaries for run " + runId);
        }
        return max;
    }


    private void calculateAll(long runId) {
        int leafCount = leaves(runId).size();
        int claims = 0;
        while (claims < leafCount
                && Routines.calculateNextLeafInWorker(dsl.configuration(), runId) != null) {
            claims++;
        }
        int claimed = claims;
        assertTrue(leaves(runId).stream().allMatch(leaf -> "calculated".equals(leaf.getState())),
                () -> "run " + runId + " still has uncalculated leaves after " + claimed
                        + " of " + leafCount + " claims");
    }

}
