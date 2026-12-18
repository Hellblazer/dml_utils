package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.changelogvalidator.testing.TestResources;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the {@code 005-create-domains} rollback drops every type and
 * domain its forward changeset creates, so a rollback (or a re-apply after one)
 * cannot leave an orphan behind and fail with "type already exists".
 */
class DomainRollbackTest {

    private static final String FORWARD =
            "db/changelog/changes/sql_changes/005-create-domains.sql";
    private static final String ROLLBACK =
            "db/changelog/changes/rollback/005-create-domains-rollback.sql";

    private static final String DEFAULT_SCHEMA = "dml_utils_data";
    private static final Pattern CREATED = Pattern.compile(
            "\\bCREATE\\s+(TYPE|DOMAIN)\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([a-z0-9_.]+)",
            Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);
    private static final Pattern DROPPED = Pattern.compile(
            "\\bDROP\\s+(TYPE|DOMAIN)\\s+(?:IF\\s+EXISTS\\s+)?([a-z0-9_.]+)",
            Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);

    private static Set<String> matches(Pattern pattern, String text) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            String kind = matcher.group(1).toUpperCase(java.util.Locale.ROOT);
            String name = matcher.group(2).toLowerCase(java.util.Locale.ROOT);
            if (!name.contains(".")) {
                name = DEFAULT_SCHEMA + "." + name;
            }
            found.add(kind + " " + name);
        }
        return found;
    }

    private static Set<String> difference(Set<String> left, Set<String> right) {
        Set<String> missing = new LinkedHashSet<>(left);
        missing.removeAll(right);
        return missing;
    }

    /**
     * Every {@code CREATE TYPE}/{@code CREATE DOMAIN} in the forward changeset has
     * a matching {@code DROP ... IF EXISTS} in its rollback.
     */
    @Test
    void rollbackDropsEveryTypeAndDomainTheChangesetCreates() throws Exception {
        Set<String> created = matches(CREATED, TestResources.read(FORWARD));
        Set<String> dropped = matches(DROPPED, TestResources.read(ROLLBACK));

        Set<String> expected = Set.of(
                "TYPE dml_utils_data.migration_key",
                "TYPE dml_utils_data.chunking_strategy",
                "DOMAIN dml_utils_data.positive_integer",
                "DOMAIN dml_utils_data.non_negative_integer",
                "DOMAIN dml_utils_data.positive_bigint",
                "DOMAIN dml_utils_data.non_negative_bigint",
                "DOMAIN dml_utils_data.non_null_text",
                "DOMAIN dml_utils_data.non_null_bigint",
                "DOMAIN dml_utils_data.non_null_timestamptz",
                "DOMAIN dml_utils_data.non_null_oid",
                "DOMAIN dml_utils_data.non_null_boolean",
                "DOMAIN dml_utils_data.non_null_element_integer_array",
                "DOMAIN dml_utils_data.non_null_element_bigint_array",
                "DOMAIN dml_utils_data.non_null_element_text_array",
                "DOMAIN dml_utils_data.non_null_element_name_array");
        assertEquals(expected, created,
                "the forward changeset should create exactly the expected objects");
        assertTrue(dropped.containsAll(created),
                "the rollback must drop every created object; missing "
                        + difference(created, dropped));
    }
}
