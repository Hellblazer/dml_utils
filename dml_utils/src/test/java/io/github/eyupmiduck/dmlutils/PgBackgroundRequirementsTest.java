package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the pg_background precondition and thread-limit checks: a thread count
 * over pg_background.max_workers is rejected with 22023 before a run row exists,
 * and a server without pg_background installed in schema public fails on the
 * public entry point with a clear 0A000 precondition error.
 */
class PgBackgroundRequirementsTest extends PostgresTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";

    /**
     * Setting pg_background.max_workers below the requested thread count rejects
     * the call at resolution time, before any run row is created.
     */
    @Test
    void rejectsThreadsOverPgBackgroundMaxWorkersBeforeCreatingARun() throws Exception {
        seedBigint(1);
        String label = uniqueLabel("pg-background-max-workers");
        try (Connection connection = openTestConnection()) {
            DSLContext context = DSL.using(connection, SQLDialect.POSTGRES);
            // Call a pg_background function first so the extension library is loaded
            // and its max_workers GUC exists in this session.
            context.fetchOne("SELECT count(*) FROM public.pg_background_stats()");
            context.execute("SET pg_background.max_workers = 2");
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.runMigrationChunks(context.configuration(), TEMPLATE,
                            schema(TEST_BIGINT), name(TEST_BIGINT), label, 1, 3, "t",
                            ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));
            assertEquals("22023", sqlState(failure),
                    () -> "unexpected failure: " + failure.getMessage());
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            assertTrue(cause.getMessage().contains("pg_background.max_workers"),
                    () -> "the error should name pg_background.max_workers: " + cause.getMessage());
        }
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected thread count must not create a run");
    }

    /**
     * A direct call to the thread-limit validator on a fresh session still
     * verifies pg_background and loads its GUC defaults, so direct callers keep
     * the clear precondition behavior even though public entry points skip the
     * duplicate catalog check after loading the defaults themselves.
     */
    @Test
    void directThreadValidatorLoadsPgBackgroundDefaultsOnAFreshSession() throws Exception {
        try (Connection connection = openTestConnection()) {
            DSLContext context = DSL.using(connection, SQLDialect.POSTGRES);
            assertNull(context.fetchOne(
                                    "SELECT pg_catalog.current_setting('pg_background.max_workers', true)")
                            .get(0, String.class),
                    "a fresh session has not loaded the pg_background GUC yet");

            io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                    .assertThreadsWithinMaxWorkerProcesses(context.configuration(), 1);

            assertNotNull(context.fetchOne(
                                    "SELECT pg_catalog.current_setting('pg_background.max_workers', true)")
                            .get(0, String.class),
                    "the direct validator must load pg_background defaults");
        }
    }

    /**
     * A scratch database without pg_background halts the first changeset with a
     * clear precondition error before any schema is created; the undefined handle
     * type never surfaces as an opaque migration failure.
     */
    @Test
    void reportsAClearPreconditionErrorWhenPgBackgroundIsMissing() throws Exception {
        String database = "no_pg_background_" + UUID.randomUUID().toString().replace('-', '_');
        createDatabase(database);
        try {
            try (Connection admin = openAdminConnection(database);
                 Statement statement = admin.createStatement()) {
                statement.execute("GRANT CREATE ON DATABASE \"" + database + "\" TO " + OWNER_USER);
                statement.execute("GRANT CREATE ON SCHEMA public TO " + OWNER_USER);
                statement.execute("CREATE SCHEMA IF NOT EXISTS " + LIQUIBASE_SCHEMA
                        + " AUTHORIZATION " + OWNER_USER);
            }
            try (Connection admin = openAdminConnection(database)) {
                PostgresTestBase.installDdlUtils(admin);
            }
            try (Connection owner = openOwnerConnection(database)) {
                Throwable failure = assertThrows(Exception.class,
                        () -> applyChangelog(owner, new ClassLoaderResourceAccessor()));
                StringBuilder messages = new StringBuilder();
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    messages.append(cause.getMessage()).append('\n');
                }
                assertTrue(messages.toString().contains("pg_background 2.0"),
                        () -> "the error should name the pg_background precondition: "
                                + messages);
                try (Statement check = owner.createStatement();
                     var rows = check.executeQuery(
                             "SELECT count(*) FROM pg_catalog.pg_namespace"
                                     + " WHERE nspname IN ('dml_utils', 'dml_utils_data',"
                                     + " 'dml_utils_lib')")) {
                    rows.next();
                    assertEquals(0, rows.getInt(1),
                            "the failed precondition must not create a dml_utils schema");
                }
            }
        } finally {
            dropDatabase(database);
        }
    }
}
