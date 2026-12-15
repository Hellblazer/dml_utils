package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationErrorRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Cross-cutting transient-retry guarantees through
 * {@code dml_utils.run_migration_chunks}: per-boundary retry counts complete
 * after exactly {@code max_retries} failures and fail the run after
 * {@code max_retries + 1}; pause and cancellation interrupt a long retry backoff
 * before the persisted {@code retry_after} timestamp; and concurrent failures
 * on different boundaries are counted independently.
 */
class ChunkExecutionRetryTest extends PostgresTestBase {

    private static final String PROBE = "public.ce_retry_probe";
    private static final String PROBE_SIGNATURE = PROBE + "(bigint)";
    private static final String SEQ = "public.ce_retry_seq";
    private static final String SEQ_A = "public.ce_retry_seq_a";
    private static final String SEQ_B = "public.ce_retry_seq_b";
    private static final String TEMPLATE =
            "SELECT " + PROBE + "(t.id) FROM <driving_table> WHERE <chunking_clause>";

    /**
     * Clears the fixtures, metadata and probe objects before each test.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dropProbes();
    }

    /**
     * Drops the probe function and sequences after each test.
     */
    @AfterEach
    void cleanupProbes() {
        dropProbes();
    }

    /**
     * A single boundary that fails with 40P01 exactly {@code max_retries} times
     * completes on the next attempt, recording the retry count and no error row.
     */
    @Test
    void boundarySucceedingAfterExactlyMaxRetriesCompletes() {
        seedOne();
        int maxRetries = 2;
        createSingleProbe(maxRetries);
        String label = uniqueLabel("retry-completes");

        Routines.runMigrationChunks(dsl.configuration(), TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, maxRetries, 50);

        long runId = runId(label);
        MigrationRunRecord run = migrationRun(runId);
        assertNotNull(run.getCompletedAt(), "the run completes after the last retry");
        assertEquals(1L, run.getTotalChunksCompleted(), "the chunk completed once");
        MigrationBoundaryRecord boundary = boundary(runId, 0L);
        assertNotNull(boundary.getCompletedAt(), "the boundary completed");
        assertEquals(maxRetries, boundary.getRetryCount(),
                "the boundary recorded exactly max_retries retryable failures");
        assertEquals(3L, sequenceValue(SEQ),
                "the probe ran initial attempt plus max_retries retries");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                "a recovered retry leaves no error row");
    }

    /**
     * A boundary that fails with 40P01 {@code max_retries + 1} times exhausts the
     * budget, fails the CALL with 40P01, records one error row and leaves the run
     * incomplete.
     */
    @Test
    void boundaryFailingMaxRetriesPlusOneTimesFailsTheRun() {
        seedOne();
        int maxRetries = 2;
        createSingleProbe(maxRetries + 1);
        String label = uniqueLabel("retry-exhausted");

        assertSqlState("40P01", () -> Routines.runMigrationChunks(dsl.configuration(), TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, maxRetries, 50));

        long runId = runId(label);
        assertNull(migrationRun(runId).getCompletedAt(), "the exhausted run is incomplete");
        assertEquals(maxRetries + 1, boundary(runId, 0L).getRetryCount(),
                "every failure up to the exhausted budget is recorded");
        assertEquals(3L, sequenceValue(SEQ),
                "the probe ran initial attempt plus max_retries retries, not more");
        List<MigrationErrorRecord> errors = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId)).fetch();
        assertEquals(1, errors.size(), "exhaustion records exactly one error row");
        assertEquals("40P01", errors.getFirst().getSqlstate(),
                "the final transient SQLSTATE is recorded");
        assertEquals(0L, errors.getFirst().getBoundaryNo(),
                "the error is recorded against the failing boundary");
    }

    /**
     * A pause during a 30-second retry backoff ends the wait early: the run
     * returns paused with no error row, and after resume with zero backoff the
     * boundary's {@code completed_at} is before the original
     * {@code retry_after}, proving the full backoff was never waited out.
     *
     * @throws Exception if the asynchronous call fails
     */
    @Test
    void pauseInterruptsRetryBackoffBeforeRetryAfter() throws Exception {
        seedOne();
        createSingleProbe(1);
        String label = uniqueLabel("retry-pause");
        CompletableFuture<Void> run = startCall(TEMPLATE, label, 1, 1, 3, 30_000);
        long runId = awaitRun(label);
        OffsetDateTime retryAfter = awaitRetryAfter(runId);
        assertEquals(1, boundary(runId, 0L).getRetryCount(),
                "the first transient failure is counted before the backoff");

        assertEquals(runId, Routines.pauseMigrationRun(dsl.configuration(), label));
        run.get(10, TimeUnit.SECONDS);

        MigrationRunRecord paused = migrationRun(runId);
        assertNotNull(paused.getPausedAt(), "the run is paused");
        assertNull(paused.getCompletedAt(), "the paused run is incomplete");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                "a pause during backoff records no error");
        MigrationBoundaryRecord interrupted = boundary(runId, 0L);
        assertNotNull(interrupted.getRetryAfter(), "retry_after remains persisted");
        assertEquals(retryAfter, interrupted.getRetryAfter(),
                "the persisted retry_after is the full backoff deadline");
        assertTrue(dbClock().isBefore(retryAfter),
                "the coordinator returned before the full backoff deadline");

        Routines.setMigrationRunRetries(dsl.configuration(), label, 3, 0);
        assertEquals(runId, Routines.resumeMigrationRun(dsl.configuration(), label));
        Routines.runMigrationChunks(dsl.configuration(), TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 0);

        MigrationBoundaryRecord completed = boundary(runId, 0L);
        assertNotNull(migrationRun(runId).getCompletedAt(), "the resumed run completes");
        assertNotNull(completed.getCompletedAt(), "the boundary completed");
        assertTrue(completed.getCompletedAt().isBefore(retryAfter),
                "the boundary completed before the original full-backoff retry_after");
        assertEquals(2L, sequenceValue(SEQ),
                "the resume executes the successful second attempt");
    }

    /**
     * Cancelling during a 30-second retry backoff ends the wait early: the
     * boundary's {@code cancelled_at} is before its persisted
     * {@code retry_after}, no error row is recorded, and the run is terminal.
     *
     * @throws Exception if the asynchronous call fails
     */
    @Test
    void cancellationInterruptsRetryBackoffBeforeRetryAfter() throws Exception {
        seedOne();
        createSingleProbe(1);
        String label = uniqueLabel("retry-cancel");
        CompletableFuture<Void> run = startCall(TEMPLATE, label, 1, 1, 3, 30_000);
        long runId = awaitRun(label);
        OffsetDateTime retryAfter = awaitRetryAfter(runId);

        assertEquals(runId, Routines.cancelMigrationRun(dsl.configuration(), label));
        run.get(10, TimeUnit.SECONDS);

        MigrationRunRecord cancelled = migrationRun(runId);
        assertNotNull(cancelled.getCancelledAt(), "the run is cancelled");
        assertNull(cancelled.getCompletedAt(), "the cancelled run did not complete");
        MigrationBoundaryRecord boundary = boundary(runId, 0L);
        assertNotNull(boundary.getRetryAfter(), "retry_after was persisted");
        assertEquals(retryAfter, boundary.getRetryAfter(),
                "the persisted retry_after is the full backoff deadline");
        assertNotNull(boundary.getCancelledAt(),
                "the boundary was marked cancelled by the cancel step");
        assertTrue(boundary.getCancelledAt().isBefore(boundary.getRetryAfter()),
                "the cancellation happened before the full backoff deadline");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                "cancellation during backoff records no error row");
    }

    /**
     * With four threads, two different boundaries fail transiently different
     * numbers of times; each boundary's retry_count and probe attempt count are
     * independent, the run completes, and no error row is recorded.
     */
    @Test
    void concurrentRetriesOnDifferentBoundariesAreCountedIndependently() {
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, 4) AS g");
        createPerBoundaryProbe();
        String label = uniqueLabel("retry-independent");

        Routines.runMigrationChunks(dsl.configuration(), TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 4, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 100);

        long runId = runId(label);
        MigrationRunRecord run = migrationRun(runId);
        assertNotNull(run.getCompletedAt(), "the run completes");
        assertEquals(4L, run.getTotalChunksCompleted(), "all four chunks complete");
        assertEquals(4L, run.getTotalRowsAffected(), "all four rows are counted");
        assertEquals(2, boundary(runId, 0L).getRetryCount(),
                "boundary 0 recorded its two retries");
        assertEquals(1, boundary(runId, 1L).getRetryCount(),
                "boundary 1 recorded its one retry");
        assertEquals(0, boundary(runId, 2L).getRetryCount(),
                "boundary 2 never failed");
        assertEquals(0, boundary(runId, 3L).getRetryCount(),
                "boundary 3 never failed");
        assertEquals(3L, sequenceValue(SEQ_A),
                "boundary 0's probe ran two failures plus one success");
        assertEquals(2L, sequenceValue(SEQ_B),
                "boundary 1's probe ran one failure plus one success");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                "a successful retry leaves no error row");
    }

    /**
     * Seeds the single-row bigint fixture.
     */
    private void seedOne() {
        seedBigint(1);
    }

    /**
     * Creates the probe that raises 40P01 for the first {@code failTimes} calls
     * across the sequence.
     *
     * @param failTimes how many calls raise 40P01
     */
    private void createSingleProbe(int failTimes) {
        dsl.execute("CREATE SEQUENCE " + SEQ);
        dsl.execute("GRANT USAGE, SELECT ON SEQUENCE " + SEQ + " TO dml_utils_test");
        dsl.execute("CREATE OR REPLACE FUNCTION public.ce_retry_probe(p_id bigint)"
                + " RETURNS void LANGUAGE plpgsql AS $$"
                + " BEGIN"
                + "   IF nextval('" + SEQ + "') <= " + failTimes + " THEN"
                + "     RAISE EXCEPTION 'transient' USING ERRCODE = '40P01';"
                + "   END IF;"
                + " END $$");
        dsl.execute("GRANT EXECUTE ON FUNCTION " + PROBE_SIGNATURE + " TO dml_utils_test");
    }

    /**
     * Creates the probe that fails id 1 twice and id 2 once on independent
     * sequences, and never fails ids 3 and 4.
     */
    private void createPerBoundaryProbe() {
        dsl.execute("CREATE SEQUENCE " + SEQ_A);
        dsl.execute("CREATE SEQUENCE " + SEQ_B);
        dsl.execute("GRANT USAGE, SELECT ON SEQUENCE " + SEQ_A + ", " + SEQ_B
                + " TO dml_utils_test");
        dsl.execute("CREATE OR REPLACE FUNCTION public.ce_retry_probe(p_id bigint)"
                + " RETURNS void LANGUAGE plpgsql AS $$"
                + " BEGIN"
                + "   IF p_id = 1 THEN"
                + "     IF nextval('" + SEQ_A + "') <= 2 THEN"
                + "       RAISE EXCEPTION 'transient b0' USING ERRCODE = '40P01';"
                + "     END IF;"
                + "   ELSIF p_id = 2 THEN"
                + "     IF nextval('" + SEQ_B + "') <= 1 THEN"
                + "       RAISE EXCEPTION 'transient b1' USING ERRCODE = '40P01';"
                + "     END IF;"
                + "   END IF;"
                + " END $$");
        dsl.execute("GRANT EXECUTE ON FUNCTION " + PROBE_SIGNATURE + " TO dml_utils_test");
    }

    /**
     * Drops the probe function and sequences if they exist.
     */
    private void dropProbes() {
        dsl.execute("DROP FUNCTION IF EXISTS " + PROBE_SIGNATURE);
        dsl.execute("DROP SEQUENCE IF EXISTS " + SEQ);
        dsl.execute("DROP SEQUENCE IF EXISTS " + SEQ_A);
        dsl.execute("DROP SEQUENCE IF EXISTS " + SEQ_B);
    }

    /**
     * Reads a sequence's last generated value.
     *
     * @param sequence the sequence name
     * @return the last value
     */
    private long sequenceValue(String sequence) {
        return dsl.fetchOne("SELECT last_value FROM " + sequence).get(0, Long.class);
    }

    /**
     * Reads one boundary record.
     *
     * @param runId      the run id
     * @param boundaryNo the boundary number
     * @return the boundary record
     */
    private MigrationBoundaryRecord boundary(long runId, long boundaryNo) {
        return dsl.selectFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(boundaryNo))
                .fetchOne();
    }

    /**
     * Builds the top-level CALL statement for the standard template.
     *
     * @param template     the chunk template
     * @param label        the run label
     * @param chunkSize    the chunk size
     * @param threads      the thread count
     * @param maxRetries   the retry budget
     * @param backoffMs    the retry backoff
     * @return the CALL statement
     */
    private static String callSql(String template, String label, int chunkSize, int threads,
                                  int maxRetries, int backoffMs) {
        return "CALL dml_utils.run_migration_chunks("
                + DSL.inline(template) + ", "
                + DSL.inline(schema(TEST_BIGINT)) + ", "
                + DSL.inline(name(TEST_BIGINT)) + ", "
                + DSL.inline(label) + ", " + chunkSize + ", " + threads
                + ", 't', 'primary_key', 1, 0, NULL, false, "
                + maxRetries + ", " + backoffMs + ")";
    }

    /**
     * Starts a CALL on a fresh connection in a background thread.
     *
     * @param template   the chunk template
     * @param label      the run label
     * @param chunkSize  the chunk size
     * @param threads    the thread count
     * @param maxRetries the retry budget
     * @param backoffMs  the retry backoff
     * @return a future that completes when the CALL returns
     */
    private CompletableFuture<Void> startCall(String template, String label, int chunkSize,
                                              int threads, int maxRetries, int backoffMs) {
        String call = callSql(template, label, chunkSize, threads, maxRetries, backoffMs);
        return CompletableFuture.runAsync(() -> {
            try (Connection connection = openTestConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute(call);
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        });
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
     * Waits until the failed boundary has a persisted {@code retry_after}
     * timestamp and returns it.
     *
     * @param runId the run id
     * @return the persisted retry_after
     * @throws InterruptedException if the wait is interrupted
     */
    private OffsetDateTime awaitRetryAfter(long runId) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            OffsetDateTime retryAfter = dsl.select(MIGRATION_BOUNDARY.RETRY_AFTER)
                    .from(MIGRATION_BOUNDARY)
                    .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                    .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                    .fetchOne(MIGRATION_BOUNDARY.RETRY_AFTER);
            if (retryAfter != null) {
                return retryAfter;
            }
            Thread.sleep(25);
        }
        return fail("no retry_after appeared for run " + runId);
    }

    /**
     * Returns the current database clock timestamp.
     *
     * @return the timestamp
     */
    private OffsetDateTime dbClock() {
        return dsl.fetchOne("SELECT pg_catalog.clock_timestamp()")
                .get(0, OffsetDateTime.class);
    }
}
