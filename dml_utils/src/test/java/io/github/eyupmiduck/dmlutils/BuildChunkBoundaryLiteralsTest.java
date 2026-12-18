package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.BuildChunkBoundaryLiterals;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies {@code dml_utils_lib.build_chunk_boundary_literals}: boundary values
 * become typed SQL literals, the first differing column and its direction are
 * reported (text under the supplied collation), equal values report no
 * difference, invalid or malformed value arrays and unsupported kinds are
 * rejected with {@code 22023}, and malformed column/kind domains or NULL kind
 * elements are rejected with {@code 23514}.
 */
class BuildChunkBoundaryLiteralsTest extends PostgresTestBase {

    private BuildChunkBoundaryLiterals literals(String[] columns, String[] kinds,
                                                String[] collations, String[] start,
                                                String[] end) {
        return Routines.buildChunkBoundaryLiterals(dsl.configuration(), columns, kinds,
                collations, start, end);
    }

    /**
     * A bigint range becomes cast literals and reports an ascending difference at
     * the first column.
     */
    @Test
    void buildsBigintLiteralsAndFindsTheFirstDifference() {
        BuildChunkBoundaryLiterals result = literals(new String[]{"t.id"},
                new String[]{"bigint"}, new String[]{null},
                new String[]{"1"}, new String[]{"5"});

        assertArrayEquals(new String[]{"'1'::bigint"}, result.getOStartLiterals());
        assertArrayEquals(new String[]{"'5'::bigint"}, result.getOEndLiterals());
        assertEquals(-1, result.getOFirstDifference());
        assertEquals(1, result.getOFirstDifferencePosition());
    }

    /**
     * A reversed bigint range reports a positive difference rather than failing;
     * the caller owns the range check.
     */
    @Test
    void reportsAReversedRangeAsPositive() {
        BuildChunkBoundaryLiterals result = literals(new String[]{"t.id"},
                new String[]{"bigint"}, new String[]{null},
                new String[]{"5"}, new String[]{"1"});

        assertEquals(1, result.getOFirstDifference());
        assertEquals(1, result.getOFirstDifferencePosition());
    }

    /**
     * Equal values report no difference and the position is zero.
     */
    @Test
    void reportsNoDifferenceForEqualValues() {
        BuildChunkBoundaryLiterals result = literals(new String[]{"t.id", "t.kind"},
                new String[]{"bigint", "text"}, new String[]{null, "\"C\""},
                new String[]{"1", "a"}, new String[]{"1", "a"});

        assertEquals(0, result.getOFirstDifference());
        assertEquals(0, result.getOFirstDifferencePosition());
    }

    /**
     * A NULL collation (a column not in the catalog) compares with the default
     * collation and still reports the first differing text column.
     */
    @Test
    void comparesTextWithTheDefaultCollationWhenNoneIsGiven() {
        BuildChunkBoundaryLiterals result = literals(
                new String[]{"t.a", "t.b"},
                new String[]{"text", "bigint"},
                new String[]{null, null},
                new String[]{"a", "1"},
                new String[]{"b", "2"});

        assertEquals(-1, result.getOFirstDifference());
        assertEquals(1, result.getOFirstDifferencePosition());
    }

    /**
     * The first differing column wins even when a later column also differs. (The
     * supplied collation is passed through to the comparison; the chosen values
     * differ under every collation, so the order here does not depend on it.)
     */
    @Test
    void findsTheFirstDifferingColumn() {
        BuildChunkBoundaryLiterals result = literals(
                new String[]{"t.a", "t.b", "t.c"},
                new String[]{"bigint", "text", "bigint"},
                new String[]{null, "\"C\"", null},
                new String[]{"1", "a", "9"},
                new String[]{"1", "b", "8"});

        assertEquals(-1, result.getOFirstDifference());
        assertEquals(2, result.getOFirstDifferencePosition());
        assertArrayEquals(new String[]{"'1'::bigint", "'a'::text", "'9'::bigint"},
                result.getOStartLiterals());
        assertArrayEquals(new String[]{"'1'::bigint", "'b'::text", "'8'::bigint"},
                result.getOEndLiterals());
    }

    /**
     * uuid and timestamptz values are validated and rendered with their casts.
     */
    @Test
    void buildsUuidAndTimestamptzLiterals() {
        BuildChunkBoundaryLiterals result = literals(
                new String[]{"t.id", "t.created_at"},
                new String[]{"uuid", "timestamptz"},
                new String[]{null, null},
                new String[]{"00000000-0000-0000-0000-000000000001",
                        "2026-01-01T00:00:00Z"},
                new String[]{"00000000-0000-0000-0000-000000000002",
                        "2026-01-02T00:00:00Z"});

        assertArrayEquals(new String[]{
                "'00000000-0000-0000-0000-000000000001'::uuid",
                "'2026-01-01 00:00:00+00'::timestamptz"}, result.getOStartLiterals());
        assertArrayEquals(new String[]{
                "'00000000-0000-0000-0000-000000000002'::uuid",
                "'2026-01-02 00:00:00+00'::timestamptz"}, result.getOEndLiterals());
        assertEquals(-1, result.getOFirstDifference());
        assertEquals(1, result.getOFirstDifferencePosition());
    }

    /**
     * A bytea range is rendered through {@code decode} of normalized lower-case
     * hex, never as a quoted backslash-hex string, so the literal does not depend
     * on {@code standard_conforming_strings} or {@code bytea_output}. The order
     * is unsigned byte order, so {@code ff} sorts after {@code 7f} and a longer
     * key after its prefix.
     */
    @Test
    void buildsByteaLiteralsAndOrdersThemByUnsignedBytes() {
        BuildChunkBoundaryLiterals result = literals(new String[]{"t.chash"},
                new String[]{"bytea"}, new String[]{null},
                new String[]{"7F"}, new String[]{"ff"});

        assertArrayEquals(new String[]{"pg_catalog.decode('7f', 'hex')"}, result.getOStartLiterals());
        assertArrayEquals(new String[]{"pg_catalog.decode('ff', 'hex')"}, result.getOEndLiterals());
        assertEquals(-1, result.getOFirstDifference(), "0x7f sorts before 0xff");

        assertEquals(-1, literals(new String[]{"t.chash"}, new String[]{"bytea"},
                new String[]{null}, new String[]{"00"}, new String[]{"0000"})
                .getOFirstDifference(), "a prefix sorts before its extension");
        assertEquals(-1, literals(new String[]{"t.chash"}, new String[]{"bytea"},
                new String[]{null}, new String[]{""}, new String[]{"00"})
                .getOFirstDifference(), "the empty key sorts first");
        assertEquals(1, literals(new String[]{"t.chash"}, new String[]{"bytea"},
                new String[]{null}, new String[]{"ff00"}, new String[]{"ff"})
                .getOFirstDifference(), "0xff00 sorts after 0xff");
        assertEquals(0, literals(new String[]{"t.chash"}, new String[]{"bytea"},
                new String[]{null}, new String[]{"0A"}, new String[]{"0a"})
                .getOFirstDifference(), "hex case does not matter");
    }

    /**
     * A bytea column after text columns reports the first difference at the
     * bytea position only when the text prefixes are equal.
     */
    @Test
    void reportsAByteaDifferenceAfterEqualTextColumns() {
        BuildChunkBoundaryLiterals result = literals(
                new String[]{"t.tenant_id", "t.collection", "t.chash"},
                new String[]{"text", "text", "bytea"},
                new String[]{null, null, null},
                new String[]{"a", "b", "00ff"}, new String[]{"a", "b", "0100"});

        assertEquals(-1, result.getOFirstDifference());
        assertEquals(3, result.getOFirstDifferencePosition());
        assertArrayEquals(new String[]{"'a'::text", "'b'::text", "pg_catalog.decode('00ff', 'hex')"},
                result.getOStartLiterals());
        assertArrayEquals(new String[]{"'a'::text", "'b'::text", "pg_catalog.decode('0100', 'hex')"},
                result.getOEndLiterals());
    }

    /**
     * A bytea value that is not hex digits, or has an odd number of them, is
     * rejected with {@code 22023}.
     */
    @Test
    void rejectsInvalidByteaValues() {
        assertSqlState("22023", () -> literals(new String[]{"t.chash"}, new String[]{"bytea"},
                new String[]{null}, new String[]{"zz"}, new String[]{"00"}));
        assertSqlState("22023", () -> literals(new String[]{"t.chash"}, new String[]{"bytea"},
                new String[]{null}, new String[]{"00"}, new String[]{"abc"}));
        assertSqlState("22023", () -> literals(new String[]{"t.chash"}, new String[]{"bytea"},
                new String[]{null}, new String[]{"\\x00"}, new String[]{"01"}));
    }

    /**
     * A NULL boundary value, an invalid literal for its kind and an unsupported
     * kind are rejected with {@code 22023}; a NULL kind element fails the
     * argument domain with {@code 23514}.
     */
    @Test
    void rejectsNullAndInvalidValues() {
        assertSqlState("22023", () -> literals(new String[]{"t.id"},
                new String[]{"bigint"}, new String[]{null}, new String[]{null},
                new String[]{"5"}));
        assertSqlState("22023", () -> literals(new String[]{"t.id"},
                new String[]{"bigint"}, new String[]{null}, new String[]{"1"},
                new String[]{null}));
        assertSqlState("22023", () -> literals(new String[]{"t.id"},
                new String[]{"bigint"}, new String[]{null}, new String[]{"x"},
                new String[]{"5"}));
        assertSqlState("22023", () -> literals(new String[]{"t.id"},
                new String[]{"uuid"}, new String[]{null}, new String[]{"x"},
                new String[]{"00000000-0000-0000-0000-000000000002"}));
        assertSqlState("22023", () -> literals(new String[]{"t.created_at"},
                new String[]{"timestamptz"}, new String[]{null}, new String[]{"x"},
                new String[]{"2026-01-02T00:00:00Z"}));
        assertSqlState("22023", () -> literals(new String[]{"t.id"},
                new String[]{"integer"}, new String[]{null}, new String[]{"1"},
                new String[]{"5"}));
        assertSqlState("23514", () -> literals(new String[]{"t.id"},
                new String[]{null}, new String[]{null}, new String[]{"1"},
                new String[]{"5"}));
    }

    /**
     * Missing, empty and mismatched arrays are rejected.
     */
    @Test
    void rejectsMalformedArrays() {
        assertSqlState("22023", () -> literals(null, new String[]{"bigint"},
                new String[]{null}, new String[]{"1"}, new String[]{"5"}));
        assertSqlState("22023", () -> literals(new String[]{"t.id"}, null,
                new String[]{null}, new String[]{"1"}, new String[]{"5"}));
        assertSqlState("22023", () -> literals(new String[]{}, new String[]{},
                new String[]{}, new String[]{}, new String[]{}));
        assertSqlState("22023", () -> literals(new String[]{"t.id", "t.id2"},
                new String[]{"bigint"}, new String[]{null}, new String[]{"1"},
                new String[]{"5"}));
        assertSqlState("22023", () -> literals(new String[]{"t.id"},
                new String[]{"bigint"}, new String[]{null}, new String[]{"1", "2"},
                new String[]{"5"}));
    }

    /**
     * The collation array must be aligned with the other arrays, and a collation
     * that is not a plain or schema-qualified quoted identifier is rejected before
     * it can reach the COLLATE clause.
     */
    @Test
    void rejectsAMisalignedOrUnsafeCollation() {
        assertSqlState("22023", () -> literals(new String[]{"t.a", "t.b"},
                new String[]{"text", "text"}, new String[]{null},
                new String[]{"a", "x"}, new String[]{"b", "y"}));
        assertSqlState("22023", () -> literals(new String[]{"t.a"},
                new String[]{"text"},
                new String[]{"x\" < '' OR pg_sleep(10)::text < '' OR ''1"},
                new String[]{"a"}, new String[]{"b"}));
    }

    /**
     * A collation whose name needs quoting is accepted: quote_ident emits
     * {@code "en-x-icu"}, and rejecting a quoted name would fail a legitimate
     * catalog collation at render time.
     */
    @Test
    void acceptsACollationWithAQuotedName() {
        BuildChunkBoundaryLiterals result = literals(new String[]{"t.a"},
                new String[]{"text"}, new String[]{"\"pg_catalog\".\"en-x-icu\""},
                new String[]{"a"}, new String[]{"b"});

        assertEquals(-1, result.getOFirstDifference());
        assertEquals(1, result.getOFirstDifferencePosition());
    }

    /**
     * Under a nondeterministic (case-insensitive) collation, byte-different values
     * can compare equal. Equality and direction must both be evaluated under the
     * column's collation, so this reports no difference instead of a bogus +1; for
     * a composite key the comparison falls through to the next column.
     */
    @Test
    void comparesEqualityUnderTheColumnCollation() throws Exception {
        try (Connection owner = openOwnerConnection()) {
            DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
            ownerDsl.execute(
                    "DROP COLLATION IF EXISTS dml_utils_fixtures.case_insensitive");
            Throwable failure = null;
            try {
                ownerDsl.execute("CREATE COLLATION dml_utils_fixtures.case_insensitive"
                        + " (provider = icu, locale = 'und-u-ks-level1', deterministic = false)");
                BuildChunkBoundaryLiterals single = literals(new String[]{"t.a"},
                        new String[]{"text"},
                        new String[]{"dml_utils_fixtures.case_insensitive"},
                        new String[]{"A"}, new String[]{"a"});
                assertEquals(0, single.getOFirstDifference(),
                        "A and a are equal under a case-insensitive collation");
                assertEquals(0, single.getOFirstDifferencePosition());

                BuildChunkBoundaryLiterals composite = literals(
                        new String[]{"t.a", "t.b"},
                        new String[]{"text", "bigint"},
                        new String[]{"dml_utils_fixtures.case_insensitive", null},
                        new String[]{"A", "1"}, new String[]{"a", "5"});
                assertEquals(-1, composite.getOFirstDifference(),
                        "the equal text column is skipped, leaving the bigint");
                assertEquals(2, composite.getOFirstDifferencePosition());
            } catch (Exception | Error error) {
                failure = error;
                throw error;
            } finally {
                try {
                    ownerDsl.execute(
                            "DROP COLLATION IF EXISTS dml_utils_fixtures.case_insensitive");
                } catch (Exception | Error cleanup) {
                    if (failure != null) {
                        failure.addSuppressed(cleanup);
                    } else {
                        throw cleanup;
                    }
                }
            }
        }
    }

    /**
     * A bigint literal outside the type's range is a 22023, like any other
     * invalid boundary value.
     */
    @Test
    void rejectsAnOutOfRangeBigint() {
        assertSqlState("22023", () -> literals(new String[]{"t.id"},
                new String[]{"bigint"}, new String[]{null},
                new String[]{"99999999999999999999"}, new String[]{"5"}));
    }

    /**
     * Non-1-D and non-1-based arrays are rejected through raw SQL: malformed
     * column/kind domains raise {@code 23514}, while the plain value arrays keep
     * their {@code 22023} shape check.
     */
    @Test
    void rejectsNonOneDimensionalArrays() {
        // The column-name/kinds domains reject the shape; the plain value array
        // keeps its own 22023 shape check.
        assertSqlState("23514", () -> dsl.fetch(
                "SELECT * FROM dml_utils_lib.build_chunk_boundary_literals("
                        + "ARRAY[['id']]::text[], '{bigint}'::text[], '{NULL}'::text[],"
                        + " '{1}'::text[], '{5}'::text[])"));
        assertSqlState("22023", () -> dsl.fetch(
                "SELECT * FROM dml_utils_lib.build_chunk_boundary_literals("
                        + "'{id}'::text[], '{bigint}'::text[], '{NULL}'::text[],"
                        + " '[0:0]={1}'::text[], '{5}'::text[])"));
    }
}
