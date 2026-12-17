package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.testing.ExtensionContract;
import io.github.eyupmiduck.changelogvalidator.testing.ProjectProfile;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.junit.jupiter.api.Test;

import java.util.List;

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
     * The best-effort worker cleanup helper tolerates an unknown handle in both
     * cancel-and-detach and detach-only modes without surfacing an error.
     */
    @Test
    void cleanupBackgroundWorkerIgnoresAnUnknownHandle() {
        assertDoesNotThrow(() -> Routines.cleanupBackgroundWorker(dsl.configuration(),
                Integer.MAX_VALUE, Long.MAX_VALUE, true));
        assertDoesNotThrow(() -> Routines.cleanupBackgroundWorker(dsl.configuration(),
                Integer.MAX_VALUE, Long.MAX_VALUE, false));
    }

    /**
     * The cancellation-in-worker helper tolerates a missing run id without
     * raising, matching the best-effort cancellation path.
     */
    @Test
    void markMigrationRunCancelledInWorkerIgnoresAMissingRun() {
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
