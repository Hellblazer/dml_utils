package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the worker-pool snapshot horizon: with {@code sleep_ms = 300},
 * two threads and ten chunks, each worker's {@code backend_xmin} advances
 * across chunk and sleep-slice commits, no single non-null snapshot is held for
 * the whole run, a concurrent mid-run VACUUM reclaims dead tuples deleted by
 * earlier committed chunks instead of the whole run pinning them, and every row
 * is deleted exactly once.
 */
class ChunkExecutionHorizonTest extends PostgresTestBase {

    private static final int ROWS = 200;
    private static final int CHUNK_SIZE = 20;
    private static final int CHUNKS = ROWS / CHUNK_SIZE;
    private static final int THREADS = 2;
    private static final int SLEEP_MS = 300;
    private static final String TEMPLATE =
            "DELETE FROM <driving_table> WHERE <chunking_clause>";
    private static final Pattern VACUUM_TUPLES = Pattern.compile(
            "tuples: (\\d+) removed, (\\d+) remain, (\\d+) are dead but not yet removable");

    /**
     * Seeds the driving table with {@value #ROWS} rows, turns autovacuum off so
     * only the test's VACUUM reclaims dead tuples, and clears migration metadata.
     *
     * @throws SQLException if the setup DDL fails
     */
    @BeforeEach
    void seedWithAutovacuumOff() throws SQLException {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, ?) AS g", ROWS);
        executeAsOwner("ALTER TABLE dml_utils_fixtures.test_bigint"
                + " SET (autovacuum_enabled = false)");
    }

    /**
     * Restores autovacuum after each test.
     *
     * @throws SQLException if the restore fails
     */
    @org.junit.jupiter.api.AfterEach
    void restoreAutovacuum() throws SQLException {
        executeAsOwner("ALTER TABLE dml_utils_fixtures.test_bigint"
                + " RESET (autovacuum_enabled)");
    }

    /**
     * Samples every worker during a 10-chunk, 2-thread, 300 ms-slept run,
     * VACUUMs the driving table once several chunks have committed, and asserts
     * that worker snapshots advance and stay bounded while VACUUM reclaims dead
     * tuples from earlier committed chunks.
     *
     * @throws Exception if the run, sampling or VACUUM fails
     */
    @Test
    void workerSnapshotsAdvanceAndMidRunVacuumReclaimsDeadTuples() throws Exception {
        String label = uniqueLabel("horizon");
        String call = "CALL dml_utils.run_migration_chunks("
                + DSL.inline(TEMPLATE) + ", "
                + DSL.inline(schema(TEST_BIGINT)) + ", "
                + DSL.inline(name(TEST_BIGINT)) + ", "
                + DSL.inline(label) + ", " + CHUNK_SIZE + ", " + THREADS
                + ", 't', 'primary_key', 1, " + SLEEP_MS
                + ", NULL, false, 3, 1000)";
        CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
            try (Connection connection = openTestConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute(call);
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        });

        long runId = awaitRun(label);
        Map<Integer, XminSpan> spans = new HashMap<>();
        Set<String> xmins = new HashSet<>();
        long maxSpanNanos = 0;
        String maxSpanXmin = null;
        int maxConcurrent = 0;
        int totalSamples = 0;
        int nullSamples = 0;
        boolean vacuumed = false;
        long chunksBefore = 0;
        long chunksAfter = 0;
        VacuumReading vacuum = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!run.isDone()) {
            if (System.nanoTime() > deadline) {
                fail("the horizon run did not finish within 60s");
            }
            List<Record> active = dsl.fetch(
                    "SELECT pid, backend_xmin::text AS xmin"
                            + " FROM pg_catalog.pg_stat_activity"
                            + " WHERE backend_type = 'pg_background'"
                            + " AND datname = pg_catalog.current_database()"
                            + " AND application_name LIKE ?",
                    "dml_utils run " + runId + " worker %");
            maxConcurrent = Math.max(maxConcurrent, active.size());
            Set<Integer> activePids = new HashSet<>();
            for (Record row : active) {
                activePids.add(row.get("pid", Integer.class));
            }
            spans.keySet().retainAll(activePids);

            long completed = completedChunks(runId);
            long now = System.nanoTime();
            for (Record row : active) {
                int pid = row.get("pid", Integer.class);
                String xmin = row.get("xmin", String.class);
                totalSamples++;
                if (xmin == null) {
                    nullSamples++;
                    spans.remove(pid);
                    continue;
                }
                xmins.add(xmin);
                XminSpan previous = spans.get(pid);
                if (previous == null || !previous.xmin().equals(xmin)) {
                    spans.put(pid, new XminSpan(xmin, now, completed));
                } else {
                    long span = now - previous.startedNanos();
                    if (span > maxSpanNanos) {
                        maxSpanNanos = span;
                        maxSpanXmin = xmin;
                    }
                }
            }

            if (!vacuumed && completed >= 3) {
                vacuumed = true;
                chunksBefore = completed;
                vacuum = vacuum();
                chunksAfter = completedChunks(runId);
            }
            Thread.sleep(50);
        }
        run.get(30, TimeUnit.SECONDS);

        assertNotNull(vacuum, "the run ran long enough for a mid-run VACUUM");
        assertTrue(maxConcurrent <= THREADS,
                "never more than threads workers were sampled: " + maxConcurrent);
        assertTrue(totalSamples > 0, "workers were sampled while emitting snapshots");
        assertTrue(xmins.size() > 1,
                "worker backend_xmin advances across chunk/slice commits: " + xmins
                        + " (null samples=" + nullSamples + ")");
        assertTrue(maxSpanNanos <= TimeUnit.MILLISECONDS.toNanos(2000),
                "one snapshot horizon stayed bounded (xmin " + maxSpanXmin + " held "
                        + TimeUnit.NANOSECONDS.toMillis(maxSpanNanos) + " ms)");
        assertTrue(vacuum.removed() > 0,
                "VACUUM reclaims dead tuples deleted by earlier committed chunks while"
                        + " the run is still active: " + vacuum + " (chunksBefore="
                        + chunksBefore + ", chunksAfter=" + chunksAfter + ")");

        MigrationRunRecord runRecord = migrationRun(runId);
        assertNotNull(runRecord.getCompletedAt(), "the run completed");
        assertEquals((long) CHUNKS, runRecord.getTotalChunksCompleted(),
                "all ten chunks completed");
        assertEquals((long) ROWS, runRecord.getTotalRowsAffected(),
                "rows_affected equals the source row count");
        assertEquals(0, dsl.fetchCount(TEST_BIGINT),
                "every row was deleted exactly once");
    }

    /**
     * Waits for the run row with the given label to exist.
     *
     * @param label the run label
     * @return the run id
     * @throws InterruptedException if the wait is interrupted
     */
    private long awaitRun(String label) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            Long id = dsl.fetchValue(MIGRATION_RUN.RUN_ID, MIGRATION_RUN.LABEL.eq(label));
            if (id != null) {
                return id;
            }
            Thread.sleep(25);
        }
        return fail("run " + label + " was never created");
    }

    /**
     * Returns the run's completed chunk count, or 0 before the run row exists.
     *
     * @param runId the run id
     * @return the completed chunk count
     */
    private long completedChunks(long runId) {
        Long completed = dsl.fetchValue(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED,
                MIGRATION_RUN.RUN_ID.eq(runId));
        return completed == null ? 0L : completed;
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
     * One non-null backend_xmin observation window for a worker.
     *
     * @param xmin                   the snapshot xmin text
     * @param startedNanos           when this xmin was first sampled
     * @param completedWhenStarted   chunks completed at the first sample
     */
    private record XminSpan(String xmin, long startedNanos, long completedWhenStarted) {
    }

    /**
     * The tuple counts printed by one VACUUM.
     *
     * @param removed         dead rows removed
     * @param notYetRemovable dead rows the VACUUM could not remove
     */
    private record VacuumReading(long removed, long notYetRemovable) {
    }
}
