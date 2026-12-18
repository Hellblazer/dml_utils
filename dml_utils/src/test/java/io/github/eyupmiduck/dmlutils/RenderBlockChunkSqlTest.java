package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.render_block_chunk_sql}: it substitutes the
 * driving table and a half-open ctid range into the template, and rejects bad
 * ranges and templates.
 */
class RenderBlockChunkSqlTest extends PostgresTestBase {

    private static final String TEMPLATE =
            "SELECT 1 FROM <driving_table> WHERE <chunking_clause>";

    /**
     * The rendered predicate is a half-open ctid range with quoted tid literals.
     */
    @Test
    void rendersAHalfOpenCtidRange() {
        String sql = Routines.renderBlockChunkSql(dsl.configuration(), TEMPLATE,
                PUBLIC_SCHEMA, "some_table", "t", 0L, 1000L);

        assertEquals("SELECT 1 FROM public.some_table t WHERE "
                + "((t.ctid) >= ('(0,0)'::tid) AND (t.ctid) < ('(1000,0)'::tid))", sql);
    }

    /**
     * Simple double-quoted identifiers (including escaped {@code ""} quotes)
     * stay on the fast path: tokens inside them are data and are preserved,
     * while the real driving-table and chunking-clause tokens are replaced.
     */
    @Test
    void preservesTokensInsideDoubleQuotedIdentifiers() {
        String template = "INSERT INTO \"bench\"\"schema\".\"bench_target\""
                + " (\"k1\", \"<chunking_clause>\")"
                + " SELECT t.k1, \"<driving_table>\" FROM <driving_table> WHERE <chunking_clause>";

        String sql = Routines.renderBlockChunkSql(dsl.configuration(), template,
                PUBLIC_SCHEMA, "some_table", "t", 0L, 10L);

        assertEquals("INSERT INTO \"bench\"\"schema\".\"bench_target\""
                + " (\"k1\", \"<chunking_clause>\")"
                + " SELECT t.k1, \"<driving_table>\" FROM public.some_table t"
                + " WHERE ((t.ctid) >= ('(0,0)'::tid) AND (t.ctid) < ('(10,0)'::tid))", sql);
    }

    /**
     * The prepared blocks context is run-invariant: it replaces both tokens with
     * sentinels once (preserving tokens in quoted identifiers, literals,
     * comments and dollar-quoted bodies), and rendering from it matches the
     * one-shot renderer for every block range.
     */
    @Test
    void preparedRendererMatchesOneShotRenderer() {
        String[] templates = {
                "INSERT INTO \"bench\"\"schema\".\"bench_target\" (\"k1\", \"<chunking_clause>\")"
                        + " SELECT t.k1, \"<driving_table>\" FROM <driving_table> WHERE <chunking_clause>",
                "INSERT INTO target (id, payload)"
                        + " SELECT t.id, '<chunking_clause>; <driving_table>', $$<driving_table>$$"
                        + " FROM <driving_table> WHERE <chunking_clause>"
                        + " /* keep <chunking_clause> */"
        };
        for (String template : templates) {
            String prepared = Routines.prepareBlockChunkSqlRender(dsl.configuration(), template);
            for (long[] range : new long[][]{{0L, 10L}, {100L, 100L + 1}, {0L, 4294967295L}}) {
                String direct = Routines.renderBlockChunkSql(dsl.configuration(), template,
                        PUBLIC_SCHEMA, "some_table", "t", range[0], range[1]);
                String fromPrepared = Routines.renderPreparedBlockChunkSql(dsl.configuration(),
                        prepared, PUBLIC_SCHEMA, "some_table", "t", range[0], range[1]);
                assertEquals(direct, fromPrepared,
                        "prepared and one-shot block render must agree: " + template);
            }
        }
        assertEquals("INSERT INTO target (id, payload)"
                        + " SELECT t.id, '<chunking_clause>; <driving_table>',"
                        + " $$<driving_table>$$"
                        + " FROM public.some_table t"
                        + " WHERE ((t.ctid) >= ('(0,0)'::tid) AND (t.ctid) < ('(10,0)'::tid))"
                        + " /* keep <chunking_clause> */",
                Routines.renderBlockChunkSql(dsl.configuration(), templates[1],
                        PUBLIC_SCHEMA, "some_table", "t", 0L, 10L),
                "tokens inside literals, dollar quotes and comments are preserved");
        assertEquals("SELECT 1", Routines.prepareBlockChunkSqlRender(dsl.configuration(), "SELECT 1"),
                "a tokenless template is prepared unchanged");
    }

    /**
     * The prepared block routines reject reserved substitution characters and
     * invalid ranges with the same 22023 diagnostics as the one-shot renderer.
     */
    @Test
    void preparedRendererRejectsBadInputs() {
        for (String sentinel : new String[]{"" + (char) 1, "" + (char) 2}) {
            assertSqlState("22023", () -> Routines.prepareBlockChunkSqlRender(
                    dsl.configuration(),
                    "SELECT 1 FROM <driving_table> WHERE <chunking_clause> /*" + sentinel + "*/"));
        }
        String prepared = Routines.prepareBlockChunkSqlRender(dsl.configuration(), TEMPLATE);
        assertSqlState("22023", () -> Routines.renderPreparedBlockChunkSql(
                dsl.configuration(), prepared, PUBLIC_SCHEMA, "some" + (char) 1 + "_table",
                "t", 0L, 10L));
        assertSqlState("22023", () -> Routines.renderPreparedBlockChunkSql(
                dsl.configuration(), prepared, PUBLIC_SCHEMA, "some_table",
                "t" + (char) 2, 0L, 10L));
        assertSqlState("22023", () -> Routines.renderPreparedBlockChunkSql(
                dsl.configuration(), prepared, "some" + (char) 1 + "_schema",
                "some_table", "t", 0L, 10L));
        assertSqlState("22023", () -> Routines.renderPreparedBlockChunkSql(
                dsl.configuration(), prepared, "some" + (char) 2 + "_schema",
                "some_table", "t", 0L, 10L));
        assertSqlState("22023", () -> Routines.renderPreparedBlockChunkSql(
                dsl.configuration(), prepared, PUBLIC_SCHEMA, "some_table", "t", 10L, 10L));
        assertSqlState("22023", () -> Routines.renderPreparedBlockChunkSql(
                dsl.configuration(), prepared, PUBLIC_SCHEMA, "some_table", "t", 0L, 4294967296L));
        assertDomainViolation(() -> Routines.renderPreparedBlockChunkSql(
                dsl.configuration(), prepared, PUBLIC_SCHEMA, "some_table", "t", -1L, 5L));
    }

    /**
     * A NULL, reversed or empty block range is rejected with {@code 22023}.
     */
    @Test
    void rejectsBadRanges() {
        assertDomainViolation(() -> Routines.renderBlockChunkSql(dsl.configuration(),
                TEMPLATE, PUBLIC_SCHEMA, "some_table", "t", null, 10L));
        assertSqlState("22023", () -> Routines.renderBlockChunkSql(dsl.configuration(),
                TEMPLATE, PUBLIC_SCHEMA, "some_table", "t", 10L, 10L));
        assertSqlState("22023", () -> Routines.renderBlockChunkSql(dsl.configuration(),
                TEMPLATE, PUBLIC_SCHEMA, "some_table", "t", 10L, 5L));
        assertEquals("SELECT 1 FROM public.some_table t WHERE "
                        + "((t.ctid) >= ('(0,0)'::tid) AND (t.ctid) < ('(4294967295,0)'::tid))",
                Routines.renderBlockChunkSql(dsl.configuration(), TEMPLATE,
                        PUBLIC_SCHEMA, "some_table", "t", 0L, 4294967295L),
                "the highest representable tid block must still be accepted");
        assertSqlState("22023", () -> Routines.renderBlockChunkSql(dsl.configuration(),
                TEMPLATE, PUBLIC_SCHEMA, "some_table", "t", 0L, 4294967296L));
        assertDomainViolation(() -> Routines.renderBlockChunkSql(dsl.configuration(),
                TEMPLATE, PUBLIC_SCHEMA, "some_table", "t", -1L, 5L));
    }

    /**
     * A tokenless template is rejected by the renderer itself (fail closed, as in
     * the key-strategy renderer), while the worker also validates its setup so a
     * stored template cannot render predicate-less DML.
     *
     * @throws Exception if the run setup or worker launch fails
     */
    @Test
    void validatesTheTemplateInTheWorkerNotTheRenderer() throws Exception {
        assertSqlState("22023", () -> Routines.renderBlockChunkSql(dsl.configuration(),
                "SELECT 1", PUBLIC_SCHEMA, "some_table", "t", 0L, 10L));
        assertSqlState("22023", () -> Routines.renderPreparedBlockChunkSql(dsl.configuration(),
                "SELECT 1", PUBLIC_SCHEMA, "some_table", "t", 0L, 10L));

        long runId = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .populateMigrationBoundaries(dsl.configuration(), schema(), name(),
                        "bad-block-template-" + java.util.UUID.randomUUID(), TEMPLATE, 1, 1,
                        io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy.blocks,
                        "t", 0, null, false, 3, 1000, true);
        int updated = dsl.update(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN)
                .set(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN.SQL_TEXT,
                        "SELECT 1")
                .where(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN.RUN_ID.eq(runId))
                .execute();
        assertEquals(1, updated, "the seeded run's template must be replaced");
        java.time.OffsetDateTime attempt = dsl.fetchOne(
                "SELECT pg_catalog.clock_timestamp()").get(0, java.time.OffsetDateTime.class);
        try (Connection launcherConnection = openTestConnection()) {
            DSLContext launcher = DSL.using(launcherConnection, SQLDialect.POSTGRES);
            launcher.execute("SET statement_timeout = '0'");
            int coordinatorPid = launcher.fetchOne(
                    "SELECT pg_catalog.pg_backend_pid()").get(0, Integer.class);
            io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                    .acquireMigrationRunProcessingLock(launcher.configuration(), runId);
            try {
                org.jooq.Record outcome = launcher.fetchOne(
                        "SELECT has_error, sqlstate FROM public.pg_background_run(?::text)",
                        "CALL dml_utils_lib.run_migration_worker("
                                + "i_run_id => " + runId + ", "
                                + "i_coordinator_pid => " + coordinatorPid + ", "
                                + "i_attempt_started_at => '" + attempt + "'::timestamptz, "
                                + "i_worker_no => 1)");
                assertEquals(Boolean.TRUE, outcome.get("has_error", Boolean.class),
                        "the worker rejects the tokenless blocks template");
                assertEquals("22023", outcome.get("sqlstate", String.class));
            } finally {
                io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                        .releaseMigrationRunProcessingLock(launcher.configuration(), runId);
            }
        } finally {
            dsl.deleteFrom(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN)
                    .where(io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN.RUN_ID.eq(runId))
                    .execute();
        }
    }

    /**
     * The one-shot wrapper checks the block range before it prepares the
     * template, preserving the original diagnostic precedence when a call has
     * both a bad range and a reserved template character.
     */
    @Test
    void rejectsTheRangeBeforePreparingTheTemplate() {
        String reserved = "SELECT 1 FROM <driving_table> WHERE <chunking_clause> /*"
                + (char) 1 + "*/";

        DataAccessException emptyRange = assertThrows(DataAccessException.class,
                () -> Routines.renderBlockChunkSql(dsl.configuration(), reserved,
                        PUBLIC_SCHEMA, "some_table", "t", 10L, 10L));
        assertTrue(emptyRange.getMessage().contains("block range must satisfy 0 <= start < end"),
                () -> "the empty-range diagnostic runs first: " + emptyRange.getMessage());

        DataAccessException highEnd = assertThrows(DataAccessException.class,
                () -> Routines.renderBlockChunkSql(dsl.configuration(), reserved,
                        PUBLIC_SCHEMA, "some_table", "t", 0L, 4294967296L));
        assertTrue(highEnd.getMessage().contains("block range end must not exceed 4294967295"),
                () -> "the end-limit diagnostic runs first: " + highEnd.getMessage());
    }

    /**
     * A reserved substitution character in the template or in a quoted identifier
     * is rejected with {@code 22023}, so the sentinel substitution stays
     * unambiguous. Only the template and the formatted identifiers can introduce
     * one; the generated clause is built from integers.
     */
    @Test
    void rejectsReservedSubstitutionCharacters() {
        for (String sentinel : new String[]{"" + (char) 1, "" + (char) 2}) {
            assertSqlState("22023", () -> Routines.renderBlockChunkSql(dsl.configuration(),
                    "SELECT 1 FROM <driving_table> WHERE <chunking_clause> /*" + sentinel + "*/",
                    PUBLIC_SCHEMA, "some_table", "t", 0L, 10L));
            assertSqlState("22023", () -> Routines.renderBlockChunkSql(dsl.configuration(),
                    TEMPLATE, PUBLIC_SCHEMA, "some" + sentinel + "_table", "t", 0L, 10L));
            assertSqlState("22023", () -> Routines.renderBlockChunkSql(dsl.configuration(),
                    TEMPLATE, "some" + sentinel + "_schema", "some_table", "t", 0L, 10L));
            assertSqlState("22023", () -> Routines.renderBlockChunkSql(dsl.configuration(),
                    TEMPLATE, PUBLIC_SCHEMA, "some_table", "t" + sentinel, 0L, 10L));
        }
    }

    /**
     * A NULL or empty table alias is rejected by the non-null text domain
     * before the body runs.
     */
    @Test
    void rejectsABadAlias() {
        assertDomainViolation(() -> Routines.renderBlockChunkSql(dsl.configuration(),
                TEMPLATE, PUBLIC_SCHEMA, "some_table", null, 0L, 10L));
        assertDomainViolation(() -> Routines.renderBlockChunkSql(dsl.configuration(),
                TEMPLATE, PUBLIC_SCHEMA, "some_table", "", 0L, 10L));
    }
}
