package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.MigrationRunSummaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Collectors;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.MigrationRunSummary.MIGRATION_RUN_SUMMARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the runnable examples in {@code examples/} against the test database.
 * Each script must complete its run, backfill every seeded row, and — on a second
 * run — report only the current run, with no duplicated boundary numbers.
 */
class DogBreedsExampleTest extends PostgresTestBase {

    private static final Path EXAMPLES = Path.of("..", "examples");
    private static final int SEEDED_BREEDS = 52;

    /**
     * The table-driven example backfills all rows and reruns cleanly. The second
     * run is what exercises the archived-run filters the example now uses.
     */
    @Test
    void dogBreedsExampleBackfillsAndRerunsCleanly() throws Exception {
        runExample("dog_breeds");
        assertExampleOutcome("dog_breeds", "dogs-status-backfill");
        runExample("dog_breeds");
        assertExampleOutcome("dog_breeds", "dogs-status-backfill");
    }

    /**
     * The function-over-table example backfills all rows and reruns cleanly, and
     * its summary and boundary queries report only the current run.
     */
    @Test
    void dogBreedsFunctionExampleBackfillsAndRerunsCleanly() throws Exception {
        runExample("dog_breeds_function");
        assertExampleOutcome("dog_breeds_function", "dogs-review-function");
        runExample("dog_breeds_function");
        assertExampleOutcome("dog_breeds_function", "dogs-review-function");
    }

    /**
     * The function-over-table example creates its objects in its own
     * {@code dog_breeds_function} schema: a pre-existing {@code public.dogs}
     * table (which the script used to drop) is left untouched.
     */
    @Test
    void dogBreedsFunctionExampleDoesNotTouchPublicTables() throws Exception {
        String database = currentDatabase();
        try (Connection admin = openAdminConnection(database);
             Statement statement = admin.createStatement()) {
            // Drop the probe afterwards so the test is re-executable against the
            // same database (as the other admin-created probes in the suite are).
            statement.execute("DROP TABLE IF EXISTS public.dogs");
            statement.execute("CREATE TABLE public.dogs (breed text PRIMARY KEY)");
            statement.execute("INSERT INTO public.dogs VALUES ('sentinel')");
            try {
                runExample("dog_breeds_function");

                // Read through the admin connection: dml_utils_test has no grants
                // on a table the example must never reference.
                try (var rows = statement.executeQuery(
                        "SELECT count(*), min(breed) FROM public.dogs")) {
                    assertTrue(rows.next(), "the sentinel query returns a row");
                    assertEquals(1, rows.getInt(1),
                            "the example must not touch a public.dogs table");
                    assertEquals("sentinel", rows.getString(2),
                            "the public.dogs row is unchanged");
                }
            } finally {
                statement.execute("DROP TABLE IF EXISTS public.dogs");
            }
        }
    }

    /**
     * Executes one example script as the superuser (the README's instructions),
     * after dropping the psql meta-commands ({@code \set}, {@code \echo}) that
     * JDBC cannot run. The cloned test database does not let the owner create
     * schemas, and the example creates one.
     *
     * <p>Each statement runs on its own (autocommit, like psql): the migration
     * worker is a separate session, so it must see the committed schema, table and
     * seed rows. Running the whole script as one multi-statement query would put
     * them in one implicit transaction the worker cannot see.
     *
     * @param directory the example directory, which also names the script
     * @throws Exception if the script cannot be read or executed
     */
    private void runExample(String directory) throws Exception {
        Path script = EXAMPLES.resolve(directory).resolve(directory + ".sql");
        String sql = Files.readString(script).lines()
                .filter(line -> !line.stripLeading().startsWith("\\"))
                .collect(Collectors.joining("\n"));

        String database = currentDatabase();
        try (Connection admin = openAdminConnection(database);
             Statement statement = admin.createStatement()) {
            for (String single : splitStatements(sql)) {
                statement.execute(single);
            }
        }
    }

    /**
     * Asserts the example's observable outcome: every seeded row is backfilled,
     * exactly one current run is reported, its boundaries are complete and
     * unique, and the run itself completed.
     *
     * @param schema the schema holding the example's {@code dogs} table
     * @param label  the run label the example uses
     */
    private void assertExampleOutcome(String schema, String label) {
        Table<?> dogs = DSL.table(DSL.name(schema, "dogs"));
        assertEquals(SEEDED_BREEDS, dsl.fetchCount(dogs,
                        DSL.field(DSL.name("status"), String.class).eq("reviewed")),
                "every seeded breed is backfilled");

        List<MigrationRunSummaryRecord> summaries = dsl.selectFrom(
                        MIGRATION_RUN_SUMMARY.call(label))
                .where(MIGRATION_RUN_SUMMARY.ARCHIVED_AT.isNull())
                .fetch();
        assertEquals(1, summaries.size(), "the example reports only the current run");
        assertNotNull(summaries.getFirst().getCompletedAt(), "the current run completed");

        // The terminal high-water boundary has no chunk to complete, so every
        // boundary must be completed or be the terminal one.
        MigrationRunSummaryRecord summary = summaries.getFirst();
        List<MigrationBoundaryRecord> boundaries = dsl.selectFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.in(
                        dsl.select(MIGRATION_RUN.RUN_ID)
                                .from(MIGRATION_RUN)
                                .where(MIGRATION_RUN.LABEL.eq(label)
                                        .and(MIGRATION_RUN.ARCHIVED_AT.isNull()))))
                .orderBy(MIGRATION_BOUNDARY.BOUNDARY_NO)
                .fetch();
        int total = boundaries.size();
        assertTrue(total > 0, "the example stores chunk boundaries");
        assertEquals(summary.getBoundaryCount().intValue(), total,
                "the summary boundary_count matches the stored boundary rows");
        long maxNo = boundaries.getLast().getBoundaryNo();
        assertEquals(total - 1L, maxNo,
                "boundary numbers are contiguous 0..maxNo");
        assertNull(boundaries.getLast().getCompletedAt(),
                "the terminal high-water boundary is incomplete");
        for (int i = 0; i < total - 1; i++) {
            MigrationBoundaryRecord boundary = boundaries.get(i);
            assertEquals(i, boundary.getBoundaryNo().longValue(),
                    "chunk boundary numbers are contiguous");
            assertNotNull(boundary.getCompletedAt(),
                    "chunk boundary " + i + " completed");
        }
    }
}
