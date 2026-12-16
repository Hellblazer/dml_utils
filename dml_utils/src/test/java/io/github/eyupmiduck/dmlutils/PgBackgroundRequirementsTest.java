package io.github.eyupmiduck.dmlutils;

import liquibase.resource.ClassLoaderResourceAccessor;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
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
        try (Connection connection = openTestConnection();
             Statement statement = connection.createStatement()) {
            // Call a pg_background function first so the extension library is loaded
            // and its max_workers GUC exists in this session.
            statement.execute("SELECT count(*) FROM public.pg_background_stats()");
            statement.execute("SET pg_background.max_workers = 2");
            SQLException failure = assertThrows(SQLException.class, () -> statement.execute(
                    "CALL dml_utils.run_migration_chunks("
                            + "i_sql_text => " + DSL.inline(TEMPLATE) + ", "
                            + "i_driving_table_schema_name => " + DSL.inline(schema(TEST_BIGINT)) + ", "
                            + "i_driving_table_name => " + DSL.inline(name(TEST_BIGINT)) + ", "
                            + "i_label => " + DSL.inline(label) + ", "
                            + "i_chunk_size => 1, i_threads => 3)"));
            assertEquals("22023", failure.getSQLState(),
                    () -> "unexpected failure: " + failure.getMessage());
            assertTrue(failure.getMessage().contains("pg_background.max_workers"),
                    () -> "the error should name pg_background.max_workers: " + failure.getMessage());
        }
        assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                "a rejected thread count must not create a run");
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
                assertTrue(messages.toString().contains("pg_background 2.0 or later"),
                        () -> "the error should name the pg_background precondition: "
                                + messages);
            }
        } finally {
            dropDatabase(database);
        }
    }
}
