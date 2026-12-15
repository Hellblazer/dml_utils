package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigintTarget.TEST_BIGINT_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestText.TEST_TEXT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTextTarget.TEST_TEXT_TARGET;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.migrationRunCalculationLockKey;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.migrationRunProcessingLockKey;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Cross-cutting concurrency guarantees of worker-pool chunk execution: two
 * different runs with different labels process concurrently without
 * interfering, a second coordinator on one run is rejected with 55006, and a
 * partition-wise leaf calculation holding its calculation advisory lock does
 * not block processing of a different run (the calculation and processing lock
 * namespaces are distinct).
 */
class ChunkExecutionConcurrencyTest extends PostgresTestBase {

    private static final String SLOW_FUNCTION = "public.ce_concurrency_slow(bigint)";
    private static final String SLOW_TEXT_FUNCTION = "public.ce_concurrency_slow(text)";

    /**
     * Resets the fixture tables, migration metadata and slow probe functions
     * before each test.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.truncate(TEST_BIGINT_TARGET).execute();
        dsl.truncate(TEST_TEXT).execute();
        dsl.truncate(TEST_TEXT_TARGET).execute();
        dsl.truncate(TEST_PARTITIONED_RANGE).execute();
        dsl.execute("DROP FUNCTION IF EXISTS " + SLOW_FUNCTION);
        dsl.execute("DROP FUNCTION IF EXISTS " + SLOW_TEXT_FUNCTION);
    }

    /**
     * Drops the slow probe functions and any calculation-blocking trigger after
     * each test.
     */
    @AfterEach
    void dropProbes() {
        dsl.execute("DROP FUNCTION IF EXISTS " + SLOW_FUNCTION);
        dsl.execute("DROP FUNCTION IF EXISTS " + SLOW_TEXT_FUNCTION);
        dsl.execute("DROP TRIGGER IF EXISTS ce_calc_block ON dml_utils_data.migration_run_leaf");
        dsl.execute("DROP FUNCTION IF EXISTS public.ce_calc_block()");
    }

    /**
     * Two runs with different labels and driving tables process concurrently:
     * both targets receive every row exactly once, both record their own
     * counters, neither adds an error row, and both worker pools are observed
     * running at the same time.
     *
     * @throws Exception if the asynchronous calls or observation fail
     */
    @Test
    void twoDifferentRunsProcessConcurrentlyWithoutInterference() throws Exception {
        installSlowFunctions();
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, 6) AS g");
        dsl.execute("INSERT INTO dml_utils_fixtures.test_text (id)"
                + " SELECT 'k' || g FROM generate_series(1, 6) AS g");
        String labelA = uniqueLabel("concurrent-a");
        String labelB = uniqueLabel("concurrent-b");
        String templateA = "WITH inserted AS ("
                + "INSERT INTO dml_utils_fixtures.test_bigint_target (id)"
                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>"
                + " RETURNING id)"
                + " SELECT public.ce_concurrency_slow(i.id) FROM inserted AS i";
        String templateB = "WITH inserted AS ("
                + "INSERT INTO dml_utils_fixtures.test_text_target (id)"
                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>"
                + " RETURNING id)"
                + " SELECT public.ce_concurrency_slow(i.id) FROM inserted AS i";

        CompletableFuture<Void> runA = startCall(callSql(templateA, schema(TEST_BIGINT),
                name(TEST_BIGINT), labelA, 1, 2));
        CompletableFuture<Void> runB = startCall(callSql(templateB, schema(TEST_TEXT),
                name(TEST_TEXT), labelB, 1, 2));

        long runAId = awaitRun(labelA);
        long runBId = awaitRun(labelB);
        boolean bothRunning = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (activeWorkers(runAId) > 0 && activeWorkers(runBId) > 0) {
                bothRunning = true;
                break;
            }
            if (runA.isDone() && runB.isDone()) {
                break;
            }
            Thread.sleep(20);
        }
        assertTrue(bothRunning, "both runs had workers active at the same time");

        runA.get(30, TimeUnit.SECONDS);
        runB.get(30, TimeUnit.SECONDS);

        MigrationRunRecord recordA = migrationRun(runAId);
        MigrationRunRecord recordB = migrationRun(runBId);
        assertNotNull(recordA.getCompletedAt(), "run A completed");
        assertNotNull(recordB.getCompletedAt(), "run B completed");
        assertEquals(6L, recordA.getTotalChunks(), "run A has six chunks");
        assertEquals(6L, recordA.getTotalChunksCompleted(),
                "run A completed its six chunks");
        assertEquals(6L, recordA.getTotalRowsAffected(),
                "run A counted six rows");
        assertEquals(6L, recordB.getTotalChunks(), "run B has six chunks");
        assertEquals(6L, recordB.getTotalChunksCompleted(),
                "run B completed its six chunks");
        assertEquals(6L, recordB.getTotalRowsAffected(),
                "run B counted six rows");
        assertEquals(6, dsl.fetchCount(TEST_BIGINT_TARGET),
                "run A inserted every bigint row exactly once");
        assertEquals(6, dsl.fetchCount(TEST_TEXT_TARGET),
                "run B inserted every text row exactly once");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR,
                        MIGRATION_ERROR.RUN_ID.eq(runAId)),
                "run A has no error rows");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR,
                        MIGRATION_ERROR.RUN_ID.eq(runBId)),
                "run B has no error rows");
    }

    /**
     * A second coordinator CALL on the same run label fails with 55006 while the
     * first coordinator runs, and the first coordinator completes every chunk.
     *
     * @throws Exception if the asynchronous call fails
     */
    @Test
    void secondCoordinatorOnTheSameRunIsRejectedWith55006() throws Exception {
        installSlowFunctions();
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, 6) AS g");
        String label = uniqueLabel("same-run-second");
        String template = "WITH inserted AS ("
                + "INSERT INTO dml_utils_fixtures.test_bigint_target (id)"
                + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>"
                + " RETURNING id)"
                + " SELECT public.ce_concurrency_slow(i.id) FROM inserted AS i";
        CompletableFuture<Void> first = startCall(callSql(template, schema(TEST_BIGINT),
                name(TEST_BIGINT), label, 1, 2));
        long runId = awaitRun(label);
        awaitWorkerOfRun(runId);

        assertSqlState("55006", () -> Routines.runMigrationChunks(dsl.configuration(),
                template, schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 2, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000));

        first.get(30, TimeUnit.SECONDS);
        assertEquals(6L, migrationRun(runId).getTotalChunksCompleted(),
                "the first coordinator completed every chunk");
        assertNotNull(migrationRun(runId).getCompletedAt(), "the first run completes");
        assertEquals(6, dsl.fetchCount(TEST_BIGINT_TARGET),
                "every row was inserted exactly once");
        assertEquals(1, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "no second run was created");
    }

    /**
     * Holding a partition-wise run's calculation advisory lock while its leaf
     * worker is blocked does not prevent a different run from processing; the
     * calculation then finishes once the block is released, and the calculation
     * and processing lock keys for one run id are distinct.
     *
     * @throws Exception if the calculation or processing call fails
     */
    @Test
    void leafCalculationLockDoesNotBlockAnotherRunsProcessing() throws Exception {
        dsl.execute("INSERT INTO dml_utils_fixtures.test_partitioned_range (id, payload)"
                + " VALUES (0, 'p'), (100, 'p'), (200, 'p')");
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, 6) AS g");
        String calcLabel = uniqueLabel("calc-lock");
        long calcRunId = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .populateMigrationBoundaries(dsl.configuration(),
                "dml_utils_fixtures", "test_partitioned_range", calcLabel,
                "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>",
                2, 1, ChunkingStrategy.primary_key, "t", 0, null, true, 3, 1000);

        long calcKey = migrationRunCalculationLockKey(dsl.configuration(), calcRunId);
        long processingKey = migrationRunProcessingLockKey(dsl.configuration(), calcRunId);
        assertNotEquals(calcKey, processingKey,
                "calculation and processing use distinct advisory lock keys for one run id");

        int triggerKey = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        try (Connection blocker = openTestConnection()) {
            blocker.setAutoCommit(false);
            DSLContext blockerDsl = DSL.using(blocker, SQLDialect.POSTGRES);
            blockerDsl.execute("SELECT pg_advisory_xact_lock(?, 4242)", triggerKey);
            executeAsOwner("CREATE OR REPLACE FUNCTION public.ce_calc_block()"
                    + " RETURNS trigger LANGUAGE plpgsql AS $$"
                    + " BEGIN PERFORM pg_catalog.pg_advisory_xact_lock("
                    + triggerKey + ", 4242); RETURN NEW; END $$");
            executeAsOwner("GRANT EXECUTE ON FUNCTION public.ce_calc_block()"
                    + " TO dml_utils_test");
            executeAsOwner("DROP TRIGGER IF EXISTS ce_calc_block"
                    + " ON dml_utils_data.migration_run_leaf");
            executeAsOwner("CREATE TRIGGER ce_calc_block"
                    + " BEFORE UPDATE ON dml_utils_data.migration_run_leaf"
                    + " FOR EACH ROW WHEN (NEW.state = 'calculated'"
                    + " AND NEW.run_id = " + calcRunId + ")"
                    + " EXECUTE FUNCTION public.ce_calc_block()");

            CompletableFuture<Void> calculation = CompletableFuture.runAsync(() -> {
                try (Connection connection = openTestConnection();
                     Statement statement = connection.createStatement()) {
                    statement.execute("SELECT dml_utils_lib.calculate_migration_run_boundaries("
                            + calcRunId + ")");
                } catch (SQLException error) {
                    throw new CompletionException(error);
                }
            });
            awaitAdvisoryLockHeld(calcKey);
            awaitAdvisoryWaiters(triggerKey, 1);

            String processLabel = uniqueLabel("calc-other-run");
            String template = "INSERT INTO dml_utils_fixtures.test_bigint_target (id)"
                    + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>";
            Routines.runMigrationChunks(dsl.configuration(), template,
                    schema(TEST_BIGINT), name(TEST_BIGINT), processLabel, 3, 2, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000);

            assertNotNull(migrationRun(runId(processLabel)).getCompletedAt(),
                    "the different run completed while the calculation lock was held");
            assertEquals(6, dsl.fetchCount(TEST_BIGINT_TARGET),
                    "the different run inserted every row exactly once");
            assertTrue(advisoryLockHeld(calcKey),
                    "the calculation lock is still held while the blocked calculation waits");

            blocker.rollback();
            calculation.get(30, TimeUnit.SECONDS);
        } finally {
            executeAsOwner("DROP TRIGGER IF EXISTS ce_calc_block"
                    + " ON dml_utils_data.migration_run_leaf");
            executeAsOwner("DROP FUNCTION IF EXISTS public.ce_calc_block()");
        }

        MigrationRunRecord calcRun = migrationRun(calcRunId);
        assertNotNull(calcRun.getBoundariesCalculatedAt(),
                "the calculation finalized after the block was released");
    }

    /**
     * Installs the two overloaded slow probe functions used to keep concurrent
     * runs in flight long enough to observe both worker pools.
     */
    private void installSlowFunctions() {
        dsl.execute("CREATE OR REPLACE FUNCTION public.ce_concurrency_slow(p_id bigint)"
                + " RETURNS void LANGUAGE plpgsql AS $$"
                + " BEGIN PERFORM pg_catalog.pg_sleep(0.2); END $$");
        dsl.execute("CREATE OR REPLACE FUNCTION public.ce_concurrency_slow(p_id text)"
                + " RETURNS void LANGUAGE plpgsql AS $$"
                + " BEGIN PERFORM pg_catalog.pg_sleep(0.2); END $$");
        dsl.execute("GRANT EXECUTE ON FUNCTION " + SLOW_FUNCTION
                + " TO dml_utils_test");
        dsl.execute("GRANT EXECUTE ON FUNCTION " + SLOW_TEXT_FUNCTION
                + " TO dml_utils_test");
    }

    /**
     * Builds a top-level CALL for a primary-key run.
     *
     * @param template     the chunk template
     * @param tableSchema  the driving schema
     * @param tableName    the driving table
     * @param label        the run label
     * @param chunkSize    the chunk size
     * @param threads      the thread count
     * @return the CALL statement
     */
    private static String callSql(String template, String tableSchema, String tableName,
                                  String label, int chunkSize, int threads) {
        return "CALL dml_utils.run_migration_chunks("
                + DSL.inline(template) + ", "
                + DSL.inline(tableSchema) + ", "
                + DSL.inline(tableName) + ", "
                + DSL.inline(label) + ", " + chunkSize + ", " + threads
                + ", 't', 'primary_key', 1, 0, NULL, false, 3, 1000)";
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
     * Waits until at least one worker of the run is present.
     *
     * @param runId the run id
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitWorkerOfRun(long runId) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (activeWorkers(runId) > 0) {
                return;
            }
            Thread.sleep(25);
        }
        fail("no worker appeared for run " + runId);
    }

    /**
     * Counts active worker backends of the run.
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
     * Waits until a granted advisory lock with the given bigint key is visible.
     *
     * @param key the advisory lock key
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitAdvisoryLockHeld(long key) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (advisoryLockHeld(key)) {
                return;
            }
            Thread.sleep(25);
        }
        fail("advisory lock " + key + " was never acquired");
    }

    /**
     * Returns whether any session holds a granted advisory lock with the given
     * bigint key.
     *
     * @param key the advisory lock key
     * @return true when the lock is held
     */
    private boolean advisoryLockHeld(long key) {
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
     * Waits until at least the expected number of sessions are waiting on the
     * two-int advisory lock key.
     *
     * @param lockKey  the advisory lock class id
     * @param expected the number of waiters
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitAdvisoryWaiters(int lockKey, int expected)
            throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (countAdvisoryLockWaiters(lockKey) >= expected) {
                return;
            }
            Thread.sleep(25);
        }
        fail("expected " + expected + " waiters on advisory lock " + lockKey);
    }

    /**
     * Counts sessions waiting on the two-int advisory lock key.
     *
     * @param lockKey the advisory lock class id
     * @return the waiter count
     */
    private int countAdvisoryLockWaiters(int lockKey) {
        return dsl.fetchOne(
                        "SELECT count(*) FROM pg_catalog.pg_locks"
                                + " WHERE locktype = 'advisory' AND NOT granted"
                                + " AND classid = ? AND objid = 4242",
                        lockKey).get(0, Integer.class);
    }
}
