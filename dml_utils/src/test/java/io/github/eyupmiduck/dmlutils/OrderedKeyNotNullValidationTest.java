package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import org.jooq.Record;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies that an ordered-key column must have a validated NOT NULL constraint
 * on PostgreSQL 18+, where {@code ALTER TABLE ... ADD CONSTRAINT ... NOT NULL ...
 * NOT VALID} sets {@code attnotnull} while NULL rows may still remain. The same
 * column check is used for a partition-wise leaf's child index.
 */
class OrderedKeyNotNullValidationTest extends PostgresTestBase {

    private static final String SCHEMA = "dml_utils_fixtures";
    private static final String PLAIN = "dml_test_not_valid_plain";
    private static final String PLAIN_INDEX = "dml_test_not_valid_plain_idx";
    private static final String PARTITIONED = "dml_test_not_valid_part";
    private static final String LEAF = "dml_test_not_valid_part_p1";
    private static final String PARTITIONED_INDEX = "dml_test_not_valid_part_idx";
    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";

    /**
     * Cleans any dynamic fixture tables left by a failed test.
     *
     * @throws Exception if the owner cleanup fails
     */
    @AfterEach
    void cleanup() throws Exception {
        executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + LEAF + " CASCADE");
        executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + PARTITIONED + " CASCADE");
        executeAsOwner("DROP TABLE IF EXISTS " + SCHEMA + "." + PLAIN + " CASCADE");
    }

    /**
     * A plain table's ordered-key index over a column with NOT NULL NOT VALID is
     * rejected with 0A000 by both the catalog validator and the run path before a
     * run row exists.
     */
    @Test
    void rejectsAnUnvalidatedNotNullColumnBeforeCreatingARun() throws Exception {
        assumeTrue(serverVersion() >= 180000,
                "NOT NULL ... NOT VALID is available on PostgreSQL 18 and newer");
        executeAsOwner("CREATE TABLE " + SCHEMA + "." + PLAIN
                + " (a int NOT NULL, b int, payload text)");
        executeAsOwner("CREATE UNIQUE INDEX " + PLAIN_INDEX + " ON "
                + SCHEMA + "." + PLAIN + " (a, b)");
        executeAsOwner("INSERT INTO " + SCHEMA + "." + PLAIN + " (a, b) VALUES (1, NULL)");
        executeAsOwner("ALTER TABLE " + SCHEMA + "." + PLAIN
                + " ADD CONSTRAINT dml_test_b_nn NOT NULL b NOT VALID");
        executeAsOwner("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                + SCHEMA + "." + PLAIN + " TO " + TEST_USER + ", dml_utils_caller");

        String label = uniqueLabel("not-valid-plain");
        assertSqlState("0A000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .orderedKeyAttributes(dsl.configuration(), SCHEMA, PLAIN, PLAIN_INDEX));
        assertSqlState("0A000", () -> Routines.runMigrationChunks(dsl.configuration(),
                TEMPLATE, SCHEMA, PLAIN, label, 1, 1, "t", ChunkingStrategy.ordered_key,
                1, 0, PLAIN_INDEX, false, 3, 1000, true));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected NOT VALID key must not create a run");
    }

    /**
     * The leaf-level validator applies the same validated-NOT-NULL rule to a
     * partition leaf's child index.
     */
    @Test
    void rejectsAnUnvalidatedNotNullLeafColumn() throws Exception {
        assumeTrue(serverVersion() >= 180000,
                "NOT NULL ... NOT VALID is available on PostgreSQL 18 and newer");
        executeAsOwner("CREATE TABLE " + SCHEMA + "." + PARTITIONED
                + " (a int NOT NULL, b int, payload text) PARTITION BY RANGE (a)");
        executeAsOwner("CREATE TABLE " + SCHEMA + "." + LEAF
                + " PARTITION OF " + SCHEMA + "." + PARTITIONED
                + " FOR VALUES FROM (0) TO (100)");
        executeAsOwner("CREATE UNIQUE INDEX " + PARTITIONED_INDEX + " ON "
                + SCHEMA + "." + PARTITIONED + " (a, b)");
        executeAsOwner("INSERT INTO " + SCHEMA + "." + PARTITIONED
                + " (a, b) VALUES (1, NULL)");
        executeAsOwner("ALTER TABLE " + SCHEMA + "." + PARTITIONED
                + " ADD CONSTRAINT dml_test_part_b_nn NOT NULL b NOT VALID");

        Record child = dsl.fetchOne("""
                SELECT ci.indexrelid AS oid, ic.relname::text AS index_name
                FROM pg_catalog.pg_index AS ci
                         JOIN pg_catalog.pg_class AS ic ON ic.oid = ci.indexrelid
                         JOIN pg_catalog.pg_class AS tc ON tc.oid = ci.indrelid
                WHERE tc.oid = ?::regclass
                  AND ci.indisunique
                  AND NOT ci.indisprimary
                """, SCHEMA + "." + LEAF);
        assertNotNull(child, "leaf child index missing");
        long childOid = child.get("oid", Long.class);
        String childName = child.get("index_name", String.class);
        Integer attnotnull = dsl.fetchOne(
                        "SELECT count(*)::int FROM pg_catalog.pg_attribute"
                                + " WHERE attrelid = ?::regclass AND attname = 'b'"
                                + " AND attnotnull",
                        SCHEMA + "." + LEAF).get(0, Integer.class);
        assertEquals(1, attnotnull,
                "the leaf column must carry attnotnull for this case to be meaningful");

        assertSqlState("0A000", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .orderedKeyAttributesForIndex(dsl.configuration(), childOid, SCHEMA,
                        LEAF, childName));
    }

    /**
     * Returns the server version number as an integer.
     *
     * @return the server_version_num value
     */
    private int serverVersion() {
        return dsl.fetchOne(
                        "SELECT pg_catalog.current_setting('server_version_num')::integer")
                .get(0, Integer.class);
    }
}
