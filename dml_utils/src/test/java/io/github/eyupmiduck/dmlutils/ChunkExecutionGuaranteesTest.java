package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import org.jooq.Table;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.stream.Stream;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigintTarget.TEST_BIGINT_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestByteaCompositePk.TEST_BYTEA_COMPOSITE_PK;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestByteaCompositeTarget.TEST_BYTEA_COMPOSITE_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestByteaPk.TEST_BYTEA_PK;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestByteaTarget.TEST_BYTEA_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestChunksFour.TEST_CHUNKS_FOUR;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestChunksFourTarget.TEST_CHUNKS_FOUR_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeFour.TEST_COMPOSITE_FOUR;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeFourTarget.TEST_COMPOSITE_FOUR_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeMixed.TEST_COMPOSITE_MIXED;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeMixedTarget.TEST_COMPOSITE_MIXED_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeThree.TEST_COMPOSITE_THREE;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeThreeTarget.TEST_COMPOSITE_THREE_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKey.TEST_ORDERED_KEY;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKeyTarget.TEST_ORDERED_KEY_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRangeTarget.TEST_PARTITIONED_RANGE_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestText.TEST_TEXT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTextTarget.TEST_TEXT_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTimestamptzCompositePk.TEST_TIMESTAMPTZ_COMPOSITE_PK;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTimestamptzCompositeTarget.TEST_TIMESTAMPTZ_COMPOSITE_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTimestamptzPk.TEST_TIMESTAMPTZ_PK;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTimestamptzTarget.TEST_TIMESTAMPTZ_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestUuid.TEST_UUID;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestUuidTarget.TEST_UUID_TARGET;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Cross-cutting exactly-once and accounting guarantees of worker-pool chunk
 * execution through {@code dml_utils.run_migration_chunks}: every supported
 * strategy and key shape, with one and four threads, inserts each source row
 * into a uniquely constrained target exactly once, records matching chunk/row
 * counters and valid boundary timestamps, and a repeated CALL is a no-op.
 */
class ChunkExecutionGuaranteesTest extends PostgresTestBase {

    private static final List<Table<?>> FIXTURE_TABLES = List.of(
            TEST_BIGINT, TEST_BIGINT_TARGET,
            TEST_TEXT, TEST_TEXT_TARGET,
            TEST_UUID, TEST_UUID_TARGET,
            TEST_TIMESTAMPTZ_PK, TEST_TIMESTAMPTZ_TARGET,
            TEST_BYTEA_PK, TEST_BYTEA_TARGET,
            TEST_COMPOSITE_MIXED, TEST_COMPOSITE_MIXED_TARGET,
            TEST_TIMESTAMPTZ_COMPOSITE_PK, TEST_TIMESTAMPTZ_COMPOSITE_TARGET,
            TEST_COMPOSITE_THREE, TEST_COMPOSITE_THREE_TARGET,
            TEST_BYTEA_COMPOSITE_PK, TEST_BYTEA_COMPOSITE_TARGET,
            TEST_COMPOSITE_FOUR, TEST_COMPOSITE_FOUR_TARGET,
            TEST_CHUNKS_FOUR, TEST_CHUNKS_FOUR_TARGET,
            TEST_ORDERED_KEY, TEST_ORDERED_KEY_TARGET,
            TEST_PARTITIONED_RANGE, TEST_PARTITIONED_RANGE_TARGET);

    /**
     * Builds the parameter matrix: every strategy/key shape case at threads 1
     * and 4.
     *
     * @return the parameterized cases
     */
    private static Stream<Arguments> guaranteesCases() {
        return guaranteeCases().stream().flatMap(testCase ->
                Stream.of(1, 4).map(threads -> Arguments.of(testCase, threads)));
    }

    /**
     * Builds the guarantee cases: primary-key keys from one to four columns over
     * every key kind, ordered_key, blocks, and partition-wise primary_key,
     * ordered_key and blocks.
     *
     * @return the cases
     */
    private static List<GuaranteeCase> guaranteeCases() {
        String uuidExpr = "('00000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid";
        String tsExpr = "('2026-01-01 00:00:00+00'::timestamptz + (g || ' seconds')::interval)";
        return List.of(
                new GuaranteeCase("primary-key-bigint",
                        TEST_BIGINT, TEST_BIGINT_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_bigint_target (id)"
                                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_bigint (id)"
                                + " SELECT g FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-text",
                        TEST_TEXT, TEST_TEXT_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_text_target (id)"
                                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_text (id)"
                                + " SELECT 'k' || lpad(g::text, 2, '0')"
                                + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-uuid",
                        TEST_UUID, TEST_UUID_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_uuid_target (id)"
                                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_uuid (id)"
                                + " SELECT " + uuidExpr + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-timestamptz",
                        TEST_TIMESTAMPTZ_PK, TEST_TIMESTAMPTZ_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_timestamptz_target (created_at)"
                                + " SELECT t.created_at FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_timestamptz_pk (created_at)"
                                + " SELECT " + tsExpr + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-bytea",
                        TEST_BYTEA_PK, TEST_BYTEA_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_bytea_target (chash)"
                                + " SELECT t.chash FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_bytea_pk (chash)"
                                + " SELECT decode(lpad(to_hex(g), 2, '0'), 'hex')"
                                + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-two-column-mixed",
                        TEST_COMPOSITE_MIXED, TEST_COMPOSITE_MIXED_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_composite_mixed_target (a, b)"
                                + " SELECT t.a, t.b FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_composite_mixed (a, b)"
                                + " SELECT g, 'k' || lpad(g::text, 2, '0')"
                                + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-two-column-timestamptz",
                        TEST_TIMESTAMPTZ_COMPOSITE_PK, TEST_TIMESTAMPTZ_COMPOSITE_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_timestamptz_composite_target"
                                + " (created_at, id)"
                                + " SELECT t.created_at, t.id"
                                + " FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_timestamptz_composite_pk"
                                + " (created_at, id)"
                                + " SELECT " + tsExpr + ", g FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-three-column-mixed",
                        TEST_COMPOSITE_THREE, TEST_COMPOSITE_THREE_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_composite_three_target (a, b, c)"
                                + " SELECT t.a, t.b, t.c"
                                + " FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_composite_three (a, b, c)"
                                + " SELECT 'a' || g, g, " + uuidExpr
                                + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-three-column-bytea",
                        TEST_BYTEA_COMPOSITE_PK, TEST_BYTEA_COMPOSITE_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_bytea_composite_target"
                                + " (tenant_id, collection, chash)"
                                + " SELECT t.tenant_id, t.collection, t.chash"
                                + " FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_bytea_composite_pk"
                                + " (tenant_id, collection, chash)"
                                + " SELECT 't' || (g % 3), 'c' || (g % 2),"
                                + " decode(lpad(to_hex(g), 2, '0'), 'hex')"
                                + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-four-column-mixed",
                        TEST_COMPOSITE_FOUR, TEST_COMPOSITE_FOUR_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_composite_four_target"
                                + " (a, b, c, d)"
                                + " SELECT t.a, t.b, t.c, t.d"
                                + " FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_composite_four (a, b, c, d)"
                                + " SELECT 'a' || g, g, " + uuidExpr + ", " + tsExpr
                                + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("primary-key-four-column-bytea",
                        TEST_CHUNKS_FOUR, TEST_CHUNKS_FOUR_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_chunks_four_target"
                                + " (tenant_id, collection, chash, embedding_model)"
                                + " SELECT t.tenant_id, t.collection, t.chash, t.embedding_model"
                                + " FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, false, 3,
                        "INSERT INTO dml_utils_fixtures.test_chunks_four"
                                + " (tenant_id, collection, chash, embedding_model)"
                                + " SELECT 't' || (g % 2), 'c' || (g % 3),"
                                + " decode(lpad(to_hex(g), 2, '0'), 'hex'), 'm' || (g % 2)"
                                + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("ordered-key",
                        TEST_ORDERED_KEY, TEST_ORDERED_KEY_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_ordered_key_target (id)"
                                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.ordered_key, "test_ordered_key_created_at_id_idx",
                        false, 3,
                        "INSERT INTO dml_utils_fixtures.test_ordered_key"
                                + " (id, created_at, external_id, label, collated_label,"
                                + " numeric_key)"
                                + " SELECT g, " + tsExpr + ", " + uuidExpr + ","
                                + " 'k' || g, 'k' || g, g"
                                + " FROM generate_series(1, 12) AS g",
                        12),
                new GuaranteeCase("blocks",
                        TEST_BIGINT, TEST_BIGINT_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_bigint_target (id)"
                                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.blocks, null, false, 2,
                        "INSERT INTO dml_utils_fixtures.test_bigint (id, payload)"
                                + " SELECT g, repeat('x', 200)"
                                + " FROM generate_series(1, 1000) AS g",
                        1000),
                new GuaranteeCase("partition-wise-primary-key",
                        TEST_PARTITIONED_RANGE, TEST_PARTITIONED_RANGE_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_partitioned_range_target (id)"
                                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.primary_key, null, true, 3,
                        "INSERT INTO dml_utils_fixtures.test_partitioned_range (id, payload)"
                                + " SELECT g, 'p' || g FROM ("
                                + " SELECT generate_series(0, 9) AS g"
                                + " UNION ALL SELECT generate_series(100, 109)"
                                + " UNION ALL SELECT generate_series(200, 209)"
                                + ") AS rows",
                        30),
                new GuaranteeCase("partition-wise-ordered-key",
                        TEST_PARTITIONED_RANGE, TEST_PARTITIONED_RANGE_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_partitioned_range_target (id)"
                                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.ordered_key,
                        "test_partitioned_range_ordered_key_idx", true, 3,
                        "INSERT INTO dml_utils_fixtures.test_partitioned_range (id, payload)"
                                + " SELECT g, 'p' || g FROM ("
                                + " SELECT generate_series(0, 9) AS g"
                                + " UNION ALL SELECT generate_series(100, 109)"
                                + " UNION ALL SELECT generate_series(200, 209)"
                                + ") AS rows",
                        30),
                new GuaranteeCase("partition-wise-blocks",
                        TEST_PARTITIONED_RANGE, TEST_PARTITIONED_RANGE_TARGET,
                        "INSERT INTO dml_utils_fixtures.test_partitioned_range_target (id)"
                                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>",
                        ChunkingStrategy.blocks, null, true, 1,
                        "INSERT INTO dml_utils_fixtures.test_partitioned_range (id, payload)"
                                + " SELECT g, repeat('p', 500) FROM ("
                                + " SELECT generate_series(0, 9) AS g"
                                + " UNION ALL SELECT generate_series(100, 109)"
                                + " UNION ALL SELECT generate_series(200, 209)"
                                + ") AS rows",
                        30));
    }

    /**
     * Truncates every source/target fixture and clears migration metadata before
     * each parameterized invocation.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        for (Table<?> table : FIXTURE_TABLES) {
            dsl.truncate(table).execute();
        }
    }

    /**
     * Each strategy/key-shape case inserts every source row into the unique
     * target exactly once, matches chunk and row counters, records ordered
     * boundary timestamps, and treats a repeated CALL as a no-op.
     *
     * @param testCase the strategy/key-shape case
     * @param threads  the requested worker thread count
     */
    @ParameterizedTest(name = "{0}, threads={1}")
    @MethodSource("guaranteesCases")
    void processesEveryRowExactlyOnceWithMatchingCountersAndNoOpRepeat(
            GuaranteeCase testCase, int threads) {
        dsl.execute(testCase.seedSql());
        assertEquals(testCase.expectedRows(), dsl.fetchCount(testCase.source()),
                "the seed inserted every source row");
        String label = uniqueLabel("guarantee-" + testCase.name());

        runChunks(testCase, label, threads);

        long runId = runId(label);
        MigrationRunRecord run = migrationRun(runId);
        assertEquals(testCase.expectedRows(), dsl.fetchCount(testCase.target()),
                "every source row was inserted into the unique target exactly once");
        assertTrue(run.getTotalChunks() > 0, "the run produced at least one chunk");
        long expectedChunks = testCase.expectedChunks();
        if (expectedChunks > 0) {
            assertEquals(expectedChunks, run.getTotalChunks(),
                    "total_chunks equals the expected chunk count");
        }
        assertEquals(run.getTotalChunks(), run.getTotalChunksCompleted(),
                "every chunk is counted complete");
        assertEquals((long) testCase.expectedRows(), run.getTotalRowsAffected(),
                "total_rows_affected equals the source row count");
        assertNotNull(run.getStartedAt(), "the run records started_at");
        assertNotNull(run.getCompletedAt(), "the run completed");

        long completedBoundaries = 0;
        long allNullBoundaries = 0;
        for (MigrationBoundaryRecord boundary : boundaries(runId)) {
            if (boundary.getStartedAt() == null && boundary.getCompletedAt() == null) {
                allNullBoundaries++;
                continue;
            }
            if (boundary.getStartedAt() != null) {
                assertFalse(boundary.getStartedAt().isBefore(run.getStartedAt()),
                        "boundary " + boundary.getBoundaryNo()
                                + " started within the run window");
                assertNotNull(boundary.getCompletedAt(),
                        "a started boundary " + boundary.getBoundaryNo() + " completed");
                assertFalse(boundary.getStartedAt().isAfter(boundary.getCompletedAt()),
                        "boundary " + boundary.getBoundaryNo()
                                + " started_at must not be after completed_at");
            }
            if (boundary.getCompletedAt() != null) {
                completedBoundaries++;
                assertFalse(boundary.getCompletedAt().isAfter(run.getCompletedAt()),
                        "boundary " + boundary.getBoundaryNo()
                                + " completed within the run window");
                assertNotNull(boundary.getStartedAt(),
                        "a completed boundary " + boundary.getBoundaryNo() + " has started_at");
            }
        }
        assertEquals(run.getTotalChunks(), completedBoundaries,
                "completed boundaries equal total chunks");
        assertEquals(testCase.expectedTerminalBoundaries(), allNullBoundaries,
                "only the terminal high-water boundaries are all-NULL");

        OffsetDateTime firstCompletedAt = run.getCompletedAt();
        long firstRowsAffected = run.getTotalRowsAffected();
        long firstChunks = run.getTotalChunks();
        long firstChunksCompleted = run.getTotalChunksCompleted();
        List<String> firstBoundaries = boundarySnapshots(runId);
        int targetRows = dsl.fetchCount(testCase.target());
        runChunks(testCase, label, threads);

        MigrationRunRecord repeated = migrationRun(runId);
        assertEquals(firstCompletedAt, repeated.getCompletedAt(),
                "the repeated CALL is a no-op and leaves completed_at unchanged");
        assertEquals(firstRowsAffected, repeated.getTotalRowsAffected(),
                "the repeated CALL leaves total_rows_affected unchanged");
        assertEquals(firstChunks, repeated.getTotalChunks(),
                "the repeated CALL leaves total_chunks unchanged");
        assertEquals(firstChunksCompleted, repeated.getTotalChunksCompleted(),
                "the repeated CALL leaves total_chunks_completed unchanged");
        assertEquals(firstBoundaries, boundarySnapshots(runId),
                "the repeated CALL leaves the boundary rows unchanged");
        assertEquals(targetRows, dsl.fetchCount(testCase.target()),
                "the repeated CALL inserts no rows");
        assertEquals(1, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "the repeated CALL reuses the same run");
        assertRunConsistent(runId);
    }

    /**
     * Runs one guarantee case through the top-level procedure.
     *
     * @param testCase the strategy/key-shape case
     * @param label    the run label
     * @param threads  the requested worker thread count
     */
    private void runChunks(GuaranteeCase testCase, String label, int threads) {
        Routines.runMigrationChunks(dsl.configuration(), testCase.template(),
                schema(testCase.source()), name(testCase.source()), label,
                testCase.chunkSize(), threads, "t", testCase.strategy(), 1, 0,
                testCase.orderedKeyIndex(), testCase.partitionWise(), 3, 1000, true);
    }

    /**
     * Captures the observable boundary state for before/after repeat comparison.
     *
     * @param runId the run id
     * @return one snapshot string per boundary in boundary order
     */
    private List<String> boundarySnapshots(long runId) {
        return boundaries(runId).stream()
                .map(boundary -> boundary.getBoundaryNo() + "|" + boundary.getStartedAt()
                        + "|" + boundary.getCompletedAt() + "|" + boundary.getRowsAffected()
                        + "|" + boundary.getCancelledAt())
                .toList();
    }

    /**
     * One parameterized execution case: the source/target fixtures, template,
     * strategy, chunk size, seed SQL and expected row count.
     *
     * @param name            the display name
     * @param source          the driving fixture table
     * @param target          the unique target fixture table
     * @param template        the chunk SQL template
     * @param strategy        the chunking strategy
     * @param orderedKeyIndex the ordered-key index, or null
     * @param partitionWise   whether the run is partition-wise
     * @param chunkSize       the chunk size
     * @param seedSql         the source seed SQL
     * @param expectedRows    the expected source and target row count
     */
    private record GuaranteeCase(String name, Table<?> source, Table<?> target,
                                 String template, ChunkingStrategy strategy,
                                 String orderedKeyIndex, boolean partitionWise,
                                 int chunkSize, String seedSql, int expectedRows) {

        @Override
        public String toString() {
            return name;
        }

        /**
         * Returns the exact expected chunk count for deterministic key strategies,
         * or 0 when the blocks/leaf layout makes it page-dependent.
         *
         * @return the expected chunk count, or 0 to assert only a positive count
         */
        private long expectedChunks() {
            if (strategy == ChunkingStrategy.blocks || partitionWise) {
                return 0L;
            }
            return (expectedRows + (long) chunkSize - 1) / chunkSize;
        }

        /**
         * Returns the expected number of all-NULL terminal high-water boundaries:
         * the single terminal boundary written by finalization for every run.
         *
         * @return the expected all-NULL terminal boundary count
         */
        private long expectedTerminalBoundaries() {
            return 1L;
        }
    }
}
