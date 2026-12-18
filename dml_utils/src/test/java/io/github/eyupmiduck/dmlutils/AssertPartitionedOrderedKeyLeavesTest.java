package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;


import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRunLeaf.MIGRATION_RUN_LEAF;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.assert_partitioned_ordered_key_leaves}: it
 * validates the resolved parent index before the per-leaf walk (including for a
 * run with an empty manifest) and rejects a NULL run id through its domain.
 */
class AssertPartitionedOrderedKeyLeavesTest extends PartitionTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";
    private static final String PARENT_INDEX = "test_partitioned_range_ordered_key_idx";
    private static final String ON_ONLY_INDEX = "test_partitioned_range_parent_on_only_idx";

    /**
     * Runs a test body with cleanup that cannot mask the body's failure: a
     * cleanup error is attached as suppressed to the primary failure, or thrown
     * when the body succeeded.
     *
     * @param body    the test body
     * @param cleanup the restore action
     * @throws Exception if the body or cleanup fails
     */
    private static void withCleanup(TestBody body, TestCleanup cleanup) throws Exception {
        Throwable failure = null;
        try {
            body.run();
        } catch (Exception | Error error) {
            failure = error;
            throw error;
        } finally {
            try {
                cleanup.run();
            } catch (Exception | Error cleanupError) {
                if (failure != null) {
                    failure.addSuppressed(cleanupError);
                } else {
                    throw cleanupError;
                }
            }
        }
    }

    /**
     * Empties the fixture and the migration metadata between tests.
     */
    @BeforeEach
    void reset() {
        resetRunsAndRange();
    }

    /**
     * A valid parent index and manifest pass the check.
     */
    @Test
    void acceptsAValidManifest() {
        long runId = populatePartitionWise("key-leaves-valid", PARTITIONED_RANGE, TEMPLATE,
                ChunkingStrategy.ordered_key, 1, PARENT_INDEX);

        assertDoesNotThrow(() -> Routines.assertPartitionedOrderedKeyLeaves(
                dsl.configuration(), runId, PARENT_INDEX));
    }

    /**
     * An unusable (ON ONLY) parent index is reported at the parent level before the
     * leaf walk, so a run with no manifest cannot validate nothing.
     */
    @Test
    void rejectsAnUnusableParentIndexEvenWithoutLeaves() throws Exception {
        long runId = insertOrderedRun(uniqueLabel("key-leaves-on-only"), ON_ONLY_INDEX);
        withCleanup(() -> {
            executeAsOwner("CREATE UNIQUE INDEX " + ON_ONLY_INDEX + " ON ONLY "
                    + PARTITION_SCHEMA + "." + PARTITIONED_RANGE + " (id)");

            assertEquals(0, dsl.fetchCount(MIGRATION_RUN_LEAF,
                            MIGRATION_RUN_LEAF.RUN_ID.eq(runId)),
                    "the run intentionally has no manifest");

            assertSqlState("55000", () -> Routines.assertPartitionedOrderedKeyLeaves(
                    dsl.configuration(), runId, ON_ONLY_INDEX));
        }, () -> executeAsOwner("DROP INDEX IF EXISTS " + PARTITION_SCHEMA + "."
                + ON_ONLY_INDEX));
    }

    /**
     * With a real manifest the parent check still wins: replacing the parent index
     * with an ON ONLY one reports the parent-level 55000, not a missing child index
     * for every leaf (the leaf-level 0A000 that the pre-check code produced).
     */
    @Test
    void reportsTheParentBeforeTheLeaves() throws Exception {
        long runId = populatePartitionWise("key-leaves-replaced", PARTITIONED_RANGE, TEMPLATE,
                ChunkingStrategy.ordered_key, 1, PARENT_INDEX);

        executeAsOwner("DROP INDEX " + PARTITION_SCHEMA + "." + PARENT_INDEX);
        withCleanup(() -> {
            executeAsOwner("CREATE UNIQUE INDEX " + PARENT_INDEX + " ON ONLY "
                    + PARTITION_SCHEMA + "." + PARTITIONED_RANGE + " (id)");

            assertSqlState("55000", () -> Routines.assertPartitionedOrderedKeyLeaves(
                    dsl.configuration(), runId, PARENT_INDEX));
        }, () -> {
            executeAsOwner("DROP INDEX IF EXISTS " + PARTITION_SCHEMA + "." + PARENT_INDEX);
            executeAsOwner("CREATE UNIQUE INDEX " + PARENT_INDEX + " ON "
                    + PARTITION_SCHEMA + "." + PARTITIONED_RANGE + " (id)");
        });
    }

    /**
     * The supplied name must be the run's stored ordered_key_index, so a caller
     * cannot validate a different real unique index on the same table
     * ({@code 22023}).
     *
     * @throws Exception if the other index cannot be created or dropped
     */
    @Test
    void rejectsAnIndexThatIsNotTheRunsStoredIndex() throws Exception {
        long runId = populatePartitionWise("key-leaves-mismatch", PARTITIONED_RANGE, TEMPLATE,
                ChunkingStrategy.ordered_key, 1, PARENT_INDEX);
        String otherIndex = "test_partitioned_range_other_unique_idx";

        withCleanup(
                () -> {
                    executeAsOwner("CREATE UNIQUE INDEX " + otherIndex + " ON "
                            + PARTITION_SCHEMA + "." + PARTITIONED_RANGE + " (id, payload)");
                    assertSqlState("22023", () -> Routines.assertPartitionedOrderedKeyLeaves(
                            dsl.configuration(), runId, otherIndex));
                },
                () -> executeAsOwner("DROP INDEX IF EXISTS " + PARTITION_SCHEMA + "."
                        + otherIndex));
    }

    /**
     * A parent index that no longer exists on the run's table is {@code 42704},
     * before any leaf is walked.
     *
     * @throws Exception if the index cannot be dropped or recreated
     */
    @Test
    void rejectsAMissingParentIndex() throws Exception {
        long runId = populatePartitionWise("key-leaves-missing-parent", PARTITIONED_RANGE,
                TEMPLATE, ChunkingStrategy.ordered_key, 1, PARENT_INDEX);
        executeAsOwner("DROP INDEX " + PARTITION_SCHEMA + "." + PARENT_INDEX);
        withCleanup(() -> assertSqlState("42704",
                        () -> Routines.assertPartitionedOrderedKeyLeaves(
                                dsl.configuration(), runId, PARENT_INDEX)),
                () -> executeAsOwner("CREATE UNIQUE INDEX " + PARENT_INDEX + " ON "
                        + PARTITION_SCHEMA + "." + PARTITIONED_RANGE + " (id)"));
    }

    /**
     * A child index that exists in the tree but is not valid/ready fails the
     * per-leaf validation with {@code 55000}, not the missing-child {@code 0A000}.
     *
     * @throws Exception if the child index cannot be flagged or restored
     */
    @Test
    void rejectsAnUnusableChildIndex() throws Exception {
        long runId = populatePartitionWise("key-leaves-bad-child", PARTITIONED_RANGE,
                TEMPLATE, ChunkingStrategy.ordered_key, 1, PARENT_INDEX);
        String child = childIndexFor("test_partitioned_range_low");
        // A system catalog can only be updated by the superuser, not the owner.
        withCleanup(
                () -> {
                    executeAsSuperuser("UPDATE pg_catalog.pg_index"
                            + " SET indisvalid = false, indisready = false"
                            + " WHERE indexrelid = '" + PARTITION_SCHEMA + "." + child
                            + "'::regclass");
                    assertSqlState("55000", () -> Routines.assertPartitionedOrderedKeyLeaves(
                            dsl.configuration(), runId, PARENT_INDEX));
                },
                () -> executeAsSuperuser("UPDATE pg_catalog.pg_index"
                        + " SET indisvalid = true, indisready = true"
                        + " WHERE indexrelid = '" + PARTITION_SCHEMA + "." + child
                        + "'::regclass"));
    }

    /**
     * A NULL run id cannot reach the body: the non-null domain rejects it before
     * the lookup, so it is not reported as a missing run.
     */
    @Test
    void rejectsANullRunId() {
        assertDomainViolation(() -> Routines.assertPartitionedOrderedKeyLeaves(
                dsl.configuration(), null, PARENT_INDEX));
    }

    /**
     * Returns the child index of one leaf under the fixture parent index.
     *
     * @param leaf the storage leaf name
     * @return the child index name
     */
    private String childIndexFor(String leaf) {
        var row = dsl.fetchOne("""
                SELECT ic.relname
                FROM pg_catalog.pg_inherits AS inh
                         JOIN pg_catalog.pg_class AS ic ON ic.oid = inh.inhrelid
                         JOIN pg_catalog.pg_index AS ci ON ci.indexrelid = inh.inhrelid
                         JOIN pg_catalog.pg_class AS tc ON tc.oid = ci.indrelid
                         JOIN pg_catalog.pg_class AS p ON p.oid = inh.inhparent
                         JOIN pg_catalog.pg_namespace AS n ON n.oid = p.relnamespace
                WHERE n.nspname = ? AND p.relname = ? AND tc.relname = ?
                """, PARTITION_SCHEMA, PARENT_INDEX, leaf);
        assertNotNull(row, () -> "no inherited child index for leaf " + leaf);
        return row.get(0, String.class);
    }

    /**
     * Inserts an ordered-key partition-wise run with no manifest, so the parent
     * check is the only thing that can validate anything.
     *
     * @param label the run label
     * @param index the ordered-key index name to store
     * @return the run id
     */
    private long insertOrderedRun(String label, String index) {
        Long runId = dsl.insertInto(MIGRATION_RUN)
                .columns(MIGRATION_RUN.LABEL, MIGRATION_RUN.SQL_TEXT,
                        MIGRATION_RUN.CHUNK_SIZE, MIGRATION_RUN.CHUNK_BY,
                        MIGRATION_RUN.PARTITION_WISE, MIGRATION_RUN.THREADS,
                        MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME,
                        MIGRATION_RUN.DRIVING_TABLE_NAME, MIGRATION_RUN.ORDERED_KEY_INDEX,
                        MIGRATION_RUN.ORDERED_KEY_COLUMNS, MIGRATION_RUN.ORDERED_KEY_KINDS)
                .values(label, "SELECT 1", 1, ChunkingStrategy.ordered_key, true, 1,
                        PARTITION_SCHEMA, PARTITIONED_RANGE, index,
                        new String[]{"id"}, new String[]{"bigint"})
                .returningResult(MIGRATION_RUN.RUN_ID)
                .fetchOne(MIGRATION_RUN.RUN_ID);
        assertNotNull(runId, "the ordered run insert returned no id");
        return runId;
    }

    /**
     * A test body that may throw a checked exception.
     */
    @FunctionalInterface
    private interface TestBody {
        void run() throws Exception;
    }

    /**
     * A cleanup action that may throw a checked exception.
     */
    @FunctionalInterface
    private interface TestCleanup {
        void run() throws Exception;
    }
}
