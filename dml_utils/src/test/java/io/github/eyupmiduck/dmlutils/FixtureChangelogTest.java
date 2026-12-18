package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.testing.TestResources;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.ArrayList;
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

    private static final String CHANGELOG =
            "db/changelog-fixtures/db.changelog-fixtures.xml";

    /**
     * Reads the forward SQL files of the fixture changelog's replayable
     * changesets, skipping changesets guarded by a precondition.
     *
     * @return the classpath resources to replay
     * @throws Exception if the changelog cannot be parsed
     */
    private static List<String> replayableChanges() throws Exception {
        Document document = DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(new InputSource(new StringReader(TestResources.read(CHANGELOG))));
        List<String> resources = new ArrayList<>();
        NodeList changeSets = document.getElementsByTagName("changeSet");
        for (int i = 0; i < changeSets.getLength(); i++) {
            Element changeSet = (Element) changeSets.item(i);
            if (hasChild(changeSet, "preConditions")) {
                continue;
            }
            for (Node child = changeSet.getFirstChild(); child != null;
                 child = child.getNextSibling()) {
                if (child.getNodeType() == Node.ELEMENT_NODE
                        && "sqlFile".equals(child.getNodeName())) {
                    Element sqlFile = (Element) child;
                    String path = sqlFile.getAttribute("path");
                    if ("true".equals(sqlFile.getAttribute("relativeToChangelogFile"))) {
                        path = "db/changelog-fixtures/" + path;
                    }
                    resources.add(path);
                }
            }
        }
        assertFalse(resources.isEmpty(), "the fixture changelog has replayable SQL files");
        return resources;
    }

    /**
     * Whether an element has a direct child with the given tag name.
     *
     * @param parent the parent element
     * @param name   the child tag name
     * @return true when such a child exists
     */
    private static boolean hasChild(Element parent, String name) {
        for (Node child = parent.getFirstChild(); child != null;
             child = child.getNextSibling()) {
            if (child.getNodeType() == Node.ELEMENT_NODE && name.equals(child.getNodeName())) {
                return true;
            }
        }
        return false;
    }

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

        for (String resource : replayableChanges()) {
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
