package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationErrorRecord;
import org.jooq.Field;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedList.TEST_PARTITIONED_LIST;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the caller contract that a chunk template must not change the run's key
 * columns (for every strategy, partition-wise included). Re-keying a primary key
 * moves rows into later pending ranges and processes them again; changing a
 * partition key is rejected by the leaf partition constraint and recorded as a
 * chunk error.
 */
class KeyMutationContractTest extends PostgresTestBase {

    private static final String SCHEMA = "dml_utils_fixtures";
    private static final String REKEY_TABLE = "dml_test_rekey_contract";

    /**
     * Clears the metadata, the list-partitioned fixture and the dynamic re-key
     * table before each test.
     *
     * @throws Exception if cleanup fails
     */
    @BeforeEach
    void resetFixtures() throws Exception {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_PARTITIONED_LIST).execute();
        executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + REKEY_TABLE + " CASCADE");
    }

    /**
     * A primary-key template that raises every key into later pending ranges is
     * processed again by those ranges: rows_affected and sum(n) exceed the source
     * row count. This is documented unsupported behavior; re-keying migrations
     * must INSERT ... SELECT into a new table instead.
     */
    @Test
    void rekeyingTemplateProcessesMovedRowsAgain() throws Exception {
        executeAsOwner("CREATE TABLE " + SCHEMA + "." + REKEY_TABLE
                + " (id bigint PRIMARY KEY, n integer NOT NULL DEFAULT 0)");
        executeAsOwner("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                + SCHEMA + "." + REKEY_TABLE + " TO dml_utils_test, dml_utils_caller");
        executeAsOwner("INSERT INTO " + SCHEMA + "." + REKEY_TABLE + " (id)"
                + " SELECT g * 10 FROM generate_series(1, 100) AS g");
        String label = uniqueLabel("rekey-double");
        String template = "UPDATE <driving_table> SET id = id + 101, n = n + 1"
                + " WHERE <chunking_clause>";
        try {
            Routines.runMigrationChunks(dsl.configuration(), template, SCHEMA,
                    REKEY_TABLE, label, 10, 1, "t", ChunkingStrategy.primary_key,
                    1, 0, null, false, 3, 1000, true);

            long runId = runId(label);
            assertTrue(runCompleted(runId), "the re-keying run completes");
            Table<?> rekeyTable = DSL.table(DSL.name(SCHEMA, REKEY_TABLE));
            Field<Integer> n = DSL.field(DSL.name("n"), Integer.class);
            long sumN = dsl.select(DSL.sum(n))
                    .from(rekeyTable)
                    .fetchOne(0, BigDecimal.class)
                    .longValue();
            int maxN = dsl.select(DSL.max(n))
                    .from(rekeyTable)
                    .fetchOne(0, Integer.class);
            assertTrue(sumN > 100, "rows moved into later pending ranges are processed again");
            assertTrue(maxN > 1, "at least one row is processed more than once");
            assertEquals(migrationRun(runId).getTotalRowsAffected().longValue(), sumN,
                    "rows_affected counts the repeated processing");
            assertRunConsistent(runId);
        } finally {
            executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + REKEY_TABLE + " CASCADE");
        }
    }

    /**
     * In a partition-wise run, a template that changes the partition key fails
     * with 23514 (new row violates the leaf's partition constraint) and records a
     * migration_error row; earlier/later chunks do not falsely complete the run.
     */
    @Test
    void changingThePartitionKeyFailsWith23514AndIsRecorded() {
        dsl.insertInto(TEST_PARTITIONED_LIST, TEST_PARTITIONED_LIST.ID)
                .values(1).values(2).values(3).execute();
        String label = uniqueLabel("partition-key-mutation");
        String template = "UPDATE <driving_table> SET id = 3, payload = 'done'"
                + " WHERE id = 1 AND <chunking_clause>";

        assertSqlState("23514", () -> Routines.runMigrationChunks(dsl.configuration(),
                template, SCHEMA, "test_partitioned_list", label, 2, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, true, 3, 1000, true));

        long runId = runId(label);
        assertFalse(runCompleted(runId), "the partition constraint failure leaves the run incomplete");
        MigrationErrorRecord error = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId))
                .fetchOne();
        assertNotNull(error, "the 23514 partition-key failure is recorded");
        assertEquals("23514", error.getSqlstate());
        assertEquals(1, dsl.fetchCount(TEST_PARTITIONED_LIST,
                        TEST_PARTITIONED_LIST.ID.eq(1)),
                "the failed chunk rolled back its row update");
        assertEquals(0, dsl.fetchCount(TEST_PARTITIONED_LIST,
                        TEST_PARTITIONED_LIST.ID.eq(3)
                                .and(TEST_PARTITIONED_LIST.PAYLOAD.isNotNull())),
                "the target row's payload is unchanged");
        assertEquals(0L, dsl.fetchCount(TEST_PARTITIONED_LIST,
                        TEST_PARTITIONED_LIST.PAYLOAD.eq("done")),
                "no chunk SQL ran successfully");
    }
}
