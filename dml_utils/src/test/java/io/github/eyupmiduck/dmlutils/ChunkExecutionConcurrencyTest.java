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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.migrationRunCalculationLockKey;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.migrationRunProcessingLockKey;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigintTarget.TEST_BIGINT_TARGET;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestText.TEST_TEXT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestTextTarget.TEST_TEXT_TARGET;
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
     * Starts a primary-key run asynchronously through the generated routine.
     *
     * @param template    the chunk template
     * @param tableSchema the driving schema
     * @param tableName   the driving table
     * @param label       the run label
     * @param chunkSize   the chunk size
     * @param threads     the thread count
     * @return the asynchronous call
     */
    private CompletableFuture<Void> startRun(String template, String tableSchema,
                                             String tableName, String label,
                                             int chunkSize, int threads) {
        return startCallAsync(context -> Routines.runMigrationChunks(context.configuration(),
                template, tableSchema, tableName, label, chunkSize, threads, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));
    }

    /**
     * Starts a primary-key run on a dedicated executor thread so concurrent
     * coordinators do not depend on the common ForkJoinPool parallelism.
     *
     * @param executor    the executor running the coordinator
     * @param template    the chunk template
     * @param tableSchema the driving schema
     * @param tableName   the driving table
     * @param label       the run label
     * @param chunkSize   the chunk size
     * @param threads     the thread count
     * @return the asynchronous call
     */
    private CompletableFuture<Void> startRun(ExecutorService executor, String template,
                                             String tableSchema, String tableName,
                                             String label, int chunkSize, int threads) {
        return CompletableFuture.runAsync(() -> {
            try (Connection connection = openTestConnection()) {
                Routines.runMigrationChunks(
                        DSL.using(connection, SQLDialect.POSTGRES).configuration(),
                        template, tableSchema, tableName, label, chunkSize, threads, "t",
                        ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        }, executor);
    }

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
     * Drops the slow probe functions and the owner-created calculation-blocking
     * trigger and function after each test.
     *
     * @throws SQLException if the owner-side cleanup fails
     */
    @AfterEach
    void dropProbes() throws SQLException {
        dsl.execute("DROP FUNCTION IF EXISTS " + SLOW_FUNCTION);
        dsl.execute("DROP FUNCTION IF EXISTS " + SLOW_TEXT_FUNCTION);
        executeAsOwner("DROP TRIGGER IF EXISTS ce_calc_block"
                + " ON dml_utils_data.migration_run_leaf");
        executeAsOwner("DROP FUNCTION IF EXISTS public.ce_calc_block()");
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

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CompletableFuture<Void> runA = null;
        CompletableFuture<Void> runB = null;
        try {
            runA = startRun(executor, templateA, schema(TEST_BIGINT),
                    name(TEST_BIGINT), labelA, 1, 2);
            runB = startRun(executor, templateB, schema(TEST_TEXT),
                    name(TEST_TEXT), labelB, 1, 2);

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
            assertTrue(bothRunning, "both runs had workers active at the same time: "
                    + "runA workers=" + activeWorkers(runAId) + " done=" + runA.isDone()
                    + ", runB workers=" + activeWorkers(runBId) + " done=" + runB.isDone());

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
        } finally {
            cleanUpRunCall(labelB, runB);
            cleanUpRunCall(labelA, runA);
            executor.shutdownNow();
        }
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
        CompletableFuture<Void> first = startRun(template, schema(TEST_BIGINT),
                name(TEST_BIGINT), label, 1, 2);
        try {
            long runId = awaitRun(label);
            awaitWorkerOfRun(runId);

            assertSqlState("55006", () -> Routines.runMigrationChunks(dsl.configuration(),
                    template, schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 2, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));

            first.get(30, TimeUnit.SECONDS);
            assertEquals(6L, migrationRun(runId).getTotalChunksCompleted(),
                    "the first coordinator completed every chunk");
            assertNotNull(migrationRun(runId).getCompletedAt(), "the first run completes");
            assertEquals(6, dsl.fetchCount(TEST_BIGINT_TARGET),
                    "every row was inserted exactly once");
            assertEquals(1, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                    "no second run was created");
        } finally {
            cleanUpRunCall(label, first);
        }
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
        dsl.insertInto(TEST_PARTITIONED_RANGE,
                        TEST_PARTITIONED_RANGE.ID, TEST_PARTITIONED_RANGE.PAYLOAD)
                .values(0L, "p")
                .values(100L, "p")
                .values(200L, "p")
                .execute();
        dsl.execute("INSERT INTO dml_utils_fixtures.test_bigint (id)"
                + " SELECT g FROM generate_series(1, 6) AS g");
        String calcLabel = uniqueLabel("calc-lock");
        long calcRunId = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .populateMigrationBoundaries(dsl.configuration(),
                        "dml_utils_fixtures", "test_partitioned_range", calcLabel,
                        "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>",
                        2, 1, ChunkingStrategy.primary_key, "t", 0, null, true, 3, 1000, true);

        long calcKey = migrationRunCalculationLockKey(dsl.configuration(), calcRunId);
        long processingKey = migrationRunProcessingLockKey(dsl.configuration(), calcRunId);
        assertNotEquals(calcKey, processingKey,
                "calculation and processing use distinct advisory lock keys for one run id");

        int triggerKey = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        CompletableFuture<Void> calculation = null;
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

            calculation = CompletableFuture.runAsync(() -> {
                try (Connection connection = openTestConnection()) {
                    DSLContext calculationDsl = DSL.using(connection, SQLDialect.POSTGRES);
                    io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                            .calculateMigrationRunBoundaries(calculationDsl.configuration(),
                                    calcRunId);
                } catch (SQLException error) {
                    throw new CompletionException(error);
                }
            });
            awaitAdvisoryLockHeld(calcKey);
            awaitAdvisoryWaiters(triggerKey, 4242, 1);

            String processLabel = uniqueLabel("calc-other-run");
            String template = "INSERT INTO dml_utils_fixtures.test_bigint_target (id)"
                    + " SELECT t.id FROM <driving_table> WHERE <chunking_clause>";
            Routines.runMigrationChunks(dsl.configuration(), template,
                    schema(TEST_BIGINT), name(TEST_BIGINT), processLabel, 3, 2, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

            assertNotNull(migrationRun(runId(processLabel)).getCompletedAt(),
                    "the different run completed while the calculation lock was held");
            assertEquals(6, dsl.fetchCount(TEST_BIGINT_TARGET),
                    "the different run inserted every row exactly once");
            assertTrue(advisoryLockHeld(calcKey),
                    "the calculation lock is still held while the blocked calculation waits");

            blocker.rollback();
            calculation.get(30, TimeUnit.SECONDS);
        } finally {
            cleanUpRunCall(null, calculation);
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
                + " BEGIN PERFORM pg_catalog.pg_sleep(0.5); END $$");
        dsl.execute("CREATE OR REPLACE FUNCTION public.ce_concurrency_slow(p_id text)"
                + " RETURNS void LANGUAGE plpgsql AS $$"
                + " BEGIN PERFORM pg_catalog.pg_sleep(0.5); END $$");
        dsl.execute("GRANT EXECUTE ON FUNCTION " + SLOW_FUNCTION
                + " TO dml_utils_test");
        dsl.execute("GRANT EXECUTE ON FUNCTION " + SLOW_TEXT_FUNCTION
                + " TO dml_utils_test");
    }

}
