package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.ExplainMigrationChunkRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.ExplainMigrationChunksRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import org.jooq.Table;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestByteaCompositePk.TEST_BYTEA_COMPOSITE_PK;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeMixed.TEST_COMPOSITE_MIXED;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeThree.TEST_COMPOSITE_THREE;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestNumeric.TEST_NUMERIC;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKey.TEST_ORDERED_KEY;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedEmpty.TEST_PARTITIONED_EMPTY;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedHash.TEST_PARTITIONED_HASH;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedList.TEST_PARTITIONED_LIST;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedMulti.TEST_PARTITIONED_MULTI;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestText.TEST_TEXT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTimestamptzPk.TEST_TIMESTAMPTZ_PK;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestUuid.TEST_UUID;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils.explain_migration_chunks}: it returns the EXPLAIN
 * plans of the boundary-population insert and of a representative non-final and
 * final chunk for the supplied template, and it is read-only (no run, no
 * boundary and no driving-table change).
 */
class ExplainMigrationChunksTest extends PostgresTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";

    private static final List<String> THREE_KINDS =
            List.of("boundary_population", "chunk_non_final", "chunk_final");

    private static List<String> planKinds(List<ExplainMigrationChunksRecord> plans) {
        return plans.stream().map(ExplainMigrationChunksRecord::getOPlanKind).toList();
    }

    /**
     * The rejected explicit ranges.
     *
     * @return the range shapes
     */
    private static java.util.stream.Stream<Arguments> invalidExplicitRanges() {
        return java.util.stream.Stream.of(
                Arguments.of("reversed", new String[]{"9", "b"}, new String[]{"7", "a"}),
                Arguments.of("empty", new String[]{"7", "a"}, new String[]{"7", "a"}),
                Arguments.of("arity mismatch", new String[]{"7"}, new String[]{"7", "b"}));
    }

    /**
     * Empties the fixture table and the migration metadata so rows or runs left by
     * an earlier test cannot change this test's row estimates or plan output.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
    }

    /**
     * A timestamptz primary key yields the three plan kinds with timestamp
     * literals in the synthetic chunk.
     */
    @Test
    void plansATimestamptzPrimaryKey() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_TIMESTAMPTZ_PK),
                name(TEST_TIMESTAMPTZ_PK), 10, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(THREE_KINDS, planKinds(plans));
        assertTrue(plans.get(1).getOSqlText().contains("'2026-01-01 00:00:00+00'::timestamptz"),
                "the non-final chunk uses the synthetic timestamptz range");
        plans.forEach(plan -> assertEquals("ModifyTable", planNodeType(plan.getOPlan())));
    }

    /**
     * A composite (text, text, bytea) primary key yields the three plan kinds
     * with the synthetic bytea range rendered through {@code decode}.
     */
    @Test
    void plansACompositeByteaPrimaryKey() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_BYTEA_COMPOSITE_PK),
                name(TEST_BYTEA_COMPOSITE_PK), 10, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(THREE_KINDS, planKinds(plans));
        assertTrue(plans.get(1).getOSqlText().contains("pg_catalog.decode('00', 'hex')"),
                "the non-final chunk uses the synthetic bytea range");
        plans.forEach(plan -> assertEquals("ModifyTable", planNodeType(plan.getOPlan())));
    }

    /**
     * A bigint-keyed table yields exactly the three plan kinds in order.
     */
    @Test
    void returnsTheThreePlansInOrder() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_BIGINT), name(TEST_BIGINT), 10, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(THREE_KINDS, planKinds(plans));
    }

    /**
     * An ordered_key run resolves the index and plans a timestamptz chunk.
     */
    @Test
    void returnsTheThreePlansForAnOrderedKey() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_ORDERED_KEY), name(TEST_ORDERED_KEY),
                10, "t", ChunkingStrategy.ordered_key,
                "test_ordered_key_created_at_id_idx", false, null);

        assertEquals(THREE_KINDS, planKinds(plans));
        assertTrue(plans.get(0).getOSqlText().contains("ORDER BY"),
                "the boundary plan scans in key order");
        assertTrue(plans.get(1).getOSqlText().contains("'2026-01-01 00:00:00+00'::timestamptz"),
                "the non-final chunk uses the synthetic timestamptz range");
    }

    /**
     * The ordered_key strategy requires an index, and the other strategies reject
     * one; both are invalid-parameter errors.
     */
    @Test
    void rejectsAnInvalidOrderedKeyOrIndexCombination() {
        assertSqlState("22023", () -> Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_ORDERED_KEY), name(TEST_ORDERED_KEY),
                10, "t", ChunkingStrategy.ordered_key, null, false, null));
        assertSqlState("22023", () -> Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_BIGINT), name(TEST_BIGINT),
                10, "t", ChunkingStrategy.primary_key, "test_bigint_pkey", false, null));
    }

    /**
     * The explicit form explains an ordered-key chunk whose values are
     * timestamptz and bigint.
     */
    @Test
    void explainsAnExplicitOrderedKeyChunk() {
        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_ORDERED_KEY), name(TEST_ORDERED_KEY),
                new String[]{"2026-01-01T00:00:01+00", "1"},
                new String[]{"2026-01-01T00:00:03+00", "5"},
                false, "t", ChunkingStrategy.ordered_key,
                "test_ordered_key_created_at_id_idx", false, null);

        assertEquals(1, plans.size(), "one row for the explicit chunk");
        assertEquals("chunk_non_final", plans.get(0).getOPlanKind());
        assertTrue(plans.get(0).getOSqlText().contains("::timestamptz"),
                "the predicate casts the timestamp values");
        assertNotNull(plans.get(0).getOPlan(), "the row carries the JSON plan");
    }

    /**
     * The explicit form rejects block chunks; use explain_migration_chunks for
     * those synthetic plans.
     */
    @Test
    void rejectsBlockChunksOnTheExplicitForm() {
        assertSqlState("0A000", () -> Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_BIGINT), name(TEST_BIGINT),
                new String[]{"0"}, new String[]{"10"}, false, "t",
                ChunkingStrategy.blocks, null, false, null));
    }

    /**
     * A NULL finality flag cannot reach the body: the non-null domain rejects it
     * before any plan is rendered, so it cannot silently behave like "final".
     */
    @Test
    void rejectsANullFinalityFlag() {
        assertDomainViolation(() -> Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_BIGINT), name(TEST_BIGINT),
                new String[]{"0"}, new String[]{"10"}, null, "t",
                ChunkingStrategy.primary_key, null, false, null));
    }

    /**
     * The block strategy plans the block boundary insert and two half-open ctid
     * ranges, without executing anything.
     */
    @Test
    void plansTheBlockStrategy() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_BIGINT), name(TEST_BIGINT), 10, "t",
                ChunkingStrategy.blocks, null, false, null);

        assertEquals(THREE_KINDS, planKinds(plans));
        assertTrue(plans.get(0).getOSqlText().contains("INSERT INTO dml_utils_data.migration_boundary"),
                "the boundary plan is the boundary insert");
        assertTrue(plans.get(1).getOSqlText().contains("ctid")
                        && plans.get(1).getOSqlText().contains("'(0,0)'::tid")
                        && plans.get(1).getOSqlText().contains("'(10,0)'::tid"),
                "the non-final chunk is a half-open ctid range");
        assertTrue(plans.get(2).getOSqlText().contains("'(20,0)'::tid"),
                "the final chunk is a later half-open ctid range");
    }

    /**
     * A text key renders text literals in the chunk predicate and still plans
     * all three statements as a ModifyTable.
     */
    @Test
    void plansATextKeyWithTextLiterals() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_TEXT), name(TEST_TEXT), 10, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(THREE_KINDS, planKinds(plans));
        assertTrue(plans.get(1).getOSqlText().contains("'a'::text"),
                "the non-final text range starts at the synthetic a");
        assertTrue(plans.get(1).getOSqlText().contains("'b'::text"),
                "the non-final text range ends at the synthetic b");
        plans.forEach(plan -> assertEquals("ModifyTable", planNodeType(plan.getOPlan())));
    }

    /**
     * A uuid key renders uuid literals in the chunk predicate and still plans
     * all three statements as a ModifyTable.
     */
    @Test
    void plansAUuidKeyWithUuidLiterals() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_UUID), name(TEST_UUID), 10, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(THREE_KINDS, planKinds(plans));
        assertTrue(plans.get(1).getOSqlText()
                        .contains("'00000000-0000-0000-0000-000000000000'::uuid"),
                "the non-final uuid range starts at the all-zero value");
        assertTrue(plans.get(1).getOSqlText()
                        .contains("'00000000-0000-0000-0000-000000000001'::uuid"),
                "the non-final uuid range ends at the all-zero-plus-one value");
        plans.forEach(plan -> assertEquals("ModifyTable", planNodeType(plan.getOPlan())));
    }

    /**
     * A composite key renders a row-value predicate with each position cast to
     * its own kind (bigint and text here).
     */
    @Test
    void plansACompositeKeyWithEachKindsLiteral() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_COMPOSITE_MIXED),
                name(TEST_COMPOSITE_MIXED), 10, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(THREE_KINDS, planKinds(plans), "the three plan kinds come back in order");
        String nonFinal = plans.get(1).getOSqlText();
        assertTrue(nonFinal.contains("t.a = '0'::bigint"),
                "the predicate constrains the composite key column by column");
        assertTrue(nonFinal.contains("t.b >= 'a'::text"),
                "the text position uses a text literal bound to its column");
        assertTrue(plans.get(2).getOSqlText().contains("t.b <= "),
                "the final composite chunk is inclusive");
    }

    /**
     * Each row carries the statement that was explained and its plan: the
     * boundary insert and the chunk updates all plan as a ModifyTable, and the
     * non-final chunk uses a half-open range while the final one is inclusive.
     */
    @Test
    void plansTheBoundaryInsertAndBothChunkForms() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_BIGINT), name(TEST_BIGINT), 10, "t", ChunkingStrategy.primary_key, null, false, null);

        ExplainMigrationChunksRecord boundary = plans.get(0);
        assertTrue(boundary.getOSqlText().contains("INSERT INTO dml_utils_data.migration_boundary"),
                "the boundary plan explains the boundary insert");
        assertEquals("ModifyTable", planNodeType(boundary.getOPlan()));

        ExplainMigrationChunksRecord nonFinal = plans.get(1);
        assertTrue(nonFinal.getOSqlText().contains("t.id < "),
                "the non-final chunk is half-open");
        assertEquals("ModifyTable", planNodeType(nonFinal.getOPlan()));

        ExplainMigrationChunksRecord finalChunk = plans.get(2);
        assertTrue(finalChunk.getOSqlText().contains("t.id <= "),
                "the final chunk is inclusive");
        assertEquals("ModifyTable", planNodeType(finalChunk.getOPlan()));
    }

    /**
     * The call is read-only: it creates no run or boundary and does not run the
     * template (the row this test inserts keeps its payload).
     */
    @Test
    void writesNothing() {
        dsl.insertInto(TEST_BIGINT, TEST_BIGINT.ID, TEST_BIGINT.PAYLOAD)
                .values(1L, "original")
                .execute();

        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT), 10, "t",
                ChunkingStrategy.primary_key, null, false, null);

        assertEquals(THREE_KINDS, planKinds(plans), "the read-only call still returns the plans");
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN), "no run is created");
        assertEquals(0, dsl.fetchCount(MIGRATION_BOUNDARY), "no boundary is written");
        assertEquals("original",
                dsl.select(TEST_BIGINT.PAYLOAD)
                        .from(TEST_BIGINT)
                        .where(TEST_BIGINT.ID.eq(1L))
                        .fetchOne(TEST_BIGINT.PAYLOAD),
                "the template must not run");
    }

    /**
     * A template without the required tokens is rejected with {@code 22023}
     * before any plan is produced.
     */
    @Test
    void rejectsABadTemplate() {
        assertSqlState("22023", () -> Routines.explainMigrationChunks(dsl.configuration(),
                "UPDATE nothing", schema(TEST_BIGINT), name(TEST_BIGINT), 10, "t", ChunkingStrategy.primary_key, null, false, null));
    }

    /**
     * A table whose primary key is an unsupported type is rejected with
     * {@code 22023}.
     */
    @Test
    void rejectsAnUnsupportedKeyType() {
        assertSqlState("22023", () -> Routines.explainMigrationChunks(dsl.configuration(),
                TEMPLATE, schema(TEST_NUMERIC), name(TEST_NUMERIC), 10, "t", ChunkingStrategy.primary_key, null, false, null));
    }

    /**
     * A missing driving table is rejected with {@code 42P01}.
     */
    @Test
    void rejectsAMissingTable() {
        assertSqlState("42P01", () -> Routines.explainMigrationChunks(dsl.configuration(),
                TEMPLATE, "dml_utils_fixtures", "no_such_table", 10, "t", ChunkingStrategy.primary_key, null, false, null));
    }

    /**
     * The block strategy rejects a partitioned table with {@code 42809}.
     */
    @Test
    void rejectsAPartitionedTableForBlocks() {
        assertSqlState("42809", () -> Routines.explainMigrationChunks(dsl.configuration(),
                TEMPLATE, "dml_utils_fixtures", "test_partitioned", 10, "t", ChunkingStrategy.blocks, null, false, null));
    }

    /**
     * The explicit-boundary form explains one chunk whose first key column
     * differs, so the predicate is the full three-box decomposition.
     */
    @Test
    void explainsAChunkWhoseFirstKeyColumnDiffers() {
        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_COMPOSITE_MIXED), name(TEST_COMPOSITE_MIXED),
                new String[]{"7", "a"}, new String[]{"9", "b"}, false, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(1, plans.size(), "one row for the explained chunk");
        assertEquals("chunk_non_final", plans.get(0).getOPlanKind());
        String sql = plans.get(0).getOSqlText();
        assertTrue(sql.contains("t.a = '7'::bigint AND t.b >= 'a'::text"),
                "the lower tail fixes the shared prefix and opens the suffix");
        assertTrue(sql.contains("t.a > '7'::bigint AND t.a < '9'::bigint"),
                "the middle box ranges over the first differing column");
        assertTrue(sql.contains("t.a = '9'::bigint AND t.b < 'b'::text"),
                "the upper tail fixes the end column and closes the suffix");
        assertEquals("ModifyTable", planNodeType(plans.get(0).getOPlan()));
    }

    /**
     * A chunk whose leading key column is equal in both boundaries (only the
     * second column differs) renders the single-box prefix-equality shape that
     * the synthetic explain never produces.
     */
    @Test
    void explainsAChunkWhoseLeadingKeyColumnIsEqual() {
        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_COMPOSITE_MIXED), name(TEST_COMPOSITE_MIXED),
                new String[]{"7", "a"}, new String[]{"7", "b"}, false, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(1, plans.size());
        assertEquals("chunk_non_final", plans.get(0).getOPlanKind());
        String sql = plans.get(0).getOSqlText();
        assertTrue(sql.contains("t.a = '7'::bigint AND t.b >= 'a'::text AND t.b < 'b'::text"),
                "the whole range is one equality-plus-scalar-range box");
        assertFalse(sql.contains(" OR "), "a single differing last column is one box");
        assertEquals("ModifyTable", planNodeType(plans.get(0).getOPlan()));
    }

    /**
     * The explicit final chunk uses an inclusive upper bound on its last key
     * column.
     */
    @Test
    void explainsAnExplicitFinalChunkInclusively() {
        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_COMPOSITE_MIXED), name(TEST_COMPOSITE_MIXED),
                new String[]{"7", "a"}, new String[]{"7", "b"}, true, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals("chunk_final", plans.get(0).getOPlanKind());
        assertTrue(plans.get(0).getOSqlText().contains("t.b <= 'b'::text"),
                "the final chunk captures the upper boundary");
    }

    /**
     * A three-column key whose second column differs renders the three-box
     * decomposition: a lower tail, the middle and an upper tail.
     */
    @Test
    void explainsAThreeColumnChunkWhoseMiddleKeyColumnDiffers() {
        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_COMPOSITE_THREE), name(TEST_COMPOSITE_THREE),
                new String[]{"1", "a", "00000000-0000-0000-0000-000000000000"},
                new String[]{"1", "b", "00000000-0000-0000-0000-000000000001"}, false, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(1, plans.size());
        String sql = plans.get(0).getOSqlText();
        assertTrue(sql.contains("t.b = '1'::bigint AND t.a = 'a'::text"
                        + " AND t.c >= '00000000-0000-0000-0000-000000000000'::uuid"),
                "the lower tail fixes the shared prefix");
        assertTrue(sql.contains("t.b = '1'::bigint AND t.a > 'a'::text AND t.a < 'b'::text"),
                "the middle box ranges over the differing column");
        assertTrue(sql.contains("t.b = '1'::bigint AND t.a = 'b'::text"
                        + " AND t.c < '00000000-0000-0000-0000-000000000001'::uuid"),
                "the upper tail fixes the end column");
    }

    /**
     * A three-column key where only the last column differs renders one scalar
     * range box.
     */
    @Test
    void explainsAThreeColumnChunkWhoseLastKeyColumnDiffers() {
        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_COMPOSITE_THREE), name(TEST_COMPOSITE_THREE),
                new String[]{"1", "a", "00000000-0000-0000-0000-000000000000"},
                new String[]{"1", "a", "00000000-0000-0000-0000-000000000001"}, false, "t", ChunkingStrategy.primary_key, null, false, null);

        assertEquals(1, plans.size(), "one row for the explicit chunk");
        String sql = plans.get(0).getOSqlText();
        assertTrue(sql.contains("t.b = '1'::bigint AND t.a = 'a'::text"));
        assertTrue(sql.contains("t.c >= '00000000-0000-0000-0000-000000000000'::uuid"));
        assertTrue(sql.contains("t.c < '00000000-0000-0000-0000-000000000001'::uuid"));
        assertFalse(sql.contains(" OR "), "only the last column differs, so one box");
    }

    /**
     * A reversed, equal or arity-mismatched explicit range is rejected with
     * {@code 22023}.
     *
     * @param description the rejected range shape
     * @param startValues the lower-bound values
     * @param endValues   the upper-bound values
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidExplicitRanges")
    void rejectsInvalidExplicitRanges(String description, String[] startValues,
                                      String[] endValues) {
        assertSqlState("22023", () -> Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_COMPOSITE_MIXED),
                name(TEST_COMPOSITE_MIXED), startValues, endValues, false, "t",
                ChunkingStrategy.primary_key, null, false, null));
    }

    /**
     * The explicit-boundary call is read-only: it writes no run or boundary and
     * does not run the template.
     */
    @Test
    void explicitBoundariesWriteNothing() {
        dsl.insertInto(TEST_BIGINT, TEST_BIGINT.ID, TEST_BIGINT.PAYLOAD)
                .values(1L, "original")
                .execute();

        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT),
                new String[]{"0"}, new String[]{"10"}, false, "t",
                ChunkingStrategy.primary_key, null, false, null);

        assertEquals(1, plans.size(), "the read-only call still returns the chunk plan");
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN), "no run is created");
        assertEquals(0, dsl.fetchCount(MIGRATION_BOUNDARY), "no boundary is written");
        assertEquals("original",
                dsl.select(TEST_BIGINT.PAYLOAD)
                        .from(TEST_BIGINT)
                        .where(TEST_BIGINT.ID.eq(1L))
                        .fetchOne(TEST_BIGINT.PAYLOAD),
                "the template must not run");
    }

    /**
     * A partition-wise primary-key explain renders the selected leaf, not the
     * parent, across the supported partition shapes.
     */
    @Test
    void explainsPartitionWiseLeavesAcrossShapes() {
        for (Table<?> table : List.of(TEST_PARTITIONED_RANGE, TEST_PARTITIONED_LIST,
                TEST_PARTITIONED_HASH, TEST_PARTITIONED_MULTI)) {
            List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                    dsl.configuration(), TEMPLATE, schema(table), name(table), 10, "t",
                    ChunkingStrategy.primary_key, null, true, null);

            assertEquals(THREE_KINDS, planKinds(plans), table.getName());
            assertNotNull(plans.get(0).getOLeafSchemaName(), table.getName());
            String leafName = plans.get(0).getOLeafName();
            assertNotNull(leafName, table.getName());
            assertNotEquals(table.getName(), leafName,
                    "the reported leaf of " + table.getName() + " is a child, not the parent");
            assertTrue(leafName.startsWith(table.getName() + "_"),
                    "the reported leaf of " + table.getName() + " is a storage leaf");
            assertTrue(plans.get(0).getOSqlText().contains(leafName),
                    "the plan targets the selected leaf of " + table.getName());
        }
    }

    /**
     * A NULL leaf ordinal selects the first leaf and an explicit ordinal selects
     * that leaf.
     */
    @Test
    void selectsTheRequestedPartitionLeaf() {
        List<ExplainMigrationChunksRecord> first = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_RANGE),
                name(TEST_PARTITIONED_RANGE), 10, "t", ChunkingStrategy.primary_key, null,
                true, null);
        assertEquals(1, first.get(0).getOLeafOrdinal());
        assertEquals("test_partitioned_range_low", first.get(0).getOLeafName());
        assertTrue(first.get(0).getOSqlText().contains("test_partitioned_range_low"));

        List<ExplainMigrationChunksRecord> second = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_RANGE),
                name(TEST_PARTITIONED_RANGE), 10, "t", ChunkingStrategy.primary_key, null,
                true, 2);
        assertEquals(2, second.get(0).getOLeafOrdinal());
        assertEquals("test_partitioned_range_mid", second.get(0).getOLeafName());
        assertTrue(second.get(0).getOSqlText().contains("test_partitioned_range_mid"));
    }

    /**
     * A leaf selector is rejected for a non-partition-wise call, and a missing
     * ordinal is rejected for a partition-wise call.
     */
    @Test
    void rejectsInvalidPartitionLeafSelection() {
        assertSqlState("22023", () -> Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_BIGINT), name(TEST_BIGINT), 10, "t",
                ChunkingStrategy.primary_key, null, false, 1));
        // Ordinal 0 is the plausible off-by-one value; leaves are 1-based.
        assertSqlState("22023", () -> Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_RANGE),
                name(TEST_PARTITIONED_RANGE), 10, "t", ChunkingStrategy.primary_key, null,
                true, 0));
        assertSqlState("22023", () -> Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_RANGE),
                name(TEST_PARTITIONED_RANGE), 10, "t", ChunkingStrategy.primary_key, null,
                true, 999));
    }

    /**
     * Partition-wise ordered_key validates the parent and child indexes and
     * renders the selected leaf.
     */
    @Test
    void explainsAPartitionWiseOrderedKeyLeaf() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_RANGE),
                name(TEST_PARTITIONED_RANGE), 10, "t", ChunkingStrategy.ordered_key,
                "test_partitioned_range_ordered_key_idx", true, 1);

        assertEquals(THREE_KINDS, planKinds(plans));
        assertEquals("test_partitioned_range_low", plans.get(0).getOLeafName());
        assertTrue(plans.get(1).getOSqlText().contains("test_partitioned_range_low"));
    }

    /**
     * A multi-level parent resolves a storage leaf and validates the matching
     * descendant child index.
     */
    @Test
    void explainsAMultiLevelPartitionWiseLeaf() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_MULTI),
                name(TEST_PARTITIONED_MULTI), 10, "t", ChunkingStrategy.ordered_key,
                "test_partitioned_multi_ordered_key_idx", true, null);

        assertEquals(THREE_KINDS, planKinds(plans));
        String leafName = plans.get(0).getOLeafName();
        assertNotNull(leafName);
        assertNotEquals(TEST_PARTITIONED_MULTI.getName(), leafName);
        assertTrue(leafName.startsWith(TEST_PARTITIONED_MULTI.getName() + "_"),
                "the reported leaf is a storage leaf: " + leafName);
        assertTrue(plans.get(0).getOSqlText().contains(leafName));
    }

    /**
     * Partition-wise blocks renders a ctid range against the selected leaf, not
     * the parent.
     */
    @Test
    void explainsAPartitionWiseBlockLeaf() {
        List<ExplainMigrationChunksRecord> plans = Routines.explainMigrationChunks(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_RANGE),
                name(TEST_PARTITIONED_RANGE), 10, "t", ChunkingStrategy.blocks, null, true, 1);

        assertEquals(THREE_KINDS, planKinds(plans));
        assertEquals(1, plans.get(0).getOLeafOrdinal());
        String leafName = plans.get(0).getOLeafName();
        assertEquals("test_partitioned_range_low", leafName);
        assertTrue(plans.get(0).getOSqlText().contains(leafName),
                "the boundary plan targets the selected leaf");
        assertTrue(plans.get(1).getOSqlText().contains(leafName)
                        && plans.get(1).getOSqlText().contains("ctid"),
                "the block chunk targets the selected leaf");
    }

    /**
     * An empty partition tree reports that the parent has no storage leaves
     * instead of a missing-NULL-ordinal message, on both explain forms.
     */
    @Test
    void rejectsAnEmptyPartitionTree() {
        DataAccessException chunksFailure = assertThrows(DataAccessException.class,
                () -> Routines.explainMigrationChunks(
                        dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_EMPTY),
                        name(TEST_PARTITIONED_EMPTY), 10, "t",
                        ChunkingStrategy.primary_key, null, true, null));
        assertEquals("22023", sqlState(chunksFailure));
        assertTrue(chunksFailure.getMessage().contains("has no storage leaves"),
                chunksFailure.getMessage());
        DataAccessException chunkFailure = assertThrows(DataAccessException.class,
                () -> Routines.explainMigrationChunk(
                        dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_EMPTY),
                        name(TEST_PARTITIONED_EMPTY), new String[]{"0"}, new String[]{"10"},
                        false, "t", ChunkingStrategy.primary_key, null, true, null));
        assertEquals("22023", sqlState(chunkFailure));
        assertTrue(chunkFailure.getMessage().contains("has no storage leaves"),
                chunkFailure.getMessage());
    }

    /**
     * The explicit form renders one chunk against the selected partition leaf.
     */
    @Test
    void explainsAnExplicitPartitionWiseChunk() {
        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_RANGE),
                name(TEST_PARTITIONED_RANGE), new String[]{"0"}, new String[]{"100"},
                false, "t", ChunkingStrategy.primary_key, null, true, 1);

        assertEquals(1, plans.size());
        assertEquals(1, plans.get(0).getOLeafOrdinal());
        assertEquals("test_partitioned_range_low", plans.get(0).getOLeafName());
        assertTrue(plans.get(0).getOSqlText().contains("test_partitioned_range_low"));
    }

    /**
     * The explicit form resolves a partition-wise ordered key through the parent
     * index and renders the selected leaf.
     */
    @Test
    void explainsAnExplicitPartitionWiseOrderedKeyChunk() {
        List<ExplainMigrationChunkRecord> plans = Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_PARTITIONED_RANGE),
                name(TEST_PARTITIONED_RANGE), new String[]{"0"}, new String[]{"100"},
                false, "t", ChunkingStrategy.ordered_key,
                "test_partitioned_range_ordered_key_idx", true, 1);

        assertEquals(1, plans.size());
        assertEquals(1, plans.get(0).getOLeafOrdinal());
        assertEquals("test_partitioned_range_low", plans.get(0).getOLeafName());
        assertTrue(plans.get(0).getOSqlText().contains("test_partitioned_range_low"));
    }

    /**
     * The explicit form rejects a leaf selector on a non-partition-wise call.
     */
    @Test
    void rejectsAnExplicitLeafSelectorWithoutPartitionWise() {
        assertSqlState("22023", () -> Routines.explainMigrationChunk(
                dsl.configuration(), TEMPLATE, schema(TEST_BIGINT), name(TEST_BIGINT),
                new String[]{"0"}, new String[]{"10"}, false, "t",
                ChunkingStrategy.primary_key, null, false, 1));
    }
}
