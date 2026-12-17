package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.enums.ChunkingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the run-path template guard: the template must be one statement and
 * the two chunking tokens must occur once in executable SQL. Tokens in comments,
 * string literals, quoted identifiers or dollar-quoted bodies are rejected when
 * they are the only occurrence and preserved when they accompany real tokens.
 */
class TemplateValidationTest extends PostgresTestBase {

    private static final String TEMPLATE =
            "UPDATE <driving_table> SET payload = 'done' WHERE <chunking_clause>";
    private static final String FILTER_FUNCTION = "public.template_filter_probe";

    /**
     * Resets the fixture and migration metadata before each test.
     */
    @BeforeEach
    void resetFixtures() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        dsl.execute("DROP FUNCTION IF EXISTS " + FILTER_FUNCTION + "(bigint)");
    }

    /**
     * Drops the test probe function after each test.
     */
    @AfterEach
    void dropProbe() {
        dsl.execute("DROP FUNCTION IF EXISTS " + FILTER_FUNCTION + "(bigint)");
    }

    /**
     * A template whose token appears only in a comment, string literal, quoted
     * identifier or dollar-quoted body, or a template with a second statement, is
     * rejected with 22023 before any run row exists.
     */
    @Test
    void rejectsNonExecutableTokensAndMultipleStatementsBeforeCreatingARun() {
        seedBigint(1, 2, 3, 4);
        List<String> invalidTemplates = List.of(
                "UPDATE <driving_table> SET payload = 'x' /* WHERE <chunking_clause> */",
                "UPDATE <driving_table> SET payload = 'x'\n-- WHERE <chunking_clause>",
                "UPDATE <driving_table> SET payload = '<chunking_clause>'",
                "UPDATE <driving_table> SET payload = \"<chunking_clause>\"",
                "UPDATE <driving_table> SET payload = $$<chunking_clause>$$",
                "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>; SELECT 1",
                "UPDATE <driving_table> SET payload = 'x' WHERE <chunking_clause>;"
                        + " UPDATE <driving_table> SET payload = 'y' WHERE <chunking_clause>");

        for (int i = 0; i < invalidTemplates.size(); i++) {
            String label = uniqueLabel("invalid-template-" + i);
            String template = invalidTemplates.get(i);
            assertSqlState("22023", () -> Routines.runMigrationChunks(dsl.configuration(),
                    template, schema(TEST_BIGINT), name(TEST_BIGINT), label, 2, 1, "t",
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));
            assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                    "a rejected template must not create a run: " + template);
        }
    }

    /**
     * A semicolon and both tokens inside a string literal are data, not syntax:
     * the template is accepted, the renderer leaves the literal untouched, and the
     * run processes every row.
     */
    @Test
    void acceptsSemicolonAndTokensInsideAStringLiteral() {
        seedBigint(1, 2, 3, 4);
        String label = uniqueLabel("literal-tokens");
        String literal = "<chunking_clause>; <driving_table>";
        String template = "UPDATE <driving_table> SET payload = CASE WHEN id = 1 THEN '"
                + literal + "' ELSE 'done' END WHERE <chunking_clause>";

        Routines.runMigrationChunks(dsl.configuration(), template,
                schema(TEST_BIGINT), name(TEST_BIGINT), label, 2, 1, "t",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

        assertEquals(1, dsl.fetchCount(TEST_BIGINT,
                        TEST_BIGINT.ID.eq(1L).and(TEST_BIGINT.PAYLOAD.eq(literal))),
                "the literal must be preserved exactly");
        assertEquals(3, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.PAYLOAD.eq("done")),
                "the executable tokens must still render the chunk predicate");
        assertTrue(runCompleted(label), "the run should complete");
    }

    /**
     * Ordinary double-quoted identifiers (including escaped {@code ""} quotes)
     * keep the fast path: tokens inside them do not satisfy the contract, the
     * renderer leaves them unchanged, and real tokens are still substituted. A
     * malformed quoted identifier falls back to the lexical validator.
     */
    @Test
    void preservesTokensInsideDoubleQuotedIdentifiersOnTheFastPath() {
        String template = "UPDATE <driving_table> SET \"label\" = \"<chunking_clause>\","
                + " \"quoted\"\"name\" = \"<driving_table>\" WHERE <chunking_clause>";
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .assertChunkingTemplate(dsl.configuration(), template);

        String rendered = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.renderChunkSql(
                dsl.configuration(), template, PUBLIC_SCHEMA, "src", "t",
                new String[]{"id"}, new String[]{"bigint"},
                new String[]{"1"}, new String[]{"2"}, false);

        assertEquals("UPDATE public.src t SET \"label\" = \"<chunking_clause>\","
                        + " \"quoted\"\"name\" = \"<driving_table>\""
                        + " WHERE (t.id >= '1'::bigint AND t.id < '2'::bigint)",
                rendered,
                "quoted identifiers must be preserved verbatim while code tokens are replaced");

        assertSqlState("22023", () -> io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .assertChunkingTemplate(dsl.configuration(),
                        "UPDATE <driving_table> SET \"unterminated = 1 WHERE <chunking_clause>"));

        String replacementTemplate = "SELECT \"<driving_table>\", <chunking_clause>"
                + " FROM <driving_table> WHERE \"a\"\"b\" = 1";
        assertEquals("SELECT \"<driving_table>\", (clause)"
                        + " FROM public.some_table t WHERE \"a\"\"b\" = 1",
                io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.replaceSqlCodeTokens(
                        dsl.configuration(), replacementTemplate,
                        "public.some_table t", "(clause)"),
                "replace_sql_code_tokens must ignore tokens inside quoted identifiers");
    }

    /**
     * A token inside a block comment in addition to the real code token is
     * preserved rather than substituted by the renderer.
     */
    @Test
    void preservesTokensInsideCommentsWhenRendering() {
        String template = "/* keep <chunking_clause> */ UPDATE <driving_table>"
                + " SET payload = 'done' WHERE <chunking_clause>";
        io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines
                .assertChunkingTemplate(dsl.configuration(), template);

        String rendered = io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines.renderChunkSql(
                dsl.configuration(), template, PUBLIC_SCHEMA, "src", "t",
                new String[]{"id"}, new String[]{"bigint"},
                new String[]{"1"}, new String[]{"2"}, false);

        assertTrue(rendered.startsWith("/* keep <chunking_clause> */ UPDATE public.src t"),
                rendered);
        assertTrue(rendered.contains("WHERE (t.id >= '1'::bigint AND t.id < '2'::bigint)"),
                rendered);
    }

    /**
     * A filter with unbalanced code-state parentheses, a statement terminator or
     * a second statement is rejected by run_function_over_table before any run
     * row exists; parentheses/semicolons/tokens inside literals remain valid.
     */
    @Test
    void rejectsAnUnbalancedOrMultiStatementFilterBeforeCreatingARun() {
        seedBigint(1, 2);
        dsl.execute("CREATE OR REPLACE FUNCTION " + FILTER_FUNCTION
                + "(p_id bigint) RETURNS void LANGUAGE sql AS $$"
                + " UPDATE dml_utils_fixtures.test_bigint SET payload = 'done' WHERE id = p_id $$");
        for (String filter : List.of("true) OR (true", "t.id > 0) AND (true",
                "t.id > 0; DELETE FROM dml_utils_fixtures.test_bigint")) {
            String label = uniqueLabel("bad-filter");
            assertSqlState("22023", () -> Routines.runFunctionOverTable(dsl.configuration(),
                    schema(TEST_BIGINT), name(TEST_BIGINT), PUBLIC_SCHEMA,
                    "template_filter_probe", 1, 1, label, filter,
                    ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true));
            assertEquals(0, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.LABEL.eq(label)),
                    "a rejected filter must not create a run: " + filter);
        }

        String label = uniqueLabel("literal-filter");
        Routines.runFunctionOverTable(dsl.configuration(), schema(TEST_BIGINT),
                name(TEST_BIGINT), PUBLIC_SCHEMA, "template_filter_probe", 1, 1, label,
                "t.id = 1 AND 'x;)<driving_table><chunking_clause>' <> ''",
                ChunkingStrategy.primary_key, 1, 0, null, false, 3, 1000, true);

        assertEquals(1, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.ID.eq(1L)
                .and(TEST_BIGINT.PAYLOAD.eq("done"))), "only the matching row is processed");
        assertEquals(0, dsl.fetchCount(TEST_BIGINT, TEST_BIGINT.ID.eq(2L)
                .and(TEST_BIGINT.PAYLOAD.eq("done"))), "the other row is filtered out");
    }
}
