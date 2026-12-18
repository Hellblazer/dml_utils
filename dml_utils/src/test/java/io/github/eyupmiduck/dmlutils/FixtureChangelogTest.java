package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.testing.TestResources;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the fixture changelog's re-apply promise: its table/index and grant
 * statements are idempotent, so they can run again against a database whose
 * fixture objects survived a lost Liquibase history. The schema changeset's
 * re-apply is guarded by its Liquibase precondition (and the template build
 * applies that), so only the files without it are replayed here.
 */
class FixtureChangelogTest extends PostgresTestBase {

    private static final List<String> CHANGES = List.of(
            "db/changelog-fixtures/changes/002-create-fixture-tables.sql",
            "db/changelog-fixtures/changes/003-grant-fixtures.sql",
            "db/changelog-fixtures/changes/004-create-target-tables.sql");

    /**
     * Replaying the fixture table and grant SQL against the populated database is
     * a no-op, so a re-apply after a lost history does not fail with "already
     * exists".
     *
     * @throws Exception if the SQL cannot be executed
     */
    @Test
    void replayingTheFixtureSqlIsANoOp() throws Exception {
        assertTrue(Boolean.TRUE.equals(dsl.fetchOne(
                        "SELECT pg_catalog.to_regclass('dml_utils_fixtures.test_bigint')"
                                + " IS NOT NULL").get(0, Boolean.class)),
                "the representative fixture table exists before replay");
        List<String> before = fixtureCatalogSnapshot();
        assertFalse(before.isEmpty(), "the fixture catalog snapshot is non-empty");

        for (String resource : CHANGES) {
            executeAsOwner(TestResources.read(resource));
        }

        assertEquals(before, fixtureCatalogSnapshot(),
                "replaying the fixture SQL leaves relations and grants unchanged");
        assertTrue(before.stream().anyMatch(entry -> entry.startsWith("grant:")
                        && entry.contains("dml_utils_test")),
                "the fixture grants are present");
    }

    /**
     * Captures the fixture schema's relation identities and table grants as a
     * deterministic catalog snapshot.
     *
     * @return one description per relation and grant, sorted
     */
    private List<String> fixtureCatalogSnapshot() {
        return dsl.fetch("""
                        SELECT 'relation:' || c.relkind::text || ':' || n.nspname || '.'
                                   || c.relname || ':' || c.oid
                        FROM pg_catalog.pg_class AS c
                                 JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                        WHERE n.nspname = 'dml_utils_fixtures'
                        UNION ALL
                        SELECT 'grant:' || grantee || ':' || privilege_type || ':'
                                   || table_schema || '.' || table_name
                        FROM information_schema.role_table_grants
                        WHERE table_schema = 'dml_utils_fixtures'
                        ORDER BY 1
                        """)
                .map(row -> row.get(0, String.class));
    }
}
