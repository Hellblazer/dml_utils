package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that the blocks strategy rejects relations using a non-heap table
 * access method, for both a single-relation run and a partition-wise leaf. The
 * dummy access method reuses the core heap handler; only its catalog identity is
 * distinct, which is enough for the access-method guard.
 */
class AccessMethodGuardTest extends PostgresTestBase {

    private static final String SCHEMA = "dml_utils_fixtures";
    private static final String AM = "dml_test_heap2_am";
    private static final String FLAT = "dml_test_heap2_flat";
    private static final String PARENT = "dml_test_heap2_parent";
    private static final String LEAF = "dml_test_heap2_leaf";
    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";

    /**
     * A single-relation blocks run against a table using another access method is
     * rejected with 42809 before any run row exists.
     */
    @Test
    void rejectsASingleRelationTableUsingAnotherAccessMethod() throws Exception {
        String label = uniqueLabel("heap2-single");
        try (Connection admin = openAdminConnection(currentDatabase())) {
            installAccessMethodFixtures(admin, true, false);
            try {
                assertSqlState("42809", () -> Routines.runMigrationChunks(dsl.configuration(),
                        TEMPLATE, SCHEMA, FLAT, label, 1, 1, "t",
                        ChunkingStrategy.blocks, 1, 0, null, false, 3, 1000, true));
            } finally {
                dropAccessMethodFixtures(admin);
            }
        }
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected non-heap table must not create a run");
    }

    /**
     * A partition-wise blocks run whose leaf uses another access method is rejected
     * with 42809 during manifest validation before any run row commits.
     */
    @Test
    void rejectsAPartitionWiseLeafUsingAnotherAccessMethod() throws Exception {
        String label = uniqueLabel("heap2-partition");
        try (Connection admin = openAdminConnection(currentDatabase())) {
            installAccessMethodFixtures(admin, false, true);
            try {
                assertSqlState("42809", () -> Routines.runMigrationChunks(dsl.configuration(),
                        TEMPLATE, SCHEMA, PARENT, label, 1, 1, "t",
                        ChunkingStrategy.blocks, 1, 0, null, true, 3, 1000, true));
            } finally {
                dropAccessMethodFixtures(admin);
            }
        }
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected non-heap leaf must not create a run");
    }

    /**
     * Creates the dummy access method and the requested flat or partitioned table.
     *
     * @param admin       a superuser connection
     * @param flat        whether to create the flat table
     * @param partitioned whether to create the partitioned parent and leaf
     * @throws SQLException if the fixtures cannot be created
     */
    private void installAccessMethodFixtures(Connection admin, boolean flat,
                                             boolean partitioned) throws SQLException {
        try (Statement statement = admin.createStatement()) {
            statement.execute("CREATE ACCESS METHOD " + AM
                    + " TYPE TABLE HANDLER heap_tableam_handler");
            if (flat) {
                statement.execute("CREATE TABLE " + SCHEMA + "." + FLAT
                        + " (id bigint NOT NULL, payload text) USING " + AM);
                statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                        + SCHEMA + "." + FLAT + " TO " + TEST_USER + ", dml_utils_caller");
            }
            if (partitioned) {
                statement.execute("CREATE TABLE " + SCHEMA + "." + PARENT
                        + " (id bigint NOT NULL, payload text) PARTITION BY RANGE (id)");
                statement.execute("CREATE TABLE " + SCHEMA + "." + LEAF
                        + " PARTITION OF " + SCHEMA + "." + PARENT
                        + " FOR VALUES FROM (0) TO (100) USING " + AM);
                statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE ON "
                        + SCHEMA + "." + PARENT + ", " + SCHEMA + "." + LEAF
                        + " TO " + TEST_USER + ", dml_utils_caller");
            }
        }
    }

    /**
     * Drops the test tables and access method.
     *
     * @param admin a superuser connection
     * @throws SQLException if cleanup fails
     */
    private void dropAccessMethodFixtures(Connection admin) throws SQLException {
        try (Statement statement = admin.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS " + SCHEMA + "." + LEAF);
            statement.execute("DROP TABLE IF EXISTS " + SCHEMA + "." + PARENT);
            statement.execute("DROP TABLE IF EXISTS " + SCHEMA + "." + FLAT);
            statement.execute("DROP ACCESS METHOD IF EXISTS " + AM);
        }
    }
}
