package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.testing.ExtensionContract;
import io.github.eyupmiduck.changelogvalidator.testing.ProjectProfile;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that the extensions compiled into the custom PostgreSQL image are
 * available and installed in every test database: {@code plpgsql_check} for
 * static analysis and {@code pg_background} for the chunking routines. The
 * shared {@link ExtensionContract} performs the availability checks; the
 * {@code pg_background} API probe is dml_utils-specific.
 */
class PostgresExtensionsTest extends ExtensionContract {

    /**
     * The extensions the image provides.
     *
     * @return the extension names
     */
    @Override
    protected List<String> extensions() {
        return List.of("plpgsql_check", "pg_background");
    }

    /**
     * The dml_utils profile, so the contract reads the same container and
     * changelog as the other tests.
     *
     * @return the dml_utils profile
     */
    @Override
    protected ProjectProfile projectProfile() {
        return PostgresTestBase.PROFILE;
    }

    /**
     * The best-effort worker cleanup helper cancels and detaches a real
     * background worker, and tolerates an unknown handle in both modes without
     * surfacing an error.
     */
    @Test
    void cleanupBackgroundWorkerStopsARealWorkerAndIgnoresAnUnknownHandle() throws Exception {
        org.jooq.Record handle = dsl.fetchOne(
                "SELECT (h).pid AS pid, (h).cookie AS cookie"
                        + " FROM public.pg_background_launch(?::text) AS h",
                "SELECT pg_catalog.pg_sleep(30)");
        int pid = handle.get("pid", Integer.class);
        long cookie = handle.get("cookie", Long.class);
        try {
            Routines.cleanupBackgroundWorker(dsl.configuration(), pid, cookie, true);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (Boolean.TRUE.equals(dsl.fetchOne(
                            "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_stat_activity"
                                    + " WHERE pid = ?)", pid).get(0, Boolean.class))) {
                if (System.nanoTime() > deadline) {
                    fail("the cancelled background worker " + pid + " stayed alive");
                }
                Thread.sleep(25);
            }
        } finally {
            dsl.execute("SELECT pg_catalog.pg_cancel_backend(?)", pid);
        }
        assertDoesNotThrow(() -> Routines.cleanupBackgroundWorker(dsl.configuration(),
                Integer.MAX_VALUE, Long.MAX_VALUE, true));
        assertDoesNotThrow(() -> Routines.cleanupBackgroundWorker(dsl.configuration(),
                Integer.MAX_VALUE, Long.MAX_VALUE, false));
    }

    /**
     * The cancellation-in-worker helper cancels a real run in its autonomous
     * worker and tolerates a missing run id without raising.
     */
    @Test
    void markMigrationRunCancelledInWorkerCancelsARealRunAndIgnoresAMissingRun() throws Exception {
        String label = "extensions-cancel-" + java.util.UUID.randomUUID();
        try (java.sql.Connection owner = openOwnerConnection()) {
            org.jooq.DSLContext ownerDsl = org.jooq.impl.DSL.using(
                    owner, org.jooq.SQLDialect.POSTGRES);
            Long runId = ownerDsl.insertInto(MIGRATION_RUN)
                    .set(MIGRATION_RUN.LABEL, label)
                    .set(MIGRATION_RUN.SQL_TEXT, "SELECT 1")
                    .set(MIGRATION_RUN.CHUNK_SIZE, 1)
                    .set(MIGRATION_RUN.THREADS, 1)
                    .set(MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME, "public")
                    .set(MIGRATION_RUN.DRIVING_TABLE_NAME, "t")
                    .set(MIGRATION_RUN.STARTED_AT, java.time.OffsetDateTime.now())
                    .returningResult(MIGRATION_RUN.RUN_ID)
                    .fetchOne(MIGRATION_RUN.RUN_ID);
            assertNotNull(runId, "the run insert returns its id");
            try {
                try (java.sql.Connection callerConnection = openTestConnection()) {
                    callerConnection.setAutoCommit(true);
                    setRole(callerConnection, "dml_utils_caller");
                    org.jooq.DSLContext caller = org.jooq.impl.DSL.using(
                            callerConnection, org.jooq.SQLDialect.POSTGRES);
                    Routines.markMigrationRunCancelledInWorker(caller.configuration(), runId);
                }
                Boolean cancelled = ownerDsl.select(MIGRATION_RUN.CANCELLED_AT.isNotNull())
                        .from(MIGRATION_RUN)
                        .where(MIGRATION_RUN.RUN_ID.eq(runId))
                        .fetchOne(MIGRATION_RUN.CANCELLED_AT.isNotNull());
                assertTrue(Boolean.TRUE.equals(cancelled),
                        "the helper cancelled the run in its autonomous worker");
            } finally {
                ownerDsl.deleteFrom(MIGRATION_RUN)
                        .where(MIGRATION_RUN.RUN_ID.eq(runId))
                        .execute();
            }
        }
        assertDoesNotThrow(() -> Routines.markMigrationRunCancelledInWorker(
                dsl.configuration(), Long.MAX_VALUE));
    }

    /**
     * {@code pg_background} exposes a working SQL API: a run completes without
     * error in the test database.
     */
    @Test
    void pgBackgroundRunWorks() {
        org.jooq.Record row = dsl.fetchOne(
                "SELECT completed, has_error, sqlstate, row_count, command_tag"
                        + " FROM pg_background_run('SELECT 42')");
        assertNotNull(row, "pg_background_run should return a row");

        assertEquals(Boolean.TRUE, row.get("completed", Boolean.class),
                "pg_background_run should complete");
        assertEquals(Boolean.FALSE, row.get("has_error", Boolean.class),
                "the statement runs without error");
        assertNull(row.get("sqlstate", String.class), "a successful statement has no SQLSTATE");
        assertEquals(1, row.get("row_count", Integer.class), "SELECT 42 returns one row");
        assertEquals("SELECT", row.get("command_tag", String.class),
                "the executed statement is the SELECT");
    }
}
