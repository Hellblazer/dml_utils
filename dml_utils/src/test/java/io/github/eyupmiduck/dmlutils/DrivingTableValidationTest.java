package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that invalid driving-table shapes are rejected before a run row is
 * created: temporary tables (invisible to the worker backend) and traditional
 * INHERITS parents (not one unique-key heap for the key strategies).
 */
class DrivingTableValidationTest extends PostgresTestBase {

    private static final String SCHEMA = "dml_utils_fixtures";
    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";

    /**
     * Clears migration metadata between tests.
     */
    @BeforeEach
    void resetRuns() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
    }

    /**
     * A temporary driving table is rejected up front with 0A000 and no run row,
     * rather than failing inside the worker with "cannot access temporary tables
     * of other sessions".
     */
    @Test
    void rejectsATemporaryDrivingTableBeforeCreatingARun() throws Exception {
        String label = uniqueLabel("temp-driving");
        try (Connection connection = openTestConnection()) {
            connection.setAutoCommit(true);
            DSLContext session = DSL.using(connection, SQLDialect.POSTGRES);
            session.execute("CREATE TEMP TABLE dml_temp_probe (id bigint PRIMARY KEY, payload text)");
            session.execute("INSERT INTO dml_temp_probe (id) VALUES (1)");
            String tempSchema = session.fetchOne(
                    "SELECT pg_my_temp_schema()::regnamespace::text").get(0, String.class);

            assertSqlState("0A000", () -> Routines.runMigrationChunks(
                    session.configuration(), TEMPLATE, tempSchema, "dml_temp_probe",
                    label, 1, 1, "t", ChunkingStrategy.primary_key, 1, 0, null,
                    false, 3, 1000, true));
        }
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected temporary table must not create a run");
    }

    /**
     * The traditional INHERITS parent fixture is rejected with 42809 for both key
     * strategies before a run row exists.
     */
    @Test
    void rejectsAnInheritanceParentForKeyStrategies() throws Exception {
        executeAsOwner("ALTER TABLE " + SCHEMA + ".test_inheritance_parent"
                + " ADD CONSTRAINT test_inheritance_parent_pkey PRIMARY KEY (id)");
        try {
            dsl.execute("INSERT INTO " + SCHEMA + ".test_inheritance_parent (id) VALUES (1)");
            dsl.execute("INSERT INTO " + SCHEMA + ".test_inheritance_child (id) VALUES (1)");
            for (ChunkingStrategy strategy : new ChunkingStrategy[]{
                    ChunkingStrategy.primary_key, ChunkingStrategy.ordered_key}) {
                String label = uniqueLabel("inheritance-" + strategy);
                String index = strategy == ChunkingStrategy.ordered_key
                        ? "test_inheritance_parent_pkey" : null;
                assertSqlState("42809", () -> Routines.runMigrationChunks(dsl.configuration(),
                        TEMPLATE, SCHEMA, "test_inheritance_parent", label, 2, 1, "t",
                        strategy, 1, 0, index, false, 3, 1000, true));
                assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                        "a rejected inheritance parent must not create a run for " + strategy);
            }
        } finally {
            dsl.execute("DELETE FROM " + SCHEMA + ".test_inheritance_child WHERE id = 1");
            dsl.execute("DELETE FROM " + SCHEMA + ".test_inheritance_parent WHERE id = 1");
            executeAsOwner("ALTER TABLE " + SCHEMA + ".test_inheritance_parent"
                    + " DROP CONSTRAINT IF EXISTS test_inheritance_parent_pkey");
        }
    }
}
