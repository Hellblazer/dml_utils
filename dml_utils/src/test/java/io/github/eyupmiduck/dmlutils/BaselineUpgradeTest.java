package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.testing.ProjectProfile;
import io.github.eyupmiduck.changelogvalidator.testing.PublishedRelease;
import io.github.eyupmiduck.changelogvalidator.testing.UpgradeContract;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the incremental upgrade from the most recent published release of
 * dml_utils to the current codebase, inheriting the shared
 * {@link UpgradeContract}: the released changelog's SQL is applied to a scratch
 * database, then the current changelog, so an upgrade that only works on an
 * empty database fails here.
 *
 * <p>The previous release is resolved from GitHub Packages automatically. The
 * upgrade configuration shares every value with the regular test base except the
 * master changelog: the upgrade test must apply the plain dml_utils changelog,
 * not the install changelog that bundles ddl_utils.
 *
 * <p>The baseline is the latest published release strictly below the current
 * revision. The test is enabled in {@code verify}; it is disabled only while a
 * baseline is edited in place, then re-enabled after the replacement release.
 */
class BaselineUpgradeTest extends UpgradeContract {

    private static final List<String> CHANGED_ROUTINES = List.of(
            "dml_utils.run_migration_chunks",
            "dml_utils.run_function_over_table",
            "dml_utils.set_migration_run_sleep_ms",
            "dml_utils.pause_migration_run",
            "dml_utils.resume_migration_run",
            "dml_utils.set_migration_run_retries",
            "dml_utils.migration_run_leaves",
            "dml_utils.migration_run_progress",
            "dml_utils.explain_migration_run_chunk",
            "dml_utils.migration_run_summary",
            "dml_utils.migration_boundaries",
            "dml_utils_lib.resolve_migration_run",
            "dml_utils_lib.populate_migration_boundaries",
            "dml_utils_lib.complete_migration_boundary",
            "dml_utils_lib.complete_migration_run",
            "dml_utils_lib.reconcile_migration_run_progress");

    /**
     * The current revision, injected by the surefire configuration.
     *
     * <p>There is deliberately no silent fallback: a run outside surefire (an IDE
     * or a direct JUnit launch) must fail with an actionable message instead of
     * resolving the non-existent {@code 0.0.0-SNAPSHOT} baseline.
     *
     * @return the current project revision
     */
    private static String currentVersion() {
        String version = System.getProperty("upgrade.current.version");
        if (version == null || version.isBlank() || "0.0.0-SNAPSHOT".equals(version)) {
            throw new IllegalStateException(
                    "upgrade.current.version must be set to the current <revision>; "
                            + "run this test through Maven/surefire or set "
                            + "-Dupgrade.current.version=<revision>");
        }
        return version;
    }

    private static String runSql(String label, String template) {
        return "CALL dml_utils.run_migration_chunks(" + quote(template) + ", 'public', 'upg_src', "
                + quote(label) + ", 2, 1, 't', 'primary_key', 1, 0, NULL, true)";
    }

    /**
     * A pre-1.24 release's function form, used only when the previous release
     * still defines {@code run_migration_chunks} as a function.
     *
     * @param label    the run label
     * @param template the chunk SQL template
     * @return the SELECT statement the previous release accepts
     */
    private static String oldRunSql(String label, String template) {
        return "SELECT dml_utils.run_migration_chunks(" + quote(template) + ", 'public', 'upg_src', "
                + quote(label) + ", 2, 1, 't', 'primary_key', 1, 0, NULL, true)";
    }

    /**
     * Builds the statement for the previous release's entry point, whatever kind
     * that release used: 1.24.0 and later define a procedure, while earlier
     * releases define a function.
     *
     * @param owner    the connection to the previous-release database
     * @param label    the run label
     * @param template the chunk SQL template
     * @return the statement the previous release accepts
     * @throws SQLException if the catalog probe fails
     */
    private static String previousRunSql(Connection owner, String label, String template)
            throws SQLException {
        long procedures = scalar(owner,
                "SELECT count(*) FROM pg_catalog.pg_proc AS p"
                        + " JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace"
                        + " WHERE n.nspname = 'dml_utils'"
                        + " AND p.proname = 'run_migration_chunks' AND p.prokind = 'p'");
        return procedures > 0 ? runSql(label, template) : oldRunSql(label, template);
    }

    /**
     * Runs the previous release's entry point, falling back to the other form
     * when the preferred form does not accept this call signature (42883).
     *
     * @param owner     the connection to the previous-release database
     * @param statement the caller-side statement
     * @param label     the run label
     * @param template  the chunk SQL template
     * @return the SQLException the execution raised, or null if it succeeded
     * @throws SQLException if the fallback run itself throws while executing
     */
    private static SQLException executePreviousRelease(Connection owner, Statement statement,
                                                       String label, String template)
            throws SQLException {
        String preferred = previousRunSql(owner, label, template);
        try {
            statement.execute(preferred);
            return null;
        } catch (SQLException failure) {
            if (!"42883".equals(failure.getSQLState())) {
                return failure;
            }
            String fallback = preferred.equals(runSql(label, template))
                    ? oldRunSql(label, template) : runSql(label, template);
            try {
                statement.execute(fallback);
                return null;
            } catch (SQLException fallbackFailure) {
                fallbackFailure.addSuppressed(failure);
                return fallbackFailure;
            }
        }
    }

    private static String quote(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    private static void seedPartitionedSource(Connection owner) throws SQLException {
        try (Statement statement = owner.createStatement()) {
            statement.execute("CREATE TABLE public.upg_src (id bigint NOT NULL, payload text,"
                    + " PRIMARY KEY (id)) PARTITION BY RANGE (id)");
            statement.execute("CREATE TABLE public.upg_src_a PARTITION OF public.upg_src"
                    + " FOR VALUES FROM (1) TO (4)");
            statement.execute("CREATE TABLE public.upg_src_b PARTITION OF public.upg_src"
                    + " FOR VALUES FROM (4) TO (7)");
            statement.execute("INSERT INTO public.upg_src (id) SELECT g FROM generate_series(1, 6) AS g");
            statement.execute("GRANT USAGE ON SCHEMA public TO dml_utils_caller");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON public.upg_src,"
                    + " public.upg_src_a, public.upg_src_b TO dml_utils_caller");
        }
    }

    /**
     * Seeds a plain table with the four-column chunks key, for the post-upgrade
     * run.
     *
     * @param owner the owner connection
     * @throws SQLException if the table cannot be created or seeded
     */
    private static void seedFourColumnSource(Connection owner) throws SQLException {
        try (Statement statement = owner.createStatement()) {
            statement.execute("CREATE TABLE public.upg_four (tenant_id text NOT NULL,"
                    + " collection text NOT NULL, chash bytea NOT NULL,"
                    + " embedding_model text NOT NULL, payload text,"
                    + " PRIMARY KEY (tenant_id, collection, chash, embedding_model))");
            statement.execute("INSERT INTO public.upg_four"
                    + " (tenant_id, collection, chash, embedding_model)"
                    + " SELECT 't' || (g % 2), 'c' || (g % 2),"
                    + " pg_catalog.decode(pg_catalog.md5(g::text), 'hex'), 'm' || (g % 2)"
                    + " FROM pg_catalog.generate_series(1, 6) AS g");
            statement.execute("GRANT USAGE ON SCHEMA public TO dml_utils_caller");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON public.upg_four"
                    + " TO dml_utils_caller");
        }
    }

    private static long keyAttributes(Connection connection) throws SQLException {
        return scalar(connection, "SELECT count(*) FROM pg_catalog.pg_attribute"
                + " WHERE attrelid = (SELECT typrelid FROM pg_catalog.pg_type"
                + " WHERE oid = 'dml_utils_data.migration_key'::regtype)"
                + " AND attnum > 0 AND NOT attisdropped");
    }

    private static long scalar(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            if (!rows.next()) {
                throw new SQLException("query returned no rows: " + sql);
            }
            return rows.getLong(1);
        }
    }

    /**
     * A four-column key runs after the real previous release has been upgraded to
     * the current changelog: the shape checks and the routines accept the key, and
     * the procedure processes every row.
     */
    @Test
    void runsAFourColumnKeyAfterUpgrade() throws Exception {
        Path previousJar = previousReleaseJar().orElseThrow();
        String database = "upgrade_four_" + UUID.randomUUID().toString().replace('-', '_');
        createDatabase(database);
        try {
            try (Connection admin = openAdminConnection(database)) {
                PostgresTestBase.prepareScratchDatabaseForChangelog(admin, database, true);
            }
            try (Connection owner = openOwnerConnection(database)) {
                try (URLClassLoader previous = new URLClassLoader(
                        new URL[]{previousJar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
                    PostgresTestBase.applyChangelog(owner, new ClassLoaderResourceAccessor(previous));
                }
                PostgresTestBase.applyChangelog(owner, new ClassLoaderResourceAccessor());
                seedFourColumnSource(owner);

                String label = "upgrade-four-" + UUID.randomUUID();
                try (Connection caller = openTestConnection(database)) {
                    DSLContext callerDsl = DSL.using(caller, SQLDialect.POSTGRES);
                    Routines.runMigrationChunks(callerDsl.configuration(),
                            "UPDATE <driving_table> SET payload = coalesce(payload, '') || 'x'"
                                    + " WHERE <chunking_clause>",
                            "public", "upg_four", label, 2, 1, "t",
                            ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);
                }
                assertEquals(6, scalar(owner, "SELECT count(*) FROM public.upg_four"
                        + " WHERE payload = 'x'"), "every row is processed exactly once");
                assertEquals(1, DSL.using(owner, SQLDialect.POSTGRES).fetchCount(MIGRATION_RUN,
                                MIGRATION_RUN.LABEL.eq(label)
                                        .and(MIGRATION_RUN.COMPLETED_AT.isNotNull())),
                        "the four-column run completes after the upgrade");
            }
        } finally {
            dropDatabase(database);
        }
    }

    @Override
    protected PublishedRelease.Coordinates releaseCoordinates() {
        return new PublishedRelease.Coordinates(
                "https://maven.pkg.github.com/eyupmiduck/dml_utils",
                "io.github.eyupmiduck", "dml_utils", currentVersion());
    }

    /**
     * Returns the upgrade profile, which shares every value with the regular
     * test base except the master changelog.
     *
     * @return the project profile
     */
    @Override
    protected ProjectProfile projectProfile() {
        return PostgresTestBase.UPGRADE_PROFILE;
    }

    /**
     * The upgraded database has the dml_utils schemas, and the changed routines
     * have one signature each.
     */
    @Override
    protected void assertUpgradedDatabase() {
        assertEquals(3, upgradeDsl().fetchOne(
                                "SELECT count(*) FROM pg_namespace "
                                        + "WHERE nspname IN ('dml_utils', 'dml_utils_lib', 'dml_utils_data')")
                        .get(0, Integer.class),
                "the upgraded database should have the dml_utils schemas");

        // One input signature per changed routine: counting all rows together
        // cannot prove that (they could be distributed unevenly).
        String routineFilter = CHANGED_ROUTINES.stream()
                .map(routine -> "'" + routine + "'")
                .collect(Collectors.joining(", "));
        var signatures = upgradeDsl().fetch(
                "SELECT n.nspname, p.proname, count(*) AS signatures"
                        + " FROM pg_catalog.pg_proc AS p"
                        + " JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace"
                        + " WHERE (n.nspname || '.' || p.proname) IN (" + routineFilter + ")"
                        + " GROUP BY n.nspname, p.proname");
        Set<String> actualRoutines = signatures.stream()
                .map(row -> row.get("nspname", String.class)
                        + "." + row.get("proname", String.class))
                .collect(Collectors.toSet());
        assertEquals(Set.copyOf(CHANGED_ROUTINES), actualRoutines,
                "every changed routine is present after upgrade");
        assertEquals(1, upgradeDsl().fetchOne(
                        "SELECT count(*) FROM pg_catalog.pg_class AS c"
                                + " JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace"
                                + " WHERE n.nspname = 'dml_utils_data'"
                                + "   AND c.relname = 'migration_run_worker_progress'"
                                + "   AND c.relkind = 'r'")
                .get(0, Integer.class), "the progress shard table exists after upgrade");
        for (org.jooq.Record signature : signatures) {
            assertEquals(1, signature.get("signatures", Integer.class),
                    () -> "the changed routine " + signature.get("nspname", String.class)
                            + "." + signature.get("proname", String.class)
                            + " must have one signature after upgrade");
        }

        for (String constraint : List.of("migration_run_ordered_key_shape_check",
                "migration_run_primary_key_shape_check")) {
            var check = upgradeDsl().fetchOne(
                    "SELECT convalidated"
                            + " FROM pg_catalog.pg_constraint"
                            + " WHERE conname = '" + constraint + "'"
                            + " AND conrelid = 'dml_utils_data.migration_run'::regclass");
            assertNotNull(check, "the upgraded " + constraint + " should exist");
            assertTrue(check.get("convalidated", Boolean.class),
                    "the upgraded " + constraint + " is validated");
        }
        assertKeyShapeConstraintsAreBehavioral();
        assertEquals(List.of("bigint_values:bigint[]", "text_values:text[]",
                        "uuid_values:uuid[]", "timestamptz_values:timestamp with time zone[]",
                        "bytea_values:bytea[]"),
                upgradeDsl().fetch(
                                "SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod)"
                                        + " AS type_name"
                                        + " FROM pg_catalog.pg_attribute AS a"
                                        + " WHERE a.attrelid = (SELECT typrelid"
                                        + " FROM pg_catalog.pg_type"
                                        + " WHERE oid = 'dml_utils_data.migration_key'::regtype)"
                                        + " AND a.attnum > 0 AND NOT a.attisdropped"
                                        + " ORDER BY a.attnum")
                        .map(row -> row.get("attname", String.class)
                                + ":" + row.get("type_name", String.class)),
                "the upgraded migration_key has the expected attributes and types");
    }

    /**
     * Proves the upgraded key-shape constraints admit bytea keys and reject
     * five-column keys behaviorally instead of matching deparsed SQL text.
     */
    private void assertKeyShapeConstraintsAreBehavioral() {
        String orderedLabel = "upgrade-ordered-bytea-" + UUID.randomUUID();
        String primaryLabel = "upgrade-primary-bytea-" + UUID.randomUUID();
        try (Connection owner = openOwnerConnection(upgradeDatabaseName())) {
            DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
            try {
                ownerDsl.insertInto(MIGRATION_RUN)
                        .set(MIGRATION_RUN.LABEL, orderedLabel)
                        .set(MIGRATION_RUN.SQL_TEXT, "SELECT 1")
                        .set(MIGRATION_RUN.CHUNK_SIZE, 1)
                        .set(MIGRATION_RUN.THREADS, 1)
                        .set(MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME, "public")
                        .set(MIGRATION_RUN.DRIVING_TABLE_NAME, "t")
                        .set(MIGRATION_RUN.CHUNK_BY, ChunkingStrategy.ordered_key)
                        .set(MIGRATION_RUN.ORDERED_KEY_INDEX, "ordered_idx")
                        .set(MIGRATION_RUN.ORDERED_KEY_COLUMNS, new String[]{"k"})
                        .set(MIGRATION_RUN.ORDERED_KEY_KINDS, new String[]{"bytea"})
                        .execute();
                ownerDsl.insertInto(MIGRATION_RUN)
                        .set(MIGRATION_RUN.LABEL, primaryLabel)
                        .set(MIGRATION_RUN.SQL_TEXT, "SELECT 1")
                        .set(MIGRATION_RUN.CHUNK_SIZE, 1)
                        .set(MIGRATION_RUN.THREADS, 1)
                        .set(MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME, "public")
                        .set(MIGRATION_RUN.DRIVING_TABLE_NAME, "t")
                        .set(MIGRATION_RUN.PRIMARY_KEY_COLUMNS, new String[]{"k"})
                        .set(MIGRATION_RUN.PRIMARY_KEY_KINDS, new String[]{"bytea"})
                        .execute();
                assertThrows(DataAccessException.class, () -> ownerDsl.insertInto(MIGRATION_RUN)
                                .set(MIGRATION_RUN.LABEL, "upgrade-ordered-five-" + UUID.randomUUID())
                                .set(MIGRATION_RUN.SQL_TEXT, "SELECT 1")
                                .set(MIGRATION_RUN.CHUNK_SIZE, 1)
                                .set(MIGRATION_RUN.THREADS, 1)
                                .set(MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME, "public")
                                .set(MIGRATION_RUN.DRIVING_TABLE_NAME, "t")
                                .set(MIGRATION_RUN.CHUNK_BY, ChunkingStrategy.ordered_key)
                                .set(MIGRATION_RUN.ORDERED_KEY_INDEX, "ordered_idx")
                                .set(MIGRATION_RUN.ORDERED_KEY_COLUMNS,
                                        new String[]{"k1", "k2", "k3", "k4", "k5"})
                                .set(MIGRATION_RUN.ORDERED_KEY_KINDS,
                                        new String[]{"bigint", "bigint", "bigint", "bigint", "bigint"})
                                .execute(),
                        "the ordered key shape constraint rejects five columns");
                assertThrows(DataAccessException.class, () -> ownerDsl.insertInto(MIGRATION_RUN)
                                .set(MIGRATION_RUN.LABEL, "upgrade-primary-five-" + UUID.randomUUID())
                                .set(MIGRATION_RUN.SQL_TEXT, "SELECT 1")
                                .set(MIGRATION_RUN.CHUNK_SIZE, 1)
                                .set(MIGRATION_RUN.THREADS, 1)
                                .set(MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME, "public")
                                .set(MIGRATION_RUN.DRIVING_TABLE_NAME, "t")
                                .set(MIGRATION_RUN.PRIMARY_KEY_COLUMNS,
                                        new String[]{"k1", "k2", "k3", "k4", "k5"})
                                .set(MIGRATION_RUN.PRIMARY_KEY_KINDS,
                                        new String[]{"bigint", "bigint", "bigint", "bigint", "bigint"})
                                .execute(),
                        "the primary key shape constraint rejects five columns");
            } finally {
                ownerDsl.deleteFrom(MIGRATION_RUN)
                        .where(MIGRATION_RUN.LABEL.in(orderedLabel, primaryLabel))
                        .execute();
            }
        } catch (SQLException failure) {
            throw new AssertionError("upgrade owner connection failed", failure);
        }
    }

    /**
     * A partition-wise run that failed part way on the previous release, with its
     * leaf terminals stored in the four-attribute key, resumes after the upgrade:
     * the stored boundaries and terminals stay readable, and finishing the run
     * processes every row exactly once.
     */
    @Test
    void resumesARunStoppedOnThePreviousRelease() throws Exception {
        Path previousJar = previousReleaseJar().orElseThrow();
        String database = "upgrade_resume_" + UUID.randomUUID().toString().replace('-', '_');
        createDatabase(database);
        try {
            try (Connection admin = openAdminConnection(database)) {
                PostgresTestBase.prepareScratchDatabaseForChangelog(admin, database, true);
            }

            try (Connection owner = openOwnerConnection(database)) {
                try (URLClassLoader previous = new URLClassLoader(
                        new URL[]{previousJar.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
                    PostgresTestBase.applyChangelog(owner, new ClassLoaderResourceAccessor(previous));
                }
                long previousAttributes = keyAttributes(owner);
                assertTrue(previousAttributes == 4 || previousAttributes == 5,
                        "the previous release has a four- or five-array key: " + previousAttributes);
                seedPartitionedSource(owner);

                String label = "upgrade-resume-" + UUID.randomUUID();
                try (Connection caller = openTestConnection(database);
                     Statement statement = caller.createStatement()) {
                    SQLException failure = executePreviousRelease(owner, statement, label,
                            "UPDATE <driving_table> SET payload = CASE WHEN t.id = 3"
                                    + " THEN (t.id / (t.id - 3))::text ELSE 'x' END"
                                    + " WHERE <chunking_clause>");
                    assertNotNull(failure, "the first run fails on id 3");
                    assertEquals("22012", failure.getSQLState(), "the first run fails on id 3: " + failure.getMessage());
                }
                assertEquals(1, scalar(owner, "SELECT count(*) FROM dml_utils_data.migration_boundary"
                        + " WHERE completed_at IS NOT NULL"), "one chunk completed before the failure");
                assertEquals(2, scalar(owner, "SELECT count(*) FROM dml_utils_data.migration_run_leaf"
                                + " WHERE (terminal_boundary_id).bigint_values IS NOT NULL"),
                        "both leaves stored a terminal key");
                long runId = scalar(owner, "SELECT run_id FROM dml_utils_data.migration_run"
                        + " WHERE label = '" + label + "'");

                PostgresTestBase.applyChangelog(owner, new ClassLoaderResourceAccessor());
                assertEquals(5, keyAttributes(owner), "the current key has the bytea attribute");
                long completedBeforeResume = scalar(owner,
                        "SELECT count(*) FROM dml_utils_data.migration_boundary AS b"
                                + " WHERE b.run_id = " + runId
                                + "   AND b.completed_at IS NOT NULL"
                                + "   AND EXISTS (SELECT 1 FROM dml_utils_data.migration_boundary AS next"
                                + "               WHERE next.run_id = b.run_id"
                                + "                 AND next.boundary_no = b.boundary_no + 1)");
                assertTrue(completedBeforeResume >= 1,
                        "the previous release completed at least one chunk start");
                long rowsBeforeResume = scalar(owner,
                        "SELECT coalesce(sum(b.rows_affected), 0)::bigint"
                                + " FROM dml_utils_data.migration_boundary AS b"
                                + " WHERE b.run_id = " + runId
                                + "   AND b.completed_at IS NOT NULL"
                                + "   AND EXISTS (SELECT 1 FROM dml_utils_data.migration_boundary AS next"
                                + "               WHERE next.run_id = b.run_id"
                                + "                 AND next.boundary_no = b.boundary_no + 1)");
                long shardRowsBeforeResume = scalar(owner,
                        "SELECT count(*) FROM dml_utils_data.migration_run_worker_progress"
                                + " WHERE run_id = " + runId);
                if (shardRowsBeforeResume > 0) {
                    // A previous release that already uses the sharded progress
                    // protocol must have agreed with its completed boundaries
                    // before the upgrade; an older release had no shard rows and
                    // relied on the boundary-derived read fallback below.
                    assertEquals(completedBeforeResume, scalar(owner,
                                    "SELECT coalesce(sum(completed_chunks), 0)::bigint"
                                            + " FROM dml_utils_data.migration_run_worker_progress"
                                            + " WHERE run_id = " + runId),
                            "previous-release progress shards agree with completed boundaries");
                    assertEquals(rowsBeforeResume, scalar(owner,
                                    "SELECT coalesce(sum(rows_affected), 0)::bigint"
                                            + " FROM dml_utils_data.migration_run_worker_progress"
                                            + " WHERE run_id = " + runId),
                            "previous-release row shards agree with completed boundaries");
                }
                DSLContext upgradedOwner = DSL.using(owner, SQLDialect.POSTGRES);
                var progressBefore = Routines.migrationRunProgress(
                        upgradedOwner.configuration(), runId).getFirst();
                assertEquals(completedBeforeResume, progressBefore.getCompletedChunks(),
                        "upgraded progress reports completed chunks matching boundaries");
                assertEquals(rowsBeforeResume, progressBefore.getTotalRowsAffected(),
                        "upgraded progress reports rows matching completed boundaries");
                assertEquals(completedBeforeResume, Routines.migrationRunSummary(
                                        upgradedOwner.configuration(), label).getFirst()
                                .getTotalChunksCompleted(),
                        "upgraded summary reports completed chunks matching boundaries");
                assertEquals(2, scalar(owner, "SELECT count(*) FROM dml_utils_data.migration_run_leaf"
                                + " WHERE (terminal_boundary_id).bigint_values IS NOT NULL"
                                + " AND (terminal_boundary_id).bytea_values IS NULL"),
                        "stored terminal keys still read, with no bytea array");

                assertEquals(3, scalar(owner, "SELECT (terminal_boundary_id).bigint_values[1]"
                                + " FROM dml_utils_data.migration_run_leaf"
                                + " WHERE run_id = " + runId + " AND leaf_ordinal = 1"),
                        "the first leaf terminal stored by the previous release is readable");
                assertEquals(6, scalar(owner, "SELECT (terminal_boundary_id).bigint_values[1]"
                                + " FROM dml_utils_data.migration_run_leaf"
                                + " WHERE run_id = " + runId + " AND leaf_ordinal = 2"),
                        "the second leaf terminal stored by the previous release is readable");
                try (Connection caller = openTestConnection(database)) {
                    DSLContext callerDsl = DSL.using(caller, SQLDialect.POSTGRES);
                    Routines.setMigrationRunSqlText(callerDsl.configuration(), label,
                            "UPDATE <driving_table> SET payload = coalesce(payload, '') || 'x'"
                                    + " WHERE <chunking_clause>");
                    Routines.runMigrationChunks(callerDsl.configuration(),
                            "UPDATE <driving_table> SET payload = coalesce(payload, '') || 'x'"
                                    + " WHERE <chunking_clause>",
                            "public", "upg_src", label, 2, 1, "t",
                            ChunkingStrategy.primary_key, 1, 0, null, true, 3, 1000, true);
                }
                assertEquals(6, scalar(owner, "SELECT count(*) FROM public.upg_src WHERE payload = 'x'"),
                        "every row is processed exactly once across the upgrade");
                long completedAfter = scalar(owner,
                        "SELECT count(*) FROM dml_utils_data.migration_boundary AS b"
                                + " WHERE b.run_id = " + runId
                                + "   AND b.completed_at IS NOT NULL"
                                + "   AND EXISTS (SELECT 1 FROM dml_utils_data.migration_boundary AS next"
                                + "               WHERE next.run_id = b.run_id"
                                + "                 AND next.boundary_no = b.boundary_no + 1)");
                long rowsAfter = scalar(owner,
                        "SELECT coalesce(sum(b.rows_affected), 0)::bigint"
                                + " FROM dml_utils_data.migration_boundary AS b"
                                + " WHERE b.run_id = " + runId
                                + "   AND b.completed_at IS NOT NULL"
                                + "   AND EXISTS (SELECT 1 FROM dml_utils_data.migration_boundary AS next"
                                + "               WHERE next.run_id = b.run_id"
                                + "                 AND next.boundary_no = b.boundary_no + 1)");
                assertEquals(1, DSL.using(owner, SQLDialect.POSTGRES).fetchCount(MIGRATION_RUN,
                                MIGRATION_RUN.RUN_ID.eq(runId)
                                        .and(MIGRATION_RUN.COMPLETED_AT.isNotNull())
                                        .and(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED
                                                .eq(MIGRATION_RUN.TOTAL_CHUNKS))
                                        .and(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED
                                                .eq(completedAfter))
                                        .and(MIGRATION_RUN.TOTAL_ROWS_AFFECTED
                                                .eq(rowsAfter))),
                        "the resumed run completes with exact boundary-derived totals");
                DSLContext finalOwnerDsl = DSL.using(owner, SQLDialect.POSTGRES);
                var progressAfter = Routines.migrationRunProgress(
                        finalOwnerDsl.configuration(), runId).getFirst();
                assertEquals(completedAfter, progressAfter.getCompletedChunks(),
                        "finalized progress reports every completed chunk");
                assertEquals(rowsAfter, progressAfter.getTotalRowsAffected(),
                        "finalized progress reports every completed row");
                assertEquals(completedAfter, Routines.migrationRunSummary(
                                        finalOwnerDsl.configuration(), label).getFirst()
                                .getTotalChunksCompleted(),
                        "finalized summary reports every completed chunk");
                assertEquals(1, scalar(owner,
                                "SELECT count(*) FROM dml_utils_data.migration_run_worker_progress"
                                        + " WHERE run_id = " + runId),
                        "finalization leaves exactly one reconciliation shard");
                assertEquals(1, scalar(owner,
                                "SELECT count(*) FROM dml_utils_data.migration_run_worker_progress"
                                        + " WHERE run_id = " + runId
                                        + "   AND worker_pid = 0"
                                        + "   AND completed_chunks = " + completedAfter
                                        + "   AND rows_affected = " + rowsAfter),
                        "the reconciliation shard carries the exact boundary totals");
            }
        } finally {
            dropDatabase(database);
        }
    }
}
