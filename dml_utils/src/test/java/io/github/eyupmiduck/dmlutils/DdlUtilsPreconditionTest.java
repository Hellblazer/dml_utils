package io.github.eyupmiduck.dmlutils;

import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the precondition on changeset {@code 008-add-bytea-key-kind}: a
 * database without ddl_utils halts at 008 before anything changes, so the
 * {@code migration_key} type is never left with the bytea attribute while the
 * routines that build a key still construct the old, narrower row.
 */
class DdlUtilsPreconditionTest extends PostgresTestBase {

    private static final String KEY_ATTRIBUTES =
            "SELECT count(*) FROM pg_catalog.pg_attribute AS a"
                    + " WHERE a.attrelid = (SELECT typrelid FROM pg_catalog.pg_type"
                    + "                     WHERE oid = 'dml_utils_data.migration_key'::regtype)"
                    + " AND a.attnum > 0 AND NOT a.attisdropped";

    private static String trackedChangeSets(String id) {
        return "SELECT count(*) FROM " + LIQUIBASE_SCHEMA + "." + DATABASE_CHANGELOG_TABLE
                + " WHERE id = '" + id + "'";
    }

    private static long count(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static String messages(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            text.append(cause.getMessage()).append('\n');
        }
        return text.toString();
    }

    /**
     * Applying the changelog to a database that has no ddl_utils schema halts at
     * the changelog-level precondition before creating any schema, and re-running
     * after ddl_utils is installed applies the full changelog.
     */
    @Test
    void haltsBeforeCreatingSchemasWhenDdlUtilsIsMissing() throws Exception {
        String database = "no_ddl_utils_" + UUID.randomUUID().toString().replace('-', '_');
        createDatabase(database);
        try {
            prepare(database);
            try (Connection owner = openOwnerConnection(database)) {
                Throwable failure = assertThrows(Exception.class,
                        () -> applyChangelog(owner, new ClassLoaderResourceAccessor()));

                boolean preconditionHalt = false;
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    preconditionHalt |= cause instanceof liquibase.exception.PreconditionFailedException;
                }
                assertTrue(preconditionHalt,
                        "the changelog halted on its prerequisite precondition: "
                                + messages(failure));
                assertTrue(messages(failure).contains("000-check-pg-background"),
                        "the failure names the precondition changeset: " + messages(failure));
                assertTrue(messages(failure).contains("ddl_utils"),
                        "the failure names the missing ddl_utils prerequisite: "
                                + messages(failure));
                assertEquals(0, count(owner,
                                "SELECT count(*) FROM pg_catalog.pg_namespace"
                                        + " WHERE nspname IN ('dml_utils', 'dml_utils_lib',"
                                        + " 'dml_utils_data')"),
                        "no dml_utils schema exists before the prerequisite passes");
                assertEquals(0, count(owner, trackedChangeSets("000-check-pg-background")),
                        "the halted changeset is not recorded as run");
            }
            try (Connection admin = openAdminConnection(database)) {
                installDdlUtils(admin);
            }
            try (Connection owner = openOwnerConnection(database)) {
                applyChangelog(owner, new ClassLoaderResourceAccessor());
                assertEquals(5, count(owner, KEY_ATTRIBUTES),
                        "the re-run after installing ddl_utils creates migration_key with bytea");
                assertEquals(1, count(owner, trackedChangeSets("000-check-pg-background")),
                        "the re-run records the prerequisite changeset");
                assertEquals(1, count(owner, trackedChangeSets("008-add-bytea-key-kind")),
                        "the re-run records 008 after its prerequisite is present");
            }
        } finally {
            dropDatabase(database);
        }
    }

    /**
     * Prepares a scratch database the way the upgrade test does, but without
     * installing ddl_utils.
     */
    private void prepare(String database) throws SQLException {
        try (Connection admin = openAdminConnection(database)) {
            prepareScratchDatabaseForChangelog(admin, database, false);
        }
    }
}
