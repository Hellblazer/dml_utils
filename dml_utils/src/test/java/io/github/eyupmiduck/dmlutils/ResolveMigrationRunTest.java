package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.ResolveMigrationRun;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKey.TEST_ORDERED_KEY;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.resolve_migration_run}: it creates a run for a
 * new label (populating its boundaries) and returns the effective inputs, reuses
 * an active run ignoring differing inputs, reports an already-completed run, and
 * rejects a thread count over {@code max_worker_processes}.
 */
class ResolveMigrationRunTest extends PostgresTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>";

    /**
     * The index mutations a resumed ordered run must reject.
     *
     * @return the replacement CREATE INDEX statements
     */
    private static java.util.stream.Stream<Arguments> resumeIndexViolations() {
        return java.util.stream.Stream.of(
                Arguments.of("reordered", "CREATE UNIQUE INDEX test_ordered_key_created_at_id_idx"
                        + " ON dml_utils_fixtures.test_ordered_key (id, created_at)"),
                Arguments.of("non-unique", "CREATE INDEX test_ordered_key_created_at_id_idx"
                        + " ON dml_utils_fixtures.test_ordered_key (created_at, id)"),
                Arguments.of("too-many-columns", "CREATE UNIQUE INDEX test_ordered_key_created_at_id_idx"
                        + " ON dml_utils_fixtures.test_ordered_key"
                        + " (created_at, id, external_id, label, collated_label)"));
    }

    /**
     * Resets the run metadata and the fixture table between tests.
     */
    @BeforeEach
    void reset() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.truncate(TEST_ORDERED_KEY).execute();
    }

    /**
     * A new label creates a run, records its start, and returns the effective
     * inputs and resolved primary key.
     */
    @Test
    void createsANewRunAndReturnsTheEffectiveInputs() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("resolve-new");

        ResolveMigrationRun resolved = resolve(label, TEMPLATE, "t", 2, 1);

        assertNotNull(resolved.getORunId());
        assertEquals(Boolean.FALSE, resolved.getOAlreadyCompleted(), "a new run is not complete");
        assertEquals(TEMPLATE, resolved.getOEffectiveSqlText());
        assertEquals(schema(), resolved.getOEffectiveSchemaName());
        assertEquals(name(), resolved.getOEffectiveTableName());
        assertEquals("t", resolved.getOEffectiveAlias());
        assertEquals(1, resolved.getOEffectiveThreads());
        assertEquals(0, resolved.getOEffectiveSleepMs());
        assertEquals(ChunkingStrategy.primary_key, resolved.getOChunkBy());
        assertArrayEquals(new String[]{"id"}, resolved.getOKeyColumns());
        assertArrayEquals(new String[]{"bigint"}, resolved.getOKeyKinds());
        assertTrue(runStarted(resolved.getORunId()), "the new run should record started_at");
    }

    /**
     * An active run for the label is reused, and its stored sql_text, alias and
     * threads win over the differing inputs.
     */
    @Test
    void reusesAnActiveRunIgnoringDifferingInputs() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("resolve-resume");

        ResolveMigrationRun first = resolve(label, TEMPLATE, "t", 2, 1);
        ResolveMigrationRun second = resolve(label,
                "UPDATE <driving_table> SET payload = 'y' WHERE <chunking_clause>", "other", 99, 2);

        assertEquals(first.getORunId(), second.getORunId(), "the active run should be reused");
        assertEquals(Boolean.FALSE, second.getOAlreadyCompleted(),
                "a resumed run is not complete");
        assertEquals(TEMPLATE, second.getOEffectiveSqlText(), "the stored sql_text wins");
        assertEquals("t", second.getOEffectiveAlias(), "the stored alias wins");
        assertEquals(1, second.getOEffectiveThreads(), "the stored threads win");
        assertEquals(0, second.getOEffectiveSleepMs(), "the stored sleep wins");
    }

    /**
     * A new run stores the requested sleep, and a resumed run returns the stored
     * value even when the input differs.
     */
    @Test
    void storesSleepAndResumesWithTheStoredValue() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("resolve-sleep");

        ResolveMigrationRun first = resolve(label, TEMPLATE, "t", 2, 1, 25);
        assertEquals(25, first.getOEffectiveSleepMs(), "the new run uses the input sleep");

        ResolveMigrationRun second = resolve(label, TEMPLATE, "t", 2, 2, 99);
        assertEquals(25, second.getOEffectiveSleepMs(), "the stored sleep wins on resume");
        assertEquals(25, dsl.select(MIGRATION_RUN.SLEEP_MS)
                .from(MIGRATION_RUN)
                .where(MIGRATION_RUN.RUN_ID.eq(first.getORunId()))
                .fetchOne(MIGRATION_RUN.SLEEP_MS), "the stored sleep is persisted");
    }

    /**
     * An active run keeps the chunking strategy it was created with; a later
     * call with a different strategy is ignored (the strategy is immutable for
     * the boundaries already computed).
     */
    @Test
    void reusesTheStoredChunkingStrategy() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("resolve-chunk-by");

        ResolveMigrationRun first = resolve(label, TEMPLATE, "t", 2, 1);
        ResolveMigrationRun second = resolveWithChunkBy(label, TEMPLATE, "t", 2, 1,
                ChunkingStrategy.blocks, 0);

        assertEquals(first.getORunId(), second.getORunId(), "the active run should be reused");
        assertEquals(ChunkingStrategy.primary_key, second.getOChunkBy(),
                "the stored strategy wins over a differing input");
        assertArrayEquals(new String[]{"id"}, second.getOKeyColumns(),
                "the stored strategy keeps the primary-key columns");
        assertArrayEquals(new String[]{"bigint"}, second.getOKeyKinds());
    }

    /**
     * A NULL chunking strategy is rejected before a run is created.
     */
    @Test
    void rejectsANullChunkingStrategy() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("resolve-chunk-by-null");

        assertSqlState("22023", () -> Routines.resolveMigrationRun(
                dsl.configuration(), TEMPLATE, schema(), name(),
                label, 2, 1, "t", null, 0, null, false, 3, 1000, true));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected resolve must not create a run row");
    }

    /**
     * A new run stores the requested retry policy, and a resumed run returns the
     * stored policy rather than the call's inputs.
     */
    @Test
    void storesRetryPolicyAndResumesWithTheStoredValues() {
        String label = uniqueLabel("resolve-retries");

        ResolveMigrationRun first = resolveWithRetries(label, 7, 250);
        assertEquals(7, first.getOEffectiveMaxRetries(), "the new run uses the input retries");
        assertEquals(250, first.getOEffectiveRetryBackoffMs(),
                "the new run uses the input backoff");

        ResolveMigrationRun second = resolveWithRetries(label, 9, 500);
        assertEquals(7, second.getOEffectiveMaxRetries(), "the stored retries win on resume");
        assertEquals(250, second.getOEffectiveRetryBackoffMs(),
                "the stored backoff wins on resume");
        assertEquals(7, dsl.select(MIGRATION_RUN.MAX_RETRIES)
                .from(MIGRATION_RUN)
                .where(MIGRATION_RUN.LABEL.eq(label))
                .fetchOne(MIGRATION_RUN.MAX_RETRIES), "the stored retries are persisted");
        assertEquals(250, dsl.select(MIGRATION_RUN.RETRY_BACKOFF_MS)
                        .from(MIGRATION_RUN)
                        .where(MIGRATION_RUN.LABEL.eq(label))
                        .fetchOne(MIGRATION_RUN.RETRY_BACKOFF_MS),
                "the stored backoff is persisted");
    }

    /**
     * A negative sleep is rejected before it can be stored.
     */
    @Test
    void rejectsANegativeSleep() {
        String label = uniqueLabel("resolve-sleep-negative");
        assertDomainViolation(() -> resolve(label, TEMPLATE, "t", 2, 1, -1));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected sleep must not create a run row");
    }

    /**
     * A NULL sleep is rejected before a run is created.
     */
    @Test
    void rejectsANullSleep() {
        String label = uniqueLabel("resolve-sleep-null");
        assertDomainViolation(() -> Routines.resolveMigrationRun(
                dsl.configuration(), TEMPLATE, schema(), name(),
                label, 2, 1, "t",
                ChunkingStrategy.primary_key, null, null, false, 3, 1000, true));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected resolve must not create a run row");
    }

    /**
     * A completed run is reported as already complete, and only the run id and
     * the flag are set: the remaining outputs are NULL, as documented, because
     * the caller stops.
     */
    @Test
    void reportsAnAlreadyCompletedRun() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("resolve-complete");
        ResolveMigrationRun first = resolve(label, TEMPLATE, "t", 2, 1);

        dsl.update(MIGRATION_RUN)
                .set(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED, MIGRATION_RUN.TOTAL_CHUNKS)
                .set(MIGRATION_RUN.COMPLETED_AT, OffsetDateTime.now())
                .where(MIGRATION_RUN.RUN_ID.eq(first.getORunId()))
                .execute();

        ResolveMigrationRun again = resolve(label, TEMPLATE, "t", 2, 1);
        assertTrue(again.getOAlreadyCompleted(), "a completed run should be reported complete");
        assertEquals(first.getORunId(), again.getORunId(), "the completed run id is returned");
        assertNull(again.getOEffectiveSqlText(), "the completed path leaves sql_text NULL");
        assertNull(again.getOEffectiveSchemaName(), "the completed path leaves the schema NULL");
        assertNull(again.getOEffectiveTableName(), "the completed path leaves the table NULL");
        assertNull(again.getOEffectiveAlias(), "the completed path leaves the alias NULL");
        assertNull(again.getOEffectiveThreads(), "the completed path leaves threads NULL");
        assertNull(again.getOEffectiveSleepMs(), "the completed path leaves sleep NULL");
        assertNull(again.getOEffectiveMaxRetries(), "the completed path leaves retries NULL");
        assertNull(again.getOEffectiveRetryBackoffMs(), "the completed path leaves backoff NULL");
        assertNull(again.getOChunkBy(), "the completed path leaves chunk_by NULL");
        assertNull(again.getOPartitionWise(), "the completed path leaves partition_wise NULL");
        assertNull(again.getOKeyColumns(), "the completed path leaves the key columns NULL");
        assertNull(again.getOKeyKinds(), "the completed path leaves the key kinds NULL");
    }

    /**
     * A cancelled unarchived run is terminal: resolving the label fails closed
     * with {@code 55000} naming the archive action, the cancelled row keeps the
     * label, and archiving frees it for a new run.
     */
    @Test
    void rejectsACancelledUnarchivedRunUntilItIsArchived() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("resolve-cancelled");
        ResolveMigrationRun cancelled = resolve(label, TEMPLATE, "t", 2, 1);
        assertEquals(cancelled.getORunId(),
                io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                        .cancelMigrationRun(dsl.configuration(), label),
                "the run is cancelled");

        DataAccessException failure = assertThrows(DataAccessException.class,
                () -> resolve(label, TEMPLATE, "t", 2, 1));

        assertEquals("55000", failure.sqlState());
        assertTrue(failure.getMessage().contains("cancelled"),
                () -> "the message should say the run is cancelled: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("archive_migration_run"),
                () -> "the message should name the archive action: " + failure.getMessage());
        assertEquals(1, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "the cancelled row still owns the label");
        MigrationRunRecord run = dsl.selectFrom(MIGRATION_RUN)
                .where(MIGRATION_RUN.RUN_ID.eq(cancelled.getORunId()))
                .fetchOne();
        assertNotNull(run.getCancelledAt(), "the run stays cancelled");
        assertNull(run.getCompletedAt(), "a cancelled run is not completed");

        assertEquals(cancelled.getORunId(),
                io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                        .archiveMigrationRun(dsl.configuration(), label));
        ResolveMigrationRun replacement = resolve(label, TEMPLATE, "t", 2, 1);

        assertNotEquals(cancelled.getORunId(), replacement.getORunId(),
                "archiving frees the label for a new run");
        assertEquals(Boolean.FALSE, replacement.getOAlreadyCompleted());
        assertEquals(2, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "the archived and the replacement run both exist");
    }

    /**
     * A boundary-population worker failure is surfaced to the caller and leaves
     * no active run behind.
     */
    @Test
    void propagatesANewRunBoundaryFailure() {
        String label = uniqueLabel("resolve-missing-table");

        assertSqlState("42P01", () -> Routines.resolveMigrationRun(
                dsl.configuration(), TEMPLATE, schema(), "does_not_exist",
                label, 2, 1, "t", ChunkingStrategy.primary_key, 0, null, false, 3, 1000, true));

        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a failed worker transaction must not leave a run row");
    }

    /**
     * A thread count above {@code max_worker_processes} is rejected with
     * {@code 22023} for a new run.
     */
    @Test
    void rejectsThreadsOverMaxWorkerProcesses() {
        int tooMany = dsl.fetchOne("SELECT current_setting('max_worker_processes')::int")
                .get(0, Integer.class) + 1;
        String label = uniqueLabel("resolve-threads");

        assertSqlState("22023", () -> resolve(label, TEMPLATE, "t", 2, tooMany));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected thread count must not create a run row");
    }

    /**
     * An ordered_key run resolves the named index and returns the descriptor
     * stored on the run.
     */
    @Test
    void resolvesAnOrderedKeyRunAndStoresTheDescriptor() {
        seedOrderedKey();
        String label = uniqueLabel("resolve-ordered");

        ResolveMigrationRun resolved = resolveOrderedKey(label,
                "test_ordered_key_created_at_id_idx");

        assertEquals(ChunkingStrategy.ordered_key, resolved.getOChunkBy());
        assertArrayEquals(new String[]{"created_at", "id"}, resolved.getOKeyColumns());
        assertArrayEquals(new String[]{"timestamptz", "bigint"}, resolved.getOKeyKinds());
        assertEquals("test_ordered_key_created_at_id_idx", storedOrderedKeyIndex(resolved));
    }

    /**
     * A resumed ordered_key run keeps the stored index and descriptor even when
     * the call names a different index.
     */
    @Test
    void resumeUsesTheStoredOrderedKeyDescriptor() {
        seedOrderedKey();
        String label = uniqueLabel("resolve-ordered-resume");

        ResolveMigrationRun first = resolveOrderedKey(label,
                "test_ordered_key_created_at_id_idx");
        ResolveMigrationRun second = resolveOrderedKey(label,
                "test_ordered_key_external_id_idx");

        assertEquals(first.getORunId(), second.getORunId(), "the active run should be reused");
        assertEquals(ChunkingStrategy.ordered_key, second.getOChunkBy());
        assertArrayEquals(new String[]{"created_at", "id"}, second.getOKeyColumns(),
                "the stored descriptor wins");
        assertArrayEquals(new String[]{"timestamptz", "bigint"}, second.getOKeyKinds());
        assertEquals("test_ordered_key_created_at_id_idx", storedOrderedKeyIndex(second));
    }

    /**
     * A resumed ordered run fails closed with {@code 55000} when the stored
     * index was dropped.
     */
    @Test
    void resumeFailsWhenTheStoredIndexWasDropped() throws Exception {
        seedOrderedKey();
        String label = uniqueLabel("resolve-ordered-dropped");
        resolveOrderedKey(label, "test_ordered_key_created_at_id_idx");

        Throwable failure = null;
        try (Connection connection = openOwnerConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP INDEX dml_utils_fixtures.test_ordered_key_created_at_id_idx");
            assertSqlState("55000", () -> resolveOrderedKey(label,
                    "test_ordered_key_created_at_id_idx"));
        } catch (Exception | Error error) {
            failure = error;
            throw error;
        } finally {
            Throwable primaryFailure = failure;
            runCleanups(primaryFailure, this::recreateOrderedKeyIndex);
        }
    }

    /**
     * A resumed ordered run fails closed with {@code 55000} when the stored
     * index is recreated with a different key order, as non-unique, or with too
     * many key columns: the stored descriptor no longer matches the index.
     *
     * @param caseName the mutated index shape
     * @param indexDdl the full CREATE statement for the replacement index
     * @throws Exception if the index cannot be replaced
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("resumeIndexViolations")
    void resumeFailsWhenTheStoredIndexChanges(String caseName, String indexDdl) throws Exception {
        seedOrderedKey();
        String label = uniqueLabel("resolve-ordered-" + caseName);
        resolveOrderedKey(label, "test_ordered_key_created_at_id_idx");

        Throwable failure = null;
        try (Connection connection = openOwnerConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP INDEX dml_utils_fixtures.test_ordered_key_created_at_id_idx");
            statement.execute(indexDdl);
            assertSqlState("55000", () -> resolveOrderedKey(label,
                    "test_ordered_key_created_at_id_idx"));
        } catch (Exception | Error error) {
            failure = error;
            throw error;
        } finally {
            Throwable primaryFailure = failure;
            runCleanups(primaryFailure, this::recreateOrderedKeyIndex);
        }
    }

    private void recreateOrderedKeyIndex() throws Exception {
        try (Connection connection = openOwnerConnection();
             Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                statement.execute("DROP INDEX IF EXISTS"
                        + " dml_utils_fixtures.test_ordered_key_created_at_id_idx");
                statement.execute("CREATE UNIQUE INDEX test_ordered_key_created_at_id_idx"
                        + " ON dml_utils_fixtures.test_ordered_key (created_at, id)");
                connection.commit();
            } catch (SQLException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    /**
     * ordered_key without an index is rejected before a run is created.
     */
    @Test
    void rejectsOrderedKeyWithoutAnIndex() {
        String label = uniqueLabel("resolve-ordered-null");
        assertSqlState("22023", () -> Routines.resolveMigrationRun(
                dsl.configuration(), TEMPLATE,
                TEST_ORDERED_KEY.getSchema().getName(), TEST_ORDERED_KEY.getName(),
                label, 2, 1, "t",
                ChunkingStrategy.ordered_key, 0, null, false, 3, 1000, true));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected ordered_key resolve must not create a run row");
    }

    /**
     * A non-ordered strategy with an index is rejected before a run is created.
     */
    @Test
    void rejectsAnIndexForANonOrderedStrategy() {
        String label = uniqueLabel("resolve-primary-index");
        assertSqlState("22023", () -> Routines.resolveMigrationRun(
                dsl.configuration(), TEMPLATE, schema(), name(),
                label, 2, 1, "t",
                ChunkingStrategy.primary_key, 0, "test_bigint_pkey", false, 3, 1000, true));
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected index must not create a run row");
    }

    /**
     * Two sessions resolving the same new label settle on one run: the loser
     * either finds the winner's committed run or retries the lookup after losing
     * the label-index race, and never surfaces the raw 23505.
     */
    @Test
    void concurrentResolvesSettleOnOneRun() throws Exception {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("resolve-race");

        ExecutorService executor = Executors.newSingleThreadExecutor();
        boolean terminated = false;
        CompletableFuture<Long> loser = null;
        Throwable failure = null;
        try {
            try (Connection winner = openTestConnection()) {
                winner.setAutoCommit(false);
                Long winnerId = Routines.populateMigrationBoundaries(
                        DSL.using(winner, SQLDialect.POSTGRES).configuration(),
                        schema(), name(), label, TEMPLATE, 2, 1, ChunkingStrategy.primary_key,
                        "t", 0, null, false, 3, 1000, true);
                assertNotNull(winnerId, "the winner creates the run");
                long winnerRunId = winnerId;

                // Run the blocking JDBC call off the common ForkJoinPool and
                // keep the handle so a failed assertion can still drain it.
                loser = CompletableFuture.supplyAsync(() -> {
                    try (Connection connection = openTestConnection()) {
                        DSLContext context = DSL.using(connection, SQLDialect.POSTGRES);
                        return Routines.resolveMigrationRun(context.configuration(), TEMPLATE,
                                        schema(), name(), label, 2, 1, "t",
                                        ChunkingStrategy.primary_key, 0, null, false, 3, 1000, true)
                                .getORunId();
                    } catch (SQLException error) {
                        throw new CompletionException(error);
                    }
                }, executor);

                awaitLoserBlockedOnTheLabelIndex();
                winner.commit();

                assertEquals(winnerRunId, loser.get(30, TimeUnit.SECONDS),
                        "both sessions resolve to the winner's run");
            }
        } catch (Exception | Error error) {
            failure = error;
            throw error;
        } finally {
            CompletableFuture<Long> pendingLoser = loser;
            try {
                runCleanups(failure, () -> {
                    if (pendingLoser != null && !pendingLoser.isDone()) {
                        pendingLoser.get(30, TimeUnit.SECONDS);
                    }
                });
            } finally {
                executor.shutdownNow();
                try {
                    terminated = executor.awaitTermination(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        assertTrue(terminated, "the losing resolve finished");

        assertEquals(1, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "exactly one run exists for the label");
    }

    /**
     * Waits until the losing session's create worker is actually blocked inserting
     * the label (a transactionid lock waiting on the winner's transaction), so the
     * test exercises the 23505 adoption path instead of a plain resume after the
     * winner commits. A fixed sleep could let the winner commit first on a slow
     * agent, and the test would pass without covering the adoption.
     *
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitLoserBlockedOnTheLabelIndex() throws InterruptedException {
        for (int attempt = 0; attempt < 200; attempt++) {
            boolean blocked = Boolean.TRUE.equals(dsl.fetchOne("""
                    SELECT EXISTS (
                        SELECT 1
                        FROM pg_catalog.pg_locks AS held
                                 JOIN pg_catalog.pg_stat_activity AS activity
                                      ON activity.pid = held.pid
                        WHERE held.locktype = 'transactionid'
                          AND NOT held.granted
                          AND activity.query LIKE '%populate_migration_boundaries%'
                          AND held.pid <> pg_catalog.pg_backend_pid())
                    """).get(0, Boolean.class));
            if (blocked) {
                return;
            }
            Thread.sleep(50);
        }
        fail("the losing resolve never reached its blocked create");
    }

    /**
     * Resolves an ordered-key run over the ordered-key fixture.
     *
     * @param label the run label
     * @param index the ordered-key index name
     * @return the resolved run
     */
    private ResolveMigrationRun resolveOrderedKey(String label, String index) {
        return Routines.resolveMigrationRun(dsl.configuration(), TEMPLATE,
                TEST_ORDERED_KEY.getSchema().getName(), TEST_ORDERED_KEY.getName(),
                label, 2, 1, "t", ChunkingStrategy.ordered_key, 0, index, false, 3, 1000, true);
    }

    private String storedOrderedKeyIndex(ResolveMigrationRun resolved) {
        return dsl.select(MIGRATION_RUN.ORDERED_KEY_INDEX)
                .from(MIGRATION_RUN)
                .where(MIGRATION_RUN.RUN_ID.eq(resolved.getORunId()))
                .fetchOne(MIGRATION_RUN.ORDERED_KEY_INDEX);
    }

    private ResolveMigrationRun resolve(String label, String sqlText, String alias, int chunkSize, int threads) {
        return resolve(label, sqlText, alias, chunkSize, threads, 0);
    }

    private ResolveMigrationRun resolve(String label, String sqlText, String alias, int chunkSize,
                                        int threads, int sleepMs) {
        return resolveWithChunkBy(label, sqlText, alias, chunkSize, threads, ChunkingStrategy.primary_key,
                sleepMs);
    }

    private ResolveMigrationRun resolveWithChunkBy(String label, String sqlText, String alias,
                                                   int chunkSize, int threads, ChunkingStrategy chunkBy,
                                                   int sleepMs) {
        return Routines.resolveMigrationRun(dsl.configuration(), sqlText, schema(), name(),
                label, chunkSize, threads, alias, chunkBy, sleepMs, null, false, 3, 1000, true);
    }

    private ResolveMigrationRun resolveWithRetries(String label, int maxRetries, int retryBackoff) {
        return Routines.resolveMigrationRun(dsl.configuration(), TEMPLATE, schema(), name(),
                label, 2, 1, "t", ChunkingStrategy.primary_key, 0, null, false,
                maxRetries, retryBackoff, true);
    }
}
