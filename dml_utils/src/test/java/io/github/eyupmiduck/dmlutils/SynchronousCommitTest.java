package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.ResolveMigrationRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the per-run {@code synchronous_commit} setting: a new run defaults
 * to durable synchronous commits, an explicit {@code false} runs the worker
 * session with {@code synchronous_commit = off}, the proven chunk or function
 * observes the setting, a resumed run uses the stored value, and the setter
 * changes only an unfinished run and rejects NULL.
 */
class SynchronousCommitTest extends PostgresTestBase {

    private static final String PROBE_TEMPLATE =
            "UPDATE <driving_table> SET payload = pg_catalog.current_setting('synchronous_commit')"
                    + " WHERE <chunking_clause>";

    /**
     * Empties the fixture and migration metadata and drops the probe function
     * left by an earlier test.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
    }

    /**
     * Drops the function the function-over-table test creates.
     */
    @AfterEach
    void dropProbeFunction() {
        dsl.execute("DROP FUNCTION IF EXISTS public.sync_commit_probe(bigint)");
    }

    /**
     * The default run stores true and the chunk transaction sees
     * {@code synchronous_commit = on}.
     */
    @Test
    void defaultRunIsDurableAndChunksSeeOn() {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("sync-default");

        Routines.runMigrationChunks(dsl.configuration(), PROBE_TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, 2, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

        MigrationRunRecord run = migrationRun(label);
        assertTrue(run.getSynchronousCommit(), "the durable default is stored on the run");
        assertTrue(runCompleted(label), "the run completes");
        assertEquals(4, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("on")),
                "each chunk transaction runs with synchronous_commit = on");
    }

    /**
     * An explicit false stores false and each chunk transaction sees
     * {@code synchronous_commit = off}.
     */
    @Test
    void explicitFalseRunsChunksWithAsyncCommitOff() {
        seedBigint(1, 2, 3, 4, 5);
        String label = uniqueLabel("sync-off");

        Routines.runMigrationChunks(dsl.configuration(), PROBE_TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, 2, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, false);

        MigrationRunRecord run = migrationRun(label);
        assertFalse(run.getSynchronousCommit(), "the asynchronous setting is stored on the run");
        assertTrue(runCompleted(label), "the run completes");
        assertEquals(5, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("off")),
                "each chunk transaction runs with synchronous_commit = off");
    }

    /**
     * {@code run_function_over_table} forwards the setting to its worker: false
     * stores false and the per-row function observes {@code off}.
     */
    @Test
    void runFunctionOverTableForwardsTheCommitSetting() {
        seedBigint(1, 2, 3);
        dsl.execute("CREATE OR REPLACE FUNCTION public.sync_commit_probe(p_id bigint)"
                + " RETURNS void LANGUAGE sql AS $$"
                + " UPDATE dml_utils_fixtures.test_bigint"
                + " SET payload = pg_catalog.current_setting('synchronous_commit')"
                + " WHERE id = p_id $$");
        String label = uniqueLabel("sync-function");

        Routines.runFunctionOverTable(dsl.configuration(), schema(TEST_BIGINT),
                name(TEST_BIGINT), PUBLIC_SCHEMA, "sync_commit_probe", 2, 1, label,
                null, ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, false);

        assertFalse(migrationRun(label).getSynchronousCommit(),
                "the function entry point stores the requested setting");
        assertTrue(runCompleted(label), "the run completes");
        assertEquals(3, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("off")),
                "the function runs in a worker session with synchronous_commit = off");
    }

    /**
     * The setter changes the stored setting of an unfinished run, a resumed call
     * uses the stored value instead of its differing argument, and the setter
     * rejects NULL, a missing label and a completed run.
     */
    @Test
    void setterChangesUnfinishedRunAndResumedCallUsesStoredValue() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("sync-setter");
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.populateMigrationBoundaries(
                dsl.configuration(), schema(TEST_BIGINT),
                name(TEST_BIGINT), label, PROBE_TEMPLATE, 2, 1,
                ChunkingStrategy.primary_key, "t", 0, null, false, 3, 1000, true);
        assertTrue(migrationRun(label).getSynchronousCommit(),
                "a direct population stores the durable default");

        Routines.setMigrationRunSynchronousCommit(dsl.configuration(), label, false);
        assertFalse(migrationRun(label).getSynchronousCommit(),
                "the setter changes the unfinished run");

        Routines.runMigrationChunks(dsl.configuration(), PROBE_TEMPLATE,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, 2, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

        assertFalse(migrationRun(label).getSynchronousCommit(),
                "the resumed call keeps the stored value despite its differing argument");
        assertEquals(3, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("off")),
                "the resumed worker uses the stored asynchronous setting");
        assertTrue(runCompleted(label), "the run completes");

        assertDomainViolation(() -> Routines.setMigrationRunSynchronousCommit(
                dsl.configuration(), label, null));
        assertSqlState("P0002", () -> Routines.setMigrationRunSynchronousCommit(
                dsl.configuration(), uniqueLabel("sync-missing"), false));
        assertSqlState("P0002", () -> Routines.setMigrationRunSynchronousCommit(
                dsl.configuration(), label, true));
    }

    /**
     * {@code resolve_migration_run} returns the requested setting for a new run
     * and the stored setting for a resumed run.
     */
    @Test
    void resolveMigrationRunReportsEffectiveStoredSetting() {
        seedBigint(1, 2, 3);
        String label = uniqueLabel("sync-resolve");

        ResolveMigrationRun first = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .resolveMigrationRun(dsl.configuration(), PROBE_TEMPLATE,
                        schema(TEST_BIGINT), name(TEST_BIGINT), label, 2, 1, "t",
                        ChunkingStrategy.primary_key, 0, null, false, 3, 1000, false);
        assertFalse(first.getOEffectiveSynchronousCommit(),
                "a new run returns the requested asynchronous setting");
        assertFalse(migrationRun(label).getSynchronousCommit(),
                "the new run persists the requested setting");

        ResolveMigrationRun second = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .resolveMigrationRun(dsl.configuration(), PROBE_TEMPLATE,
                        schema(TEST_BIGINT), name(TEST_BIGINT), label, 2, 1, "t",
                        ChunkingStrategy.primary_key, 0, null, false, 3, 1000, true);
        assertFalse(second.getOEffectiveSynchronousCommit(),
                "a resumed run returns the stored setting despite the differing argument");
        assertFalse(migrationRun(label).getSynchronousCommit(),
                "the resumed run keeps the stored setting");
    }
}
