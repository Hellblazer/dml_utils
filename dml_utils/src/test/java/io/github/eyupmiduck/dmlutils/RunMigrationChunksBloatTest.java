package io.github.eyupmiduck.dmlutils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that the committing entry points renew the coordinator's transaction
 * boundary while a run is going, rather than pinning one snapshot for the whole
 * run.
 *
 * <p>Both {@code dml_utils.run_migration_chunks} and
 * {@code dml_utils.run_function_over_table} are procedures that {@code COMMIT}
 * after every launch, wait and settle step. The assertion is on numbers read
 * back: the coordinator's {@code pg_stat_activity.backend_xmin} and the counts
 * {@code VACUUM (VERBOSE)} prints. A regression to a single statement (a
 * function) would keep one {@code backend_xmin} for the run and make the mid-run
 * {@code VACUUM} remove nothing.
 *
 * <p>Autovacuum is off on the driving table, and {@code i_sleep_ms} makes the run
 * slow enough that the {@code VACUUM} finishes inside one inter-chunk gap.
 */
class RunMigrationChunksBloatTest extends PostgresTestBase {

    private static final int ROWS = 12_000;
    private static final int CHUNK_SIZE = 1_000;
    private static final int SLEEP_MS = 400;
    private static final int CHUNKS_BEFORE_VACUUM = 5;
    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";
    private static final String MARK_FUNCTION = "bloat_mark";
    private static final Pattern VACUUM_TUPLES = Pattern.compile(
            "tuples: (\\d+) removed, (\\d+) remain, (\\d+) are dead but not yet removable");

    /**
     * Seeds the driving table and turns its autovacuum off, so only the test's own
     * VACUUM reclaims dead rows.
     */
    @BeforeEach
    void seedWithAutovacuumOff() throws SQLException {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, ?) AS g", ROWS);
        executeAsOwner("ALTER TABLE dml_utils_fixtures.test_bigint SET (autovacuum_enabled = false)");
        dsl.execute("CREATE OR REPLACE FUNCTION public." + MARK_FUNCTION + "(p_id bigint)"
                + " RETURNS void LANGUAGE sql AS $$"
                + " UPDATE dml_utils_fixtures.test_bigint"
                + " SET payload = 'done' WHERE id = p_id $$");
    }

    /**
     * Restores the table's autovacuum setting and removes the fixture function.
     */
    @AfterEach
    void restoreAutovacuum() throws SQLException {
        executeAsOwner("ALTER TABLE dml_utils_fixtures.test_bigint RESET (autovacuum_enabled)");
        dsl.execute("DROP FUNCTION IF EXISTS public." + MARK_FUNCTION + "(bigint)");
    }

    /**
     * The template entry point does not hold one snapshot across chunks: the
     * coordinator's {@code backend_xmin} advances (or is null between statements),
     * and a mid-run {@code VACUUM} reclaims committed chunks instead of reporting
     * every one of them dead but not yet removable.
     */
    @Test
    void runMigrationChunksResetsTheTransactionBoundary() throws Exception {
        Measurement measured = measure(EntryPoint.TEMPLATE);

        System.out.printf("run_migration_chunks: %s%n", measured);
        assertTrue(measured.samples() >= 20, "the coordinator was sampled during the run: " + measured);
        assertTrue(measured.nullXminSamples() > 0 || measured.distinctXmins() > 1,
                "the coordinator's xmin advances with the run, it does not stay put: " + measured);
        assertTrue(measured.removed() > 0, "VACUUM reclaimed rows mid-run: " + measured);
        assertTrue(measured.notYetRemovable()
                        <= (measured.chunksAfter() - measured.chunksBefore() + 1L) * CHUNK_SIZE,
                "no dead row of a chunk committed before the VACUUM is pinned: " + measured);
        assertEquals(ROWS, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("done")),
                "the run processed every row");
    }

    /**
     * The function-over-table entry point delegates to the same committing
     * coordinator, so it also renews the transaction boundary after every chunk.
     */
    @Test
    void runFunctionOverTableResetsTheTransactionBoundary() throws Exception {
        Measurement measured = measure(EntryPoint.FUNCTION_OVER_TABLE);

        System.out.printf("run_function_over_table: %s%n", measured);
        assertTrue(measured.samples() >= 20, "the coordinator was sampled during the run: " + measured);
        assertTrue(measured.nullXminSamples() > 0 || measured.distinctXmins() > 1,
                "the coordinator's xmin advances with the run, it does not stay put: " + measured);
        assertTrue(measured.removed() > 0, "VACUUM reclaimed rows mid-run: " + measured);
        assertTrue(measured.notYetRemovable()
                        <= (measured.chunksAfter() - measured.chunksBefore() + 1L) * CHUNK_SIZE,
                "no dead row of a chunk committed before the VACUUM is pinned: " + measured);
        assertEquals(ROWS, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("done")),
                "the wrapper processed every row");
    }

    /**
     * A partition-wise run commits between leaf calculations: the coordinator's
     * backend_xmin changes across the three delayed leaves instead of staying
     * pinned from the first leaf through finalization.
     */
    @Test
    void partitionWiseCalculationRenewsTheCoordinatorTransactionBoundary() throws Exception {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE).execute();
        dsl.execute("INSERT INTO dml_utils_fixtures.test_partitioned_range (id, payload)"
                + " VALUES (0, 'x'), (100, 'x'), (200, 'x')");
        String label = uniqueLabel("bloat-partition-wise");
        String call = "CALL dml_utils.run_migration_chunks("
                + "'UPDATE <driving_table> SET payload = ''done'' WHERE <chunking_clause>',"
                + " 'dml_utils_fixtures', 'test_partitioned_range', '" + label + "',"
                + " 2, 1, 't', 'primary_key', 1, 0, NULL, true, 3, 1000)";
        executeAsOwner("CREATE OR REPLACE FUNCTION dml_utils_fixtures.bloat_calc_delay()"
                + " RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " PERFORM pg_catalog.pg_sleep(0.5); RETURN NEW; END $$");
        executeAsOwner("DROP TRIGGER IF EXISTS bloat_calc_delay"
                + " ON dml_utils_data.migration_run_leaf");
        executeAsOwner("CREATE TRIGGER bloat_calc_delay BEFORE UPDATE"
                + " ON dml_utils_data.migration_run_leaf FOR EACH ROW"
                + " WHEN (NEW.state = 'calculated')"
                + " EXECUTE FUNCTION dml_utils_fixtures.bloat_calc_delay()");
        CompletableFuture<Void> run = null;
        try (Connection coordinator = openTestConnection()) {
            int pid = backendPid(coordinator);
            List<String> xmins = new ArrayList<>();
            int nulls = 0;
            run = CompletableFuture.runAsync(() -> {
                try (Statement statement = coordinator.createStatement()) {
                    statement.execute(call);
                } catch (SQLException error) {
                    throw new IllegalStateException(error);
                }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!run.isDone() && !boundariesCalculated(label)) {
                failIfPastDeadline(run, pid, deadline);
                nulls += sample(pid, xmins);
                Thread.sleep(25);
            }
            while (!run.isDone()) {
                failIfPastDeadline(run, pid, deadline);
                Thread.sleep(25);
            }
            run.get(30, TimeUnit.SECONDS);
            System.out.printf("partition-wise calculation: non-null xmin samples=%s null=%s%n",
                    xmins, nulls);
            assertTrue(xmins.stream().distinct().count() > 1,
                    "the coordinator xmin must advance between leaf calculations: " + xmins);
        } finally {
            cleanUpRunCall(label, run);
            executeAsOwner("DROP TRIGGER IF EXISTS bloat_calc_delay"
                    + " ON dml_utils_data.migration_run_leaf");
            executeAsOwner("DROP FUNCTION IF EXISTS dml_utils_fixtures.bloat_calc_delay()");
        }
        assertTrue(runCompleted(label), "the partition-wise run completes");
        assertEquals(3L, dsl.fetchCount(io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE,
                        io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE.PAYLOAD.eq("done")),
                "every leaf row is processed");
    }

    /**
     * Whether the run's boundary calculation milestone is committed.
     *
     * @param label the run label
     * @return true once boundaries_calculated_at is set
     */
    private boolean boundariesCalculated(String label) {
        return Boolean.TRUE.equals(dsl.fetchValue(
                "SELECT boundaries_calculated_at IS NOT NULL"
                        + " FROM dml_utils_data.migration_run WHERE label = ?", label));
    }

    /**
     * Runs a slow migration, VACUUMs the driving table once
     * {@value #CHUNKS_BEFORE_VACUUM} chunks have committed, and samples the
     * coordinator's backend_xmin throughout.
     *
     * @param entryPoint the entry point under test
     * @return the readings
     */
    private Measurement measure(EntryPoint entryPoint) throws Exception {
        String label = uniqueLabel("bloat-" + entryPoint.name().toLowerCase());
        List<String> xmins = new ArrayList<>();
        int nulls = 0;
        long before;
        long after;
        VacuumReading vacuum;

        try (Connection coordinator = openTestConnection()) {
            int pid = backendPid(coordinator);
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
                try (Statement statement = coordinator.createStatement()) {
                    statement.execute(entryPoint.call(label));
                } catch (SQLException error) {
                    throw new IllegalStateException(error);
                }
            });

            // Sample until the chunks have committed, then VACUUM once. A call that
            // fails early surfaces its error here instead of leaving this loop waiting.
            while (!run.isDone() && completedChunks(label) < CHUNKS_BEFORE_VACUUM) {
                failIfPastDeadline(run, pid, deadline);
                nulls += sample(pid, xmins);
                Thread.sleep(25);
            }
            if (run.isDone()) {
                run.get();
                fail("the run ended before " + CHUNKS_BEFORE_VACUUM + " chunks had committed");
            }
            before = completedChunks(label);
            vacuum = vacuum();
            after = completedChunks(label);

            // Keep sampling to the end of the run, bounded so a hung CALL fails the
            // test instead of hanging the build.
            while (!run.isDone()) {
                failIfPastDeadline(run, pid, deadline);
                nulls += sample(pid, xmins);
                Thread.sleep(25);
            }
            run.get();
        }
        return new Measurement(xmins, nulls, before, after, vacuum.removed(),
                vacuum.notYetRemovable());
    }

    /**
     * Fails the test and cancels the coordinator backend when a hung CALL has run
     * past its deadline.
     *
     * @param run      the asynchronous CALL
     * @param pid      the coordinator's backend PID
     * @param deadline the {@link System#nanoTime()} deadline
     */
    private void failIfPastDeadline(CompletableFuture<Void> run, int pid, long deadline) {
        if (System.nanoTime() <= deadline) {
            return;
        }
        run.cancel(true);
        cancelBackend(pid);
        fail("the coordinator run did not finish within the deadline");
    }

    /**
     * Samples the coordinator's backend_xmin once. A null xmin is counted, a
     * non-null one is appended.
     *
     * @param pid   the coordinator's backend PID
     * @param xmins the non-null samples collected so far
     * @return 1 when the sampled xmin was null, else 0
     */
    private int sample(int pid, List<String> xmins) {
        var row = dsl.fetchOne("SELECT backend_xmin::text FROM pg_catalog.pg_stat_activity"
                + " WHERE pid = ? AND state = 'active'", pid);
        if (row == null) {
            return 0;
        }
        String xmin = row.get(0, String.class);
        if (xmin == null) {
            return 1;
        }
        xmins.add(xmin);
        return 0;
    }

    /**
     * Returns the run's completed chunk count, or 0 before the run row exists.
     *
     * @param label the run label
     * @return the completed chunk count
     */
    private long completedChunks(String label) {
        Long completed = dsl.select(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED).from(MIGRATION_RUN)
                .where(MIGRATION_RUN.LABEL.eq(label))
                .fetchOne(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED);
        return completed == null ? 0 : completed;
    }

    /**
     * VACUUMs the driving table as its owner and reads the tuple counts from the
     * verbose output.
     *
     * @return the tuple counts
     * @throws SQLException if the VACUUM fails
     */
    private VacuumReading vacuum() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("VACUUM (VERBOSE) dml_utils_fixtures.test_bigint");
            for (SQLWarning warning = statement.getWarnings(); warning != null;
                 warning = warning.getNextWarning()) {
                Matcher matcher = VACUUM_TUPLES.matcher(warning.getMessage());
                if (warning.getMessage().contains("test_bigint\"") && matcher.find()) {
                    return new VacuumReading(Long.parseLong(matcher.group(1)),
                            Long.parseLong(matcher.group(3)));
                }
            }
        }
        return fail("VACUUM (VERBOSE) printed no tuple counts for the driving table");
    }

    /**
     * The entry points measured by this test.
     */
    private enum EntryPoint {

        /**
         * The template procedure.
         */
        TEMPLATE {
            @Override
            String call(String label) {
                return "CALL dml_utils.run_migration_chunks("
                        + "'" + TEMPLATE_SQL.replace("'", "''") + "',"
                        + " 'dml_utils_fixtures', 'test_bigint', '" + label + "',"
                        + " " + CHUNK_SIZE + ", 1, 't', 'primary_key', 1, " + SLEEP_MS + ","
                        + " NULL, false, 3, 1000)";
            }
        },

        /**
         * The function-over-table procedure.
         */
        FUNCTION_OVER_TABLE {
            @Override
            String call(String label) {
                return "CALL dml_utils.run_function_over_table("
                        + "'dml_utils_fixtures', 'test_bigint', 'public', '" + MARK_FUNCTION + "',"
                        + " " + CHUNK_SIZE + ", 1, '" + label + "', NULL, 'primary_key', 1, "
                        + SLEEP_MS + ","
                        + " NULL, false, 3, 1000)";
            }
        };

        private static final String TEMPLATE_SQL = RunMigrationChunksBloatTest.TEMPLATE;

        /**
         * Builds the top-level CALL for the run.
         *
         * @param label the run label
         * @return the CALL statement
         */
        abstract String call(String label);
    }

    /**
     * The tuple counts printed by one VACUUM.
     *
     * @param removed         dead rows removed
     * @param notYetRemovable dead rows the VACUUM could not remove
     */
    private record VacuumReading(long removed, long notYetRemovable) {
    }

    /**
     * What one run showed.
     *
     * @param xmins           the non-null coordinator backend_xmin samples
     * @param nullXminSamples how many samples saw a null backend_xmin
     * @param chunksBefore    chunks committed when the VACUUM started
     * @param chunksAfter     chunks committed when it ended
     * @param removed         dead rows the VACUUM removed
     * @param notYetRemovable dead rows the VACUUM could not remove
     */
    private record Measurement(List<String> xmins, int nullXminSamples, long chunksBefore,
                               long chunksAfter, long removed, long notYetRemovable) {

        /**
         * Total samples taken.
         *
         * @return the sample count
         */
        long samples() {
            return xmins.size() + (long) nullXminSamples;
        }

        /**
         * Distinct non-null xmin values.
         *
         * @return the distinct count
         */
        long distinctXmins() {
            return xmins.stream().distinct().count();
        }

        @Override
        public String toString() {
            return "xmin samples=" + samples() + " non-null=" + xmins.size()
                    + " null=" + nullXminSamples + " distinct non-null=" + distinctXmins()
                    + " chunks committed before/after VACUUM=" + chunksBefore + "/" + chunksAfter
                    + " VACUUM removed=" + removed + " not yet removable=" + notYetRemovable;
        }
    }
}
