package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationErrorRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunLeafRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.jooq.*;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeFour.TEST_COMPOSITE_FOUR;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositePk.TEST_COMPOSITE_PK;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeThree.TEST_COMPOSITE_THREE;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKey.TEST_ORDERED_KEY;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOther.TEST_OTHER;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestPartitionedRange.TEST_PARTITIONED_RANGE;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.run_migration_worker}: a directly launched
 * worker processes every chunk strategy (including partition-wise), two
 * workers claim disjoint boundaries, snapshots advance across throttled chunks
 * while vacuum can reclaim dead rows, role/database statement_timeout and
 * lock_timeout behave per ADR 0007, all four stop signals end the loop, the
 * persisted retry budget and backoff work, a detached partition is rejected,
 * and the per-chunk throttle is measured from boundary completion timestamps.
 */
class RunMigrationWorkerTest extends PartitionTestBase {

    private static final String UPDATE_TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";
    private static final String PROBE_SEQUENCE = "public.worker_retry_probe_seq";
    private static final Pattern VACUUM_TUPLES = Pattern.compile(
            "tuples: (\\d+) removed, (\\d+) remain, (\\d+) are dead but not yet removable");

    /**
     * Builds a chunk template calling one of the retry probe functions.
     *
     * @param functionName the probe function
     * @param code         the SQLSTATE to raise
     * @return the template
     */
    private static String retryTemplate(String functionName, String code) {
        return "SELECT public." + functionName + "('" + code + "')"
                + " FROM <driving_table> WHERE <chunking_clause>";
    }

    /**
     * Builds the slow chunk template that takes an advisory transaction lock
     * before sleeping, so a test can prove a chunk is in flight.
     *
     * @param lockKey the advisory lock key
     * @return the template
     */
    private static String slowTemplate(int lockKey) {
        return "SELECT pg_advisory_xact_lock(" + lockKey + ", 4242), pg_sleep(0.5)"
                + " FROM <driving_table> WHERE <chunking_clause>";
    }

    /**
     * Picks a random positive advisory lock class id for a test.
     *
     * @return the key
     */
    private static int randomLockKey() {
        return ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
    }

    /**
     * Builds the worker CALL SQL with quoted literal arguments.
     *
     * @param runId          the run id
     * @param coordinatorPid the coordinator backend pid
     * @param attempt        the attempt start timestamp
     * @param workerNo       the worker number
     * @return the CALL statement
     */
    private static String workerCall(long runId, int coordinatorPid, OffsetDateTime attempt,
                                     int workerNo) {
        return "CALL dml_utils_lib.run_migration_worker("
                + "i_run_id => " + runId
                + ", i_coordinator_pid => " + coordinatorPid
                + ", i_attempt_started_at => '"
                + attempt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                + "'::timestamptz"
                + ", i_worker_no => " + workerNo + ")";
    }

    /**
     * Builds the application name the worker sets for its pg_background session.
     *
     * @param runId    the run id
     * @param workerNo the worker number
     * @return the application name
     */
    private static String workerApplicationName(long runId, int workerNo) {
        return "dml_utils run " + runId + " worker " + workerNo;
    }

    /**
     * Asserts a worker finished normally without an error.
     *
     * @param result the worker outcome
     */
    private static void assertWorkerSucceeded(WorkerResult result) {
        assertTrue(result.completed(), "the worker completed normally: " + result);
        assertFalse(result.hasError(), "the worker must not report an error: " + result);
        assertNull(result.sqlstate(), "a successful worker has no SQLSTATE");
    }

    /**
     * Launches a worker through the given launcher session and returns its
     * pg_background handle without waiting.
     *
     * @param launcherContext the launcher session
     * @param runId           the run id
     * @param coordinatorPid  the coordinator backend pid
     * @param attempt         the attempt start timestamp
     * @param workerNo        the worker number
     * @return the background worker handle
     */
    private WorkerHandle launchWorkerHandle(DSLContext launcherContext, long runId,
                                            int coordinatorPid, OffsetDateTime attempt,
                                            int workerNo) {
        Record handle = launcherContext.fetchOne(
                "SELECT (h).pid AS pid, (h).cookie AS cookie"
                        + " FROM public.pg_background_launch(?::text) AS h",
                workerCall(runId, coordinatorPid, attempt, workerNo));
        return new WorkerHandle(handle.get("pid", Integer.class),
                handle.get("cookie", Long.class));
    }

    /**
     * Waits for a launched worker and reads its outcome, then detaches the
     * handle.
     *
     * @param launcherContext the launcher session that owns the handle
     * @param handle          the background worker handle
     * @return the worker outcome
     */
    private WorkerResult awaitWorkerHandle(DSLContext launcherContext, WorkerHandle handle) {
        launcherContext.execute("SELECT public.pg_background_wait(?::int4, ?::int8)",
                handle.pid(), handle.cookie());
        Record outcome = launcherContext.fetchOne(
                "SELECT completed, has_error, sqlstate, error_message"
                        + " FROM public.pg_background_outcome(?::int4, ?::int8)",
                handle.pid(), handle.cookie());
        launcherContext.execute("SELECT public.pg_background_detach(?::int4, ?::int8)",
                handle.pid(), handle.cookie());
        return new WorkerResult(
                Boolean.TRUE.equals(outcome.get("completed", Boolean.class)),
                Boolean.TRUE.equals(outcome.get("has_error", Boolean.class)),
                outcome.get("sqlstate", String.class),
                outcome.get("error_message", String.class),
                0L);
    }

    /**
     * Empties the fixture tables and migration metadata, then creates the retry
     * probe sequence and functions used by the transient-retry tests.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        for (Table<?> table : List.of(TEST_BIGINT, TEST_OTHER, TEST_COMPOSITE_PK,
                TEST_COMPOSITE_THREE, TEST_COMPOSITE_FOUR, TEST_ORDERED_KEY,
                TEST_PARTITIONED_RANGE)) {
            dsl.truncate(table).execute();
        }
        dsl.execute("DROP FUNCTION IF EXISTS public.worker_retry_after_two(text)");
        dsl.execute("DROP FUNCTION IF EXISTS public.worker_retry_always(text)");
        dsl.execute("DROP SEQUENCE IF EXISTS " + PROBE_SEQUENCE);
        dsl.execute("CREATE SEQUENCE " + PROBE_SEQUENCE);
        dsl.execute("GRANT USAGE, SELECT ON SEQUENCE " + PROBE_SEQUENCE
                + " TO dml_utils_owner, dml_utils_caller");
        dsl.execute("CREATE FUNCTION public.worker_retry_after_two(p_code text) RETURNS void"
                + " LANGUAGE plpgsql AS $$ BEGIN"
                + "   IF nextval('" + PROBE_SEQUENCE + "') <= 2 THEN"
                + "     RAISE EXCEPTION 'transient' USING ERRCODE = p_code;"
                + "   END IF;"
                + " END $$");
        dsl.execute("CREATE FUNCTION public.worker_retry_always(p_code text) RETURNS void"
                + " LANGUAGE plpgsql AS $$ BEGIN"
                + "   PERFORM nextval('" + PROBE_SEQUENCE + "');"
                + "   RAISE EXCEPTION 'permanent' USING ERRCODE = p_code;"
                + " END $$");
        dsl.execute("GRANT EXECUTE ON FUNCTION public.worker_retry_after_two(text)"
                + " TO dml_utils_owner, dml_utils_caller, dml_utils_test");
        dsl.execute("GRANT EXECUTE ON FUNCTION public.worker_retry_always(text)"
                + " TO dml_utils_owner, dml_utils_caller, dml_utils_test");
    }

    /**
     * Drops the retry probe sequence and functions created for the tests.
     */
    @AfterEach
    void dropProbes() {
        dsl.execute("DROP FUNCTION IF EXISTS public.worker_retry_after_two(text)");
        dsl.execute("DROP FUNCTION IF EXISTS public.worker_retry_always(text)");
        dsl.execute("DROP SEQUENCE IF EXISTS " + PROBE_SEQUENCE);
    }

    /**
     * A single worker updates every row and completes every boundary/counter for
     * primary-key runs with one to four columns, matching the coordinator on a
     * fresh copy of the same data.
     */
    @Test
    void singleWorkerMatchesCoordinatorForPrimaryKeyShapes() throws Exception {
        assertWorkerMatchesCoordinator(TEST_BIGINT, ChunkingStrategy.primary_key, null, 2,
                false, () -> seedBigint(1, 2, 3, 4, 5));
        assertWorkerMatchesCoordinator(TEST_COMPOSITE_PK, ChunkingStrategy.primary_key, null, 2,
                false, () -> {
                    for (int i = 0; i < 5; i++) {
                        dsl.insertInto(TEST_COMPOSITE_PK,
                                        TEST_COMPOSITE_PK.A, TEST_COMPOSITE_PK.B)
                                .values((long) (i / 2 + 1), (long) (i % 2 + 1))
                                .execute();
                    }
                });
        assertWorkerMatchesCoordinator(TEST_COMPOSITE_THREE, ChunkingStrategy.primary_key, null,
                2, false, () -> {
                    for (int i = 1; i <= 5; i++) {
                        dsl.insertInto(TEST_COMPOSITE_THREE,
                                        TEST_COMPOSITE_THREE.B, TEST_COMPOSITE_THREE.A,
                                        TEST_COMPOSITE_THREE.C)
                                .values(i, "label-" + (i % 2), uuid(i))
                                .execute();
                    }
                });
        assertWorkerMatchesCoordinator(TEST_COMPOSITE_FOUR, ChunkingStrategy.primary_key, null,
                2, false, () -> {
                    for (int i = 1; i <= 5; i++) {
                        dsl.insertInto(TEST_COMPOSITE_FOUR,
                                        TEST_COMPOSITE_FOUR.A, TEST_COMPOSITE_FOUR.B,
                                        TEST_COMPOSITE_FOUR.C, TEST_COMPOSITE_FOUR.D)
                                .values("label-" + (i % 2), i, uuid(i), timestamp(i / 2))
                                .execute();
                    }
                });
    }

    /**
     * A single ordered-key worker matches the coordinator on the same rows.
     */
    @Test
    void singleWorkerMatchesCoordinatorForOrderedKey() throws Exception {
        assertWorkerMatchesCoordinator(TEST_ORDERED_KEY, ChunkingStrategy.ordered_key,
                "test_ordered_key_created_at_id_idx", 2, false, () -> seedOrderedKey(5));
    }

    /**
     * A single blocks worker matches the coordinator on the same heap; the
     * read-only source is copied into the target table because an update could
     * move ctids between block chunks.
     */
    @Test
    void singleWorkerMatchesCoordinatorForBlocks() throws Exception {
        String blockTemplate = "INSERT INTO " + schema(TEST_OTHER) + "." + name(TEST_OTHER)
                + " (id, payload) SELECT t.id, t.payload FROM <driving_table>"
                + " WHERE <chunking_clause>";
        Runnable seedSource = () -> dsl.execute("INSERT INTO " + schema(TEST_BIGINT) + "."
                + name(TEST_BIGINT) + " (id, payload) SELECT g, repeat('x', 100)"
                + " FROM generate_series(1, 500) AS g");
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.truncate(TEST_OTHER).execute();
        seedSource.run();
        String coordLabel = uniqueLabel("worker-coord-blocks");
        io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(
                dsl.configuration(), blockTemplate, schema(TEST_BIGINT), name(TEST_BIGINT),
                coordLabel, 1, 1, "t", ChunkingStrategy.blocks, 1, 0, null, false, 3, 0);
        List<String> expectedRows = sortedRows(TEST_OTHER);
        assertEquals(500, expectedRows.size());

        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.truncate(TEST_OTHER).execute();
        seedSource.run();
        long runId = createRun(TEST_BIGINT, blockTemplate, 1, ChunkingStrategy.blocks,
                null, 0, 3, 0);
        WorkerResult result = runWorkerOnce(runId, dbNow());
        assertWorkerSucceeded(result);

        assertEquals(expectedRows, sortedRows(TEST_OTHER),
                "worker block chunks copy every source row exactly once");
        MigrationRunRecord run = migrationRun(runId);
        long workerChunks = run.getTotalChunks();
        assertEquals(workerChunks, completedChunkStarts(runId),
                "the worker completed every chunk boundary");
        assertEquals(500L, completedChunkStartRows(runId),
                "the worker recorded the source row count on the boundaries");
        assertEquals(0L, run.getTotalChunksCompleted(),
                "a direct worker call leaves finalization to the coordinator");
        assertEquals(workerChunks, completedBoundaries(runId));
        for (long boundaryNo = 0; boundaryNo < workerChunks; boundaryNo++) {
            assertTrue(boundaryCompleted(runId, boundaryNo),
                    "boundary " + boundaryNo + " is completed");
        }
    }

    /**
     * A single partition-wise worker matches the coordinator across all range
     * leaves.
     */
    @Test
    void singleWorkerMatchesCoordinatorForPartitionWise() throws Exception {
        assertWorkerMatchesCoordinator(TEST_PARTITIONED_RANGE, ChunkingStrategy.primary_key, null,
                2, true, () -> insertRangeRows(
                        0L, 1L, 2L, 100L, 101L, 200L, 201L, 202L));
    }

    /**
     * Two workers on one run claim disjoint boundaries without completing any
     * boundary twice, and the run counters match the processed rows.
     *
     * @throws Exception if a worker or connection fails
     */
    @Test
    void twoWorkersProcessDisjointBoundaries() throws Exception {
        seedBigint(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20);
        String slowTemplate = "SELECT pg_sleep(0.02) FROM <driving_table>"
                + " WHERE <chunking_clause>";
        long runId = createRun(TEST_BIGINT, slowTemplate, 1, ChunkingStrategy.primary_key,
                null, 0, 0, 0);
        OffsetDateTime attempt = dbNow();

        try (Connection coordinator = openTestConnection()) {
            int pid = acquireProcessingLock(coordinator, runId);
            try {
                CompletableFuture<WorkerResult> first =
                        launchWorkerAsync(runId, pid, attempt, 1);
                CompletableFuture<WorkerResult> second =
                        launchWorkerAsync(runId, pid, attempt, 2);
                assertWorkerSucceeded(first.get(30, TimeUnit.SECONDS));
                assertWorkerSucceeded(second.get(30, TimeUnit.SECONDS));
            } finally {
                releaseProcessingLock(coordinator, runId);
            }
        }

        MigrationRunRecord run = migrationRun(runId);
        assertEquals(20L, run.getTotalChunks());
        assertEquals(20L, completedChunkStarts(runId),
                "both workers completed all 20 chunk boundaries");
        assertEquals(20L, completedChunkStartRows(runId),
                "the completed boundaries record all 20 rows");
        assertEquals(20, completedBoundaries(runId));
        assertEquals(20L, dsl.select(DSL.sum(MIGRATION_BOUNDARY.ROWS_AFFECTED))
                .from(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .fetchOne(0, BigDecimal.class)
                .longValue());
        assertEquals(20, dsl.fetchCount(MIGRATION_BOUNDARY,
                        MIGRATION_BOUNDARY.RUN_ID.eq(runId)
                                .and(MIGRATION_BOUNDARY.ROWS_AFFECTED.eq(1L))),
                "every claimed boundary completed exactly once with one row");
    }

    /**
     * A throttled worker advances its snapshot horizon across 100 ms sleep-slice
     * commits and does not pin dead rows committed before a mid-run VACUUM.
     *
     * @throws Exception if the worker, VACUUM or connection fails
     */
    @Test
    void horizonAdvancesAcrossSleepSlicesAndVacuumReclaims() throws Exception {
        int rows = 200;
        int chunkSize = 10;
        long sleepMs = 200;
        dsl.execute("INSERT INTO " + schema(TEST_BIGINT) + "." + name(TEST_BIGINT)
                + " (id) SELECT g FROM generate_series(1, ?) AS g", rows);
        executeAsOwner("ALTER TABLE " + schema(TEST_BIGINT) + "." + name(TEST_BIGINT)
                + " SET (autovacuum_enabled = false)");
        List<String> xmins = new ArrayList<>();
        String maxSpanXmin = null;
        long maxSpanNanos = 0;
        VacuumReading vacuum = null;
        long chunksAfter = 0;
        long oldestSnapshotChunks = 0;
        try {
            long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                    schema(TEST_BIGINT), name(TEST_BIGINT), uniqueLabel("worker-horizon"),
                    UPDATE_TEMPLATE, chunkSize, 1, ChunkingStrategy.primary_key, "t",
                    (int) sleepMs, null, false, 3, 0);
            OffsetDateTime attempt = dbNow();
            try (Connection coordinator = openTestConnection();
                 Connection launcher = openTestConnection()) {
                int coordinatorPid = acquireProcessingLock(coordinator, runId);
                try {
                    launcher.setAutoCommit(true);
                    DSLContext launcherContext = DSL.using(launcher, SQLDialect.POSTGRES);
                    launcherContext.execute("SET statement_timeout = '0'");
                    WorkerHandle handle = launchWorkerHandle(launcherContext, runId,
                            coordinatorPid, attempt, 1);
                    int workerPid = handle.pid();
                    boolean vacuumed = false;
                    boolean appeared = false;
                    boolean finished = false;
                    long currentStart = 0;
                    long completedWhenXminStarted = 0;
                    String currentXmin = null;
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (!finished) {
                        if (System.nanoTime() > deadline) {
                            fail("the worker did not finish within 30s");
                        }
                        long completed = completedChunks(runId);
                        Record sample = dsl.fetchOne(
                                "SELECT backend_xmin::text AS xmin"
                                        + " FROM pg_catalog.pg_stat_activity WHERE pid = ?",
                                workerPid);
                        if (sample == null) {
                            if (appeared) {
                                finished = true;
                                break;
                            }
                        } else {
                            appeared = true;
                            String xmin = sample.get("xmin", String.class);
                            long now = System.nanoTime();
                            if (xmin != null) {
                                xmins.add(xmin);
                                if (!xmin.equals(currentXmin)) {
                                    currentXmin = xmin;
                                    currentStart = now;
                                    completedWhenXminStarted = completed;
                                }
                                long span = now - currentStart;
                                if (span > maxSpanNanos) {
                                    maxSpanNanos = span;
                                    maxSpanXmin = xmin;
                                }
                            } else {
                                currentXmin = null;
                                currentStart = 0;
                            }
                        }
                        if (!vacuumed && completed >= 3) {
                            vacuumed = true;
                            oldestSnapshotChunks = currentXmin == null
                                    ? completed : completedWhenXminStarted;
                            vacuum = vacuum();
                            chunksAfter = completedChunks(runId);
                        }
                        Thread.sleep(50);
                    }
                    assertWorkerSucceeded(awaitWorkerHandle(launcherContext, handle));
                } finally {
                    releaseProcessingLock(coordinator, runId);
                }
            }
            assertNotNull(vacuum, "the worker ran long enough for a mid-run VACUUM");
            assertTrue(xmins.stream().distinct().count() > 1,
                    "backend_xmin must advance across chunk/slice commits; samples=" + xmins);
            assertTrue(maxSpanNanos <= TimeUnit.MILLISECONDS.toNanos(1500),
                    "one snapshot horizon must not span the run (xmin " + maxSpanXmin
                            + " held " + TimeUnit.NANOSECONDS.toMillis(maxSpanNanos) + " ms)");
            assertTrue(vacuum.removed() > 0, "VACUUM reclaims committed earlier chunks: " + vacuum);
            long pinnedWindowChunks = Math.max(1L, chunksAfter - oldestSnapshotChunks + 1);
            assertTrue(vacuum.notYetRemovable() <= pinnedWindowChunks * chunkSize,
                    "only chunks committed since the oldest sampled snapshot may remain pinned: "
                            + vacuum + " (snapshot started at completed=" + oldestSnapshotChunks
                            + ", chunksAfter=" + chunksAfter + ")");
            MigrationRunRecord run = migrationRun(runId);
            assertEquals(20L, completedChunkStarts(runId));
            assertEquals(rows, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("done")));
        } finally {
            executeAsOwner("ALTER TABLE " + schema(TEST_BIGINT) + "." + name(TEST_BIGINT)
                    + " RESET (autovacuum_enabled)");
        }
    }

    /**
     * On PostgreSQL 17+, transaction_timeout re-arms for each per-chunk
     * transaction the worker starts after a COMMIT: a run whose total time
     * exceeds the timeout, but whose per-chunk transactions stay below it,
     * completes all boundaries.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void transactionTimeoutRearmsPerWorkerTransaction() throws Exception {
        String currentDatabase = currentDatabase();
        try (Connection admin = openAdminConnection(currentDatabase);
             Statement statement = admin.createStatement()) {
            statement.execute("ALTER ROLE " + TEST_USER + " SET transaction_timeout = '1s'");
            try {
                seedBigint(1, 2, 3, 4, 5);
                String slowTemplate = "SELECT pg_sleep(0.3) FROM <driving_table>"
                        + " WHERE <chunking_clause>";
                long runId = createRun(TEST_BIGINT, slowTemplate, 1,
                        ChunkingStrategy.primary_key, null, 0, 0, 0);
                OffsetDateTime attempt = dbNow();
                try (Connection coordinator = openTestConnection();
                     Connection launcher = openTestConnection()) {
                    int coordinatorPid = acquireProcessingLock(coordinator, runId);
                    try {
                        launcher.setAutoCommit(true);
                        DSLContext launcherContext = DSL.using(launcher, SQLDialect.POSTGRES);
                        assertEquals("1s", launcherContext.fetchOne("SHOW transaction_timeout")
                                        .get(0, String.class),
                                "the fresh launcher inherits the 1s transaction_timeout");
                        WorkerHandle handle = launchWorkerHandle(launcherContext, runId,
                                coordinatorPid, attempt, 1);
                        launcherContext.execute("SET transaction_timeout = '0'");
                        assertWorkerSucceeded(awaitWorkerHandle(launcherContext, handle));
                    } finally {
                        releaseProcessingLock(coordinator, runId);
                    }
                }
                assertEquals(5, completedBoundaries(runId),
                        "the worker ran beyond 1s total while each chunk transaction stayed below 1s");
            } finally {
                statement.execute("ALTER ROLE " + TEST_USER
                        + " RESET transaction_timeout");
            }
        }
    }

    /**
     * With the role-level statement_timeout at one second, zeroing it in the
     * launching session lets a multi-chunk worker run for more than one second
     * and complete.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void launcherClearsRoleStatementTimeoutForLongWorkerRun() throws Exception {
        String currentDatabase = currentDatabase();
        try (Connection admin = openAdminConnection(currentDatabase);
             Statement statement = admin.createStatement()) {
            statement.execute("ALTER ROLE " + TEST_USER + " SET statement_timeout = '1s'");
            try {
                seedBigint(1, 2, 3, 4);
                String slowTemplate = "SELECT pg_sleep(0.3) FROM <driving_table>"
                        + " WHERE <chunking_clause>";
                long runId = createRun(TEST_BIGINT, slowTemplate, 1,
                        ChunkingStrategy.primary_key, null, 0, 0, 0);
                WorkerResult result = runWorkerOnce(runId, dbNow());
                assertWorkerSucceeded(result);
                assertEquals(4, completedBoundaries(runId));
                assertEquals(4L, completedChunkStarts(runId));
            } finally {
                statement.execute("ALTER ROLE " + TEST_USER + " RESET statement_timeout");
            }
        }
    }

    /**
     * A pg_background worker inherits a role-level statement_timeout at launch;
     * without the launcher clearing it, the worker's single CALL statement is
     * cancelled with {@code 57014} at the timeout.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void workerInheritsRoleStatementTimeoutAtLaunch() throws Exception {
        String currentDatabase = currentDatabase();
        try (Connection admin = openAdminConnection(currentDatabase);
             Statement statement = admin.createStatement()) {
            statement.execute("ALTER ROLE " + TEST_USER + " SET statement_timeout = '1s'");
            try {
                assertInheritedTimeoutKillsWorker();
            } finally {
                statement.execute("ALTER ROLE " + TEST_USER + " RESET statement_timeout");
            }
        }
    }

    /**
     * A pg_background worker inherits a database-level statement_timeout at
     * launch; without the launcher clearing it, the worker's single CALL
     * statement is cancelled with {@code 57014} at the timeout.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void workerInheritsDatabaseStatementTimeoutAtLaunch() throws Exception {
        String database = currentDatabase();
        String quotedDatabase = dsl.fetchOne(
                        "SELECT pg_catalog.format('%I', pg_catalog.current_database())")
                .get(0, String.class);
        try (Connection admin = openAdminConnection(database);
             Statement statement = admin.createStatement()) {
            statement.execute("ALTER DATABASE " + quotedDatabase
                    + " SET statement_timeout = '1s'");
            try {
                assertInheritedTimeoutKillsWorker();
            } finally {
                statement.execute("ALTER DATABASE " + quotedDatabase
                        + " RESET statement_timeout");
            }
        }
    }

    /**
     * A role-level lock_timeout is inherited per lock wait inside the worker:
     * a chunk blocked by another transaction fails with {@code 55P03} instead
     * of waiting indefinitely.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void workerHonoursInheritedLockTimeout() throws Exception {
        String currentDatabase = currentDatabase();
        try (Connection admin = openAdminConnection(currentDatabase);
             Statement statement = admin.createStatement()) {
            statement.execute("ALTER ROLE " + TEST_USER + " SET lock_timeout = '100ms'");
            try {
                seedBigint(1, 2);
                long runId = createRun(TEST_BIGINT, UPDATE_TEMPLATE, 1,
                        ChunkingStrategy.primary_key, null, 0, 0, 0);
                try (Connection blocker = openTestConnection()) {
                    blocker.setAutoCommit(false);
                    DSLContext blockerDsl = DSL.using(blocker, SQLDialect.POSTGRES);
                    blockerDsl.select(TEST_BIGINT.ID)
                            .from(TEST_BIGINT)
                            .where(TEST_BIGINT.ID.eq(1L))
                            .forUpdate()
                            .fetchOne();
                    WorkerResult result = runWorkerOnce(runId, dbNow());
                    blocker.rollback();
                    assertTrue(result.hasError(), "the locked chunk must fail with 55P03");
                    assertEquals("55P03", result.sqlstate());
                }
                MigrationBoundaryRecord boundary = boundary(runId, 0L);
                assertNull(boundary.getCompletedAt(), "the failed boundary stays pending");
                assertEquals(1, dsl.fetchCount(MIGRATION_ERROR,
                        MIGRATION_ERROR.RUN_ID.eq(runId)
                                .and(MIGRATION_ERROR.SQLSTATE.eq("55P03"))));
            } finally {
                statement.execute("ALTER ROLE " + TEST_USER + " RESET lock_timeout");
            }
        }
    }

    /**
     * Pausing the run while the first chunk is in flight lets that chunk commit
     * and then exits the worker normally without starting another chunk.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void pauseStopsWorkerAfterTheCurrentChunk() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        int lockKey = randomLockKey();
        long runId = createRun(TEST_BIGINT, slowTemplate(lockKey), 1,
                ChunkingStrategy.primary_key, null, 0, 0, 0);
        String label = migrationRun(runId).getLabel();
        OffsetDateTime attempt = dbNow();

        try (Connection coordinator = openTestConnection()) {
            int pid = acquireProcessingLock(coordinator, runId);
            try {
                CompletableFuture<WorkerResult> future =
                        launchWorkerAsync(runId, pid, attempt, 1);
                awaitChunkInFlight(runId, lockKey, 1);
                assertEquals(runId,
                        io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                                .pauseMigrationRun(dsl.configuration(), label));
                assertWorkerSucceeded(future.get(30, TimeUnit.SECONDS));
            } finally {
                releaseProcessingLock(coordinator, runId);
            }
        }

        assertEquals(1, completedBoundaries(runId),
                "the in-flight chunk commits and no new chunk is started after pause");
        assertNotNull(migrationRun(runId).getPausedAt());
        assertNull(migrationRun(runId).getCompletedAt());
    }

    /**
     * Cancelling the run while the first chunk is in flight lets that chunk
     * commit and then exits the worker normally without starting another chunk.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void cancelStopsWorkerAfterTheCurrentChunk() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        int lockKey = randomLockKey();
        long runId = createRun(TEST_BIGINT, slowTemplate(lockKey), 1,
                ChunkingStrategy.primary_key, null, 0, 0, 0);
        String label = migrationRun(runId).getLabel();
        OffsetDateTime attempt = dbNow();

        try (Connection coordinator = openTestConnection()) {
            int pid = acquireProcessingLock(coordinator, runId);
            try {
                CompletableFuture<WorkerResult> future =
                        launchWorkerAsync(runId, pid, attempt, 1);
                awaitChunkInFlight(runId, lockKey, 1);
                assertEquals(runId,
                        io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                                .cancelMigrationRun(dsl.configuration(), label));
                assertWorkerSucceeded(future.get(30, TimeUnit.SECONDS));
            } finally {
                releaseProcessingLock(coordinator, runId);
            }
        }

        assertEquals(1, completedBoundaries(runId),
                "the in-flight chunk commits and no new chunk is started after cancellation");
        assertNotNull(migrationRun(runId).getCancelledAt());
        assertTrue(dsl.fetchCount(MIGRATION_BOUNDARY,
                        MIGRATION_BOUNDARY.RUN_ID.eq(runId)
                                .and(MIGRATION_BOUNDARY.CANCELLED_AT.isNotNull())) > 0,
                "the remaining pending boundaries are marked cancelled");
    }

    /**
     * A failure recorded for the current attempt from another session makes the
     * worker exit normally after its current chunk, before claiming another.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void attemptErrorLatchStopsWorkerAfterTheCurrentChunk() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        int lockKey = randomLockKey();
        long runId = createRun(TEST_BIGINT, slowTemplate(lockKey), 1,
                ChunkingStrategy.primary_key, null, 0, 0, 0);
        OffsetDateTime attempt = dbNow();

        try (Connection coordinator = openTestConnection()) {
            int pid = acquireProcessingLock(coordinator, runId);
            try {
                CompletableFuture<WorkerResult> future =
                        launchWorkerAsync(runId, pid, attempt, 1);
                awaitChunkInFlight(runId, lockKey, 1);
                Routines.recordMigrationError(dsl.configuration(), runId, 0L,
                        "55000", "latched failure");
                assertWorkerSucceeded(future.get(30, TimeUnit.SECONDS));
            } finally {
                releaseProcessingLock(coordinator, runId);
            }
        }

        assertEquals(1, completedBoundaries(runId),
                "the worker stops at the next state check after the latch commits");
        assertEquals(1, dsl.fetchCount(MIGRATION_ERROR,
                MIGRATION_ERROR.RUN_ID.eq(runId)));
    }

    /**
     * Losing the processing lock (coordinator gone) makes the worker exit
     * normally after its current chunk, before claiming another.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void coordinatorLossStopsWorkerAfterTheCurrentChunk() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        int lockKey = randomLockKey();
        long runId = createRun(TEST_BIGINT, slowTemplate(lockKey), 1,
                ChunkingStrategy.primary_key, null, 0, 0, 0);
        OffsetDateTime attempt = dbNow();

        try (Connection coordinator = openTestConnection()) {
            int pid = acquireProcessingLock(coordinator, runId);
            CompletableFuture<WorkerResult> future =
                    launchWorkerAsync(runId, pid, attempt, 1);
            awaitChunkInFlight(runId, lockKey, 1);
            releaseProcessingLock(coordinator, runId);
            assertWorkerSucceeded(future.get(30, TimeUnit.SECONDS));
        }

        assertEquals(1, completedBoundaries(runId),
                "the in-flight chunk commits and no new chunk is started after lock loss");
        assertNull(migrationRun(runId).getPausedAt());
        assertNull(migrationRun(runId).getCancelledAt());
    }

    /**
     * A transient failure that clears on the third attempt is retried with the
     * configured backoff and completes, leaving the persisted retry count and
     * no error row.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void retriesTransientFailuresWithBackoffThenSucceeds() throws Exception {
        seedBigint(1);
        long runId = createRun(TEST_BIGINT, retryTemplate("worker_retry_after_two", "40P01"),
                1, ChunkingStrategy.primary_key, null, 0, 3, 300);
        OffsetDateTime attempt = dbNow();

        WorkerResult result = runWorkerOnce(runId, attempt);

        assertWorkerSucceeded(result);
        assertTrue(result.elapsedMs() >= 550,
                "two retry backoffs should add at least ~600ms; elapsed=" + result.elapsedMs());
        MigrationBoundaryRecord boundary = boundary(runId, 0L);
        assertNotNull(boundary.getCompletedAt());
        assertEquals(2, boundary.getRetryCount());
        assertNotNull(boundary.getRetryAttemptStartedAt());
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)));
        assertEquals(3L, lastProbeValue());
    }

    /**
     * A boundary that always fails transiently is attempted max_retries + 1
     * times, then records one error, stays pending, and the worker raises the
     * original SQLSTATE.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void retryExhaustionRecordsErrorAndLeavesBoundaryPending() throws Exception {
        seedBigint(1, 2);
        long runId = createRun(TEST_BIGINT, retryTemplate("worker_retry_always", "40001"),
                1, ChunkingStrategy.primary_key, null, 0, 2, 0);

        WorkerResult result = runWorkerOnce(runId, dbNow());

        assertTrue(result.hasError(), "the worker must report exhaustion");
        assertEquals("40001", result.sqlstate());
        assertEquals(3L, lastProbeValue(), "one initial attempt plus two retries");
        MigrationBoundaryRecord failed = boundary(runId, 0L);
        assertNull(failed.getCompletedAt(), "the failed boundary remains pending");
        assertNull(failed.getCancelledAt());
        assertEquals(3, failed.getRetryCount());
        assertEquals(0, boundary(runId, 1L).getRetryCount(),
                "boundary 1 is untouched");
        assertNull(boundary(runId, 1L).getRetryAttemptStartedAt());
        assertEquals(1, dsl.fetchCount(MIGRATION_ERROR,
                MIGRATION_ERROR.RUN_ID.eq(runId)));
        MigrationErrorRecord error = dsl.fetchOne(MIGRATION_ERROR,
                MIGRATION_ERROR.RUN_ID.eq(runId));
        assertEquals(0L, error.getBoundaryNo());
        assertEquals("40001", error.getSqlstate());
        assertEquals(0, completedBoundaries(runId));
    }

    /**
     * A non-retryable failure (22012) is recorded immediately without retrying,
     * leaves the boundary pending, and the worker exits with that SQLSTATE.
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void nonRetryableFailureIsRecordedWithoutRetrying() throws Exception {
        seedBigint(1, 2);
        long runId = createRun(TEST_BIGINT, retryTemplate("worker_retry_always", "22012"),
                1, ChunkingStrategy.primary_key, null, 0, 3, 0);

        WorkerResult result = runWorkerOnce(runId, dbNow());

        assertTrue(result.hasError());
        assertEquals("22012", result.sqlstate());
        assertEquals(1L, lastProbeValue(), "the chunk is attempted only once");
        MigrationBoundaryRecord failed = boundary(runId, 0L);
        assertNull(failed.getCompletedAt(), "the failed boundary remains pending");
        assertEquals(0, failed.getRetryCount());
        assertNull(failed.getRetryAttemptStartedAt());
        assertEquals(1, dsl.fetchCount(MIGRATION_ERROR,
                MIGRATION_ERROR.RUN_ID.eq(runId)));
        MigrationErrorRecord error = dsl.fetchOne(MIGRATION_ERROR,
                MIGRATION_ERROR.RUN_ID.eq(runId));
        assertEquals("22012", error.getSqlstate());
        assertEquals(0L, error.getBoundaryNo());
        assertEquals(0, completedBoundaries(runId));
    }

    /**
     * Detaching a leaf after boundary calculation but before the worker reaches
     * it makes the worker raise 55000 and record the error; earlier leaves stay
     * committed and the changed leaf's boundary remains pending.
     *
     * @throws Exception if the worker, DDL or connection fails
     */
    @Test
    void detachedLeafMakesWorkerRaise55000() throws Exception {
        insertRangeRows(0L, 1L, 2L, 100L, 101L, 200L, 201L, 202L);
        long runId = createPartitionRun(PARTITIONED_RANGE, UPDATE_TEMPLATE,
                ChunkingStrategy.primary_key, 2, null, 0, 3, 0);
        List<MigrationRunLeafRecord> manifest = leaves(runId);
        long firstLeafChunks = manifest.getFirst().getBoundaryCount();
        executeAsOwner("ALTER TABLE " + PARTITION_SCHEMA + "." + PARTITIONED_RANGE
                + " DETACH PARTITION " + PARTITION_SCHEMA + "." + PARTITIONED_RANGE_MID);
        WorkerResult result;
        try {
            result = runWorkerOnce(runId, dbNow());
            assertTrue(result.hasError());
            assertEquals("55000", result.sqlstate());
        } finally {
            restoreMidPartition();
        }

        assertEquals(firstLeafChunks, completedBoundaries(runId),
                "the earlier leaf's chunks commit before the changed leaf is reached");
        MigrationBoundaryRecord changed = boundary(runId, firstLeafChunks);
        assertNull(changed.getCompletedAt());
        assertNull(changed.getCancelledAt());
        MigrationErrorRecord error = dsl.fetchOne(MIGRATION_ERROR,
                MIGRATION_ERROR.RUN_ID.eq(runId));
        assertNotNull(error, "the leaf-change failure is recorded");
        assertEquals("55000", error.getSqlstate());
        assertEquals(firstLeafChunks, error.getBoundaryNo().longValue());
    }

    /**
     * A partition-wise blocks worker re-verifies the leaf on every chunk:
     * detaching the current leaf between two chunks of that leaf makes the next
     * chunk raise 55000 instead of completing against the detached table.
     *
     * @throws Exception if the worker, DDL or connection fails
     */
    @Test
    void partitionWiseBlocksReverifiesLeafOnEveryChunk() throws Exception {
        dsl.execute("INSERT INTO " + schema(TEST_PARTITIONED_RANGE) + "."
                + name(TEST_PARTITIONED_RANGE)
                + " (id, payload) SELECT g, repeat('x', 900)"
                + " FROM generate_series(0, 99) AS g");
        String blockTemplate = "SELECT 1 FROM <driving_table> WHERE <chunking_clause>";
        long runId = createPartitionRun(PARTITIONED_RANGE, blockTemplate,
                ChunkingStrategy.blocks, 1, null, 1000, 0, 0);
        assertTrue(migrationRun(runId).getTotalChunks() > 1,
                "the low leaf needs multiple block chunks");
        OffsetDateTime attempt = dbNow();
        boolean detached = false;
        try (Connection coordinator = openTestConnection()) {
            int pid = acquireProcessingLock(coordinator, runId);
            try {
                CompletableFuture<WorkerResult> future =
                        launchWorkerAsync(runId, pid, attempt, 1);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (completedChunks(runId) < 1) {
                    if (System.nanoTime() > deadline) {
                        fail("the worker did not complete its first block chunk");
                    }
                    Thread.sleep(10);
                }
                executeAsOwner("ALTER TABLE " + PARTITION_SCHEMA + "."
                        + PARTITIONED_RANGE + " DETACH PARTITION " + PARTITION_SCHEMA
                        + ".test_partitioned_range_low");
                detached = true;
                WorkerResult result = future.get(30, TimeUnit.SECONDS);
                assertTrue(result.hasError(),
                        "the next chunk in the detached leaf must fail closed");
                assertEquals("55000", result.sqlstate());
            } finally {
                if (detached) {
                    executeAsOwner("ALTER TABLE " + PARTITION_SCHEMA + "."
                            + PARTITIONED_RANGE + " ATTACH PARTITION " + PARTITION_SCHEMA
                            + ".test_partitioned_range_low FOR VALUES FROM (0) TO (100)");
                }
                releaseProcessingLock(coordinator, runId);
            }
        }
        assertEquals(1, completedBoundaries(runId),
                "the first chunk commits before the leaf changes; the next fails");
        MigrationErrorRecord error = dsl.fetchOne(MIGRATION_ERROR,
                MIGRATION_ERROR.RUN_ID.eq(runId));
        assertNotNull(error, "the leaf-change failure is recorded");
        assertEquals("55000", error.getSqlstate());
        assertEquals(1L, error.getBoundaryNo().longValue());
    }

    /**
     * A failure from pg_background_report_progress (for example
     * insufficient_privilege after EXECUTE is revoked) is best-effort and must
     * not turn into a chunk migration_error or prevent the chunk from running.
     *
     * @throws Exception if the worker, privileges or connection fails
     */
    @Test
    void progressReportingFailureDoesNotFailChunk() throws Exception {
        String currentDatabase = currentDatabase();
        try (Connection admin = openAdminConnection(currentDatabase);
             Statement statement = admin.createStatement()) {
            statement.execute("REVOKE EXECUTE ON FUNCTION"
                    + " public.pg_background_report_progress(integer, text)"
                    + " FROM pgbackground_role");
            try {
                assertFalse(Boolean.TRUE.equals(dsl.fetchOne(
                                "SELECT pg_catalog.has_function_privilege(current_user,"
                                        + " 'public.pg_background_report_progress(integer, text)',"
                                        + " 'EXECUTE')").get(0, Boolean.class)),
                        "the worker role must be denied the progress helper");
                seedBigint(1);
                long runId = createRun(TEST_BIGINT, UPDATE_TEMPLATE, 1,
                        ChunkingStrategy.primary_key, null, 0, 0, 0);
                WorkerResult result = runWorkerOnce(runId, dbNow());
                assertWorkerSucceeded(result);
                assertEquals(1, completedBoundaries(runId));
                assertEquals(1, payloadCount(TEST_BIGINT, "done"));
            } finally {
                statement.execute("GRANT EXECUTE ON FUNCTION"
                        + " public.pg_background_report_progress(integer, text)"
                        + " TO pgbackground_role");
            }
        }
    }

    /**
     * With sleep_ms = 200 over five chunks, the four inter-chunk throttles are
     * visible in the boundary completion timestamps (at least 800 ms apart).
     *
     * @throws Exception if the worker or connection fails
     */
    @Test
    void throttleSleepsBetweenChunksMeasuredByBoundaryTimestamps() throws Exception {
        seedBigint(1, 2, 3, 4, 5);
        long runId = createRun(TEST_BIGINT, UPDATE_TEMPLATE, 1,
                ChunkingStrategy.primary_key, null, 200, 0, 0);

        WorkerResult result = runWorkerOnce(runId, dbNow());
        assertWorkerSucceeded(result);

        List<MigrationBoundaryRecord> boundaries = dsl.selectFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.lt(5L))
                .orderBy(MIGRATION_BOUNDARY.BOUNDARY_NO)
                .fetch();
        assertEquals(5, boundaries.size());
        OffsetDateTime firstCompleted = boundaries.getFirst().getCompletedAt();
        OffsetDateTime lastCompleted = boundaries.getLast().getCompletedAt();
        assertNotNull(firstCompleted);
        assertNotNull(lastCompleted);
        long elapsed = Duration.between(firstCompleted, lastCompleted).toMillis();
        assertTrue(elapsed >= 800,
                "four 200ms throttles must span at least 800ms; observed " + elapsed + " ms");
    }

    /**
     * Runs the coordinator and then the direct worker over freshly seeded copies
     * of the same data, and checks rows, counters and completed boundaries match.
     *
     * @param table         the driving table
     * @param strategy      the chunking strategy
     * @param index         the ordered-key index, or null
     * @param chunkSize     the chunk size
     * @param partitionWise whether the run is partition-wise
     * @param seed          re-seeds a clean table
     */
    private void assertWorkerMatchesCoordinator(Table<?> table, ChunkingStrategy strategy,
                                                String index, int chunkSize, boolean partitionWise,
                                                Runnable seed) throws Exception {
        String coordLabel = uniqueLabel("worker-coord-" + strategy);
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(table).execute();
        seed.run();
        io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.runMigrationChunks(
                dsl.configuration(), UPDATE_TEMPLATE, schema(table), name(table), coordLabel,
                chunkSize, 1, "t", strategy, 1, 0, index, partitionWise, 3, 0);
        long coordinateRunId = runId(coordLabel);
        MigrationRunRecord coordRun = migrationRun(coordinateRunId);
        assertNotNull(coordRun.getCompletedAt(), "the coordinator's run completes");
        List<String> expectedRows = sortedRows(table);
        long expectedChunks = coordRun.getTotalChunks();

        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(table).execute();
        seed.run();
        long runId = partitionWise
                ? createPartitionRun(name(table), UPDATE_TEMPLATE, strategy, chunkSize,
                index, 0, 3, 0)
                : createRun(table, UPDATE_TEMPLATE, chunkSize, strategy, index, 0, 3, 0);
        WorkerResult result = runWorkerOnce(runId, dbNow());
        assertWorkerSucceeded(result);

        assertEquals(expectedRows, sortedRows(table),
                "worker row results match the coordinator on the same data");
        MigrationRunRecord run = migrationRun(runId);
        long workerChunks = run.getTotalChunks();
        assertTrue(workerChunks > 0, "the worker run has chunks");
        assertEquals(expectedChunks, workerChunks,
                "the same data produces the same chunk count");
        assertEquals(workerChunks, completedChunkStarts(runId),
                "the worker completed every chunk boundary");
        assertEquals(expectedRows.size(), completedChunkStartRows(runId),
                "the worker recorded every processed row on the boundaries");
        assertEquals(workerChunks, completedBoundaries(runId));
        for (long boundaryNo = 0; boundaryNo < workerChunks; boundaryNo++) {
            assertTrue(boundaryCompleted(runId, boundaryNo),
                    "boundary " + boundaryNo + " is completed");
        }
    }

    /**
     * Returns rows from a fixture table as sorted strings of all column values.
     *
     * @param table the fixture table
     * @return the sorted row snapshots
     */
    private List<String> sortedRows(Table<?> table) {
        List<String> rows = new ArrayList<>();
        for (Record record : dsl.select(DSL.asterisk()).from(table).fetch()) {
            List<String> values = new ArrayList<>();
            for (Field<?> field : table.fields()) {
                values.add(String.valueOf(record.get(field)));
            }
            rows.add(String.join("|", values));
        }
        rows.sort(String::compareTo);
        return rows;
    }

    /**
     * Creates a single-relation run with the given settings and returns its id.
     *
     * @param table          the driving table
     * @param sqlText        the chunk template
     * @param chunkSize      the chunk size
     * @param strategy       the chunking strategy
     * @param index          the ordered-key index, or null
     * @param sleepMs        the per-chunk throttle
     * @param maxRetries     the retry budget
     * @param retryBackoffMs the retry backoff
     * @return the run id
     */
    private long createRun(Table<?> table, String sqlText, int chunkSize,
                           ChunkingStrategy strategy, String index, int sleepMs,
                           int maxRetries, int retryBackoffMs) {
        return Routines.populateMigrationBoundaries(dsl.configuration(), schema(table),
                name(table), uniqueLabel("worker-" + strategy), sqlText, chunkSize, 1,
                strategy, "t", sleepMs, index, false, maxRetries, retryBackoffMs);
    }

    /**
     * Creates a partition-wise run and calculates all leaf boundaries.
     *
     * @param tableName      the partitioned parent name
     * @param sqlText        the chunk template
     * @param strategy       the chunking strategy
     * @param chunkSize      the chunk size
     * @param index          the ordered-key index, or null
     * @param sleepMs        the per-chunk throttle
     * @param maxRetries     the retry budget
     * @param retryBackoffMs the retry backoff
     * @return the run id
     */
    private long createPartitionRun(String tableName, String sqlText, ChunkingStrategy strategy,
                                    int chunkSize, String index, int sleepMs,
                                    int maxRetries, int retryBackoffMs) {
        long runId = Routines.populateMigrationBoundaries(dsl.configuration(),
                PARTITION_SCHEMA, tableName, uniqueLabel("worker-part-" + strategy), sqlText,
                chunkSize, 1, strategy, "t", sleepMs, index, true, maxRetries,
                retryBackoffMs);
        Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId);
        return runId;
    }

    /**
     * Returns the database clock timestamp, used as the attempt start.
     *
     * @return the timestamp
     */
    private OffsetDateTime dbNow() {
        return dsl.fetchOne("SELECT pg_catalog.clock_timestamp()")
                .get(0, OffsetDateTime.class);
    }

    /**
     * Acquires the run's session processing lock on the given coordinator
     * connection and returns its backend pid.
     *
     * @param coordinator the coordinator connection
     * @param runId       the run id
     * @return the coordinator backend pid
     * @throws SQLException if the lock call fails
     */
    private int acquireProcessingLock(Connection coordinator, long runId) throws SQLException {
        coordinator.setAutoCommit(true);
        DSLContext context = DSL.using(coordinator, SQLDialect.POSTGRES);
        Routines.acquireMigrationRunProcessingLock(context.configuration(), runId);
        return backendPid(coordinator);
    }

    /**
     * Releases the run's session processing lock on the given connection.
     *
     * @param coordinator the coordinator connection
     * @param runId       the run id
     * @throws SQLException if the unlock call fails
     */
    private void releaseProcessingLock(Connection coordinator, long runId) throws SQLException {
        Routines.releaseMigrationRunProcessingLock(
                DSL.using(coordinator, SQLDialect.POSTGRES).configuration(), runId);
    }

    /**
     * Launches one worker through a fresh launcher session that zeroes
     * statement_timeout before {@code pg_background_run}, per ADR 0007.
     *
     * @param runId          the run id
     * @param coordinatorPid the coordinator backend pid
     * @param attempt        the attempt start timestamp
     * @param workerNo       the worker number
     * @return the worker outcome
     * @throws Exception if the connection or launch fails
     */
    private WorkerResult runWorkerViaLauncher(long runId, int coordinatorPid,
                                              OffsetDateTime attempt, int workerNo)
            throws Exception {
        try (Connection launcher = openTestConnection()) {
            launcher.setAutoCommit(true);
            DSLContext context = DSL.using(launcher, SQLDialect.POSTGRES);
            context.execute("SET statement_timeout = '0'");
            Record row = context.fetchOne(
                    "SELECT completed, has_error, sqlstate, error_message, elapsed_ms"
                            + " FROM public.pg_background_run(?::text)", workerCall(runId,
                            coordinatorPid, attempt, workerNo));
            return new WorkerResult(
                    Boolean.TRUE.equals(row.get("completed", Boolean.class)),
                    Boolean.TRUE.equals(row.get("has_error", Boolean.class)),
                    row.get("sqlstate", String.class),
                    row.get("error_message", String.class),
                    row.get("elapsed_ms", Long.class) == null ? 0L
                            : row.get("elapsed_ms", Long.class));
        }
    }

    /**
     * Runs one worker to completion while holding the run's processing lock in a
     * dedicated coordinator session.
     *
     * @param runId   the run id
     * @param attempt the attempt start timestamp
     * @return the worker outcome
     * @throws Exception if the worker or connection fails
     */
    private WorkerResult runWorkerOnce(long runId, OffsetDateTime attempt) throws Exception {
        try (Connection coordinator = openTestConnection()) {
            int pid = acquireProcessingLock(coordinator, runId);
            try {
                return runWorkerViaLauncher(runId, pid, attempt, 1);
            } finally {
                releaseProcessingLock(coordinator, runId);
            }
        }
    }

    /**
     * Launches one worker asynchronously on its own launcher connection.
     *
     * @param runId          the run id
     * @param coordinatorPid the coordinator backend pid
     * @param attempt        the attempt start timestamp
     * @param workerNo       the worker number
     * @return a future with the worker outcome
     */
    private CompletableFuture<WorkerResult> launchWorkerAsync(long runId, int coordinatorPid,
                                                              OffsetDateTime attempt,
                                                              int workerNo) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return runWorkerViaLauncher(runId, coordinatorPid, attempt, workerNo);
            } catch (Exception error) {
                throw new CompletionException(error);
            }
        });
    }

    /**
     * Launches a worker without clearing the launcher's inherited
     * statement_timeout, then zeroes the launcher's own timeout so it can wait
     * and read the worker outcome.
     *
     * @throws Exception if the launch, wait or connection fails
     */
    private void assertInheritedTimeoutKillsWorker() throws Exception {
        seedBigint(1);
        String slowTemplate = "SELECT pg_sleep(1.5) FROM <driving_table>"
                + " WHERE <chunking_clause>";
        long runId = createRun(TEST_BIGINT, slowTemplate, 1,
                ChunkingStrategy.primary_key, null, 0, 0, 0);
        OffsetDateTime attempt = dbNow();
        try (Connection coordinator = openTestConnection()) {
            int coordinatorPid = acquireProcessingLock(coordinator, runId);
            try {
                try (Connection launcher = openTestConnection()) {
                    launcher.setAutoCommit(true);
                    DSLContext context = DSL.using(launcher, SQLDialect.POSTGRES);
                    assertEquals("1s", context.fetchOne("SHOW statement_timeout")
                                    .get(0, String.class),
                            "the fresh launcher inherits the 1s role/database timeout");
                    WorkerHandle handle = launchWorkerHandle(context, runId,
                            coordinatorPid, attempt, 1);
                    context.execute("SET statement_timeout = '0'");
                    WorkerResult result = awaitWorkerHandle(context, handle);
                    assertTrue(result.hasError(),
                            "the inherited statement_timeout must kill the worker CALL: "
                                    + result);
                    assertEquals("57014", result.sqlstate(),
                            "the worker CALL is cancelled by its inherited timeout");
                }
            } finally {
                releaseProcessingLock(coordinator, runId);
            }
        }
        assertNull(boundary(runId, 0L).getCompletedAt(),
                "the timed-out CALL leaves the boundary pending");
    }

    /**
     * Waits until the worker holds the slow template's advisory transaction
     * lock, proving the first chunk is in flight, and checks its application
     * name was set.
     *
     * @param runId    the run id
     * @param lockKey  the advisory lock class id
     * @param workerNo the worker number
     * @throws InterruptedException if the wait is interrupted
     */
    private void awaitChunkInFlight(long runId, int lockKey, int workerNo)
            throws InterruptedException {
        String applicationName = workerApplicationName(runId, workerNo);
        for (int attempt = 0; attempt < 400; attempt++) {
            Boolean present = dsl.fetchOne(
                    "SELECT EXISTS (SELECT 1"
                            + " FROM pg_catalog.pg_locks AS l"
                            + " JOIN pg_catalog.pg_stat_activity AS a ON a.pid = l.pid"
                            + " WHERE l.locktype = 'advisory'"
                            + " AND l.classid = ? AND l.objid = 4242"
                            + " AND a.backend_type = 'pg_background'"
                            + " AND a.datname = pg_catalog.current_database()"
                            + " AND a.application_name = ?)",
                    lockKey, applicationName).get(0, Boolean.class);
            if (Boolean.TRUE.equals(present)) {
                return;
            }
            Thread.sleep(25);
        }
        fail("worker for run " + runId + " never started a chunk with application_name "
                + applicationName);
    }

    /**
     * Returns the run's completed chunk count, or 0 before the run row exists.
     *
     * @param runId the run id
     * @return the completed count
     */
    private long completedChunks(long runId) {
        return completedChunkStarts(runId);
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
            statement.execute("VACUUM (VERBOSE) " + schema(TEST_BIGINT) + "."
                    + name(TEST_BIGINT));
            for (SQLWarning warning = statement.getWarnings(); warning != null;
                 warning = warning.getNextWarning()) {
                Matcher matcher = VACUUM_TUPLES.matcher(warning.getMessage());
                if (warning.getMessage().contains(name(TEST_BIGINT) + "\"")
                        && matcher.find()) {
                    return new VacuumReading(Long.parseLong(matcher.group(1)),
                            Long.parseLong(matcher.group(3)));
                }
            }
        }
        return fail("VACUUM (VERBOSE) printed no tuple counts for the driving table");
    }

    /**
     * Reads one boundary row.
     *
     * @param runId      the run id
     * @param boundaryNo the boundary number
     * @return the boundary row
     */
    private MigrationBoundaryRecord boundary(long runId, long boundaryNo) {
        MigrationBoundaryRecord row = dsl.selectFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(boundaryNo))
                .fetchOne();
        assertNotNull(row, () -> "no boundary " + boundaryNo + " for run " + runId);
        return row;
    }

    /**
     * Returns the probe sequence's last value.
     *
     * @return the last value
     */
    private long lastProbeValue() {
        return dsl.fetchOne("SELECT last_value FROM " + PROBE_SEQUENCE).get(0, Long.class);
    }

    private record WorkerResult(boolean completed, boolean hasError, String sqlstate,
                                String errorMessage, long elapsedMs) {
    }

    private record WorkerHandle(int pid, long cookie) {
    }

    private record VacuumReading(long removed, long notYetRemovable) {
    }
}
