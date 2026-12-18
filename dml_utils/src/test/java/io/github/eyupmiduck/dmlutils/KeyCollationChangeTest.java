package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKeyText.TEST_ORDERED_KEY_TEXT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the key-collation snapshot: a text key's collation is recorded at run
 * creation and a later collation change fails closed with 55000 on resume,
 * boundary-key resolution and a partition-wise leaf. A legacy row with a NULL
 * snapshot remains resumable.
 */
class KeyCollationChangeTest extends PostgresTestBase {

    private static final String SCHEMA = "dml_utils_fixtures";
    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";
    private static final String PK_TABLE = "dml_test_collation_pk";
    private static final String ORDERED_TABLE = "dml_test_collation_ordered";
    private static final String ORDERED_INDEX = "dml_test_collation_ordered_idx";
    private static final String PARTITIONED_TABLE = "dml_test_collation_part";
    private static final String PARTITIONED_LEAF = "dml_test_collation_part_x";

    /**
     * Resets fixture data and removes dynamic collation tables before each test.
     *
     * @throws Exception if cleanup fails
     */
    @BeforeEach
    void resetFixtures() throws Exception {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_ORDERED_KEY_TEXT).execute();
        executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + PARTITIONED_LEAF + " CASCADE");
        executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + PARTITIONED_TABLE + " CASCADE");
        executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + ORDERED_TABLE + " CASCADE");
        executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + PK_TABLE + " CASCADE");
    }

    /**
     * A primary-key run whose text key collation changes after a failed chunk is
     * rejected with 55000 on resume and by migration_run_boundary_key.
     */
    @Test
    void rejectsAPrimaryKeyCollationChangeOnResume() throws Exception {
        executeAsOwner("CREATE TABLE " + SCHEMA + "." + PK_TABLE
                + " (id text COLLATE \"en-x-icu\" PRIMARY KEY, payload text)");
        executeAsOwner("INSERT INTO " + SCHEMA + "." + PK_TABLE + " (id) VALUES"
                + " ('a'), ('B'), ('c'), ('D'), ('e'), ('g')");
        executeAsOwner("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                + SCHEMA + "." + PK_TABLE + " TO dml_utils_test, dml_utils_caller");
        try {
            String label = uniqueLabel("collation-pk");
            String failing = "UPDATE <driving_table> SET payload = CASE"
                    + " WHEN id = 'c' THEN (length(id) / 0)::text ELSE 'done' END"
                    + " WHERE <chunking_clause>";
            assertSqlState("22012", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(dsl.configuration(),
                    failing, SCHEMA, PK_TABLE, label, 2, 1, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));
            long runId = runId(label);
            assertFalse(runCompleted(runId), "the failing chunk must leave the run incomplete");
            assertTrue(completedChunkStarts(runId) > 0,
                    "chunks before the failing row complete and commit");
            executeAsOwner("ALTER TABLE " + SCHEMA + "." + PK_TABLE
                    + " ALTER COLUMN id TYPE text COLLATE \"C\"");
            io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.setMigrationRunSqlText(dsl.configuration(), label, TEMPLATE);

            assertSqlState("55000", () -> Routines.migrationRunBoundaryKey(
                    dsl.configuration(), runId));
            assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(dsl.configuration(),
                    TEMPLATE, SCHEMA, PK_TABLE, label, 2, 1, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));
        } finally {
            executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + PK_TABLE + " CASCADE");
        }
    }

    /**
     * An ordered-key run over a text unique index rejects a collation change on
     * resume with 55000.
     */
    @Test
    void rejectsAnOrderedKeyCollationChangeOnResume() throws Exception {
        executeAsOwner("CREATE TABLE " + SCHEMA + "." + ORDERED_TABLE
                + " (id text COLLATE \"en-x-icu\" NOT NULL, payload text)");
        executeAsOwner("CREATE UNIQUE INDEX " + ORDERED_INDEX + " ON "
                + SCHEMA + "." + ORDERED_TABLE + " (id)");
        executeAsOwner("INSERT INTO " + SCHEMA + "." + ORDERED_TABLE + " (id) VALUES"
                + " ('a'), ('B'), ('c'), ('D'), ('e'), ('g')");
        executeAsOwner("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                + SCHEMA + "." + ORDERED_TABLE + " TO dml_utils_test, dml_utils_caller");
        try {
            String label = uniqueLabel("collation-ordered");
            String failing = "UPDATE <driving_table> SET payload = CASE"
                    + " WHEN id = 'c' THEN (length(id) / 0)::text ELSE 'done' END"
                    + " WHERE <chunking_clause>";
            assertSqlState("22012", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(dsl.configuration(),
                    failing, SCHEMA, ORDERED_TABLE, label, 2, 1, "t",
                    ChunkingStrategy.ordered_key, 1, 0, ORDERED_INDEX, false, 3, 1000, true));
            long runId = runId(label);
            assertTrue(completedChunkStarts(runId) > 0,
                    "chunks before the failing row complete and commit");
            executeAsOwner("ALTER TABLE " + SCHEMA + "." + ORDERED_TABLE
                    + " ALTER COLUMN id TYPE text COLLATE \"C\"");
            io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.setMigrationRunSqlText(dsl.configuration(), label, TEMPLATE);

            assertSqlState("55000", () -> Routines.migrationRunBoundaryKey(
                    dsl.configuration(), runId));
            assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(dsl.configuration(),
                    TEMPLATE, SCHEMA, ORDERED_TABLE, label, 2, 1, "t",
                    ChunkingStrategy.ordered_key, 1, 0, ORDERED_INDEX, false, 3, 1000, true));
        } finally {
            executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + ORDERED_TABLE + " CASCADE");
        }
    }

    /**
     * A partition-wise run checks the parent and every manifest leaf; changing a
     * non-partition-key text key column's collation fails resume with 55000.
     */
    @Test
    void rejectsAPartitionWiseLeafCollationChange() throws Exception {
        executeAsOwner("CREATE TABLE " + SCHEMA + "." + PARTITIONED_TABLE
                + " (part text NOT NULL, id text COLLATE \"en-x-icu\" NOT NULL,"
                + " payload text, PRIMARY KEY (part, id)) PARTITION BY LIST (part)");
        executeAsOwner("CREATE TABLE " + SCHEMA + "." + PARTITIONED_LEAF
                + " PARTITION OF " + SCHEMA + "." + PARTITIONED_TABLE
                + " FOR VALUES IN ('x')");
        executeAsOwner("INSERT INTO " + SCHEMA + "." + PARTITIONED_TABLE
                + " (part, id) VALUES ('x', 'a'), ('x', 'B'), ('x', 'c'), ('x', 'D')");
        executeAsOwner("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                + SCHEMA + "." + PARTITIONED_TABLE + ", " + SCHEMA + "."
                + PARTITIONED_LEAF + " TO dml_utils_test, dml_utils_caller");
        try {
            String label = uniqueLabel("collation-part");
            long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                    SCHEMA, PARTITIONED_TABLE, label, TEMPLATE, 2, 1,
                    ChunkingStrategy.primary_key, "t", 0, null, true, 3, 1000, true);
            Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId);
            assertNotNull(migrationRun(runId).getBoundariesCalculatedAt());
            executeAsOwner("ALTER TABLE " + SCHEMA + "." + PARTITIONED_TABLE
                    + " ALTER COLUMN id TYPE text COLLATE \"C\"");

            assertSqlState("55000", () -> Routines.migrationRunBoundaryKey(
                    dsl.configuration(), runId));
            assertSqlState("55000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(dsl.configuration(),
                    TEMPLATE, SCHEMA, PARTITIONED_TABLE, label, 2, 1, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, true, 3, 1000, true));
            assertEquals(0, dsl.fetchCount(
                            DSL.table(DSL.name(SCHEMA, PARTITIONED_TABLE)),
                            DSL.field(DSL.name("payload"), String.class).eq("done")),
                    "the rejected run must not process any chunk");
        } finally {
            executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "."
                    + PARTITIONED_TABLE + " CASCADE");
        }
    }

    /**
     * A legacy row whose key-collation snapshot is NULL remains resumable.
     */
    @Test
    void legacyRunWithNullCollationSnapshotRemainsResumable() throws Exception {
        dsl.insertInto(TEST_ORDERED_KEY_TEXT, TEST_ORDERED_KEY_TEXT.NATURAL_KEY)
                .values("k1").execute();
        dsl.insertInto(TEST_ORDERED_KEY_TEXT, TEST_ORDERED_KEY_TEXT.NATURAL_KEY)
                .values("k2").execute();
        String label = uniqueLabel("collation-legacy");
        long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                SCHEMA, TEST_ORDERED_KEY_TEXT.getName(), label, TEMPLATE, 1, 1,
                ChunkingStrategy.primary_key, "t", 0, null, false, 3, 1000, true);
        // A legacy row predates the freeze on the collation snapshot; lift the
        // immutability trigger briefly to simulate it.
        executeAsOwner("ALTER TABLE dml_utils_data.migration_run"
                + " DISABLE TRIGGER migration_run_immutable");
        try {
            dsl.update(MIGRATION_RUN)
                    .setNull(MIGRATION_RUN.PRIMARY_KEY_COLLATIONS)
                    .where(MIGRATION_RUN.RUN_ID.eq(runId))
                    .execute();
        } finally {
            executeAsOwner("ALTER TABLE dml_utils_data.migration_run"
                    + " ENABLE TRIGGER migration_run_immutable");
        }

        io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(dsl.configuration(), TEMPLATE, SCHEMA,
                TEST_ORDERED_KEY_TEXT.getName(), label, 1, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

        assertTrue(runCompleted(label), "a legacy NULL collation snapshot must remain resumable");
        assertEquals(2, dsl.fetchCount(TEST_ORDERED_KEY_TEXT,
                TEST_ORDERED_KEY_TEXT.PAYLOAD.eq("done")));
    }
}
