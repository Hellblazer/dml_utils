package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.testing.ChangelogTestSupport;
import io.github.eyupmiduck.changelogvalidator.testing.ProjectProfile;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.MigrationRunProgressRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.MigrationRunSummaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationBoundaryRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationRunWorkerProgressRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.resource.ResourceAccessor;
import org.jooq.DSLContext;
import org.jooq.JSON;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRunWorkerProgress.MIGRATION_RUN_WORKER_PROGRESS;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestCompositeMixed.TEST_COMPOSITE_MIXED;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestOrderedKey.TEST_ORDERED_KEY;
import static org.junit.jupiter.api.Assertions.*;

/**
 * dml_utils' PostgreSQL test base: the shared
 * {@link io.github.eyupmiduck.changelogvalidator.testing.PostgresTestBase}
 * configured for the dml_utils roles, schemas and changelog, plus the
 * dml_utils-specific fixture and run helpers.
 *
 * <p>The shared base starts one container, migrates a template database from
 * the production changelog and the dml_utils fixture changelog, and clones a
 * private database per test class as the {@code dml_utils_test} role.
 */
abstract class PostgresTestBase extends io.github.eyupmiduck.changelogvalidator.testing.PostgresTestBase {

    /**
     * The schema Liquibase keeps its tracking tables in, so they stay out of the
     * application schemas.
     */
    static final String LIQUIBASE_SCHEMA = "liquibase";
    static final String DATABASE_CHANGELOG_TABLE = "dml_utils_databasechangelog";
    static final String DATABASE_CHANGELOG_LOCK_TABLE = "dml_utils_databasechangeloglock";
    /**
     * The test-only fixture changelog (fixture tables the tests drive the
     * routines over), applied to the template database after the production
     * changelog.
     */
    static final String FIXTURES_RESOURCE = "db/changelog-fixtures/db.changelog-fixtures.xml";
    /**
     * The container configuration, shared by this base and
     * {@link BaselineUpgradeTest} so the two cannot drift (the container's
     * template database is prepared once per JVM from the first class that
     * runs, so an inconsistent configuration would be order-dependent).
     */
    static final String POSTGRES_IMAGE = "dml-utils-postgres:17-alpine";
    static final String DATABASE = "dml_utils";
    static final String OWNER_USER = "dml_utils_owner";
    static final String OWNER_PASSWORD = "dml_utils_owner";
    static final String TEST_USER = "dml_utils_test";
    static final String TEST_PASSWORD = "dml_utils_test";
    /**
     * The one container and changelog configuration, returned by this class and
     * by {@link BaselineUpgradeTest} so the two cannot drift.
     *
     * <p>The master changelog is the install changelog: ddl_utils first, then the
     * dml_utils changes, so the test database has the DDL helpers that future
     * migrations call.
     */
    static final Configuration CONFIGURATION = new Configuration(
            DATABASE, OWNER_USER, OWNER_PASSWORD, TEST_USER, TEST_PASSWORD,
            POSTGRES_IMAGE, "db/changelog-install/db.changelog-install.xml",
            DATABASE_CHANGELOG_TABLE, DATABASE_CHANGELOG_LOCK_TABLE, FIXTURES_RESOURCE,
            PostgresTestBase::installProjectExtensions);
    /**
     * The configuration for {@link BaselineUpgradeTest}. It differs from
     * {@link #CONFIGURATION} only in the master changelog: the upgrade test
     * compares dml_utils with its own previous release, so it must apply the
     * plain dml_utils changelog and not the install changelog that bundles
     * ddl_utils. Its template is still built from its own extension hook, which
     * pre-installs ddl_utils, so the roles, image, tracking tables and fixtures
     * stay shared.
     */
    static final Configuration UPGRADE_CONFIGURATION = new Configuration(
            DATABASE, OWNER_USER, OWNER_PASSWORD, TEST_USER, TEST_PASSWORD,
            POSTGRES_IMAGE, ChangelogTestSupport.MASTER_RESOURCE,
            DATABASE_CHANGELOG_TABLE, DATABASE_CHANGELOG_LOCK_TABLE, FIXTURES_RESOURCE,
            PostgresTestBase::installProjectExtensionsAndDdlUtils);
    /**
     * The one project profile, shared by this base and every contract so a
     * schema, role or directory rename cannot drift between them. The managed
     * schemas are the application schemas; the round-trip schemas also include
     * the fixture schema and the installed ddl_utils baseline.
     *
     * <p>The round-trip/re-apply contracts use the plain production master plus
     * the staged ddl_utils changelog as a baseline; the install changelog cannot
     * be rolled back because its role-bootstrap changeset has no rollback.
     */
    static final ProjectProfile PROFILE = ProjectProfile.builder(CONFIGURATION)
            .managedSchemas("dml_utils", "dml_utils_lib", "dml_utils_data")
            .routineSchemas(TestSchemas.APPLICATION)
            .callerRole("dml_utils_caller")
            .routineRollbackDirectories(
                    "db/changelog/changes/functions-rollback",
                    "db/changelog/changes/procedures-rollback",
                    "db/changelog/changes/rollback")
            .triggerRollbackDirectories("db/changelog/changes/triggers-rollback")
            .roundTripSchemas("dml_utils", "dml_utils_lib", "dml_utils_data",
                    "dml_utils_fixtures", "ddl_utils", "ddl_utils_lib")
            .baselineChangelogs("db/changelog-install/ddl-utils/db/changelog/db.changelog-master.xml")
            .build();
    /**
     * The profile for the previous-release upgrade test: the plain dml_utils
     * master (not the install changelog) so it compares dml_utils with its own
     * previous release. Its extension hook pre-installs ddl_utils.
     */
    static final ProjectProfile UPGRADE_PROFILE = ProjectProfile.builder(UPGRADE_CONFIGURATION)
            .managedSchemas("dml_utils", "dml_utils_lib", "dml_utils_data")
            .routineSchemas(TestSchemas.APPLICATION)
            .callerRole("dml_utils_caller")
            .build();
    private static final Pattern VACUUM_TUPLES = Pattern.compile(
            "tuples: (\\d+) removed, (\\d+) remain, (\\d+) are dead but not yet removable");

    /**
     * Installs the extensions the changelog's routines need into a database,
     * and grants the roles they require. Shared with
     * {@link BaselineUpgradeTest}, whose scratch database needs the same
     * extensions before the changelog runs.
     *
     * @param admin a superuser connection to the target database
     * @throws SQLException if the extensions cannot be installed
     */
    static void installProjectExtensions(Connection admin) throws SQLException {
        try (java.sql.Statement statement = admin.createStatement()) {
            // plpgsql_check for static analysis; pg_background for the chunking
            // routines, which declare its types, so the extension must exist
            // when Liquibase creates them.
            statement.execute("CREATE EXTENSION IF NOT EXISTS plpgsql_check");
            statement.execute("CREATE EXTENSION IF NOT EXISTS pg_background");
            // pg_background grants no access to PUBLIC; grant its role to the
            // owner and test roles (membership is cluster-wide).
            statement.execute("GRANT pgbackground_role TO " + OWNER_USER);
            statement.execute("GRANT pgbackground_role TO " + TEST_USER);
            // postgres_fdw lets the leaf-enumeration test attach a foreign-table
            // partition, which has no heap and must be rejected. The test creates
            // and drops the placeholder server itself.
            statement.execute("CREATE EXTENSION IF NOT EXISTS postgres_fdw");
            statement.execute("GRANT USAGE ON FOREIGN DATA WRAPPER postgres_fdw TO " + OWNER_USER);
            // ddl_utils is installed alongside dml_utils; its grants target
            // ddl_utils_caller, so create the role and let the dml_utils roles
            // call the DDL helpers.
            statement.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles "
                    + "WHERE rolname = 'ddl_utils_caller') THEN CREATE ROLE ddl_utils_caller; END IF; END $$;");
            statement.execute("GRANT ddl_utils_caller TO " + OWNER_USER);
            statement.execute("GRANT ddl_utils_caller TO " + TEST_USER);
        }
    }

    /**
     * Installs the staged ddl_utils changelog into the given database as a
     * superuser. The normal test template uses the install changelog, which
     * already includes ddl_utils; the upgrade test applies the previous release
     * first, so it installs ddl_utils separately so the current changelog can
     * call its helpers.
     *
     * @param admin a superuser connection to the target database
     * @throws SQLException if the changelog cannot be applied
     */
    static void installDdlUtils(Connection admin) throws SQLException {
        try (java.sql.Statement statement = admin.createStatement()) {
            // The image creates the liquibase schema for the dml_utils database;
            // the upgrade test's scratch database needs it too, owned by the role
            // that applies the previous release so Liquibase can create its
            // tracking table there.
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + LIQUIBASE_SCHEMA
                    + " AUTHORIZATION " + OWNER_USER);
            statement.execute("ALTER SCHEMA " + LIQUIBASE_SCHEMA + " OWNER TO " + OWNER_USER);
            statement.execute("GRANT CREATE, USAGE ON SCHEMA " + LIQUIBASE_SCHEMA
                    + " TO " + OWNER_USER);
        }
        try {
            // Liquibase's Database.close() closes the underlying connection. The
            // admin connection is caller-owned and shared by several setup steps, so
            // wrap it in a delegate whose close() is a no-op.
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(
                            new JdbcConnection(closeIgnoring(admin)));
            database.setDefaultSchemaName("public");
            database.setLiquibaseSchemaName(LIQUIBASE_SCHEMA);
            database.setDatabaseChangeLogTableName("ddl_utils_databasechangelog");
            database.setDatabaseChangeLogLockTableName("ddl_utils_databasechangeloglock");
            try {
                new Liquibase(
                        "db/changelog-install/ddl-utils/db/changelog/db.changelog-master.xml",
                        new ClassLoaderResourceAccessor(),
                        database).update();
            } finally {
                database.close();
            }
        } catch (Exception error) {
            throw new SQLException("could not install ddl_utils", error);
        }
    }


    /**
     * Installs the extensions and grants the template and upgrade scratch
     * databases need: the image's extensions and role grants, then the staged
     * ddl_utils changelog, so the upgrade test's plain dml_utils changelog can
     * call the DDL helpers.
     *
     * @param admin a superuser connection to the target database
     * @throws SQLException if an installation step fails
     */
    static void installProjectExtensionsAndDdlUtils(Connection admin) throws SQLException {
        installProjectExtensions(admin);
        installDdlUtils(admin);
    }

    /**
     * Applies the project master changelog to the given owner connection.
     *
     * @param owner    the owner connection
     * @param accessor the resource accessor holding the changelog
     * @throws Exception if Liquibase cannot apply the changelog
     */
    protected static void applyChangelog(Connection owner, ResourceAccessor accessor)
            throws Exception {
        Database database = DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(owner));
        database.setLiquibaseSchemaName(LIQUIBASE_SCHEMA);
        database.setDatabaseChangeLogTableName(DATABASE_CHANGELOG_TABLE);
        database.setDatabaseChangeLogLockTableName(DATABASE_CHANGELOG_LOCK_TABLE);
        new Liquibase(ChangelogTestSupport.MASTER_RESOURCE, accessor, database).update();
        // Liquibase leaves the connection in manual-commit mode; the seeding and
        // the pg_background workers need what follows to be committed.
        owner.setAutoCommit(true);
    }

    /**
     * Prepares a scratch database for a changelog run the way the upgrade and
     * precondition tests need it: the project extensions (and optionally the
     * staged ddl_utils changelog), the owner's CREATE grants and the Liquibase
     * tracking schema.
     *
     * @param admin           a superuser connection to the scratch database
     * @param database        the scratch database name
     * @param installDdlUtils whether to install ddl_utils as well
     * @throws SQLException if a setup step fails
     */
    static void prepareScratchDatabaseForChangelog(Connection admin, String database,
                                                   boolean installDdlUtils) throws SQLException {
        if (installDdlUtils) {
            installProjectExtensionsAndDdlUtils(admin);
        } else {
            installProjectExtensions(admin);
        }
        try (Statement statement = admin.createStatement()) {
            statement.execute("GRANT CREATE ON DATABASE \"" + database + "\" TO " + OWNER_USER);
            statement.execute("GRANT CREATE ON SCHEMA public TO " + OWNER_USER);
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + LIQUIBASE_SCHEMA
                    + " AUTHORIZATION " + OWNER_USER);
        }
    }

    /**
     * A synthetic uuid for the uuid-key fixtures, with the given value in its
     * final twelve digits. Shared so every test builds the same values.
     *
     * @param n the trailing value; it must be non-negative
     * @return the synthetic uuid
     * @throws IllegalArgumentException if {@code n} is negative (the formatted
     *                                  literal would not be a valid uuid)
     */
    protected static UUID uuid(int n) {
        if (n < 0) {
            throw new IllegalArgumentException("uuid() trailing value must not be negative: " + n);
        }
        return UUID.fromString(
                String.format(Locale.ROOT, "00000000-0000-0000-0000-%012d", n));
    }

    /**
     * A synthetic timestamptz {@code second} seconds after 2026-01-01T00:00:00Z,
     * for the ordered-key fixtures. Built arithmetically, so any count (including
     * 60+, or negative) yields a valid instant instead of an unparseable literal.
     *
     * @param second seconds after the fixture epoch
     * @return the synthetic instant
     */
    protected static OffsetDateTime timestamp(int second) {
        return OffsetDateTime.parse("2026-01-01T00:00:00Z").plusSeconds(second);
    }

    /**
     * Sets {@code standard_conforming_strings = off} on a session. PostgreSQL 19
     * removed non-standard string literals and rejects the setting, so only on a
     * 19 or newer server is a failure tolerated (there is nothing to be
     * independent of, and the session is left as it is); on an older server a
     * failed SET is a test failure, not a quietly weaker test.
     *
     * @param session a session on an autocommit connection
     * @return {@code true} when the setting took effect, {@code false} on a
     * server that no longer supports it
     */
    protected static boolean tryDisableStandardConformingStrings(DSLContext session) {
        try {
            session.execute("SET standard_conforming_strings = off");
            return true;
        } catch (DataAccessException unsupported) {
            int major = Integer.parseInt(
                    session.fetchOne("SHOW server_version_num").get(0, String.class)) / 10000;
            if (major < 19) {
                throw unsupported;
            }
            return false;
        }
    }

    /**
     * Returns the default bigint fixture's schema name.
     *
     * @return the schema name
     */
    protected static String schema() {
        return schema(TEST_BIGINT);
    }

    /**
     * Returns the default bigint fixture's table name.
     *
     * @return the table name
     */
    protected static String name() {
        return name(TEST_BIGINT);
    }

    /**
     * Splits an SQL script into statements on top-level semicolons, respecting
     * quoting and comments; see {@link SqlStatements#split(String)}.
     * Used by the tests that execute changelog or example scripts, so a
     * semicolon inside a literal or a function body cannot corrupt a statement.
     *
     * @param script the SQL script
     * @return the statements, in order
     */
    protected static List<String> splitStatements(String script) {
        return SqlStatements.split(script);
    }

    /**
     * Asserts the two position-aligned parts of a {@code (timestamptz, bigint)}
     * boundary key.
     *
     * @param boundary the boundary row
     * @param second   the expected timestamp, in seconds after the fixture epoch
     * @param id       the expected bigint tiebreaker
     */
    protected static void assertTimestamptzBigint(MigrationBoundaryRecord boundary, int second,
                                                  long id) {
        assertEquals(timestamp(second).toInstant(),
                boundary.getBoundaryId().getTimestamptzValues()[0].toInstant(),
                "timestamptz position");
        assertEquals(id, boundary.getBoundaryId().getBigintValues()[1].longValue(),
                "bigint position");
    }

    /**
     * Returns a sorted copy of the values.
     *
     * @param values the values to sort
     * @return the sorted copy
     */
    protected static List<String> sorted(List<String> values) {
        List<String> copy = new ArrayList<>(values);
        Collections.sort(copy);
        return copy;
    }

    /**
     * Grants the test harness its extra setup privileges after the template
     * database is migrated.
     *
     * <p>The production changelog deliberately gives {@code dml_utils_caller}
     * read-only metadata access and delegates writes to owner-owned helpers. The
     * test role still needs direct metadata writes for fixture setup and
     * assertions, and needs the caller's application-table privileges so it can
     * exercise the invoker-owned chunk path. These are test-only grants: they are
     * applied per test database as the owner, not by the production changelog.
     */
    @BeforeEach
    void grantTestHarnessPrivileges() throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE"
                    + " ON dml_utils_data.migration_run TO dml_utils_test");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE"
                    + " ON dml_utils_data.migration_boundary TO dml_utils_test");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE"
                    + " ON dml_utils_data.migration_error TO dml_utils_test");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE"
                    + " ON dml_utils_data.migration_run_leaf TO dml_utils_test");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE"
                    + " ON dml_utils_data.migration_run_worker_progress TO dml_utils_test");

            statement.execute("GRANT USAGE ON SCHEMA dml_utils_fixtures TO dml_utils_caller");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE"
                    + " ON ALL TABLES IN SCHEMA dml_utils_fixtures TO dml_utils_caller");
        }
    }

    @Override
    protected ProjectProfile projectProfile() {
        return PROFILE;
    }

    /**
     * Reads the top-level plan node type from an {@code EXPLAIN (FORMAT JSON)}
     * document, so plan-content tests assert a statement's shape without
     * duplicating the json path.
     *
     * @param plan the {@code EXPLAIN (FORMAT JSON)} document
     * @return the plan's {@code Node Type}
     */
    protected String planNodeType(JSON plan) {
        return dsl.select(DSL.jsonGetAttributeAsText(
                        DSL.jsonGetAttribute(DSL.jsonGetElement(plan, 0), "Plan"),
                        "Node Type"))
                .fetchOne(0, String.class);
    }

    /**
     * Inserts one row per id into {@code dml_utils_fixtures.test_bigint}, the
     * single-bigint-key fixture the routines are driven over.
     *
     * @param ids the primary-key values to insert
     */
    protected void seedBigint(long... ids) {
        if (ids.length == 0) {
            return;
        }
        var insert = dsl.insertInto(TEST_BIGINT, TEST_BIGINT.ID);
        for (long id : ids) {
            insert = insert.values(id);
        }
        insert.execute();
    }

    /**
     * Seeds the five-row ordered-key fixture: timestamps repeat in pairs, so
     * the bigint column is the tiebreaker.
     */
    protected void seedOrderedKey() {
        seedOrderedKey(5);
    }

    /**
     * Seeds the ordered-key fixture with a chosen number of rows.
     *
     * @param rows the row count
     */
    protected void seedOrderedKey(int rows) {
        for (int i = 1; i <= rows; i++) {
            dsl.insertInto(TEST_ORDERED_KEY,
                            TEST_ORDERED_KEY.ID, TEST_ORDERED_KEY.CREATED_AT,
                            TEST_ORDERED_KEY.EXTERNAL_ID, TEST_ORDERED_KEY.LABEL,
                            TEST_ORDERED_KEY.COLLATED_LABEL, TEST_ORDERED_KEY.NUMERIC_KEY)
                    .values((long) i, timestamp((i + 1) / 2), uuid(i), "k" + i, "k" + i,
                            BigDecimal.valueOf(i))
                    .execute();
        }
    }

    /**
     * A per-invocation unique run label: {@code prefix-UUID}, so tests never
     * collide on the one-active-run-per-label rule regardless of order.
     *
     * @param prefix a short descriptive prefix
     * @return a unique label
     */
    protected String uniqueLabel(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    /**
     * Returns the id of the run for a label.
     *
     * @param label the run label
     * @return the run id
     */
    protected long runId(String label) {
        Long id = dsl.fetchValue(MIGRATION_RUN.RUN_ID, MIGRATION_RUN.LABEL.eq(label));
        if (id == null) {
            throw new IllegalStateException("no migration run with label " + label);
        }
        return id;
    }

    /**
     * Returns the run's total chunk count.
     *
     * @param runId the run id
     * @return the total chunk count
     */
    protected long totalChunks(long runId) {
        Long total = dsl.fetchValue(MIGRATION_RUN.TOTAL_CHUNKS, MIGRATION_RUN.RUN_ID.eq(runId));
        if (total == null) {
            throw new IllegalStateException("no migration run with id " + runId);
        }
        return total;
    }

    /**
     * Returns the run's completed chunk count.
     *
     * @param runId the run id
     * @return the completed chunk count
     */
    protected long totalChunksCompleted(long runId) {
        Long completed = dsl.fetchValue(MIGRATION_RUN.TOTAL_CHUNKS_COMPLETED,
                MIGRATION_RUN.RUN_ID.eq(runId));
        if (completed == null) {
            throw new IllegalStateException("no migration run with id " + runId);
        }
        return completed;
    }

    /**
     * Computes the run's boundary-derived progress totals in one pass over its
     * boundaries.
     *
     * @param runId the run id
     * @return the boundary progress totals
     */
    protected BoundaryProgress boundaryProgress(long runId) {
        List<MigrationBoundaryRecord> rows = boundaries(runId);
        Set<Long> boundaryNumbers = new HashSet<>();
        for (MigrationBoundaryRecord boundary : rows) {
            boundaryNumbers.add(boundary.getBoundaryNo());
        }
        long chunkStarts = 0;
        long completedChunkStarts = 0;
        long completedRows = 0;
        long pendingChunkStarts = 0;
        for (MigrationBoundaryRecord boundary : rows) {
            if (!boundaryNumbers.contains(boundary.getBoundaryNo() + 1)) {
                continue;
            }
            chunkStarts++;
            if (boundary.getCompletedAt() != null) {
                completedChunkStarts++;
                if (boundary.getRowsAffected() != null) {
                    completedRows += boundary.getRowsAffected();
                }
            } else if (boundary.getCancelledAt() == null) {
                pendingChunkStarts++;
            }
        }
        return new BoundaryProgress(chunkStarts, completedChunkStarts,
                completedRows, pendingChunkStarts);
    }

    /**
     * Counts the run's authoritative completed chunk starts: boundaries with
     * {@code completed_at} set that have a following boundary (the terminal
     * high-water boundary has none and is not a chunk).
     *
     * @param runId the run id
     * @return the completed chunk-start count
     */
    protected long completedChunkStarts(long runId) {
        return boundaryProgress(runId).completedChunkStarts();
    }

    /**
     * Sums the rows affected over the run's authoritative completed chunk
     * starts.
     *
     * @param runId the run id
     * @return the completed chunk-start rows-affected total
     */
    protected long completedChunkStartRows(long runId) {
        return boundaryProgress(runId).completedRows();
    }

    /**
     * Reads the single progress row for a run.
     *
     * @param runId the run id
     * @return the progress row
     */
    protected MigrationRunProgressRecord runProgress(long runId) {
        return io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                .migrationRunProgress(dsl.configuration(), runId).getFirst();
    }

    /**
     * Makes a direct call to complete_migration_boundary on a test connection.
     *
     * @param connection   the worker session
     * @param runId        the run id
     * @param boundaryNo   the boundary number
     * @param rowsAffected the row count
     */
    protected void completeBoundaryOn(Connection connection, long runId,
                                      long boundaryNo, long rowsAffected) {
        DSLContext context = DSL.using(connection, SQLDialect.POSTGRES);
        Routines.completeMigrationBoundary(context.configuration(), runId, boundaryNo,
                OffsetDateTime.now(), rowsAffected);
    }

    /**
     * Returns one shard's completed-chunk count, failing when the shard row is
     * missing.
     *
     * @param runId     the run id
     * @param workerPid the worker shard key
     * @return the shard's completed-chunk count
     */
    protected long shardCompletedChunks(long runId, int workerPid) {
        return shardFieldValue(runId, workerPid, true);
    }

    /**
     * Returns one shard's rows-affected total, failing when the shard row is
     * missing.
     *
     * @param runId     the run id
     * @param workerPid the worker shard key
     * @return the shard's rows-affected total
     */
    protected long shardRowsAffected(long runId, int workerPid) {
        return shardFieldValue(runId, workerPid, false);
    }

    private long shardFieldValue(long runId, int workerPid, boolean completedChunks) {
        var field = completedChunks
                ? MIGRATION_RUN_WORKER_PROGRESS.COMPLETED_CHUNKS
                : MIGRATION_RUN_WORKER_PROGRESS.ROWS_AFFECTED;
        Long value = dsl.select(field)
                .from(MIGRATION_RUN_WORKER_PROGRESS)
                .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                .and(MIGRATION_RUN_WORKER_PROGRESS.WORKER_PID.eq(workerPid))
                .fetchOne(field);
        assertNotNull(value, () -> "missing progress shard for run " + runId
                + " and worker " + workerPid);
        return value;
    }

    /**
     * Returns the summed progress-shard counters for a run and whether the
     * reserved reconciliation/baseline shard is present.
     *
     * @param runId the run id
     * @return the shard totals
     */
    protected ShardTotals shardTotals(long runId) {
        List<MigrationRunWorkerProgressRecord> shards = dsl.selectFrom(
                        MIGRATION_RUN_WORKER_PROGRESS)
                .where(MIGRATION_RUN_WORKER_PROGRESS.RUN_ID.eq(runId))
                .fetch();
        boolean hasBaseline = false;
        long completedChunks = 0;
        long rowsAffected = 0;
        for (MigrationRunWorkerProgressRecord shard : shards) {
            if (shard.getWorkerPid() == 0) {
                hasBaseline = true;
            }
            completedChunks += shard.getCompletedChunks();
            rowsAffected += shard.getRowsAffected();
        }
        return new ShardTotals(hasBaseline, completedChunks, rowsAffected, shards.size());
    }

    /**
     * Counts the run's completed boundaries.
     *
     * @param runId the run id
     * @return the number of boundaries with {@code completed_at} set
     */
    protected int completedBoundaries(long runId) {
        return dsl.fetchCount(MIGRATION_BOUNDARY,
                MIGRATION_BOUNDARY.RUN_ID.eq(runId).and(MIGRATION_BOUNDARY.COMPLETED_AT.isNotNull()));
    }

    /**
     * Creates a void function over the composite fixture that appends a value to
     * each processed row's payload, so processing a row twice is observable.
     *
     * @param functionName the function name in the {@code public} schema
     * @param value        the value to append
     */
    protected void createCompositeMarkFunction(String functionName, String value) {
        // Append rather than overwrite: a row processed twice would then hold the
        // value twice, so an exact match proves each row was processed once
        // (which a plain assignment could not show). The literal is quoted by
        // DSL.inline, and the body is wrapped in a dollar-quote tag that cannot
        // occur in it, so neither quotes nor dollar-quote tags can break the body.
        String body = "UPDATE " + schema(TEST_COMPOSITE_MIXED) + "."
                + name(TEST_COMPOSITE_MIXED)
                + " SET payload = coalesce(payload, '') || " + DSL.inline(value)
                + " WHERE a = p_a AND b = p_b";
        dsl.execute("CREATE OR REPLACE FUNCTION public." + quoteIdentifier(functionName)
                + "(p_a bigint, p_b text) RETURNS void LANGUAGE sql AS "
                + dollarQuoted(body));
    }

    /**
     * Wraps a SQL body in a dollar-quote tag that does not occur in the body.
     *
     * @param body the SQL body
     * @return the dollar-quoted body
     */
    protected static String dollarQuoted(String body) {
        String tag = "$body$";
        int suffix = 0;
        while (body.contains(tag)) {
            tag = "$body" + suffix++ + "$";
        }
        return tag + body + tag;
    }

    /**
     * Returns the run's boundaries in boundary order.
     *
     * @param runId the run id
     * @return the boundary rows
     */
    protected List<MigrationBoundaryRecord> boundaries(long runId) {
        return dsl.selectFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .orderBy(MIGRATION_BOUNDARY.BOUNDARY_NO)
                .fetch();
    }

    /**
     * Reads a run row, failing with the run id when it is missing.
     *
     * @param runId the run id
     * @return the run record
     */
    protected MigrationRunRecord migrationRun(long runId) {
        MigrationRunRecord row = dsl.selectFrom(MIGRATION_RUN)
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .fetchOne();
        assertNotNull(row, () -> "no migration run " + runId);
        return row;
    }

    /**
     * Reads a run row by its label, failing when it is missing.
     *
     * @param label the run label
     * @return the run record
     */
    protected MigrationRunRecord migrationRun(String label) {
        MigrationRunRecord row = dsl.selectFrom(MIGRATION_RUN)
                .where(MIGRATION_RUN.LABEL.eq(label))
                .fetchOne();
        assertNotNull(row, () -> "no migration run for label " + label);
        return row;
    }

    /**
     * Reads the single summary row for a label.
     *
     * @param label the run label
     * @return the summary row
     */
    protected MigrationRunSummaryRecord runSummary(String label) {
        List<MigrationRunSummaryRecord> summaries =
                io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                        .migrationRunSummary(dsl.configuration(), label);
        assertEquals(1, summaries.size(), "the label has exactly one run");
        return summaries.getFirst();
    }

    /**
     * VACUUMs a fixture table as its owner and reads the tuple counts from the
     * verbose output.
     *
     * @param table the table to vacuum
     * @return the tuple counts
     * @throws SQLException if the VACUUM fails
     */
    protected VacuumReading vacuumTable(Table<?> table) throws SQLException {
        try (Connection owner = openOwnerConnection();
             Statement statement = owner.createStatement()) {
            statement.execute("VACUUM (VERBOSE) " + schema(table) + "." + name(table));
            for (SQLWarning warning = statement.getWarnings(); warning != null;
                 warning = warning.getNextWarning()) {
                Matcher matcher = VACUUM_TUPLES.matcher(warning.getMessage());
                if (warning.getMessage().contains(name(table) + "\"") && matcher.find()) {
                    return new VacuumReading(Long.parseLong(matcher.group(1)),
                            Long.parseLong(matcher.group(3)));
                }
            }
        }
        return fail("VACUUM (VERBOSE) printed no tuple counts for the driving table");
    }

    /**
     * Creates a non-partition-wise run over the bigint fixture with a label
     * derived from a prefix and a non-executed {@code SELECT 1} template.
     *
     * @param labelPrefix a short descriptive prefix
     * @param chunkSize   the chunk size
     * @return the run id
     */
    protected long populateSingleRelationWithLabelPrefix(String labelPrefix, int chunkSize) {
        return populateSingleRelation(uniqueLabel(labelPrefix), "SELECT 1", chunkSize);
    }

    /**
     * Creates a non-partition-wise run over the bigint fixture with an exact
     * label, without processing any chunk.
     *
     * @param label     the exact run label
     * @param sqlText   the chunk SQL template
     * @param chunkSize the chunk size
     * @return the run id
     */
    protected long populateSingleRelation(String label, String sqlText, int chunkSize) {
        return Routines.populateMigrationBoundaries(dsl.configuration(),
                schema(TEST_BIGINT), name(TEST_BIGINT), label, sqlText, chunkSize, 1,
                ChunkingStrategy.primary_key, "t", 0, null, false, 3, 1000, true);
    }

    /**
     * Creates a non-partition-wise run over the bigint fixture with a label
     * derived from a prefix, without processing any chunk.
     *
     * @param labelPrefix a short descriptive prefix
     * @param sqlText     the chunk SQL template
     * @param chunkSize   the chunk size
     * @return the run id
     */
    protected long populateSingleRelationWithLabelPrefix(String labelPrefix, String sqlText,
                                                         int chunkSize) {
        return populateSingleRelation(uniqueLabel(labelPrefix), sqlText, chunkSize);
    }

    /**
     * Calculates every leaf boundary of a partition-wise run and finalizes it.
     *
     * @param runId the run id
     */
    protected void calculateRun(long runId) {
        Routines.calculateMigrationRunBoundaries(dsl.configuration(), runId);
    }

    /**
     * Empties the migration metadata and the single-bigint fixture between tests.
     */
    protected void resetRunsAndBigint() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
    }

    /**
     * Executes one statement as the owner.
     *
     * @param sql the statement to run
     * @throws SQLException if the statement fails
     */
    protected void executeAsOwner(String sql) throws SQLException {
        try (Connection connection = openOwnerConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * Inserts a run for a table with a generated label and returns its id.
     *
     * @param table the driving table
     * @return the run id
     */
    protected long insertRun(Table<?> table) {
        return insertRun("test-run", table);
    }

    /**
     * Inserts a run for a table with a generated label prefix.
     *
     * @param labelPrefix the label prefix
     * @param table       the driving table
     * @return the run id
     */
    protected long insertRun(String labelPrefix, Table<?> table) {
        return insertRun(labelPrefix + "-" + UUID.randomUUID(), schema(table), name(table));
    }

    /**
     * Inserts a run with an exact label and driving-table coordinates.
     *
     * @param label      the run label
     * @param schemaName the driving table's schema
     * @param tableName  the driving table's name
     * @return the run id
     */
    protected long insertRun(String label, String schemaName, String tableName) {
        Long id = dsl.insertInto(MIGRATION_RUN)
                .columns(MIGRATION_RUN.LABEL, MIGRATION_RUN.SQL_TEXT, MIGRATION_RUN.CHUNK_SIZE,
                        MIGRATION_RUN.THREADS, MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME,
                        MIGRATION_RUN.DRIVING_TABLE_NAME)
                .values(label, "SELECT 1", 1, 1, schemaName, tableName)
                .returningResult(MIGRATION_RUN.RUN_ID)
                .fetchOne(MIGRATION_RUN.RUN_ID);
        if (id == null) {
            throw new IllegalStateException("the run insert for " + label + " returned no id");
        }
        return id;
    }

    /**
     * Counts the rows of a fixture table whose {@code payload} equals a value.
     *
     * @param table the fixture table
     * @param value the expected payload
     * @return the matching row count
     */
    protected int payloadCount(Table<?> table, String value) {
        return dsl.fetchCount(table, table.field("payload", String.class).eq(value));
    }

    /**
     * Whether the run with the given id has completed.
     *
     * @param runId the run id
     * @return {@code true} when {@code completed_at} is set
     */
    protected boolean runCompleted(long runId) {
        Boolean completed = dsl.select(MIGRATION_RUN.COMPLETED_AT.isNotNull())
                .from(MIGRATION_RUN)
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .fetchOne(MIGRATION_RUN.COMPLETED_AT.isNotNull());
        assertNotNull(completed, () -> "no migration run " + runId);
        return completed;
    }

    /**
     * Whether the run with the given label has completed.
     *
     * @param label the run label
     * @return {@code true} when {@code completed_at} is set
     */
    protected boolean runCompleted(String label) {
        Boolean completed = dsl.select(MIGRATION_RUN.COMPLETED_AT.isNotNull())
                .from(MIGRATION_RUN)
                .where(MIGRATION_RUN.LABEL.eq(label))
                .fetchOne(MIGRATION_RUN.COMPLETED_AT.isNotNull());
        assertNotNull(completed, () -> "no migration run for label " + label);
        return completed;
    }

    /**
     * Asserts the shared run-completion invariant used by end-to-end tests:
     * migration_boundary is authoritative (chunk starts are boundaries with a
     * successor; the terminal high-water boundary is not a chunk), the
     * progress shards agree with completed boundaries when a baseline shard
     * marks them trustworthy, a completed run's finalized counters equal the
     * boundary-derived totals, a completed run has no pending chunk start, and
     * an uncancelled, unpaused run with every chunk start complete has
     * completed_at set.
     *
     * @param runId the run id
     */
    protected void assertRunConsistent(long runId) {
        MigrationRunRecord run = migrationRun(runId);
        BoundaryProgress progress = boundaryProgress(runId);
        assertEquals(progress.chunkStarts(), run.getTotalChunks(),
                () -> "total_chunks must match chunk starts for run " + runId);

        ShardTotals shards = shardTotals(runId);
        if (shards.hasBaseline()) {
            assertEquals(progress.completedChunkStarts(), shards.completedChunks(),
                    () -> "progress shards must match completed chunk starts for run " + runId);
            assertEquals(progress.completedRows(), shards.rowsAffected(),
                    () -> "progress shard rows must match completed chunk rows for run " + runId);
        }

        OffsetDateTime completedAt = run.getCompletedAt();
        if (completedAt != null) {
            assertEquals(0L, progress.pendingChunkStarts(),
                    () -> "a completed run must have no pending chunk starts: " + runId);
            assertEquals(progress.completedChunkStarts(), run.getTotalChunksCompleted(),
                    () -> "a finalized run's total_chunks_completed must match completed chunk starts for run "
                            + runId);
            assertEquals(progress.completedRows(), run.getTotalRowsAffected(),
                    () -> "a finalized run's total_rows_affected must equal completed chunk rows for run "
                            + runId);
        }
        if (run.getCancelledAt() == null && run.getPausedAt() == null
                && progress.pendingChunkStarts() == 0L) {
            assertNotNull(completedAt,
                    () -> "a run with every chunk complete and no pause/cancel must complete: "
                            + runId);
        }
    }

    /**
     * Whether the run with the given id has started processing.
     *
     * @param runId the run id
     * @return {@code true} when {@code started_at} is set
     */
    protected boolean runStarted(long runId) {
        Boolean started = dsl.select(MIGRATION_RUN.STARTED_AT.isNotNull())
                .from(MIGRATION_RUN)
                .where(MIGRATION_RUN.RUN_ID.eq(runId))
                .fetchOne(MIGRATION_RUN.STARTED_AT.isNotNull());
        assertNotNull(started, () -> "no migration run " + runId);
        return started;
    }

    /**
     * Whether the boundary {@code (runId, boundaryNo)} has completed.
     *
     * @param runId      the run id
     * @param boundaryNo the boundary number
     * @return {@code true} when {@code completed_at} is set
     */
    protected boolean boundaryCompleted(long runId, long boundaryNo) {
        Boolean completed = dsl.select(MIGRATION_BOUNDARY.COMPLETED_AT.isNotNull())
                .from(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId)
                        .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(boundaryNo)))
                .fetchOne(MIGRATION_BOUNDARY.COMPLETED_AT.isNotNull());
        assertNotNull(completed,
                () -> "no migration boundary " + boundaryNo + " for run " + runId);
        return completed;
    }

    /**
     * Whether the boundary {@code (runId, boundaryNo)} has been claimed and
     * started processing.
     *
     * @param runId      the run id
     * @param boundaryNo the boundary number
     * @return {@code true} when {@code started_at} is set
     */
    protected boolean boundaryStarted(long runId, long boundaryNo) {
        Boolean started = dsl.select(MIGRATION_BOUNDARY.STARTED_AT.isNotNull())
                .from(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId)
                        .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(boundaryNo)))
                .fetchOne(MIGRATION_BOUNDARY.STARTED_AT.isNotNull());
        assertNotNull(started,
                () -> "no migration boundary " + boundaryNo + " for run " + runId);
        return started;
    }

    /**
     * Waits for the run row with the given label to exist and returns its id.
     *
     * @param label the run label
     * @return the run id
     * @throws InterruptedException if the wait is interrupted
     */
    protected long awaitRun(String label) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            Long id = dsl.fetchValue(MIGRATION_RUN.RUN_ID, MIGRATION_RUN.LABEL.eq(label));
            if (id != null) {
                return id;
            }
            Thread.sleep(25);
        }
        return org.junit.jupiter.api.Assertions.fail("run " + label + " was never created");
    }

    /**
     * Counts active worker backends of a run by their application-name prefix.
     *
     * @param runId the run id
     * @return the active worker count
     */
    protected int activeWorkers(long runId) {
        return dsl.fetchOne(
                        "SELECT count(*) FROM pg_catalog.pg_stat_activity"
                                + " WHERE backend_type = 'pg_background'"
                                + " AND datname = pg_catalog.current_database()"
                                + " AND application_name LIKE ?",
                        "dml_utils run " + runId + " worker %")
                .get(0, Integer.class);
    }

    /**
     * Waits until at least one worker of the run is present.
     *
     * @param runId the run id
     * @throws InterruptedException if the wait is interrupted
     */
    protected void awaitWorkerOfRun(long runId) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (activeWorkers(runId) > 0) {
                return;
            }
            Thread.sleep(25);
        }
        org.junit.jupiter.api.Assertions.fail("no worker appeared for run " + runId);
    }

    /**
     * Returns the pid of an active worker of the run.
     *
     * @param runId the run id
     * @return the worker backend pid
     * @throws InterruptedException if the wait is interrupted
     */
    protected int awaitWorkerPid(long runId) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            org.jooq.Record row = dsl.fetchOne(
                    "SELECT pid FROM pg_catalog.pg_stat_activity"
                            + " WHERE backend_type = 'pg_background'"
                            + " AND datname = pg_catalog.current_database()"
                            + " AND application_name LIKE ?"
                            + " AND pid <> pg_catalog.pg_backend_pid()"
                            + " ORDER BY pid LIMIT 1",
                    "dml_utils run " + runId + " worker %");
            if (row != null) {
                return row.get(0, Integer.class);
            }
            Thread.sleep(25);
        }
        return org.junit.jupiter.api.Assertions.fail(
                "worker pid for run " + runId + " never appeared");
    }

    /**
     * Counts active backends with a given pid.
     *
     * @param pid the backend pid
     * @return 1 while the backend exists, else 0
     */
    protected int activeWorkerCount(int pid) {
        return dsl.fetchOne("SELECT count(*) FROM pg_catalog.pg_stat_activity WHERE pid = ?",
                pid).get(0, Integer.class);
    }

    /**
     * Waits until no worker backend for the run remains.
     *
     * @param runId      the run id
     * @param timeoutSec maximum seconds to wait
     * @throws InterruptedException if the wait is interrupted
     */
    protected void awaitNoWorkers(long runId, int timeoutSec) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        while (activeWorkers(runId) > 0) {
            if (System.nanoTime() > deadline) {
                org.junit.jupiter.api.Assertions.fail(
                        "workers of run " + runId + " did not stop within " + timeoutSec + "s");
            }
            Thread.sleep(25);
        }
    }

    /**
     * Waits until a backend pid leaves pg_stat_activity.
     *
     * @param pid       the backend pid
     * @param timeoutMs maximum milliseconds to wait
     * @throws InterruptedException if the wait is interrupted
     */
    protected void awaitWorkerGone(int pid, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (activeWorkerCount(pid) > 0) {
            if (System.nanoTime() > deadline) {
                org.junit.jupiter.api.Assertions.fail(
                        "worker " + pid + " did not leave pg_stat_activity within "
                                + timeoutMs + "ms");
            }
            Thread.sleep(25);
        }
    }

    /**
     * Returns the active coordinator backend pid for a run label.
     *
     * @param label the run label
     * @return the coordinator backend pid
     * @throws InterruptedException if the wait is interrupted
     */
    protected int coordinatorPid(String label) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            Long runId = dsl.fetchValue(MIGRATION_RUN.RUN_ID,
                    MIGRATION_RUN.LABEL.eq(label));
            if (runId != null) {
                Long key = Routines.migrationRunProcessingLockKey(dsl.configuration(), runId);
                if (key != null) {
                    org.jooq.Record row = dsl.fetchOne(
                            "SELECT pid FROM pg_catalog.pg_locks"
                                    + " WHERE locktype = 'advisory' AND granted"
                                    + " AND objsubid = 1"
                                    + " AND database = (SELECT oid FROM pg_catalog.pg_database"
                                    + "                 WHERE datname = pg_catalog.current_database())"
                                    + " AND classid = (((?::bigint >> 32) & 4294967295::bigint)::oid)"
                                    + " AND objid = ((?::bigint & 4294967295::bigint)::oid)"
                                    + " AND pid <> pg_catalog.pg_backend_pid()"
                                    + " LIMIT 1",
                            key, key);
                    if (row != null) {
                        return row.get(0, Integer.class);
                    }
                }
            }
            Thread.sleep(25);
        }
        return org.junit.jupiter.api.Assertions.fail(
                "no active coordinator for label " + label);
    }

    /**
     * Returns whether any backend holds the run's session processing lock.
     *
     * @param runId the run id
     * @return true when the lock is held
     */
    protected boolean processingLockHeld(long runId) {
        Long key = Routines.migrationRunProcessingLockKey(dsl.configuration(), runId);
        return key != null && advisoryLockHeld(key);
    }

    /**
     * Returns whether any session holds a granted bigint advisory lock.
     *
     * @param key the advisory lock key
     * @return true when the lock is held
     */
    protected boolean advisoryLockHeld(long key) {
        return Boolean.TRUE.equals(dsl.fetchOne(
                "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_locks"
                        + " WHERE locktype = 'advisory' AND granted"
                        + " AND objsubid = 1"
                        + " AND database = (SELECT oid FROM pg_catalog.pg_database"
                        + "                 WHERE datname = pg_catalog.current_database())"
                        + " AND classid = (((?::bigint >> 32) & 4294967295::bigint)::oid)"
                        + " AND objid = ((?::bigint & 4294967295::bigint)::oid))",
                key, key).get(0, Boolean.class));
    }

    /**
     * Waits until a granted bigint advisory lock is held by some session.
     *
     * @param key the advisory lock key
     * @throws InterruptedException if the wait is interrupted
     */
    protected void awaitAdvisoryLockHeld(long key) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (advisoryLockHeld(key)) {
                return;
            }
            Thread.sleep(25);
        }
        org.junit.jupiter.api.Assertions.fail("advisory lock " + key + " was never acquired");
    }

    /**
     * Waits until no backend holds the run's processing lock.
     *
     * @param runId the run id
     * @throws InterruptedException if the wait is interrupted
     */
    protected void awaitProcessingLockReleased(long runId) throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (!processingLockHeld(runId)) {
                return;
            }
            Thread.sleep(25);
        }
        org.junit.jupiter.api.Assertions.fail(
                "processing lock for run " + runId + " was not released");
    }

    /**
     * Counts sessions in this database waiting on a two-int advisory lock key.
     *
     * @param lockKey    the advisory lock class id
     * @param secondKey  the advisory lock object id
     * @return the waiter count
     */
    protected int countAdvisoryLockWaiters(int lockKey, int secondKey) {
        return dsl.fetchOne(
                "SELECT count(*) FROM pg_catalog.pg_locks"
                        + " WHERE locktype = 'advisory' AND NOT granted"
                        + " AND objsubid = 2"
                        + " AND database = (SELECT oid FROM pg_catalog.pg_database"
                        + "                 WHERE datname = pg_catalog.current_database())"
                        + " AND classid = ? AND objid = ?",
                lockKey, secondKey).get(0, Integer.class);
    }

    /**
     * Waits until at least the expected number of sessions in this database wait
     * on a two-int advisory lock key.
     *
     * @param lockKey   the advisory lock class id
     * @param secondKey the advisory lock object id
     * @param expected  the expected waiter count
     * @throws InterruptedException if the wait is interrupted
     */
    protected void awaitAdvisoryWaiters(int lockKey, int secondKey, int expected)
            throws InterruptedException {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (countAdvisoryLockWaiters(lockKey, secondKey) >= expected) {
                return;
            }
            Thread.sleep(25);
        }
        org.junit.jupiter.api.Assertions.fail(
                "expected " + expected + " waiters on advisory lock "
                        + lockKey + ", " + secondKey);
    }

    /**
     * Terminates a backend as the test role.
     *
     * @param pid the target backend pid
     * @return whether the signal was sent
     */
    protected boolean terminateBackend(int pid) {
        return Boolean.TRUE.equals(dsl.fetchOne(
                "SELECT pg_catalog.pg_terminate_backend(?)", pid).get(0, Boolean.class));
    }

    /**
     * Returns the current database clock timestamp.
     *
     * @return the timestamp
     */
    protected OffsetDateTime dbClock() {
        return dsl.fetchOne("SELECT pg_catalog.clock_timestamp()")
                .get(0, OffsetDateTime.class);
    }

    /**
     * Starts a jOOQ call on a fresh connection in a background thread.
     *
     * @param call the top-level call, invoked with a context on the fresh connection
     * @return a future that completes when the call returns
     */
    protected CompletableFuture<Void> startCallAsync(Consumer<DSLContext> call) {
        return CompletableFuture.runAsync(() -> {
            try (Connection connection = openTestConnection()) {
                call.accept(DSL.using(connection, SQLDialect.POSTGRES));
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        });
    }

    /**
     * Best-effort cleanup for an asynchronous CALL: cancels the run if it is
     * still active, then waits for the future to finish.
     *
     * @param label the run label, or null to skip cancellation
     * @param call  the asynchronous CALL, possibly null
     */
    protected void cleanUpRunCall(String label, CompletableFuture<Void> call) {
        if (call == null) {
            return;
        }
        if (!call.isDone() && label != null) {
            try {
                io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.cancelMigrationRun(
                        dsl.configuration(), label);
            } catch (RuntimeException ignored) {
                // Best effort cleanup.
            }
        }
        try {
            call.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            call.cancel(true);
        } catch (java.util.concurrent.TimeoutException timeout) {
            if (label != null) {
                try {
                    io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.cancelMigrationRun(
                            dsl.configuration(), label);
                } catch (RuntimeException ignoredCancel) {
                    // Best effort cleanup.
                }
            }
            call.cancel(true);
        } catch (Exception ignored) {
            call.cancel(true);
        }
    }

    /**
     * Runs every cleanup action even when one fails. A cleanup failure is
     * suppressed on the primary test failure when there is one; otherwise the
     * first cleanup failure is thrown with later failures suppressed.
     *
     * @param primaryFailure the failure already being unwound, or null
     * @param cleanups       the cleanup actions
     * @throws Exception if a cleanup fails and there is no primary failure
     */
    protected static void runCleanups(Throwable primaryFailure, CleanupAction... cleanups)
            throws Exception {
        Throwable firstCleanupFailure = null;
        for (CleanupAction cleanup : cleanups) {
            try {
                cleanup.run();
            } catch (Exception | Error cleanupFailure) {
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(cleanupFailure);
                } else if (firstCleanupFailure == null) {
                    firstCleanupFailure = cleanupFailure;
                } else {
                    firstCleanupFailure.addSuppressed(cleanupFailure);
                }
            }
        }
        if (primaryFailure == null && firstCleanupFailure != null) {
            if (firstCleanupFailure instanceof Exception exception) {
                throw exception;
            }
            throw (Error) firstCleanupFailure;
        }
    }

    /**
     * A cleanup action that may throw a checked exception.
     */
    @FunctionalInterface
    protected interface CleanupAction {
        void run() throws Exception;
    }

    /**
     * The tuple counts printed by one VACUUM.
     *
     * @param removed         dead rows removed
     * @param notYetRemovable dead rows the VACUUM could not remove
     */
    protected record VacuumReading(long removed, long notYetRemovable) {
    }

    /**
     * The boundary-derived progress totals for one run.
     *
     * @param chunkStarts          total chunk-start boundaries
     * @param completedChunkStarts completed chunk-start boundaries
     * @param completedRows        sum of rows_affected over completed chunk starts
     * @param pendingChunkStarts   pending (neither completed nor cancelled) chunk starts
     */
    protected record BoundaryProgress(long chunkStarts, long completedChunkStarts,
                                      long completedRows, long pendingChunkStarts) {
    }

    /**
     * Progress-shard totals for one run.
     *
     * @param hasBaseline     whether the reconciliation/baseline shard exists
     * @param completedChunks summed completed chunks
     * @param rowsAffected    summed rows affected
     * @param shardCount      number of shard rows
     */
    protected record ShardTotals(boolean hasBaseline, long completedChunks,
                                 long rowsAffected, long shardCount) {
    }
}
