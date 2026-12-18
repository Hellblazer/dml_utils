package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.testing.ChangelogTestSupport;
import io.github.eyupmiduck.changelogvalidator.testing.TestResources;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies that changesets {@code 012-allow-four-column-keys},
 * {@code 013-validate-four-column-ordered-key-check} and
 * {@code 014-validate-four-column-primary-key-check} apply on an installed
 * database: one that has already run every earlier changeset, including 009 to
 * 011, and so holds the primary-key and ordered-key shape checks that allow three
 * columns. The state is reached by applying the whole changelog, then putting
 * back the old checks and forgetting 012 to 014, which is the state an install of
 * the previous revision is in. {@link BaselineUpgradeTest} covers the upgrade
 * from the last published release.
 */
class FourColumnKeyUpgradeTest extends PostgresTestBase {

    private static final String ORDERED_CHECK = "migration_run_ordered_key_shape_check";
    private static final String PRIMARY_CHECK = "migration_run_primary_key_shape_check";

    private static final List<String> FOUR_COLUMN_CHANGESETS = List.of(
            "012-allow-four-column-keys",
            "013-validate-four-column-ordered-key-check",
            "014-validate-four-column-primary-key-check");

    /**
     * Reads a Liquibase property from the production changes changelog, undoing
     * the XML escaping and the doubled quotes needed when Liquibase substitutes
     * it inside a SQL string literal.
     *
     * @param name the property name
     * @return the expression text
     * @throws Exception if the changelog cannot be read or the property is missing
     */
    private static String changelogProperty(String name) throws Exception {
        Document document = DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(new InputSource(new StringReader(
                        TestResources.read("db/changelog/changes/changes.xml"))));
        NodeList properties = document.getElementsByTagName("property");
        for (int i = 0; i < properties.getLength(); i++) {
            Element property = (Element) properties.item(i);
            if (name.equals(property.getAttribute("name"))) {
                return property.getAttribute("value").replace("''", "'");
            }
        }
        throw new IllegalStateException("changes.xml has no property named " + name);
    }

    private static String threeColumnCheck(String prefix) throws Exception {
        return changelogProperty(prefix + "_shape_check_expression");
    }

    private static String tracking() {
        return LIQUIBASE_SCHEMA + "." + DATABASE_CHANGELOG_TABLE;
    }

    private static String changesetIds() {
        return FOUR_COLUMN_CHANGESETS.stream()
                .map(id -> "'" + id + "'")
                .collect(java.util.stream.Collectors.joining(", ", "(", ")"));
    }

    private static String checkDefinitionAtMost(String check, int maxColumns) {
        return "SELECT count(*) FROM pg_catalog.pg_constraint WHERE conname = '" + check
                + "' AND conrelid = 'dml_utils_data.migration_run'::regclass"
                + " AND pg_catalog.pg_get_constraintdef(oid) ~ ('<= ' || " + maxColumns
                + " || '\\y')";
    }

    /**
     * Puts the database back in the state before 012: the three-column checks, and
     * no record that 012 to 014 ran.
     */
    private static void restoreThreeColumnState(Connection owner) throws Exception {
        try (Statement statement = owner.createStatement()) {
            for (String[] check : new String[][]{{ORDERED_CHECK, "ordered_key"},
                    {PRIMARY_CHECK, "primary_key"}}) {
                statement.execute("ALTER TABLE dml_utils_data.migration_run DROP CONSTRAINT " + check[0]);
                statement.execute("ALTER TABLE dml_utils_data.migration_run ADD CONSTRAINT " + check[0]
                        + " CHECK (" + threeColumnCheck(check[1]) + ")");
            }
            statement.execute("DELETE FROM " + tracking() + " WHERE id IN " + changesetIds());
        }
    }

    /**
     * Inserts a run whose key has the given number of text columns, in its own
     * statement so a refusal leaves no partial state.
     *
     * @param primary {@code true} for a primary-key run, {@code false} for an
     *                ordered-key run
     */
    private static void insertRun(Connection owner, int columns, String label, boolean primary) {
        String[] names = new String[columns];
        String[] kinds = new String[columns];
        for (int i = 0; i < columns; i++) {
            names[i] = "k" + (i + 1);
            kinds[i] = "text";
        }
        DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
        var insert = ownerDsl.insertInto(MIGRATION_RUN)
                .set(MIGRATION_RUN.LABEL, label)
                .set(MIGRATION_RUN.SQL_TEXT, "SELECT 1")
                .set(MIGRATION_RUN.CHUNK_SIZE, 1)
                .set(MIGRATION_RUN.CHUNK_BY, primary
                        ? ChunkingStrategy.primary_key : ChunkingStrategy.ordered_key)
                .set(MIGRATION_RUN.THREADS, 1)
                .set(MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME, "public")
                .set(MIGRATION_RUN.DRIVING_TABLE_NAME, "src");
        if (primary) {
            insert.set(MIGRATION_RUN.PRIMARY_KEY_COLUMNS, names)
                    .set(MIGRATION_RUN.PRIMARY_KEY_KINDS, kinds)
                    .execute();
        } else {
            insert.set(MIGRATION_RUN.ORDERED_KEY_INDEX, "src_idx")
                    .set(MIGRATION_RUN.ORDERED_KEY_COLUMNS, names)
                    .set(MIGRATION_RUN.ORDERED_KEY_KINDS, kinds)
                    .execute();
        }
    }

    private static void applyNextChangesets(Connection owner, int count) throws Exception {
        Database database = DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(owner));
        database.setLiquibaseSchemaName(LIQUIBASE_SCHEMA);
        database.setDatabaseChangeLogTableName(DATABASE_CHANGELOG_TABLE);
        database.setDatabaseChangeLogLockTableName(DATABASE_CHANGELOG_LOCK_TABLE);
        new Liquibase(ChangelogTestSupport.MASTER_RESOURCE, new ClassLoaderResourceAccessor(), database)
                .update(count, "");
        owner.setAutoCommit(true);
    }

    private static long count(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    /**
     * On a database that holds the three-column checks, a four-column primary key
     * and ordered key are refused; after the changelog is applied again, 012 to
     * 014 run, the new checks are validated and admit four columns but not five,
     * and no other changeset runs a second time.
     */
    @Test
    void appliesTheFourColumnChangesetsToAnInstalledDatabase() throws Exception {
        String database = "four_col_upgrade_" + UUID.randomUUID().toString().replace('-', '_');
        createDatabase(database);
        try {
            prepare(database);
            try (Connection owner = openOwnerConnection(database)) {
                applyChangelog(owner, new ClassLoaderResourceAccessor());
                long changesetsBefore = count(owner, "SELECT count(*) FROM " + tracking());
                restoreThreeColumnState(owner);

                for (String check : List.of(ORDERED_CHECK, PRIMARY_CHECK)) {
                    assertEquals(1, count(owner, checkDefinitionAtMost(check, 3)),
                            "the installed " + check + " allows three columns");
                }
                for (boolean primary : new boolean[]{false, true}) {
                    DataAccessException refused = assertThrows(DataAccessException.class,
                            () -> insertRun(owner, 4, "installed-four-" + primary, primary));
                    assertEquals("23514", sqlState(refused),
                            "check_violation: " + refused.getMessage());
                }

                applyChangelog(owner, new ClassLoaderResourceAccessor());

                assertEquals(3, count(owner, "SELECT count(*) FROM " + tracking() + " WHERE id IN "
                                + changesetIds()),
                        "012 to 014 are recorded");
                assertEquals(changesetsBefore, count(owner, "SELECT count(*) FROM " + tracking()),
                        "the second application records exactly the changesets the first one did");
                for (String check : List.of(ORDERED_CHECK, PRIMARY_CHECK)) {
                    assertEquals(1, count(owner, "SELECT count(*) FROM pg_catalog.pg_constraint"
                                    + " WHERE conname = '" + check + "' AND convalidated"),
                            "the new " + check + " is validated");
                    assertEquals(1, count(owner, checkDefinitionAtMost(check, 4)),
                            "the new " + check + " allows four columns");
                }

                for (boolean primary : new boolean[]{false, true}) {
                    insertRun(owner, 4, "upgraded-four-" + primary, primary);
                    DataAccessException five = assertThrows(DataAccessException.class,
                            () -> insertRun(owner, 5, "upgraded-five-" + primary, primary));
                    assertEquals("23514", sqlState(five),
                            "five columns stay refused: " + five.getMessage());
                }
            }
        } finally {
            dropDatabase(database);
        }
    }

    /**
     * A database that has applied 012 but not yet 013 and 014 holds the new checks
     * NOT VALID: they are already enforced for new rows (four columns pass, five
     * are refused) and a four-column run row recorded in that window validates
     * when 013 and 014 run.
     */
    @Test
    void validatesARowRecordedBetweenTheChangesets() throws Exception {
        String database = "four_col_window_" + UUID.randomUUID().toString().replace('-', '_');
        createDatabase(database);
        try {
            prepare(database);
            try (Connection owner = openOwnerConnection(database)) {
                applyChangelog(owner, new ClassLoaderResourceAccessor());
                restoreThreeColumnState(owner);

                applyNextChangesets(owner, 1);

                assertEquals(1, count(owner, "SELECT count(*) FROM " + tracking()
                                + " WHERE id = '012-allow-four-column-keys'"),
                        "012 is recorded");
                assertEquals(0, count(owner, "SELECT count(*) FROM " + tracking()
                                + " WHERE id IN ('013-validate-four-column-ordered-key-check',"
                                + " '014-validate-four-column-primary-key-check')"),
                        "013 and 014 have not run");
                for (String check : List.of(ORDERED_CHECK, PRIMARY_CHECK)) {
                    assertEquals(1, count(owner, "SELECT count(*) FROM pg_catalog.pg_constraint"
                                    + " WHERE conname = '" + check + "' AND NOT convalidated"),
                            "the new " + check + " is NOT VALID until its validating changeset");
                    assertEquals(1, count(owner, checkDefinitionAtMost(check, 4)),
                            "the new " + check + " allows four columns");
                }
                for (boolean primary : new boolean[]{false, true}) {
                    DataAccessException five = assertThrows(DataAccessException.class,
                            () -> insertRun(owner, 5, "window-five-" + primary, primary));
                    assertEquals("23514", sqlState(five),
                            "five columns are refused while the check is NOT VALID: " + five.getMessage());
                    insertRun(owner, 4, "window-four-" + primary, primary);
                }

                applyChangelog(owner, new ClassLoaderResourceAccessor());

                assertEquals(2, count(owner, "SELECT count(*) FROM " + tracking()
                                + " WHERE id IN ('013-validate-four-column-ordered-key-check',"
                                + " '014-validate-four-column-primary-key-check')"),
                        "013 and 014 are recorded");
                for (String check : List.of(ORDERED_CHECK, PRIMARY_CHECK)) {
                    assertEquals(1, count(owner, "SELECT count(*) FROM pg_catalog.pg_constraint"
                                    + " WHERE conname = '" + check + "' AND convalidated"),
                            check + " validates with the four-column row in place");
                }
                assertEquals(2, DSL.using(owner, SQLDialect.POSTGRES).fetchCount(MIGRATION_RUN,
                                MIGRATION_RUN.LABEL.like("window-four-%")),
                        "the four-column rows recorded in the window are kept");
            }
        } finally {
            dropDatabase(database);
        }
    }

    /**
     * Prepares a scratch database the way the upgrade test does: the extensions,
     * the staged ddl_utils changelog and a Liquibase schema the owner can use.
     */
    private void prepare(String database) throws SQLException {
        try (Connection admin = openAdminConnection(database)) {
            prepareScratchDatabaseForChangelog(admin, database, true);
        }
    }
}
