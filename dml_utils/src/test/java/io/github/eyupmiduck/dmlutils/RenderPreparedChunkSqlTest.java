package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.PrepareChunkSqlRender;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@code dml_utils_lib.render_prepared_chunk_sql}: it renders one chunk
 * from the context returned by {@code prepare_chunk_sql_render}, so a caller can
 * prepare once per run and render every chunk without repeating the template
 * validation and quoting.
 */
class RenderPreparedChunkSqlTest extends PostgresTestBase {

    /**
     * Sentinel that prepare_chunk_sql_render leaves for <driving_table>.
     */
    private static final char DRIVING_TABLE_SENTINEL = 1;
    /**
     * Sentinel that prepare_chunk_sql_render leaves for <chunking_clause>.
     */
    private static final char CLAUSE_SENTINEL = 2;
    private static final String TEMPLATE =
            "UPDATE <driving_table> SET processed = true WHERE <chunking_clause>";

    /**
     * Two different chunks rendered from the same prepared context produce the
     * expected box disjunctions, so one context serves a whole run.
     */
    @Test
    void rendersDifferentChunksFromOnePreparedContext() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a", "b"}, new String[]{"bigint", "text"});
        String[] kinds = {"bigint", "text"};

        String nonFinal = renderPrepared(prepared, kinds,
                new String[]{"1", "x"}, new String[]{"2", "y"}, false);
        String finalChunk = renderPrepared(prepared, kinds,
                new String[]{"2", "y"}, new String[]{"3", "z"}, true);

        assertEquals(
                "UPDATE public.src t SET processed = true"
                        + " WHERE (t.a = '1'::bigint AND t.b >= 'x'::text"
                        + " OR t.a > '1'::bigint AND t.a < '2'::bigint"
                        + " OR t.a = '2'::bigint AND t.b < 'y'::text)",
                nonFinal);
        assertEquals(
                "UPDATE public.src t SET processed = true"
                        + " WHERE (t.a = '2'::bigint AND t.b >= 'y'::text"
                        + " OR t.a > '2'::bigint AND t.a < '3'::bigint"
                        + " OR t.a = '3'::bigint AND t.b <= 'z'::text)",
                finalChunk);
    }

    /**
     * A timestamptz/bigint composite key renders both positions with their own
     * casts and compares the timestamp as a timestamp, not as text.
     */
    @Test
    void rendersATimestamptzCompositeKey() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"created_at", "id"}, new String[]{"timestamptz", "bigint"});

        String rendered = renderPrepared(prepared, new String[]{"timestamptz", "bigint"},
                new String[]{"2026-01-01T00:00:00+00", "1"},
                new String[]{"2026-01-02T00:00:00+00", "5"}, false);

        assertEquals(
                "UPDATE public.src t SET processed = true"
                        + " WHERE (t.created_at = '2026-01-01 00:00:00+00'::timestamptz"
                        + " AND t.id >= '1'::bigint"
                        + " OR t.created_at > '2026-01-01 00:00:00+00'::timestamptz"
                        + " AND t.created_at < '2026-01-02 00:00:00+00'::timestamptz"
                        + " OR t.created_at = '2026-01-02 00:00:00+00'::timestamptz"
                        + " AND t.id < '5'::bigint)",
                rendered);
    }

    /**
     * A malformed timestamptz literal is rejected as an invalid boundary value
     * rather than failing later when a worker parses the chunk SQL.
     */
    @Test
    void rejectsAnInvalidTimestamptzLiteral() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"created_at"}, new String[]{"timestamptz"});

        assertSqlStateAndMessage("22023", "is not a valid timestamptz",
                () -> renderPrepared(prepared, new String[]{"timestamptz"},
                        new String[]{"not-a-date"},
                        new String[]{"2026-01-02T00:00:00+00"}, false));
    }

    /**
     * A prepared template without the chunking-clause placeholder is rejected,
     * since the clause would never be substituted and the chunk would render with
     * no predicate.
     */
    @Test
    void rejectsATemplateWithoutTheClausePlaceholder() {
        assertSqlStateAndMessage("22023", "missing the chunking-clause placeholder",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), "UPDATE public.src t SET processed = true",
                        "public", "src", "t",
                        new String[]{"t.a"}, new String[]{"bigint"}, new String[]{null},
                        new String[]{"1"}, new String[]{"2"}, false));
    }

    /**
     * A prepared template with the clause sentinel but no driving-table sentinel is
     * rejected: the chunk would render against whatever table the template
     * hard-codes instead of the caller's.
     */
    @Test
    void rejectsATemplateWithoutTheDrivingTablePlaceholder() {
        assertSqlStateAndMessage("22023", "missing the driving-table placeholder",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(),
                        "UPDATE public.src t SET processed = true WHERE " + CLAUSE_SENTINEL,
                        "public", "src", "t",
                        new String[]{"t.a"}, new String[]{"bigint"}, new String[]{null},
                        new String[]{"1"}, new String[]{"2"}, false));
    }

    /**
     * Pins the production sentinel values to the constants used by the tests, so
     * a sentinel change cannot turn the missing-placeholder test into a pass for
     * the wrong reason.
     */
    @Test
    void pinsTheProductionPlaceholderSentinels() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a"}, new String[]{"bigint"});
        String driving = dsl.fetchOne("SELECT pg_catalog.chr(1)").get(0, String.class);
        String clause = dsl.fetchOne("SELECT pg_catalog.chr(2)").get(0, String.class);
        assertEquals("UPDATE " + driving + " SET processed = true WHERE " + clause,
                prepared.getOTemplate(),
                "prepare_chunk_sql_render emits the chr(1)/chr(2) sentinels");
        String rendered = Routines.renderPreparedChunkSql(dsl.configuration(),
                "UPDATE " + driving + " SET processed = true WHERE " + clause,
                "public", "src", "t", new String[]{"t.a"}, new String[]{"bigint"},
                new String[]{null}, new String[]{"1"}, new String[]{"2"}, false);
        assertEquals("UPDATE public.src t SET processed = true"
                        + " WHERE (t.a >= '1'::bigint AND t.a < '2'::bigint)",
                rendered,
                "a template built from pg_catalog.chr(1)/chr(2) renders");
    }

    /**
     * The column names in the prepared context are qualified with the prepare-time
     * alias, so rendering with a different alias is rejected rather than producing
     * a predicate that no longer binds the driving table.
     */
    @Test
    void rejectsADifferentAlias() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a"}, new String[]{"bigint"});

        assertSqlStateAndMessage("22023", "is not a single identifier qualified with alias",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), prepared.getOTemplate(), "public", "src", "other",
                        prepared.getOColumnNames(), new String[]{"bigint"},
                        prepared.getOKeyCollations(), new String[]{"1"}, new String[]{"2"}, false));
    }

    /**
     * A column name must be exactly the alias-qualified identifier, not just
     * start with it: an element carrying an operator or a comment would be
     * interpolated into the predicate verbatim.
     */
    @Test
    void rejectsAColumnNameThatIsNotOneQualifiedIdentifier() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a"}, new String[]{"bigint"});

        assertSqlStateAndMessage("22023", "is not a single identifier qualified with alias",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), prepared.getOTemplate(), "public", "src", "t",
                        new String[]{"t.a OR true --"}, new String[]{"bigint"},
                        new String[]{null}, new String[]{"1"}, new String[]{"2"}, false));
        // Under a linguistic collation [a-z] would also match A-Z; the producer
        // always quotes an uppercase name, so the unquoted form is rejected.
        assertSqlStateAndMessage("22023", "is not a single identifier qualified with alias",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), prepared.getOTemplate(), "public", "src", "t",
                        new String[]{"t.Abc"}, new String[]{"bigint"}, new String[]{null},
                        new String[]{"1"}, new String[]{"2"}, false));
    }

    /**
     * A column name that needs quoting is accepted: build_key_render_columns
     * emits the doubled-quote form, and the validator must recognise it.
     */
    @Test
    void acceptsAQuotedColumnName() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a b", "a\"c"}, new String[]{"bigint", "bigint"});

        String rendered = renderPrepared(prepared, new String[]{"bigint", "bigint"},
                new String[]{"1", "3"}, new String[]{"2", "4"}, false);

        assertTrue(rendered.contains("t.\"a b\""), rendered);
        assertTrue(rendered.contains("t.\"a\"\"c\""), rendered);
    }

    /**
     * An alias that needs quoting is accepted: the validator rebuilds the prefix
     * with quote_ident, a path the simple "t" alias never reaches.
     */
    @Test
    void acceptsAQuotedAlias() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "T odd",
                new String[]{"a"}, new String[]{"bigint"});

        String rendered = Routines.renderPreparedChunkSql(
                dsl.configuration(), prepared.getOTemplate(), "public", "src", "T odd",
                prepared.getOColumnNames(), new String[]{"bigint"},
                prepared.getOKeyCollations(), new String[]{"1"}, new String[]{"2"}, false);

        assertTrue(rendered.contains("\"T odd\".a"), rendered);
    }

    /**
     * A schema, table or alias containing a reserved substitution character, or
     * a boundary value whose rendered clause contains one, is rejected before the
     * substitution.
     */
    @Test
    void rejectsAnIdentifierOrClauseWithASentinelCharacter() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a"}, new String[]{"bigint"});

        assertSqlStateAndMessage("22023", "contains a reserved substitution character",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), prepared.getOTemplate(), "public",
                        "src" + DRIVING_TABLE_SENTINEL, "t",
                        prepared.getOColumnNames(), new String[]{"bigint"},
                        prepared.getOKeyCollations(), new String[]{"1"}, new String[]{"2"},
                        false));
        assertSqlStateAndMessage("22023", "contains a reserved substitution character",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), prepared.getOTemplate(),
                        "public" + DRIVING_TABLE_SENTINEL, "src", "t",
                        prepared.getOColumnNames(), new String[]{"bigint"},
                        prepared.getOKeyCollations(), new String[]{"1"}, new String[]{"2"},
                        false));
        assertSqlStateAndMessage("22023", "contains a reserved substitution character",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), prepared.getOTemplate(), "public", "src",
                        "t" + DRIVING_TABLE_SENTINEL,
                        prepared.getOColumnNames(), new String[]{"bigint"},
                        prepared.getOKeyCollations(), new String[]{"1"}, new String[]{"2"},
                        false));

        PrepareChunkSqlRender textPrepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a"}, new String[]{"text"});
        assertSqlStateAndMessage("22023", "the chunking clause contains a reserved",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), textPrepared.getOTemplate(), "public", "src", "t",
                        textPrepared.getOColumnNames(), new String[]{"text"},
                        textPrepared.getOKeyCollations(),
                        new String[]{"a" + CLAUSE_SENTINEL}, new String[]{"b"}, false));
    }

    /**
     * A reversed range is rejected: the predicate would match no rows while the
     * worker still marks the boundary complete.
     */
    @Test
    void rejectsAReversedRange() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a"}, new String[]{"bigint"});

        assertSqlStateAndMessage("22023", "must be less than the end boundary",
                () -> renderPrepared(prepared, new String[]{"bigint"},
                        new String[]{"2"}, new String[]{"1"}, false));
    }

    /**
     * Boundary arrays that do not match the prepared columns are rejected.
     */
    @Test
    void rejectsMismatchedBoundaryArrays() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a", "b"}, new String[]{"bigint", "text"});

        assertSqlStateAndMessage("22023",
                "one-dimensional, 1-based, same-length and non-empty",
                () -> renderPrepared(prepared, new String[]{"bigint", "text"},
                        new String[]{"1"}, new String[]{"2", "y"}, false));
    }

    /**
     * The collation array must be present and aligned with the column names; a
     * missing or shorter array would silently compare under the wrong collation.
     */
    @Test
    void rejectsMissingOrMisalignedKeyCollations() {
        PrepareChunkSqlRender prepared = Routines.prepareChunkSqlRender(
                dsl.configuration(), TEMPLATE, "public", "src", "t",
                new String[]{"a", "b"}, new String[]{"text", "text"});

        assertSqlStateAndMessage("22023",
                "key collations must be a one-dimensional, 1-based array aligned with the"
                        + " column names",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), prepared.getOTemplate(), "public", "src", "t",
                        prepared.getOColumnNames(), new String[]{"text", "text"}, null,
                        new String[]{"a", "x"}, new String[]{"b", "y"}, false));
        assertSqlStateAndMessage("22023",
                "key collations must be a one-dimensional, 1-based array aligned with the"
                        + " column names",
                () -> Routines.renderPreparedChunkSql(
                        dsl.configuration(), prepared.getOTemplate(), "public", "src", "t",
                        prepared.getOColumnNames(), new String[]{"text", "text"},
                        new String[]{null}, new String[]{"a", "x"}, new String[]{"b", "y"},
                        false));
    }

    /**
     * Asserts the SQLSTATE and that the server error message includes the expected
     * rule description.
     *
     * @param state       the expected SQLSTATE
     * @param messagePart the substring expected in the error message
     * @param action      the call under test
     */
    private static void assertSqlStateAndMessage(String state, String messagePart,
                                                 Executable action) {
        DataAccessException failure = assertThrows(DataAccessException.class, action);
        assertEquals(state, sqlState(failure), failure.getMessage());
        assertTrue(failure.getMessage() != null && failure.getMessage().contains(messagePart),
                () -> "expected message containing '" + messagePart + "': "
                        + failure.getMessage());
    }

    private String renderPrepared(PrepareChunkSqlRender prepared, String[] kinds,
                                  String[] start, String[] end, boolean isFinal) {
        return Routines.renderPreparedChunkSql(
                dsl.configuration(),
                prepared.getOTemplate(),
                "public", "src", "t",
                prepared.getOColumnNames(),
                kinds,
                prepared.getOKeyCollations(),
                start, end, isFinal);
    }
}
