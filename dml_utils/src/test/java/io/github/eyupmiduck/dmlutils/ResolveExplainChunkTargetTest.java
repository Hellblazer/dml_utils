package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.ResolveExplainChunkTarget;
import org.junit.jupiter.api.Test;

import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKey.TEST_ORDERED_KEY;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedEmpty.TEST_PARTITIONED_EMPTY;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies {@code dml_utils_lib.resolve_explain_chunk_target}: it resolves the
 * plan schema/table, partition leaf and key columns/kinds shared by the two
 * public explain functions, and preserves their validation order and
 * diagnostics.
 */
class ResolveExplainChunkTargetTest extends PostgresTestBase {

    private static final String ORDERED_KEY_INDEX = "test_ordered_key_created_at_id_idx";

    /**
     * A plain primary_key target resolves to the driving table itself with its
     * primary-key column and kind and no leaf selection.
     */
    @Test
    void resolvesAPrimaryKeyTarget() {
        ResolveExplainChunkTarget target = Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_BIGINT), name(TEST_BIGINT),
                ChunkingStrategy.primary_key, null, false, null, false);

        assertEquals(schema(TEST_BIGINT), target.getOPlanSchemaName());
        assertEquals(name(TEST_BIGINT), target.getOPlanTableName());
        assertNull(target.getOLeafSchemaName());
        assertNull(target.getOLeafName());
        assertNull(target.getOLeafOrdinal());
        assertArrayEquals(new String[]{"id"}, target.getOKeyColumns());
        assertArrayEquals(new String[]{"bigint"}, target.getOKeyKinds());
    }

    /**
     * An ordered_key target resolves the index columns and kinds in key order.
     */
    @Test
    void resolvesAnOrderedKeyTarget() {
        ResolveExplainChunkTarget target = Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_ORDERED_KEY), name(TEST_ORDERED_KEY),
                ChunkingStrategy.ordered_key, ORDERED_KEY_INDEX, false, null, false);

        assertEquals(schema(TEST_ORDERED_KEY), target.getOPlanSchemaName());
        assertEquals(name(TEST_ORDERED_KEY), target.getOPlanTableName());
        assertArrayEquals(new String[]{"created_at", "id"}, target.getOKeyColumns());
        assertArrayEquals(new String[]{"timestamptz", "bigint"}, target.getOKeyKinds());
    }

    /**
     * A blocks target validates the plain heap and returns the ctid/bigint
     * placeholders used by the block renderer.
     */
    @Test
    void resolvesABlocksTarget() {
        ResolveExplainChunkTarget target = Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_BIGINT), name(TEST_BIGINT),
                ChunkingStrategy.blocks, null, false, null, false);

        assertEquals(schema(TEST_BIGINT), target.getOPlanSchemaName());
        assertEquals(name(TEST_BIGINT), target.getOPlanTableName());
        assertArrayEquals(new String[]{"ctid"}, target.getOKeyColumns());
        assertArrayEquals(new String[]{"bigint"}, target.getOKeyKinds());
    }

    /**
     * With the explicit-chunk flag set, blocks are rejected with {@code 0A000}
     * before the strategy/index check: even an index supplied with blocks must
     * not replace the block diagnostic with {@code 22023}.
     */
    @Test
    void rejectsBlocksBeforeTheStrategyIndexCheck() {
        assertSqlState("0A000", () -> Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_BIGINT), name(TEST_BIGINT),
                ChunkingStrategy.blocks, "test_bigint_pkey", false, null, true));
    }

    /**
     * A partition-wise call resolves the requested leaf and returns it as the
     * plan target; NULL selects the first leaf and an explicit ordinal selects
     * that leaf.
     */
    @Test
    void resolvesAPartitionWiseLeaf() {
        ResolveExplainChunkTarget first = Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_PARTITIONED_RANGE), name(TEST_PARTITIONED_RANGE),
                ChunkingStrategy.primary_key, null, true, null, false);

        assertEquals(1, first.getOLeafOrdinal());
        assertNotNull(first.getOLeafSchemaName());
        assertNotNull(first.getOLeafName());
        assertEquals(first.getOLeafSchemaName(), first.getOPlanSchemaName());
        assertEquals(first.getOLeafName(), first.getOPlanTableName());
        assertArrayEquals(new String[]{"id"}, first.getOKeyColumns());

        ResolveExplainChunkTarget second = Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_PARTITIONED_RANGE), name(TEST_PARTITIONED_RANGE),
                ChunkingStrategy.primary_key, null, true, 2, false);

        assertEquals(2, second.getOLeafOrdinal());
        assertEquals(second.getOLeafSchemaName(), second.getOPlanSchemaName());
        assertEquals(second.getOLeafName(), second.getOPlanTableName());
    }

    /**
     * A leaf selector on a non-partition-wise call, an unknown ordinal, an empty
     * partition tree and a blocks table that is not a plain heap are rejected
     * with their preserved SQLSTATEs.
     */
    @Test
    void rejectsInvalidLeafAndRelationTargets() {
        assertSqlState("22023", () -> Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_BIGINT), name(TEST_BIGINT),
                ChunkingStrategy.primary_key, null, false, 1, false));
        assertSqlState("22023", () -> Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_PARTITIONED_RANGE), name(TEST_PARTITIONED_RANGE),
                ChunkingStrategy.primary_key, null, true, 999, false));
        assertSqlState("22023", () -> Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_PARTITIONED_EMPTY), name(TEST_PARTITIONED_EMPTY),
                ChunkingStrategy.primary_key, null, true, null, false));
        assertSqlState("42809", () -> Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_PARTITIONED_RANGE), name(TEST_PARTITIONED_RANGE),
                ChunkingStrategy.blocks, null, false, null, false));
    }

    /**
     * A missing table and an ordered_key call without its index are rejected
     * with the same errors as the public explain functions.
     */
    @Test
    void rejectsAMissingTableAndAMissingOrderedKeyIndex() {
        assertSqlState("42P01", () -> Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_BIGINT), "no_such_table",
                ChunkingStrategy.primary_key, null, false, null, false));
        assertSqlState("22023", () -> Routines.resolveExplainChunkTarget(
                dsl.configuration(), schema(TEST_ORDERED_KEY), name(TEST_ORDERED_KEY),
                ChunkingStrategy.ordered_key, null, false, null, false));
    }
}
