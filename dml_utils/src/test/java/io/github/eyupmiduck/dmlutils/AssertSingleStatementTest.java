package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@code dml_utils_lib.assert_single_statement}: a single statement is
 * accepted, semicolons inside literals, identifiers, dollar-quoted bodies and
 * comments do not separate statements, and a second statement raises
 * {@code 22023}.
 */
class AssertSingleStatementTest extends PostgresTestBase {

    private void accepts(String sql) {
        assertDoesNotThrow(() -> Routines.assertSingleStatement(dsl.configuration(), sql));
    }

    private void rejects(String sql, String expectedMessagePart) {
        DataAccessException failure = assertThrows(DataAccessException.class,
                () -> Routines.assertSingleStatement(dsl.configuration(), sql));
        assertEquals("22023", sqlState(failure), failure.getMessage());
        assertTrue(failure.getMessage() != null
                        && failure.getMessage().contains(expectedMessagePart),
                () -> "expected message containing '" + expectedMessagePart + "' for "
                        + sql + ": " + failure.getMessage());
    }

    private void rejectsMultipleStatements(String sql) {
        rejects(sql, "must contain exactly one statement");
    }

    private void rejectsUnterminated(String sql) {
        rejects(sql, "ends inside an unterminated");
    }

    private void rejectsNoStatement(String sql) {
        rejects(sql, "must contain one statement");
    }

    /**
     * A bare statement, with or without a trailing terminator, is accepted.
     */
    @Test
    void acceptsASingleStatement() {
        accepts("SELECT 1");
        accepts("SELECT 1;");
        accepts("SELECT 1 ; ");
    }

    /**
     * Only whitespace and comments may follow a terminator, so a trailing
     * comment is accepted while a second statement is rejected.
     */
    @Test
    void acceptsCommentsAfterTheTerminatorButNotASecondStatement() {
        accepts("SELECT 1; -- done");
        accepts("SELECT 1;\n/* done */\n");
        rejectsMultipleStatements("SELECT 1; SELECT 2");
        rejectsMultipleStatements("SELECT 1; -- trailing\nSELECT 2");
        rejectsMultipleStatements("SELECT 1;;");
    }

    /**
     * A terminator inside a single-quoted literal is data, not a separator. A
     * doubled quote stays inside the literal, and an {@code E'...'} literal
     * treats a backslash-escaped quote as content too.
     */
    @Test
    void acceptsSemicolonsInsideStringLiterals() {
        accepts("SELECT 'a;b'");
        accepts("SELECT 'it''s; fine'");
        accepts("SELECT E'it\\'s; fine'");
        rejectsMultipleStatements("SELECT 'a;b'; SELECT 2");
    }

    /**
     * A line comment ends at CR as well as LF, so a bare-CR comment cannot hide
     * a following statement; CRLF works the same way.
     */
    @Test
    void endsALineCommentAtCarriageReturn() {
        accepts("SELECT 1; -- done\r");
        rejectsMultipleStatements("SELECT 1; -- c\rSELECT 2");
        rejectsMultipleStatements("SELECT 1; -- c\r\nSELECT 2");
    }


    /**
     * A terminator inside a quoted identifier, a line comment, a nested block
     * comment or a dollar-quoted body is not a separator.
     */
    @Test
    void acceptsSemicolonsInsideIdentifiersAndComments() {
        accepts("SELECT 1 AS \"a;b\"");
        accepts("SELECT 1 -- a;b");
        accepts("SELECT 1 /* a;b */");
        accepts("SELECT 1 /* a /* b;c */ d;e */");
        accepts("SELECT $$a;b$$");
        accepts("SELECT $body$a;b$body$");
        accepts("SELECT $body$a;$$;b$body$");
        rejectsMultipleStatements("SELECT \"a;b\"; SELECT 2");
        rejectsMultipleStatements("SELECT $$a;b$$; SELECT 2");
    }

    /**
     * An E (or e) that continues an identifier is not an escape prefix, so the
     * literal is standard: the backslash is ordinary and the quote closes there.
     * The non-ASCII case pins the high-bit arm of the identifier continuation
     * check (a non-ASCII character before the E).
     */
    @Test
    void treatsAnEContinuingAnIdentifierAsText() {
        accepts("SELECT xE'a\\'");
        rejectsMultipleStatements("SELECT xE'a\\'; SELECT 2'");
        accepts("SELECT \u00e9E'a\\'");
        rejectsMultipleStatements("SELECT \u00e9E'a\\'; SELECT 2'");
    }

    /**
     * A digit may continue a dollar-quote tag but may not start one, matching
     * PostgreSQL's dolq_start/dolq_cont split, so a '$1$'-style opener cannot
     * swallow a following terminator the server treats as a separator.
     */
    @Test
    void acceptsADigitInsideATagButNotAsItsFirstCharacter() {
        accepts("SELECT $t1$;$t1$ AS x");
        rejectsMultipleStatements("SELECT $1$; SELECT 2$1$");
    }

    /**
     * A '$' that continues an identifier is not a dollar-quote opener, so the
     * terminator after the identifier is still seen. (PostgreSQL identifiers may
     * contain '$', so {@code a$b$} is one identifier.)
     */
    @Test
    void treatsADollarInsideAnIdentifierAsText() {
        accepts("SELECT 0 AS a$b$");
        rejectsMultipleStatements("SELECT 0 AS a$b$; SELECT 2");
        // A non-ASCII identifier character also blocks the opener.
        rejectsMultipleStatements("SELECT 0 AS a\u00e9$$; SELECT 2$$");
    }

    /**
     * A non-ASCII dollar-quote tag is recognised, because PostgreSQL's tag lexer
     * accepts any letter, not ASCII only.
     */
    @Test
    void acceptsANonAsciiDollarTag() {
        accepts("SELECT $t\u00e4g$a;b$t\u00e4g$");
    }

    /**
     * Text that holds no statement at all is rejected rather than passed to the
     * server as an opaque syntax error.
     */
    @Test
    void rejectsTextWithoutAStatement() {
        rejectsNoStatement(";");
        rejectsNoStatement("   ;   ");
        rejectsNoStatement("-- only a comment");
        rejectsNoStatement("/* only a comment */");
        rejectsNoStatement("-- c\n/* d */;");
    }

    /**
     * Text that ends inside an unterminated literal, quoted identifier,
     * dollar-quoted body or block comment is rejected: an unclosed body must not
     * be treated as "the rest is data", which would fail open.
     */
    @Test
    void rejectsAnUnterminatedConstruct() {
        rejectsUnterminated("SELECT 'abc");
        rejectsUnterminated("SELECT E'abc\\");
        rejectsUnterminated("SELECT \"a");
        rejectsUnterminated("SELECT $body$a;b");
        rejectsUnterminated("SELECT 1 /* a /* b */");
    }

    /**
     * An unterminated dollar tag is ordinary text, so the scan keeps looking for
     * a real statement separator.
     */
    @Test
    void treatsAnUnterminatedDollarTagAsOrdinaryText() {
        accepts("SELECT 1 FROM $");
        rejectsMultipleStatements("SELECT $x; SELECT 2");
    }
}
