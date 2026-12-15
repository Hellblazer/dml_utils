package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationErrorRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigintTarget.TEST_BIGINT_TARGET;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.migrationRunProcessingLockKey;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Cross-cutting resume guarantees through {@code dml_utils.run_migration_chunks}:
 * after a non-retryable chunk error, a pause during a chunk, cancellation of the
 * coordinator query, termination of the coordinator backend, or termination of
 * one worker backend, a later CALL finishes the run without processing any
 * chunk or row twice, and the migration_error rows are inspected per attempt.
 */
class ChunkExecutionResumeTest extends PostgresTestBase {

    private static final int ROWS = 12;
    private static final int CHUNK_SIZE = 3;
    private static final int CHUNKS = 4;
    private static final int BLOCKING_ID_LOW = 4;
    private static final int BLOCKING_ID_HIGH = 6;
    private static final String FAIL_PROBE = "public.ce_resume_fail_once(bigint)";
    private static final String LOCK_PROBE =
            "public.ce_resume_lock_probe(bigint, integer)";
    private static final String SEQUENCE = "public.ce_resume_seq";

    /**
     * Builds the CTE template that inserts each chosen source row into the
     * uniquely constrained target and calls {@code probe} once per inserted row.
     * The outer SELECT's row count is the inserted row count, and a probe failure
     * rolls back both the insert and the chunk.
     *
     * @param probeCall the probe expression using alias {@code i}
     * @return the chunk SQL template
     */
    private static String insertWithProbe(String probeCall) {
        return "WITH inserted AS ("
                + "INSERT INTO dml_utils_fixtures.test_bigint_target (id)"
                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>"
                + " RETURNING id)"
                + " SELECT " + probeCall + " FROM inserted AS i";
    }

    /**
     * Builds the top-level CALL for a 12-row, 3-row-chunk, one-thread run.
     *
     * @param template the chunk SQL template
     * @param label    the run label
     * @return the CALL statement
     */
    private static String callSql(String template, String label) {
        return "CALL dml_utils.run_migration_chunks("
                + DSL.inline(template) + ", "
                + DSL.inline(schema(TEST_BIGINT)) + ", "
                + DSL.inline(name(TEST_BIGINT)) + ", "
                + DSL.inline(label) + ", "
                + CHUNK_SIZE + ", 1, 't', 'primary_key', 1, 0, NULL, false, 3, 1000)";
    }

    /**
     * Resets the source/target fixtures, migration metadata and probe objects
     * before each test.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.truncate(TEST_BIGINT_TARGET).execute();
        dsl.execute("DROP FUNCTION IF EXISTS " + FAIL_PROBE);
        dsl.execute("DROP FUNCTION IF EXISTS " + LOCK_PROBE);
        dsl.execute("DROP SEQUENCE IF EXISTS " + SEQUENCE);
    }

    /**
     * Drops the probe objects after each test even when it failed.
     */
    @AfterEach
    void dropProbes() {
        dsl.execute("DROP FUNCTION IF EXISTS " + FAIL_PROBE);
        dsl.execute("DROP FUNCTION IF EXISTS " + LOCK_PROBE);
        dsl.execute("DROP SEQUENCE IF EXISTS " + SEQUENCE);
    }

    /**
     * A non-retryable chunk error fails the first attempt, records one error row
     * for that chunk, and a second CALL processes only the remaining chunks so
     * every row lands in the target exactly once with one error row retained from
     * the first attempt.
     */
    @Test
    void resumesAfterANonRetryableChunkError() {
        seedTwelve();
        installFailOnceProbe();
        String label = uniqueLabel("resume-error");

        assertSqlState("22012", () -> Routines.runMigrationChunks(dsl.configuration(),
                insertWithProbe("public.ce_resume_fail_once(i.id)"),
                schema(TEST_BIGINT), name(TEST_BIGINT), label, CHUNK_SIZE, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000));

        long runId = runId(label);
        assertNull(migrationRun(runId).getCompletedAt(), "the first attempt failed");
        assertEquals(1L, migrationRun(runId).getTotalChunksCompleted(),
                "the first chunk completed before the failure");
        assertEquals(3, dsl.fetchCount(TEST_BIGINT_TARGET),
                "only the completed chunk's rows are in the target");
        List<MigrationErrorRecord> errors = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId)).fetch();
        assertEquals(1, errors.size(), "the first attempt records exactly one error row");
        MigrationErrorRecord firstError = errors.getFirst();
        assertEquals(1L, firstError.getBoundaryNo(), "the failed chunk is boundary 1");
        assertEquals("22012", firstError.getSqlstate(), "the recorded SQLSTATE is preserved");

        Routines.runMigrationChunks(dsl.configuration(),
                insertWithProbe("public.ce_resume_fail_once(i.id)"),
                schema(TEST_BIGINT), name(TEST_BIGINT), label, CHUNK_SIZE, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);

        MigrationRunRecord resumed = migrationRun(runId);
        assertNotNull(resumed.getCompletedAt(), "the second CALL completes the run");
        assertEquals((long) CHUNKS, resumed.getTotalChunksCompleted(),
                "every chunk is completed once");
        assertEquals((long) ROWS, resumed.getTotalRowsAffected(),
                "rows_affected sums to the source row count");
        assertEquals(ROWS, dsl.fetchCount(TEST_BIGINT_TARGET),
                "every row was inserted into the unique target exactly once");
        List<MigrationErrorRecord> after = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId)).fetch();
        assertEquals(1, after.size(), "the second attempt adds no error rows");
        assertEquals(firstError.getErrorId(), after.getFirst().getErrorId(),
                "the first attempt's error row is retained unchanged");
    }

    /**
     * A pause while chunk k is in flight lets that chunk commit, leaves later
     * chunks pending, and a resumed second CALL finishes the remaining chunks
     * with every row inserted exactly once and no error row.
     */
    @Test
    void resumesAfterAPauseDuringAChunk() throws Exception {
        seedTwelve();
        installLockProbe();
        String label = uniqueLabel("resume-pause");
        int lockKey = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        String template = insertWithProbe(
                "public.ce_resume_lock_probe(i.id, " + lockKey + ")");

        try (Connection blocker = openTestConnection()) {
            blocker.setAutoCommit(false);
            DSLContext blockerDsl = DSL.using(blocker, SQLDialect.POSTGRES);
            blockerDsl.execute("SELECT pg_advisory_xact_lock(?, 4242)", lockKey);

            CompletableFuture<Void> first = startCall(callSql(template, label));
            long runId = awaitRun(label);
            awaitAdvisoryWaiter(lockKey);
            assertEquals(1L, migrationRun(runId).getTotalChunksCompleted(),
                    "chunk 0 completed before chunk 1 blocks");
            assertEquals(runId, Routines.pauseMigrationRun(dsl.configuration(), label));

            blocker.rollback();
            first.get(30, TimeUnit.SECONDS);

            MigrationRunRecord paused = migrationRun(runId);
            assertNotNull(paused.getPausedAt(), "the run is paused");
            assertNull(paused.getCompletedAt(), "the paused run is incomplete");
            assertEquals(2L, paused.getTotalChunksCompleted(),
                    "the in-flight chunk commits before the coordinator returns");
            assertEquals(6, dsl.fetchCount(TEST_BIGINT_TARGET),
                    "the two committed chunks' rows are in the target");
        }

        assertEquals(runId(label), Routines.resumeMigrationRun(dsl.configuration(), label));
        Routines.runMigrationChunks(dsl.configuration(), template,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, CHUNK_SIZE, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);

        long runId = runId(label);
        MigrationRunRecord completed = migrationRun(runId);
        assertNotNull(completed.getCompletedAt(), "the resumed run completes");
        assertEquals((long) CHUNKS, completed.getTotalChunksCompleted(),
                "every chunk is completed once");
        assertEquals((long) ROWS, completed.getTotalRowsAffected(),
                "rows_affected sums to the source row count");
        assertEquals(ROWS, dsl.fetchCount(TEST_BIGINT_TARGET),
                "every row was inserted exactly once");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                "a pause records no error row");
    }

    /**
     * Cancelling the coordinator query stops its worker, leaves the in-flight
     * chunk uncommitted, and a second CALL completes the run exactly once with no
     * error row.
     */
    @Test
    void resumesAfterCancellingTheCoordinatorQuery() throws Exception {
        seedTwelve();
        installLockProbe();
        String label = uniqueLabel("resume-cancel");
        int lockKey = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        String template = insertWithProbe(
                "public.ce_resume_lock_probe(i.id, " + lockKey + ")");

        try (Connection blocker = openTestConnection()) {
            blocker.setAutoCommit(false);
            DSLContext blockerDsl = DSL.using(blocker, SQLDialect.POSTGRES);
            blockerDsl.execute("SELECT pg_advisory_xact_lock(?, 4242)", lockKey);

            CompletableFuture<Void> first = startCall(callSql(template, label));
            long runId = awaitRun(label);
            awaitAdvisoryWaiter(lockKey);
            assertEquals(1L, migrationRun(runId).getTotalChunksCompleted(),
                    "chunk 0 completed before chunk 1 blocks");

            assertTrue(cancelBackend(coordinatorPid(label)),
                    "the coordinator backend accepted cancellation");
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> first.get(30, TimeUnit.SECONDS));
            assertEquals("57014", sqlState(failure.getCause()),
                    "the cancelled coordinator re-raises query_canceled");
            awaitNoWorkers(runId, 5);
            blocker.rollback();

            assertEquals(1L, migrationRun(runId).getTotalChunksCompleted(),
                    "the in-flight chunk rolled back on cancellation");
            assertEquals(3, dsl.fetchCount(TEST_BIGINT_TARGET),
                    "only the completed first chunk's rows are committed");
            assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                    "a cancellation records no error row");
        }

        Routines.runMigrationChunks(dsl.configuration(), template,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, CHUNK_SIZE, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);

        long runId = runId(label);
        assertNotNull(migrationRun(runId).getCompletedAt(), "the resumed run completes");
        assertEquals((long) CHUNKS, migrationRun(runId).getTotalChunksCompleted(),
                "every chunk is completed once");
        assertEquals((long) ROWS, migrationRun(runId).getTotalRowsAffected(),
                "rows_affected sums to the source row count");
        assertEquals(ROWS, dsl.fetchCount(TEST_BIGINT_TARGET),
                "every row was inserted exactly once");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                "the resumed attempt records no error row");
    }

    /**
     * Terminating the coordinator backend lets the current chunk commit but
     * claims no new chunk; a second CALL finishes the remaining chunks with every
     * row inserted exactly once and no error row.
     */
    @Test
    void resumesAfterTerminatingTheCoordinatorBackend() throws Exception {
        seedTwelve();
        installLockProbe();
        String label = uniqueLabel("resume-terminate-coordinator");
        int lockKey = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        String template = insertWithProbe(
                "public.ce_resume_lock_probe(i.id, " + lockKey + ")");

        try (Connection blocker = openTestConnection()) {
            blocker.setAutoCommit(false);
            DSLContext blockerDsl = DSL.using(blocker, SQLDialect.POSTGRES);
            blockerDsl.execute("SELECT pg_advisory_xact_lock(?, 4242)", lockKey);

            CompletableFuture<Void> first = startCall(callSql(template, label));
            long runId = awaitRun(label);
            awaitAdvisoryWaiter(lockKey);
            OffsetDateTime terminatedAt = dbClock();
            assertTrue(terminateBackend(coordinatorPid(label)),
                    "the coordinator backend accepted termination");
            assertThrows(ExecutionException.class, () -> first.get(30, TimeUnit.SECONDS));
            awaitProcessingLockReleased(runId);

            blocker.rollback();
            awaitNoWorkers(runId, 10);

            assertEquals(2L, migrationRun(runId).getTotalChunksCompleted(),
                    "the in-flight chunk commits and no later chunk starts");
            assertEquals(6, dsl.fetchCount(TEST_BIGINT_TARGET),
                    "only the two claimed chunks' rows are committed");
            for (MigrationBoundaryRecord boundary : boundaries(runId)) {
                if (boundary.getStartedAt() != null) {
                    assertFalse(boundary.getStartedAt().isAfter(terminatedAt),
                            "boundary " + boundary.getBoundaryNo()
                                    + " was claimed before termination");
                }
            }
            assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                    "coordinator termination records no error row");
        }

        Routines.runMigrationChunks(dsl.configuration(), template,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, CHUNK_SIZE, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);

        long runId = runId(label);
        assertNotNull(migrationRun(runId).getCompletedAt(), "the resumed run completes");
        assertEquals((long) CHUNKS, migrationRun(runId).getTotalChunksCompleted(),
                "every chunk is completed once");
        assertEquals((long) ROWS, migrationRun(runId).getTotalRowsAffected(),
                "rows_affected sums to the source row count");
        assertEquals(ROWS, dsl.fetchCount(TEST_BIGINT_TARGET),
                "every row was inserted exactly once");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                "the resumed attempt records no error row");
    }

    /**
     * Terminating the worker backend mid-chunk rolls back that chunk, records one
     * worker-failure row for the first attempt, and a second CALL completes the
     * run exactly once while retaining that one error row.
     */
    @Test
    void resumesAfterTerminatingAWorkerBackend() throws Exception {
        seedTwelve();
        installLockProbe();
        String label = uniqueLabel("resume-terminate-worker");
        int lockKey = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        String template = insertWithProbe(
                "public.ce_resume_lock_probe(i.id, " + lockKey + ")");

        try (Connection blocker = openTestConnection()) {
            blocker.setAutoCommit(false);
            DSLContext blockerDsl = DSL.using(blocker, SQLDialect.POSTGRES);
            blockerDsl.execute("SELECT pg_advisory_xact_lock(?, 4242)", lockKey);

            CompletableFuture<Void> first = startCall(callSql(template, label));
            long runId = awaitRun(label);
            awaitAdvisoryWaiter(lockKey);
            assertEquals(1L, migrationRun(runId).getTotalChunksCompleted(),
                    "chunk 0 completed before chunk 1 blocks");
            int workerPid = awaitWorkerPid(runId);
            assertTrue(terminateBackend(workerPid),
                    "the worker backend accepted termination");
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> first.get(30, TimeUnit.SECONDS));
            assertNotNull(sqlState(failure.getCause()),
                    "the terminated worker fails the first CALL: " + failure.getCause());
            awaitNoWorkers(runId, 5);
            blocker.rollback();

            assertEquals(1L, migrationRun(runId).getTotalChunksCompleted(),
                    "the terminated chunk rolled back");
            assertEquals(3, dsl.fetchCount(TEST_BIGINT_TARGET),
                    "only the completed first chunk's rows are committed");
            List<MigrationErrorRecord> errors = dsl.selectFrom(MIGRATION_ERROR)
                    .where(MIGRATION_ERROR.RUN_ID.eq(runId)).fetch();
            assertEquals(1, errors.size(),
                    "the first attempt records exactly one worker-failure row");
            assertEquals(1L, errors.getFirst().getBoundaryNo(),
                    "the failure is recorded against the pending chunk boundary");
        }

        List<MigrationErrorRecord> beforeResume = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId(label))).fetch();
        Routines.runMigrationChunks(dsl.configuration(), template,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, CHUNK_SIZE, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);

        long runId = runId(label);
        assertNotNull(migrationRun(runId).getCompletedAt(), "the resumed run completes");
        assertEquals((long) CHUNKS, migrationRun(runId).getTotalChunksCompleted(),
                "every chunk is completed once");
        assertEquals((long) ROWS, migrationRun(runId).getTotalRowsAffected(),
                "rows_affected sums to the source row count");
        assertEquals(ROWS, dsl.fetchCount(TEST_BIGINT_TARGET),
                "every row was inserted exactly once");
        List<MigrationErrorRecord> after = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId)).fetch();
        assertEquals(1, after.size(), "the resumed attempt adds no error rows");
        assertEquals(beforeResume.getFirst().getErrorId(), after.getFirst().getErrorId(),
                "the first attempt's error row is retained unchanged");
    }

    /**
     * Seeds the bigint source with {@value #ROWS} rows.
     */
    private void seedTwelve() {
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, ?) AS g", ROWS);
    }

    /**
     * Installs the probe that fails once with 22012 for the second chunk's ids.
     */
    private void installFailOnceProbe() {
        dsl.execute("CREATE SEQUENCE " + SEQUENCE);
        dsl.execute("GRANT USAGE, SELECT ON SEQUENCE " + SEQUENCE
                + " TO dml_utils_test");
        dsl.execute("CREATE OR REPLACE FUNCTION public.ce_resume_fail_once(p_id bigint)"
                + " RETURNS void LANGUAGE plpgsql AS $$"
                + " BEGIN"
                + "   IF p_id BETWEEN " + BLOCKING_ID_LOW + " AND " + BLOCKING_ID_HIGH + " THEN"
                + "     IF nextval('" + SEQUENCE + "') = 1 THEN"
                + "       RAISE EXCEPTION 'resume probe failure' USING ERRCODE = '22012';"
                + "     END IF;"
                + "   END IF;"
                + " END $$");
        dsl.execute("GRANT EXECUTE ON FUNCTION " + FAIL_PROBE + " TO dml_utils_test");
    }

    /**
     * Installs the probe that blocks the second chunk on the test's advisory
     * lock.
     */
    private void installLockProbe() {
        dsl.execute("CREATE OR REPLACE FUNCTION public.ce_resume_lock_probe("
                + "p_id bigint, p_lock_key integer) RETURNS void LANGUAGE plpgsql AS $$"
                + " BEGIN"
                + "   IF p_id BETWEEN " + BLOCKING_ID_LOW + " AND " + BLOCKING_ID_HIGH + " THEN"
                + "     PERFORM pg_catalog.pg_advisory_xact_lock(p_lock_key, 4242);"
                + "   END IF;"
                + " END $$");
        dsl.execute("GRANT EXECUTE ON FUNCTION " + LOCK_PROBE + " TO dml_utils_test");
    }

    /**
     * Starts a CALL on a fresh connection in a background thread.
     *
     * @param callSql the top-level CALL statement
     * @return a future that completes when the CALL returns
     */
    private CompletableFuture<Void> startCall(String callSql) {
        return CompletableFuture.runAsync(() -> {
            try (Connection connection = openTestConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute(callSql);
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
     * Waits until at least one backend is waiting on the test's advisory lock.
     *
     * @param lockKey the advisory lock class id
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitAdvisoryWaiter(int lockKey) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            int waiting = dsl.fetchOne(
                            "SELECT count(*) FROM pg_catalog.pg_locks"
                                    + " WHERE locktype = 'advisory' AND NOT granted"
                                    + " AND classid = ? AND objid = 4242",
                            lockKey).get(0, Integer.class);
            if (waiting >= 1) {
                return;
            }
            Thread.sleep(25);
        }
        fail("no worker waited on advisory lock " + lockKey);
    }

    /**
     * Waits until no worker backend for the run remains.
     *
     * @param runId      the run id
     * @param timeoutSec maximum seconds to wait
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitNoWorkers(long runId, int timeoutSec) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        while (activeWorkers(runId) > 0) {
            if (System.nanoTime() > deadline) {
                fail("workers of run " + runId + " did not stop within " + timeoutSec + "s");
            }
            Thread.sleep(25);
        }
    }

    /**
     * Counts active worker backends for the run from pg_stat_activity.
     *
     * @param runId the run id
     * @return the worker count
     */
    private int activeWorkers(long runId) {
        return dsl.fetchOne(
                        "SELECT count(*) FROM pg_catalog.pg_stat_activity"
                                + " WHERE backend_type = 'pg_background'"
                                + " AND datname = pg_catalog.current_database()"
                                + " AND application_name LIKE ?",
                        "dml_utils run " + runId + " worker %")
                .get(0, Integer.class);
    }

    /**
     * Returns the pid of the active worker of a one-thread run.
     *
     * @param runId the run id
     * @return the worker backend pid
     * @throws InterruptedException if the wait is interrupted
     */
    private int awaitWorkerPid(long runId) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            Record row = dsl.fetchOne(
                    "SELECT pid FROM pg_catalog.pg_stat_activity"
                            + " WHERE backend_type = 'pg_background'"
                            + " AND datname = pg_catalog.current_database()"
                            + " AND application_name LIKE ?"
                            + " ORDER BY pid LIMIT 1",
                    "dml_utils run " + runId + " worker %");
            if (row != null) {
                return row.get(0, Integer.class);
            }
            Thread.sleep(25);
        }
        return fail("worker pid for run " + runId + " never appeared");
    }

    /**
     * Returns the coordinator backend pid from the active CALL statement.
     *
     * @param label the run label
     * @return the coordinator backend pid
     * @throws InterruptedException if the wait is interrupted
     */
    private int coordinatorPid(String label) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            Record row = dsl.fetchOne(
                    "SELECT pid FROM pg_catalog.pg_stat_activity"
                            + " WHERE datname = pg_catalog.current_database()"
                            + " AND pid <> pg_catalog.pg_backend_pid()"
                            + " AND query LIKE '%run_migration_chunks%'"
                            + " AND query LIKE ?"
                            + " ORDER BY pid LIMIT 1",
                    "%" + label + "%");
            if (row != null) {
                return row.get(0, Integer.class);
            }
            Thread.sleep(25);
        }
        return fail("no active coordinator for label " + label);
    }

    /**
     * Terminates a backend as the test role.
     *
     * @param pid the target backend pid
     * @return whether the signal was sent
     */
    private boolean terminateBackend(int pid) {
        return Boolean.TRUE.equals(dsl.fetchOne(
                "SELECT pg_catalog.pg_terminate_backend(?)", pid).get(0, Boolean.class));
    }

    /**
     * Waits until no backend holds the run's processing lock.
     *
     * @param runId the run id
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitProcessingLockReleased(long runId) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (!processingLockHeld(runId)) {
                return;
            }
            Thread.sleep(25);
        }
        fail("processing lock for run " + runId + " was not released");
    }

    /**
     * Returns whether any backend holds the run's session processing lock.
     *
     * @param runId the run id
     * @return true when the lock is held
     */
    private boolean processingLockHeld(long runId) {
        Long key = migrationRunProcessingLockKey(dsl.configuration(), runId);
        return Boolean.TRUE.equals(dsl.fetchOne(
                        "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_locks"
                                + " WHERE locktype = 'advisory' AND granted"
                                + " AND objsubid = 1"
                                + " AND database = (SELECT oid FROM pg_catalog.pg_database"
                                + "                 WHERE datname = pg_catalog.current_database())"
                                + " AND classid = (((?::bigint >> 32) & 4294967295::bigint)::oid)"
                                + " AND objid = ((?::bigint & 4294967295::bigint)::oid))",
                        key, key).get(0, Boolean.class));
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
