package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.JooqSqlUsageCheck;
import io.github.eyupmiduck.changelogvalidator.testing.JooqSqlUsageContract;
import io.github.eyupmiduck.changelogvalidator.testing.ProjectProfile;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;

/**
 * Applies the shared {@link JooqSqlUsageContract} to dml_utils: Java test
 * sources may not execute raw SQL against the generated schemas, tables or
 * routines except in the explicitly allow-listed cases below.
 */
class JooqSqlUsageTest extends JooqSqlUsageContract {

    private static JooqSqlUsageCheck.AllowedRawSql allowed(String file, String sqlContains,
                                                           String reason) {
        return new JooqSqlUsageCheck.AllowedRawSql(
                Path.of("io", "github", "eyupmiduck", "dmlutils", file), sqlContains, reason);
    }

    /**
     * The one shared dml_utils profile, so the generated schemas come from the
     * same managed schema list as the other contracts.
     *
     * @return the dml_utils profile
     */
    @Override
    protected ProjectProfile projectProfile() {
        return PostgresTestBase.PROFILE;
    }

    /**
     * Project-specific owner/superuser helpers execute raw SQL from their first
     * argument, so future raw DML against generated schemas is caught too.
     *
     * @return the extra raw-SQL helper method names
     */
    @Override
    protected Collection<String> additionalRawSqlMethods() {
        return List.of("executeAsOwner", "executeAsSuperuser");
    }

    /**
     * Justified raw-SQL exceptions: previous-release upgrade harness, raw JDBC
     * warning capture, malformed array/NULL-element inputs that Java arrays
     * cannot express, PostgreSQL interval arithmetic, and set-wise SQL that
     * avoids jOOQ's UDT bytea-array round-trip limitation.
     *
     * @return the allow-list entries
     */
    @Override
    protected Collection<JooqSqlUsageCheck.AllowedRawSql> allowedRawSql() {
        return List.of(
                allowed("BaselineUpgradeTest.java", "dml_utils.run_migration_chunks",
                        "previous-release function/procedure upgrade harness must use the old call form"),
                allowed("BoundaryKeyDescriptorSqlTest.java",
                        "dml_utils_lib.boundary_key_descriptor_sql",
                        "multidimensional or zero-based name/kind arrays need raw array literals"),
                allowed("BoundaryKeyPackExpressionTest.java",
                        "dml_utils_lib.boundary_key_pack_expression",
                        "multidimensional or zero-based kind arrays need raw array literals"),
                allowed("BuildBoundaryPopulationSqlTest.java",
                        "dml_utils_lib.build_boundary_population_sql",
                        "deliberately malformed column/kind SQL fragments exercise the error path"),
                allowed("BuildChunkBoundaryLiteralsTest.java",
                        "dml_utils_lib.build_chunk_boundary_literals",
                        "multidimensional and zero-based boundary arrays need raw array literals"),
                allowed("BuildKeyRenderColumnsTest.java",
                        "dml_utils_lib.build_key_render_columns",
                        "multidimensional and zero-based name/kind arrays need raw array literals"),
                allowed("ChunkExecutionStopWorkersTest.java",
                        "dml_utils_lib.stop_migration_workers",
                        "raw JDBC is required to capture the server WARNING chain"),
                allowed("ChunkRenderingTestBase.java",
                        "dml_utils_lib.migration_key_pair_values",
                        "set-wise render query uses OUT parameters and cannot round-trip an empty bytea array element through jOOQ"),
                allowed("LeafTerminalBoundaryIdTest.java",
                        "dml_utils_lib.leaf_terminal_boundary_id",
                        "casting the composite result to text distinguishes SQL NULL from an all-NULL row"),
                allowed("MigrationBoundaryValidationTest.java",
                        "dml_utils_lib.migration_key_values",
                        "malformed and empty-bytea composite keys need raw SQL literals"),
                allowed("MigrationErrorTest.java",
                        "OVERRIDING SYSTEM VALUE",
                        "explicit identity values for error_id ordering need OVERRIDING SYSTEM VALUE, which jOOQ does not emit"),
                allowed("MigrationKeyPairValuesTest.java",
                        "dml_utils_lib.migration_key_pair_values",
                        "malformed composite keys need raw SQL array literals"),
                allowed("MigrationRunProgressTest.java", "pg_catalog.date_part('epoch'",
                        "PostgreSQL interval arithmetic has no clear jOOQ DSL equivalent"),
                allowed("MigrationTablesTest.java",
                        "INSERT INTO dml_utils_data.migration_run",
                        "deliberately malformed descriptor arrays exercise the CHECK error path"),
                allowed("RenderChunkSqlTest.java", "dml_utils_lib.render_chunk_sql",
                        "malformed multidimensional/zero-based boundary arrays need raw array literals"),
                allowed("RunMigrationChunksEdgeCasesTest.java",
                        "CALL dml_utils.run_migration_chunks",
                        "raw JDBC is required to capture the SQLWarning chain when failure recording fails"),
                allowed("RunMigrationChunksWorkerPoolTest.java",
                        "CALL dml_utils.run_migration_chunks",
                        "raw JDBC is required to capture the SQLWarning chain for a worker-slot shortage"),
                allowed("StopMigrationWorkersTest.java",
                        "dml_utils_lib.stop_migration_workers",
                        "malformed zero-based, multidimensional or NULL-element handle arrays need raw array literals"),
                allowed("SyntheticChunkBoundaryValuesTest.java",
                        "dml_utils_lib.synthetic_chunk_boundary_values",
                        "malformed multidimensional, zero-based or NULL-element kind arrays need raw array literals"));
    }
}
