package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.udt.records.MigrationKeyRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.MigrationKeyPairValues;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code dml_utils_lib.migration_key_pair_values}: it flattens a chunk's
 * start and end boundary keys together, position-aligned and in key order, and
 * rejects malformed kinds.
 */
class MigrationKeyPairValuesTest extends PostgresTestBase {

    /**
     * A single-column bigint key yields the start and end values.
     */
    @Test
    void flattensBothBoundsForABigintKey() {
        MigrationKeyPairValues values = Routines.migrationKeyPairValues(
                dsl.configuration(),
                new MigrationKeyRecord(new Long[]{1L}, null, null, null, null),
                new MigrationKeyRecord(new Long[]{10L}, null, null, null, null),
                new String[]{"bigint"});

        assertArrayEquals(new String[]{"1"}, values.getOStartValues());
        assertArrayEquals(new String[]{"10"}, values.getOEndValues());
    }

    /**
     * The helper pins search_path, so an unqualified operator or built-in in its
     * body cannot be shadowed by a caller schema.
     */
    @Test
    void pinsTheSearchPath() {
        var row = dsl.fetchOne("""
                        SELECT coalesce(pg_catalog.array_to_string(p.proconfig, ','), '')
                        FROM pg_catalog.pg_proc AS p
                        WHERE p.pronamespace = 'dml_utils_lib'::pg_catalog.regnamespace
                          AND p.proname = 'migration_key_pair_values'
                        """);
        assertNotNull(row, "migration_key_pair_values must exist in dml_utils_lib");
        String config = row.get(0, String.class);
        assertTrue(config.toLowerCase(java.util.Locale.ROOT)
                        .contains("search_path=pg_catalog, pg_temp"),
                () -> "migration_key_pair_values must pin search_path to"
                        + " pg_catalog, pg_temp: " + config);
    }

    /**
     * Both boundaries are validated like i_key_kinds: a non-1-based,
     * multidimensional or short present array raises {@code 22023} instead of
     * yielding the wrong element or a NULL.
     */
    @Test
    void rejectsMalformedValueArrays() {
        assertSqlState("22023", () -> dsl.fetchOne(
                "SELECT dml_utils_lib.migration_key_pair_values("
                        + "ROW('[0:1]={1,2}'::bigint[], NULL, NULL, NULL, NULL)"
                        + "::dml_utils_data.migration_key,"
                        + " ROW(ARRAY[1, 2]::bigint[], NULL, NULL, NULL, NULL)"
                        + "::dml_utils_data.migration_key, ARRAY['bigint', 'bigint'])"));
        assertSqlState("22023", () -> dsl.fetchOne(
                "SELECT dml_utils_lib.migration_key_pair_values("
                        + "ROW(ARRAY[1]::bigint[], NULL, NULL, NULL, NULL)"
                        + "::dml_utils_data.migration_key,"
                        + " ROW('[1:1][1:1]={{1}}'::bigint[], NULL, NULL, NULL, NULL)"
                        + "::dml_utils_data.migration_key, ARRAY['bigint'])"));
        assertSqlState("22023", () -> dsl.fetchOne(
                "SELECT dml_utils_lib.migration_key_pair_values("
                        + "ROW(ARRAY[1]::bigint[], NULL, NULL, NULL, NULL)"
                        + "::dml_utils_data.migration_key,"
                        + " ROW(ARRAY[1]::bigint[], NULL, NULL, NULL, NULL)"
                        + "::dml_utils_data.migration_key, ARRAY['bigint', 'bigint'])"));
    }

    /**
     * A two-column, mixed-kind key keeps each bound's values at their key
     * positions.
     */
    @Test
    void flattensBothBoundsForAMixedCompositeKey() {
        MigrationKeyPairValues values = Routines.migrationKeyPairValues(
                dsl.configuration(),
                new MigrationKeyRecord(new Long[]{1L, null}, new String[]{null, "x"}, null, null, null),
                new MigrationKeyRecord(new Long[]{2L, null}, new String[]{null, "y"}, null, null, null),
                new String[]{"bigint", "text"});

        assertArrayEquals(new String[]{"1", "x"}, values.getOStartValues());
        assertArrayEquals(new String[]{"2", "y"}, values.getOEndValues());
    }

    /**
     * A four-column key, the supported maximum and the nexus chunks shape (text,
     * text, bytea, text), keeps each bound's values at their key positions, with
     * the bytea column third as bare hex.
     */
    @Test
    void flattensBothBoundsForAFourColumnKey() {
        MigrationKeyPairValues values = Routines.migrationKeyPairValues(
                dsl.configuration(),
                new MigrationKeyRecord(null, new String[]{"t0", "a", null, "m1"}, null, null,
                        new byte[][]{null, null, new byte[]{0x00, (byte) 0xff}, null}),
                new MigrationKeyRecord(null, new String[]{"t1", "b", null, "m2"}, null, null,
                        new byte[][]{null, null, new byte[]{(byte) 0xab}, null}),
                new String[]{"text", "text", "bytea", "text"});

        assertArrayEquals(new String[]{"t0", "a", "00ff", "m1"}, values.getOStartValues());
        assertArrayEquals(new String[]{"t1", "b", "ab", "m2"}, values.getOEndValues());
    }

    /**
     * A timestamptz key yields the start and end values as text that casts back
     * to the original instants.
     */
    @Test
    void flattensBothBoundsForATimestamptzKey() {
        OffsetDateTime start = OffsetDateTime.parse("2026-01-01T00:00:00Z");
        OffsetDateTime end = OffsetDateTime.parse("2026-01-02T00:00:00Z");

        MigrationKeyPairValues values = Routines.migrationKeyPairValues(
                dsl.configuration(),
                new MigrationKeyRecord(null, null, null, new OffsetDateTime[]{start}, null),
                new MigrationKeyRecord(null, null, null, new OffsetDateTime[]{end}, null),
                new String[]{"timestamptz"});

        assertEquals(start.toInstant(), dsl.select(
                        DSL.inline(values.getOStartValues()[0]).cast(OffsetDateTime.class))
                .fetchOne(0, OffsetDateTime.class).toInstant());
        assertEquals(end.toInstant(), dsl.select(
                        DSL.inline(values.getOEndValues()[0]).cast(OffsetDateTime.class))
                .fetchOne(0, OffsetDateTime.class).toInstant());
    }

    /**
     * A bytea key yields its bytes as bare hex digits, in the same form whatever
     * {@code bytea_output} is (checked in the default session and in one set to
     * {@code escape} output, where {@code bytea::text} differs), at its own
     * position of a composite key.
     */
    @Test
    void flattensBothBoundsForAByteaKeyAsHex() throws SQLException {
        MigrationKeyRecord start = new MigrationKeyRecord(null, new String[]{"a", null},
                null, null, new byte[][]{null, new byte[]{0x00, (byte) 0xff}});
        MigrationKeyRecord end = new MigrationKeyRecord(null, new String[]{"a", null},
                null, null, new byte[][]{null, new byte[]{0x01, (byte) 0x80}});
        String[] kinds = {"text", "bytea"};

        MigrationKeyPairValues values = Routines.migrationKeyPairValues(
                dsl.configuration(), start, end, kinds);
        assertArrayEquals(new String[]{"a", "00ff"}, values.getOStartValues());
        assertArrayEquals(new String[]{"a", "0180"}, values.getOEndValues());

        try (Connection connection = openTestConnection()) {
            DSLContext escape = DSL.using(connection, SQLDialect.POSTGRES);
            escape.execute("SET bytea_output = 'escape'");
            assertEquals("\\000\\377", escape.fetchOne(
                            "SELECT pg_catalog.decode('00ff', 'hex')::text")
                    .get(0, String.class),
                    "the session really prints bytea in escape form");

            MigrationKeyPairValues escaped = Routines.migrationKeyPairValues(
                    escape.configuration(), start, end, kinds);
            assertArrayEquals(new String[]{"a", "00ff"}, escaped.getOStartValues());
            assertArrayEquals(new String[]{"a", "0180"}, escaped.getOEndValues());
        }
    }

    /**
     * An absent array or a NULL element at a position yields a NULL value there,
     * keeping the result's arity instead of shifting the later values.
     */
    @Test
    void keepsTheArityForAbsentOrNullPositions() {
        MigrationKeyPairValues values = Routines.migrationKeyPairValues(
                dsl.configuration(),
                new MigrationKeyRecord(null, null, null, null, null),
                new MigrationKeyRecord(new Long[]{null}, null, null, null, null),
                new String[]{"bigint"});

        assertArrayEquals(new String[]{null}, values.getOStartValues());
        assertArrayEquals(new String[]{null}, values.getOEndValues());
    }

    /**
     * An unsupported kind and an empty or NULL kinds array are rejected with
     * {@code 22023}.
     */
    @Test
    void rejectsUnsupportedOrEmptyKinds() {
        MigrationKeyRecord key = new MigrationKeyRecord(new Long[]{1L}, null, null, null, null);

        assertSqlState("22023", () -> Routines.migrationKeyPairValues(
                dsl.configuration(), key, key, new String[]{"numeric"}));
        assertSqlState("22023", () -> Routines.migrationKeyPairValues(
                dsl.configuration(), key, key, new String[]{}));
        assertSqlState("22023", () -> Routines.migrationKeyPairValues(
                dsl.configuration(), key, key,
                new String[]{"bigint", "bigint", "bigint", "bigint", "bigint"}));
        assertSqlState("22023", () -> Routines.migrationKeyPairValues(
                dsl.configuration(), key, key, null));
    }
}
