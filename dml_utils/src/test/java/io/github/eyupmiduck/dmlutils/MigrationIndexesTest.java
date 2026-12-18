package io.github.eyupmiduck.dmlutils;

import org.jooq.Record;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the supporting indexes on the {@code dml_utils_data} tables: every
 * foreign key has a valid index leading with its referencing columns, and the
 * partition-wise boundary leaf index has the expected columns, partial
 * predicate and comment.
 */
class MigrationIndexesTest extends PostgresTestBase {

    /**
     * Every foreign key in dml_utils_data is supported by a valid index whose
     * leading columns match the referencing columns in order, so cascades and
     * parent lookups do not scan the child table.
     */
    @Test
    void everyForeignKeyHasASupportingIndex() {
        List<Record> foreignKeys = dsl.fetch("""
                SELECT con.conname,
                       con.conrelid::regclass::text AS table_name,
                       ARRAY(
                           SELECT a.attname::text
                           FROM pg_catalog.unnest(con.conkey) WITH ORDINALITY AS k(attnum, ord)
                           JOIN pg_catalog.pg_attribute AS a
                                ON a.attrelid = con.conrelid AND a.attnum = k.attnum
                           ORDER BY k.ord
                       ) AS key_columns
                FROM pg_catalog.pg_constraint AS con
                         JOIN pg_catalog.pg_namespace AS n ON n.oid = con.connamespace
                WHERE con.contype = 'f'
                  AND n.nspname = 'dml_utils_data'
                ORDER BY con.conname
                """);
        assertFalse(foreignKeys.isEmpty(), "dml_utils_data has foreign keys");

        for (Record foreignKey : foreignKeys) {
            String tableName = foreignKey.get("table_name", String.class);
            String[] keyColumns = foreignKey.get("key_columns", String[].class);
            List<String[]> indexColumns = dsl.fetch("""
                    SELECT ARRAY(
                               SELECT a.attname::text
                               FROM pg_catalog.unnest(i.indkey) WITH ORDINALITY AS k(attnum, ord)
                               LEFT JOIN pg_catalog.pg_attribute AS a
                                     ON a.attrelid = i.indrelid AND a.attnum = k.attnum
                               WHERE k.ord <= i.indnkeyatts
                               ORDER BY k.ord
                           ) AS column_names
                    FROM pg_catalog.pg_index AS i
                             JOIN pg_catalog.pg_class AS c ON c.oid = i.indexrelid
                             JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                    WHERE i.indrelid = ?::pg_catalog.regclass
                      AND n.nspname = 'dml_utils_data'
                      AND i.indisvalid
                      AND i.indisready
                      AND (i.indpred IS NULL
                           OR (c.relname = 'migration_boundary_leaf_idx'
                               AND pg_catalog.pg_get_expr(i.indpred, i.indrelid)
                                   LIKE '%leaf_ordinal IS NOT NULL%'))
                    ORDER BY c.relname
                    """, tableName).getValues("column_names", String[].class);

            boolean supported = indexColumns.stream().anyMatch(columns -> {
                if (columns.length < keyColumns.length) {
                    return false;
                }
                for (int position = 0; position < keyColumns.length; position++) {
                    if (!keyColumns[position].equals(columns[position])) {
                        return false;
                    }
                }
                return true;
            });
            assertTrue(supported,
                    () -> "foreign key " + foreignKey.get("conname", String.class)
                            + " on " + tableName + " needs an index leading with "
                            + Arrays.toString(keyColumns));
        }
    }

    /**
     * The boundary leaf index leads with (run_id, leaf_ordinal, boundary_no), is
     * restricted to partition-wise boundaries whose leaf_ordinal is non-NULL, is
     * valid and carries a comment naming its FK and leaf-read consumers.
     */
    @Test
    void boundaryLeafIndexHasExpectedShapeAndComment() {
        List<String> columns = dsl.fetch("""
                SELECT a.attname::text
                FROM pg_catalog.pg_index AS i
                         JOIN pg_catalog.pg_class AS c ON c.oid = i.indexrelid
                         JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                         CROSS JOIN LATERAL pg_catalog.unnest(i.indkey)
                             WITH ORDINALITY AS k(attnum, ord)
                         JOIN pg_catalog.pg_attribute AS a
                              ON a.attrelid = i.indrelid AND a.attnum = k.attnum
                WHERE n.nspname = 'dml_utils_data'
                  AND c.relname = 'migration_boundary_leaf_idx'
                ORDER BY k.ord
                """).getValues(0, String.class);
        assertEquals(List.of("run_id", "leaf_ordinal", "boundary_no"), columns);

        Record metadata = dsl.fetchOne("""
                SELECT i.indisvalid,
                       i.indisready,
                       pg_catalog.pg_get_expr(i.indpred, i.indrelid) AS predicate,
                       pg_catalog.obj_description(i.indexrelid, 'pg_class') AS comment
                FROM pg_catalog.pg_index AS i
                         JOIN pg_catalog.pg_class AS c ON c.oid = i.indexrelid
                         JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                WHERE n.nspname = 'dml_utils_data'
                  AND c.relname = 'migration_boundary_leaf_idx'
                """);
        assertNotNull(metadata, "migration_boundary_leaf_idx must exist");
        assertTrue(metadata.get("indisvalid", Boolean.class), "the index must be valid");
        assertTrue(metadata.get("indisready", Boolean.class), "the index must be ready");
        String predicate = metadata.get("predicate", String.class);
        assertNotNull(predicate, "the index must be partial");
        assertTrue(predicate.contains("leaf_ordinal IS NOT NULL"),
                () -> "unexpected predicate: " + predicate);
        String comment = metadata.get("comment", String.class);
        assertNotNull(comment, "the index must have a comment");
        assertTrue(comment.contains("migration_boundary_leaf_fk"),
                () -> "the comment must name the FK it supports: " + comment);
        assertTrue(comment.contains("calculate_migration_leaf"),
                () -> "the comment must name the leaf reads it supports: " + comment);
    }
}
