package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedQuoted.TEST_PARTITIONED_QUOTED;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitioned_22odd_22.TEST_PARTITIONED__22ODD_22;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.build_block_leaf_boundary_population_sql}: the
 * returned statement inserts one block-chunk start per {@code i_chunk_size} blocks
 * of the named leaf, appends them after the run's existing boundaries and tags
 * them with the leaf ordinal. Bad inputs are rejected with {@code 22023}.
 */
class BuildBlockLeafBoundaryPopulationSqlTest extends PartitionTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";
    private static final String LOW = "test_partitioned_range_low";
    private static final String HIGH = "test_partitioned_range_high";
    private static final String QUOTED = "test partitioned \"odd\"";

    /**
     * Empties the range and quoted fixtures and the migration metadata between
     * tests (quotesALeafNameThatNeedsIt inserts into the quoted leaf directly).
     */
    @BeforeEach
    void reset() {
        resetRunsAndRange();
        dsl.truncate(TEST_PARTITIONED_QUOTED).execute();
    }

    /**
     * The statement names the leaf and, when executed, inserts one start per
     * chunk of blocks with the requested leaf ordinal and no per-leaf terminal.
     */
    @Test
    void insertsOneStartPerBlockChunkForTheLeaf() {
        insertManyRows(0, 100);
        long blockCount = leafBlocks(LOW);
        assertTrue(blockCount > 1, "the seeded leaf should span several blocks");
        long runId = populatePartitionWise("block-leaf-builder", "test_partitioned_range", TEMPLATE, ChunkingStrategy.blocks, 1, null);

        int lowOrdinal = leafOrdinal(runId, LOW);
        String sql = Routines.buildBlockLeafBoundaryPopulationSql(dsl.configuration(),
                PARTITION_SCHEMA, LOW, runId, 1L, lowOrdinal);

        assertTrue(sql.contains("INSERT INTO dml_utils_data.migration_boundary"));
        assertTrue(sql.contains(PARTITION_SCHEMA + "." + LOW));

        dsl.execute(sql);

        List<MigrationBoundaryRecord> boundaries = boundaries(runId);
        assertEquals(blockCount, boundaries.size(), "one start per block at chunk size one");
        for (int i = 0; i < boundaries.size(); i++) {
            assertEquals(i, boundaries.get(i).getBoundaryNo().intValue());
            assertEquals(lowOrdinal, boundaries.get(i).getLeafOrdinal());
            assertEquals(i, boundaries.get(i).getBoundaryId().getBigintValues()[0].intValue(),
                    "start i is block i");
        }
    }

    /**
     * A later leaf appends after every boundary already committed for the run.
     */
    @Test
    void appendsAfterTheAlreadyCommittedBoundaries() {
        insertManyRows(0, 50);
        insertManyRows(200, 50);
        long lowBlocks = leafBlocks(LOW);
        long highBlocks = leafBlocks(HIGH);
        long runId = populatePartitionWise("block-leaf-builder", "test_partitioned_range", TEMPLATE, ChunkingStrategy.blocks, 2, null);
        int lowOrdinal = leafOrdinal(runId, LOW);
        int highOrdinal = leafOrdinal(runId, HIGH);

        dsl.execute(Routines.buildBlockLeafBoundaryPopulationSql(dsl.configuration(),
                PARTITION_SCHEMA, LOW, runId, 2L, lowOrdinal));
        dsl.execute(Routines.buildBlockLeafBoundaryPopulationSql(dsl.configuration(),
                PARTITION_SCHEMA, HIGH, runId, 2L, highOrdinal));

        List<MigrationBoundaryRecord> boundaries = boundaries(runId);
        long lowStarts = (lowBlocks + 1) / 2;
        long highStarts = (highBlocks + 1) / 2;
        assertEquals(lowStarts + highStarts, boundaries.size());
        for (int i = 0; i < lowStarts; i++) {
            assertEquals(i, boundaries.get(i).getBoundaryNo().intValue());
            assertEquals(lowOrdinal, boundaries.get(i).getLeafOrdinal());
        }
        for (int i = 0; i < highStarts; i++) {
            MigrationBoundaryRecord boundary = boundaries.get((int) (lowStarts + i));
            assertEquals(lowStarts + i, boundary.getBoundaryNo().longValue());
            assertEquals(highOrdinal, boundary.getLeafOrdinal());
            assertEquals(i * 2L, boundary.getBoundaryId().getBigintValues()[0].longValue());
        }
    }

    /**
     * A chunk size near the bigint maximum would overflow the old
     * {@code block_count + chunk_size - 1} start-count expression; the safe form
     * still yields one start at block 0 for the leaf.
     */
    @Test
    void aHugeChunkSizeDoesNotOverflowTheStartCount() {
        insertManyRows(0, 100);
        long runId = populatePartitionWise("block-leaf-builder-huge", "test_partitioned_range",
                TEMPLATE, ChunkingStrategy.blocks, 1, null);
        int ordinal = leafOrdinal(runId, LOW);

        dsl.execute(Routines.buildBlockLeafBoundaryPopulationSql(dsl.configuration(),
                PARTITION_SCHEMA, LOW, runId, Long.MAX_VALUE, ordinal));

        List<MigrationBoundaryRecord> boundaries = boundaries(runId);
        assertEquals(1, boundaries.size(), "one start for the whole leaf");
        assertEquals(0L, boundaries.getFirst().getBoundaryNo().longValue());
        assertEquals(0L, boundaries.getFirst().getBoundaryId().getBigintValues()[0]);
    }

    /**
     * A leaf name that needs quoting survives the identifier round trip: the
     * builder embeds {@code format('%I.%I')} as a literal and the server resolves
     * it with {@code ::regclass}, so the space and embedded double quote stay part
     * of the name instead of breaking the statement.
     */
    @Test
    void quotesALeafNameThatNeedsIt() {
        dsl.insertInto(TEST_PARTITIONED__22ODD_22,
                        TEST_PARTITIONED__22ODD_22.ID, TEST_PARTITIONED__22ODD_22.PAYLOAD)
                .values(1L, "a")
                .values(2L, "b")
                .execute();
        long runId = populatePartitionWise("block-leaf-quoted", "test_partitioned_quoted",
                TEMPLATE, ChunkingStrategy.blocks, 1, null);
        int ordinal = leafOrdinal(runId, QUOTED);

        String sql = Routines.buildBlockLeafBoundaryPopulationSql(dsl.configuration(),
                PARTITION_SCHEMA, QUOTED, runId, 1L, ordinal);

        assertTrue(sql.contains("\"test partitioned \"\"odd\"\"\""),
                "the leaf name is identifier-quoted in the generated statement");
        dsl.execute(sql);

        List<MigrationBoundaryRecord> boundaries = boundaries(runId);
        assertFalse(boundaries.isEmpty(), "the quoted leaf has at least one block");
        for (MigrationBoundaryRecord boundary : boundaries) {
            assertEquals(ordinal, boundary.getLeafOrdinal(),
                    "the quoted leaf's starts carry its manifest ordinal");
        }
    }

    /**
     * An empty leaf contributes no boundaries.
     */
    @Test
    void insertsNothingForAnEmptyLeaf() {
        long runId = populatePartitionWise("block-leaf-builder", "test_partitioned_range", TEMPLATE, ChunkingStrategy.blocks, 1, null);

        dsl.execute(Routines.buildBlockLeafBoundaryPopulationSql(dsl.configuration(),
                PARTITION_SCHEMA, LOW, runId, 1L, 1));

        assertEquals(0, boundaries(runId).size());
    }

    /**
     * A NULL run id, a non-positive chunk size and a leaf ordinal below one are
     * rejected.
     */
    @Test
    void rejectsBadInputs() {
        long runId = populatePartitionWise("block-leaf-builder", "test_partitioned_range", TEMPLATE, ChunkingStrategy.blocks, 1, null);

        assertDomainViolation(() -> Routines.buildBlockLeafBoundaryPopulationSql(
                dsl.configuration(), PARTITION_SCHEMA, LOW, null, 1L, 1));
        assertDomainViolation(() -> Routines.buildBlockLeafBoundaryPopulationSql(
                dsl.configuration(), PARTITION_SCHEMA, LOW, runId, null, 1));
        assertDomainViolation(() -> Routines.buildBlockLeafBoundaryPopulationSql(
                dsl.configuration(), PARTITION_SCHEMA, LOW, runId, 0L, 1));
        assertDomainViolation(() -> Routines.buildBlockLeafBoundaryPopulationSql(
                dsl.configuration(), PARTITION_SCHEMA, LOW, runId, -1L, 1));
        assertDomainViolation(() -> Routines.buildBlockLeafBoundaryPopulationSql(
                dsl.configuration(), PARTITION_SCHEMA, LOW, runId, 1L, null));
        assertDomainViolation(() -> Routines.buildBlockLeafBoundaryPopulationSql(
                dsl.configuration(), PARTITION_SCHEMA, LOW, runId, 1L, 0));
    }


    private void insertManyRows(int firstId, int count) {
        dsl.execute("INSERT INTO " + PARTITION_SCHEMA + ".test_partitioned_range"
                        + " (id, payload) SELECT g, repeat('x', 200)"
                        + " FROM generate_series(?, ?) AS g",
                firstId, firstId + count - 1);
    }

    private long leafBlocks(String leafName) {
        return dsl.fetchOne(
                        "SELECT pg_catalog.pg_relation_size(?::regclass)"
                                + " / pg_catalog.current_setting('block_size')::bigint",
                        PARTITION_SCHEMA + "." + leafName)
                .get(0, Long.class);
    }


}
