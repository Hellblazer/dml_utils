package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunLeafRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.ClaimNextMigrationBoundary;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.tables.records.MigrationChunkRenderInputsRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.tables.records.MigrationRunBoundaryKeyRecord;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeFour.TEST_COMPOSITE_FOUR;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositePk.TEST_COMPOSITE_PK;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeThree.TEST_COMPOSITE_THREE;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKey.TEST_ORDERED_KEY;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.claim_next_migration_boundary}: it selects in
 * boundary order, returns the shared migration_chunk_render_inputs values, uses
 * {@code FOR NO KEY UPDATE SKIP LOCKED} without blocking a migration_error
 * foreign-key insert, returns all NULLs when exhausted or cancelled, handles
 * partition-wise leaves in manifest order with leaf terminal snapshots, and is
 * callable by {@code dml_utils_caller} without metadata write grants.
 */
class ClaimNextMigrationBoundaryTest extends PartitionTestBase {

    private static final String TEMPLATE =
            "SELECT 1 FROM <driving_table> WHERE <chunking_clause>";
    private static final OffsetDateTime ATTEMPT_STARTED_AT =
            OffsetDateTime.parse("2026-01-01T00:00:00Z");

    private static void assertClaimMatchesRenderInputs(ClaimNextMigrationBoundary claim,
                                                       MigrationChunkRenderInputsRecord inputs) {
        assertEquals(inputs.getOChunkSchemaName(), claim.getOChunkSchemaName());
        assertEquals(inputs.getOChunkTableName(), claim.getOChunkTableName());
        assertArrayEquals(inputs.getOStartValues(), claim.getOStartValues());
        assertArrayEquals(inputs.getOEndValues(), claim.getOEndValues());
        assertEquals(inputs.getOIsFinal(), claim.getOIsFinal());
        assertEquals(inputs.getOLeafOrdinal(), claim.getOLeafOrdinal());
    }

    private static MigrationBoundaryRecord boundaryOf(DSLContext context, long runId,
                                                      long boundaryNo) {
        MigrationBoundaryRecord boundary = context.selectFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(boundaryNo))
                .fetchOne();
        assertNotNull(boundary, "boundary " + boundaryNo + " of run " + runId);
        return boundary;
    }


    private static void assertAllNull(ClaimNextMigrationBoundary claim, String context) {
        assertNotNull(claim, context);
        assertNull(claim.getOBoundaryNo(), context + ": boundary");
        assertNull(claim.getOLeafOrdinal(), context + ": leaf ordinal");
        assertNull(claim.getOChunkSchemaName(), context + ": schema");
        assertNull(claim.getOChunkTableName(), context + ": table");
        assertNull(claim.getOStartValues(), context + ": start values");
        assertNull(claim.getOEndValues(), context + ": end values");
        assertNull(claim.getOIsFinal(), context + ": final flag");
        assertNull(claim.getOClaimedAt(), context + ": claimed at");
        assertNull(claim.getOHasMore(), context + ": has more");
    }

    /**
     * Returns the single render-input row for a chunk.
     *
     * @param context    the jOOQ context
     * @param run        the run record
     * @param boundaryNo the boundary number
     * @param keyKinds   the boundary key kinds
     * @return the render input row
     */
    private static MigrationChunkRenderInputsRecord renderInputs(
            DSLContext context, MigrationRunRecord run, long boundaryNo, String[] keyKinds) {
        List<MigrationChunkRenderInputsRecord> inputs = Routines.migrationChunkRenderInputs(
                context.configuration(), run.getRunId(), boundaryNo, run.getPartitionWise(),
                keyKinds, run.getDrivingTableSchemaName(), run.getDrivingTableName());
        assertEquals(1, inputs.size(), "one render input row for boundary " + boundaryNo);
        MigrationChunkRenderInputsRecord input = inputs.getFirst();
        assertNotNull(input, "render input record for boundary " + boundaryNo);
        return input;
    }

    /**
     * Clears the fixtures and migration metadata used by these tests.
     */
    @BeforeEach
    void reset() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.truncate(TEST_COMPOSITE_PK).execute();
        dsl.truncate(TEST_COMPOSITE_THREE).execute();
        dsl.truncate(TEST_COMPOSITE_FOUR).execute();
        dsl.truncate(TEST_ORDERED_KEY).execute();
        dsl.truncate(TEST_PARTITIONED_RANGE).execute();
    }

    /**
     * A one-column primary-key run claims and completes every boundary in order,
     * and each claim's render inputs match {@code migration_chunk_render_inputs}.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void claimsPrimaryKeyOneColumnInOrder() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 2);

        assertEquals(3L, claimAll(runId));
    }

    /**
     * A two-column primary-key run claims the boundaries in order with matching render inputs.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void claimsPrimaryKeyTwoColumnsInOrder() throws Exception {
        for (int i = 0; i < 5; i++) {
            dsl.insertInto(TEST_COMPOSITE_PK, TEST_COMPOSITE_PK.A, TEST_COMPOSITE_PK.B)
                    .values((long) (i / 2 + 1), (long) (i % 2 + 1))
                    .execute();
        }
        long runId = populate(TEST_COMPOSITE_PK, ChunkingStrategy.primary_key, null, 2);

        assertEquals(3L, claimAll(runId));
    }

    /**
     * A three-column primary-key run claims the boundaries in order with matching render inputs.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void claimsPrimaryKeyThreeColumnsInOrder() throws Exception {
        for (int i = 1; i <= 5; i++) {
            dsl.insertInto(TEST_COMPOSITE_THREE,
                            TEST_COMPOSITE_THREE.B, TEST_COMPOSITE_THREE.A,
                            TEST_COMPOSITE_THREE.C)
                    .values(i, "label-" + (i % 2), uuid(i))
                    .execute();
        }
        long runId = populate(TEST_COMPOSITE_THREE, ChunkingStrategy.primary_key, null, 2);

        assertEquals(3L, claimAll(runId));
    }

    /**
     * A four-column mixed-kind primary-key run claims the boundaries in order
     * with matching render inputs, preserving the key order rather than column order.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void claimsPrimaryKeyFourColumnsInOrder() throws Exception {
        for (int i = 1; i <= 5; i++) {
            dsl.insertInto(TEST_COMPOSITE_FOUR,
                            TEST_COMPOSITE_FOUR.A, TEST_COMPOSITE_FOUR.B,
                            TEST_COMPOSITE_FOUR.C, TEST_COMPOSITE_FOUR.D)
                    .values("label-" + (i % 2), i, uuid(i), timestamp(i / 2))
                    .execute();
        }
        long runId = populate(TEST_COMPOSITE_FOUR, ChunkingStrategy.primary_key, null, 2);

        assertEquals(3L, claimAll(runId));
    }

    /**
     * An ordered-key run claims the boundaries in order with matching render inputs.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void claimsOrderedKeyInOrder() throws Exception {
        seedOrderedKey(5);
        long runId = populate(TEST_ORDERED_KEY, ChunkingStrategy.ordered_key,
                "test_ordered_key_created_at_id_idx", 2);

        assertEquals(3L, claimAll(runId));
    }

    /**
     * A blocks run claims its ctid boundaries in order with matching render
     * inputs.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void claimsBlocksInOrder() throws Exception {
        dsl.execute("INSERT INTO " + schema(TEST_BIGINT) + "." + name(TEST_BIGINT)
                + " (id, payload) SELECT g, repeat('x', 100)"
                + " FROM generate_series(1, 500) AS g");
        long runId = populate(TEST_BIGINT, ChunkingStrategy.blocks, null, 1);

        assertTrue(migrationRun(runId).getTotalChunks() > 1,
                "the fixture should produce multiple block chunks");
        assertTrue(claimAll(runId) > 1);
    }

    /**
     * The final flag follows the max-based rule for N = 1, 2 and many boundaries.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void finalFlagMatchesMaxBasedRuleForOneTwoAndManyChunks() throws Exception {
        for (int[] shape : new int[][]{{1, 1}, {2, 1}, {5, 2}}) {
            dsl.deleteFrom(MIGRATION_RUN).execute();
            dsl.truncate(TEST_BIGINT).execute();
            for (long id = 1; id <= shape[0]; id++) {
                seedBigint(id);
            }
            long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, shape[1]);
            long total = claimAll(runId);
            assertEquals((shape[0] + shape[1] - 1) / shape[1], total,
                    "chunk count for " + shape[0] + " rows at size " + shape[1]);
        }
    }

    /**
     * SKIP LOCKED lets a second session claim boundary 1 while the first holds
     * boundary 0; after the first commits without completing, boundary 0 is
     * pending again and claimable.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void skipLockedSkipsTheClaimedBoundaryWithoutBlocking() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 2);
        String[] keyKinds = keyKinds(runId);
        MigrationRunRecord run = migrationRun(runId);

        try (Connection first = openTestConnection();
             Connection second = openTestConnection()) {
            first.setAutoCommit(false);
            second.setAutoCommit(false);
            DSLContext firstTx = DSL.using(first, SQLDialect.POSTGRES);
            DSLContext secondTx = DSL.using(second, SQLDialect.POSTGRES);

            ClaimNextMigrationBoundary owned = claimNext(firstTx, run, keyKinds);
            assertEquals(0L, owned.getOBoundaryNo(), "the first claim is boundary 0");

            try (Statement statement = second.createStatement()) {
                statement.execute("SET LOCAL lock_timeout = '100ms'");
            }
            ClaimNextMigrationBoundary skipped = claimNext(secondTx, run, keyKinds);
            assertEquals(1L, skipped.getOBoundaryNo(),
                    "SKIP LOCKED must skip the locked boundary 0 without blocking");

            second.rollback();
            first.commit();

            try (Statement statement = second.createStatement()) {
                statement.execute("SET LOCAL lock_timeout = '100ms'");
            }
            ClaimNextMigrationBoundary again = claimNext(secondTx, run, keyKinds);
            assertEquals(0L, again.getOBoundaryNo(),
                    "after the first transaction commits without completing, boundary 0 is pending");
            second.rollback();
        }
    }

    /**
     * A migration_error row for a claimed boundary inserts immediately (its
     * foreign-key KEY SHARE check does not conflict with NO KEY UPDATE).
     *
     * @throws Exception if a connection fails
     */
    @Test
    void migrationErrorInsertDoesNotBlockBehindAClaim() throws Exception {
        seedBigint(1, 2, 3);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        String[] keyKinds = keyKinds(runId);
        MigrationRunRecord run = migrationRun(runId);

        try (Connection first = openTestConnection();
             Connection second = openTestConnection()) {
            first.setAutoCommit(false);
            DSLContext firstTx = DSL.using(first, SQLDialect.POSTGRES);
            ClaimNextMigrationBoundary claim = claimNext(firstTx, run, keyKinds);
            assertNotNull(claim.getOBoundaryNo());

            second.setAutoCommit(true);
            DSLContext secondDsl = DSL.using(second, SQLDialect.POSTGRES);
            secondDsl.execute("SET lock_timeout = '100ms'");
            secondDsl.insertInto(MIGRATION_ERROR,
                            MIGRATION_ERROR.RUN_ID, MIGRATION_ERROR.BOUNDARY_NO,
                            MIGRATION_ERROR.SQLSTATE, MIGRATION_ERROR.MESSAGE)
                    .values(runId, claim.getOBoundaryNo(), "55000", "probe")
                    .execute();
            assertEquals(1, dsl.fetchCount(MIGRATION_ERROR,
                            MIGRATION_ERROR.RUN_ID.eq(runId)),
                    "the foreign-key check must not wait behind the claim");
            first.rollback();
        }
    }

    /**
     * All outputs are NULL when every chunk is completed and only the terminal
     * boundary remains, and when the run was cancelled.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void returnsAllNullsWhenExhaustedOrCancelled() throws Exception {
        seedBigint(1, 2, 3);
        long completedRun = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        long total = migrationRun(completedRun).getTotalChunks();
        for (long boundaryNo = 0; boundaryNo < total; boundaryNo++) {
            Routines.completeMigrationBoundary(dsl.configuration(), completedRun,
                    boundaryNo, OffsetDateTime.now(), 0L);
        }
        MigrationBoundaryRecord terminal = boundaryOf(completedRun, total);
        assertNotNull(terminal, "the terminal boundary remains a boundary row");
        assertNull(terminal.getCompletedAt());
        assertNull(terminal.getCancelledAt());
        assertAllNull(claimNext(dsl, migrationRun(completedRun), keyKinds(completedRun)),
                "all chunks completed");

        dsl.truncate(TEST_BIGINT).execute();
        seedBigint(1, 2, 3);
        long cancelledRun = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        Routines.markMigrationRunCancelled(dsl.configuration(), cancelledRun);
        assertAllNull(claimNext(dsl, migrationRun(cancelledRun), keyKinds(cancelledRun)),
                "cancelled run");
    }

    /**
     * Partition-wise claims walk non-empty leaves in manifest order for every
     * strategy; each leaf's last chunk is final and ends at that leaf's terminal
     * snapshot.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void partitionWiseClaimsWalkLeavesInManifestOrder() throws Exception {
        insertRangeRows(0L, 1L, 2L, 100L, 101L, 200L, 201L, 202L);
        assertPartitionWiseClaims(ChunkingStrategy.primary_key, null);
        dsl.deleteFrom(MIGRATION_RUN).execute();
        assertPartitionWiseClaims(ChunkingStrategy.ordered_key,
                "test_partitioned_range_ordered_key_idx");
        dsl.deleteFrom(MIGRATION_RUN).execute();
        assertPartitionWiseClaims(ChunkingStrategy.blocks, null);
    }

    private void assertPartitionWiseClaims(ChunkingStrategy strategy, String index)
            throws Exception {
        long runId = populatePartitionWise("claim-next-part-" + strategy, PARTITIONED_RANGE,
                TEMPLATE, strategy, 2, index);
        Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId);

        String[] keyKinds = keyKinds(runId);
        MigrationRunRecord run = migrationRun(runId);
        List<MigrationRunLeafRecord> manifest = leaves(runId);
        List<Integer> expectedLeafOrder = manifest.stream()
                .filter(leaf -> leaf.getBoundaryCount() > 0)
                .map(MigrationRunLeafRecord::getLeafOrdinal)
                .toList();
        List<Integer> claimedLeafOrder = new ArrayList<>();
        java.util.Map<Integer, Boolean> finalByLeaf = new java.util.HashMap<>();
        long total = run.getTotalChunks();

        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(false);
            DSLContext tx = DSL.using(connection, SQLDialect.POSTGRES);
            for (long expected = 0; expected < total; expected++) {
                ClaimNextMigrationBoundary claim = claimNext(tx, run, keyKinds);
                assertEquals(expected, claim.getOBoundaryNo().longValue());
                assertEquals(expected < total - 1, claim.getOHasMore().booleanValue());
                assertEquals(boundaryOf(tx, runId, expected).getLeafOrdinal(),
                        claim.getOLeafOrdinal());
                assertClaimMatchesRenderInputs(claim,
                        renderInputs(tx, run, expected, keyKinds));
                Integer leafOrdinal = claim.getOLeafOrdinal();
                assertNotNull(leafOrdinal, "claimed leaf ordinal for boundary " + expected);
                MigrationRunLeafRecord manifestLeaf = leaf(runId, leafOrdinal);
                assertEquals(PARTITION_SCHEMA, claim.getOChunkSchemaName());
                assertEquals(manifestLeaf.getLeafName(), claim.getOChunkTableName());
                if (claimedLeafOrder.isEmpty()
                        || !claimedLeafOrder.getLast().equals(manifestLeaf.getLeafOrdinal())) {
                    claimedLeafOrder.add(manifestLeaf.getLeafOrdinal());
                }
                finalByLeaf.put(manifestLeaf.getLeafOrdinal(), claim.getOIsFinal());
                if (claim.getOIsFinal()) {
                    assertArrayEquals(Routines.migrationKeyValues(tx.configuration(),
                                    manifestLeaf.getTerminalBoundaryId(), keyKinds),
                            claim.getOEndValues(),
                            "a leaf's final chunk must end at its terminal snapshot");
                }
                Routines.completeMigrationBoundary(tx.configuration(), runId, expected,
                        claim.getOClaimedAt(), 0L);
                connection.commit();
            }
            assertAllNull(claimNext(tx, run, keyKinds), "partition-wise run exhausted");
        }

        assertEquals(expectedLeafOrder, claimedLeafOrder,
                "claims must walk leaves in manifest order for " + strategy);
        for (int ordinal : expectedLeafOrder) {
            assertTrue(finalByLeaf.get(ordinal),
                    "last chunk of leaf " + ordinal + " is final for " + strategy);
        }
    }

    /**
     * Calling the claim with {@code partition_wise = true} for a single-relation
     * run (no leaf manifest) raises 55000 through the missing leaf lookup.
     */
    @Test
    void partitionWiseFlagMismatchRaises55000() {
        seedBigint(1, 2);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        String[] keyKinds = keyKinds(runId);
        MigrationRunRecord run = migrationRun(runId);

        assertSqlState("55000", () -> Routines.claimNextMigrationBoundary(
                dsl.configuration(), runId, true, keyKinds,
                run.getDrivingTableSchemaName(), run.getDrivingTableName(),
                ATTEMPT_STARTED_AT));
    }

    /**
     * {@code dml_utils_caller} can claim without write privileges on the metadata
     * tables, because the claim helper is SECURITY DEFINER.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void callerCanClaimWithoutMetadataWriteGrants() throws Exception {
        seedBigint(1, 2, 3);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 2);
        String[] keyKinds = keyKinds(runId);
        MigrationRunRecord run = migrationRun(runId);

        try (Connection callerConnection = openTestConnection()) {
            callerConnection.setAutoCommit(true);
            setRole(callerConnection, "dml_utils_caller");
            DSLContext caller = DSL.using(callerConnection, SQLDialect.POSTGRES);

            assertFalse(Boolean.TRUE.equals(dsl.fetchOne(
                                    "SELECT pg_catalog.has_table_privilege('dml_utils_caller',"
                                            + " 'dml_utils_data.migration_boundary', 'UPDATE')")
                            .get(0, Boolean.class)),
                    "this test proves the claim does not need direct UPDATE privileges");
            ClaimNextMigrationBoundary claim = claimNext(caller, run, keyKinds);
            assertEquals(0L, claim.getOBoundaryNo());
            assertNotNull(claim.getOClaimedAt());
        }
    }

    /**
     * NULL inputs are rejected through their argument domains with 23514.
     */
    @Test
    void rejectsNullArgumentsThroughDomains() {
        assertDomainViolation(() -> Routines.claimNextMigrationBoundary(
                dsl.configuration(), null, false, new String[]{"bigint"},
                "dml_utils_fixtures", "test_bigint", ATTEMPT_STARTED_AT));
        assertDomainViolation(() -> Routines.claimNextMigrationBoundary(
                dsl.configuration(), 1L, null, new String[]{"bigint"},
                "dml_utils_fixtures", "test_bigint", ATTEMPT_STARTED_AT));
        assertDomainViolation(() -> Routines.claimNextMigrationBoundary(
                dsl.configuration(), 1L, false, new String[]{"bigint"},
                null, "test_bigint", ATTEMPT_STARTED_AT));
        assertDomainViolation(() -> Routines.claimNextMigrationBoundary(
                dsl.configuration(), 1L, false, new String[]{"bigint"},
                "dml_utils_fixtures", null, ATTEMPT_STARTED_AT));
        assertDomainViolation(() -> Routines.claimNextMigrationBoundary(
                dsl.configuration(), 1L, false, new String[]{"bigint"},
                "dml_utils_fixtures", "test_bigint", null));
    }

    /**
     * Recording a retryable failure persists the attempt-scoped retry count and
     * future retry_after; the same attempt cannot claim the boundary during the
     * backoff, while a new attempt lazily resets the retry state and claims it.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void persistedRetryBackoffBlocksSameAttemptAndResetsForNewAttempt() throws Exception {
        seedBigint(1);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        MigrationRunRecord run = migrationRun(runId);
        String[] keyKinds = keyKinds(runId);

        int retryCount = Routines.recordMigrationBoundaryRetry(
                dsl.configuration(), runId, 0L, ATTEMPT_STARTED_AT, 60_000);
        assertEquals(1, retryCount);
        MigrationBoundaryRecord retried = boundaryOf(dsl, runId, 0L);
        assertEquals(1, retried.getRetryCount());
        assertEquals(ATTEMPT_STARTED_AT.toInstant(),
                retried.getRetryAttemptStartedAt().toInstant());
        assertNotNull(retried.getRetryAfter(), "a non-zero backoff sets retry_after");

        assertAllNull(claimNext(dsl, run, keyKinds, ATTEMPT_STARTED_AT),
                "the same attempt skips a boundary waiting out retry_after");

        OffsetDateTime nextAttempt = ATTEMPT_STARTED_AT.plusSeconds(1);
        ClaimNextMigrationBoundary claimed = claimNext(dsl, run, keyKinds, nextAttempt);
        assertEquals(0L, claimed.getOBoundaryNo(),
                "a retry_after from an older attempt does not block the new attempt");
        MigrationBoundaryRecord reset = boundaryOf(dsl, runId, 0L);
        assertEquals(0, reset.getRetryCount(), "the new attempt resets the retry count");
        assertEquals(nextAttempt.toInstant(),
                reset.getRetryAttemptStartedAt().toInstant(),
                "the new attempt records its timestamp on first claim");
        assertNull(reset.getRetryAfter(), "the new attempt clears the old retry_after");
    }

    /**
     * The retry count increments globally across calls, zero backoff leaves the
     * boundary immediately claimable, and recording a retry for a completed
     * boundary is a no-op returning 0.
     */
    @Test
    void retryCountIncrementsGloballyAndCompletesTerminalBoundaryAsNoOp() {
        seedBigint(1);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        MigrationRunRecord run = migrationRun(runId);
        String[] keyKinds = keyKinds(runId);

        assertEquals(1, Routines.recordMigrationBoundaryRetry(
                dsl.configuration(), runId, 0L, ATTEMPT_STARTED_AT, 0));
        assertNull(boundaryOf(dsl, runId, 0L).getRetryAfter(),
                "zero backoff leaves the boundary immediately eligible");
        ClaimNextMigrationBoundary claimed = claimNext(dsl, run, keyKinds);
        assertEquals(0L, claimed.getOBoundaryNo());
        assertEquals(1, boundaryOf(dsl, runId, 0L).getRetryCount(),
                "reclaiming within the same attempt keeps the persisted count");
        Routines.completeMigrationBoundary(dsl.configuration(), runId, 0L,
                claimed.getOClaimedAt(), 0L);

        assertEquals(0, Routines.recordMigrationBoundaryRetry(
                        dsl.configuration(), runId, 0L, ATTEMPT_STARTED_AT, 0),
                "a terminal boundary is not retried and returns 0");
        MigrationBoundaryRecord completed = boundaryOf(dsl, runId, 0L);
        assertNotNull(completed.getCompletedAt());
        assertEquals(1, completed.getRetryCount(),
                "the completed boundary is untouched by the retry record");
    }

    /**
     * The retry recorder is SECURITY DEFINER with PUBLIC revoked, so
     * dml_utils_caller can persist retry state without direct UPDATE grants.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void callerCanRecordRetryWithoutMetadataWriteGrants() throws Exception {
        seedBigint(1);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        try (Connection callerConnection = openTestConnection()) {
            callerConnection.setAutoCommit(true);
            setRole(callerConnection, "dml_utils_caller");
            DSLContext caller = DSL.using(callerConnection, SQLDialect.POSTGRES);
            assertFalse(Boolean.TRUE.equals(dsl.fetchOne(
                                    "SELECT pg_catalog.has_table_privilege('dml_utils_caller',"
                                            + " 'dml_utils_data.migration_boundary', 'UPDATE')")
                            .get(0, Boolean.class)),
                    "this test proves the recorder does not need direct UPDATE privileges");
            assertEquals(1, Routines.recordMigrationBoundaryRetry(
                    caller.configuration(), runId, 0L, ATTEMPT_STARTED_AT, 0));
        }
    }

    /**
     * Claiming a fresh boundary that has never failed retryably leaves its retry
     * state NULL/0/NULL unchanged, so the normal success path avoids an extra
     * reset update.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void freshClaimLeavesRetryStateUntouched() throws Exception {
        seedBigint(1);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        MigrationRunRecord run = migrationRun(runId);
        String[] keyKinds = keyKinds(runId);

        ClaimNextMigrationBoundary claimed = claimNext(dsl, run, keyKinds);
        assertEquals(0L, claimed.getOBoundaryNo());
        MigrationBoundaryRecord boundary = boundaryOf(dsl, runId, 0L);
        assertEquals(0, boundary.getRetryCount());
        assertNull(boundary.getRetryAttemptStartedAt(),
                "a fresh boundary is not stamped with the attempt timestamp until it retries");
        assertNull(boundary.getRetryAfter());
    }

    /**
     * Recording a retryable failure for a boundary currently claimed by another
     * worker skips the locked row with SKIP LOCKED and returns 0 immediately, so
     * an inherited lock_timeout cannot abort the failure handler.
     *
     * @throws Exception if a connection fails
     */
    @Test
    void recordRetrySkipsALockedBoundaryWithoutWaiting() throws Exception {
        seedBigint(1);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        MigrationRunRecord run = migrationRun(runId);
        String[] keyKinds = keyKinds(runId);

        try (Connection holder = openTestConnection();
             Connection recorder = openTestConnection()) {
            holder.setAutoCommit(false);
            DSLContext holderTx = DSL.using(holder, SQLDialect.POSTGRES);
            ClaimNextMigrationBoundary claimed = claimNext(holderTx, run, keyKinds);
            assertEquals(0L, claimed.getOBoundaryNo(),
                    "the holder transaction locks the boundary row");

            recorder.setAutoCommit(true);
            DSLContext recorderDsl = DSL.using(recorder, SQLDialect.POSTGRES);
            recorderDsl.execute("SET lock_timeout = '100ms'");
            assertEquals(0, Routines.recordMigrationBoundaryRetry(
                            recorderDsl.configuration(), runId, 0L,
                            ATTEMPT_STARTED_AT, 1000),
                    "SKIP LOCKED treats the in-progress claim like a non-pending boundary");
            holder.rollback();
            assertEquals(0, boundaryOf(dsl, runId, 0L).getRetryCount(),
                    "the skipped retry did not modify the boundary");
        }
    }

    /**
     * A NULL key-kinds array reaches the shared value derivation and is rejected
     * there with 22023 (the non-null-element domain permits a NULL array value).
     */
    @Test
    void rejectsNullKeyKindsWith22023() {
        seedBigint(1);
        long runId = populate(TEST_BIGINT, ChunkingStrategy.primary_key, null, 1);
        assertSqlState("22023", () -> Routines.claimNextMigrationBoundary(
                dsl.configuration(), runId, false, null,
                schema(TEST_BIGINT), name(TEST_BIGINT), ATTEMPT_STARTED_AT));
    }

    private long populate(Table<?> table, ChunkingStrategy strategy, String index, int chunkSize) {
        return Routines.populateMigrationBoundaries(dsl.configuration(),
                schema(table), name(table), uniqueLabel("claim-next"), TEMPLATE,
                chunkSize, 1, strategy, "t", 0, index, false, 3, 1000, true);
    }

    private String[] keyKinds(long runId) {
        MigrationRunRecord run = migrationRun(runId);
        if (run.getChunkBy() == ChunkingStrategy.blocks) {
            return new String[]{"bigint"};
        }
        List<MigrationRunBoundaryKeyRecord> keys =
                Routines.migrationRunBoundaryKey(dsl.configuration(), runId);
        assertEquals(1, keys.size(), "one boundary key descriptor for run " + runId);
        MigrationRunBoundaryKeyRecord key = keys.getFirst();
        assertNotNull(key, "boundary key descriptor for run " + runId);
        return key.getOKeyKinds();
    }

    private ClaimNextMigrationBoundary claimNext(DSLContext context, MigrationRunRecord run,
                                                 String[] keyKinds) {
        return claimNext(context, run, keyKinds, ATTEMPT_STARTED_AT);
    }

    private ClaimNextMigrationBoundary claimNext(DSLContext context, MigrationRunRecord run,
                                                 String[] keyKinds, OffsetDateTime attempt) {
        return Routines.claimNextMigrationBoundary(context.configuration(), run.getRunId(),
                run.getPartitionWise(), keyKinds, run.getDrivingTableSchemaName(),
                run.getDrivingTableName(), attempt);
    }

    private long claimAll(long runId) throws Exception {
        String[] keyKinds = keyKinds(runId);
        MigrationRunRecord run = migrationRun(runId);
        long total = run.getTotalChunks();
        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(false);
            DSLContext tx = DSL.using(connection, SQLDialect.POSTGRES);
            for (long expected = 0; expected < total; expected++) {
                ClaimNextMigrationBoundary claim = claimNext(tx, run, keyKinds);
                assertNotNull(claim.getOBoundaryNo(), "expected boundary " + expected);
                assertEquals(expected, claim.getOBoundaryNo().longValue());
                assertNotNull(claim.getOClaimedAt());
                assertEquals(expected < total - 1, claim.getOHasMore().booleanValue(),
                        "o_has_more reflects remaining pending chunk starts");
                if (!run.getPartitionWise()) {
                    assertEquals(expected == total - 1, claim.getOIsFinal().booleanValue(),
                            "the NOT EXISTS final flag matches the max-based rule");
                }
                assertEquals(boundaryOf(tx, runId, expected).getLeafOrdinal(),
                        claim.getOLeafOrdinal());
                assertClaimMatchesRenderInputs(claim,
                        renderInputs(tx, run, expected, keyKinds));

                Routines.completeMigrationBoundary(tx.configuration(), runId, expected,
                        claim.getOClaimedAt(), 0L);
                connection.commit();
            }
            ClaimNextMigrationBoundary none = claimNext(tx, run, keyKinds);
            assertAllNull(none, "exhausted single-relation run");
            connection.rollback();
        }
        return total;
    }

    private MigrationBoundaryRecord boundaryOf(long runId, long boundaryNo) {
        return boundaryOf(dsl, runId, boundaryNo);
    }
}
