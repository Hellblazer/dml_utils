package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.routines.FirstMigrationAttemptError;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.OffsetDateTime;
import java.util.List;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the attempt-scoped failure signal: {@code migration_run_attempt_failed}
 * ignores older errors and reports a committed error from the current attempt,
 * {@code first_migration_attempt_error} selects the earliest error by
 * {@code created_at, error_id}, the clock assumption holds when a separate
 * transaction records the error, the caller role can call both routines, and
 * the supporting index has the expected columns and comment.
 */
class MigrationRunAttemptFailureTest extends PostgresTestBase {

    /**
     * Empties the fixture and migration metadata between tests.
     */
    @BeforeEach
    void reset() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
        dsl.truncate(TEST_BIGINT).execute();
        seedBigint(1);
    }

    /**
     * No errors means the attempt has not failed.
     */
    @Test
    void attemptHasNotFailedWithoutErrors() {
        long runId = createRunWithBoundary();
        OffsetDateTime attempt = clockTimestamp();

        assertFalse(Routines.migrationRunAttemptFailed(
                dsl.configuration(), runId, attempt));
    }

    /**
     * An error recorded before the current attempt timestamp belongs to an older
     * call and does not latch the new attempt.
     */
    @Test
    void errorOlderThanTheAttemptDoesNotFailIt() throws Exception {
        long runId = createRunWithBoundary();
        try (Connection errorWriter = openTestConnection()) {
            errorWriter.setAutoCommit(true);
            DSLContext writer = DSL.using(errorWriter, SQLDialect.POSTGRES);
            Routines.recordMigrationError(writer.configuration(), runId, 0L,
                    "22012", "older failure");
        }
        OffsetDateTime attempt = clockTimestamp();

        assertFalse(Routines.migrationRunAttemptFailed(
                        dsl.configuration(), runId, attempt),
                "an error from an earlier processing call must be ignored");
    }

    /**
     * An error recorded and committed in another session after the attempt starts
     * latches the attempt, and the first-error lookup returns its boundary,
     * SQLSTATE and message.
     *
     * @throws Exception if the helper connection fails
     */
    @Test
    void errorCommittedAfterTheAttemptStartFailsIt() throws Exception {
        long runId = createRunWithBoundary();
        OffsetDateTime attempt = clockTimestamp();

        try (Connection errorWriter = openTestConnection()) {
            errorWriter.setAutoCommit(true);
            DSLContext writer = DSL.using(errorWriter, SQLDialect.POSTGRES);
            Routines.recordMigrationError(writer.configuration(), runId, 0L,
                    "23505", "duplicate key");
        }

        assertTrue(Routines.migrationRunAttemptFailed(
                dsl.configuration(), runId, attempt));
        FirstMigrationAttemptError first = Routines.firstMigrationAttemptError(
                dsl.configuration(), runId, attempt);
        assertEquals(0L, first.getOBoundaryNo());
        assertEquals("23505", first.getOSqlstate());
        assertEquals("duplicate key", first.getOMessage());

        OffsetDateTime errorCreatedAt = dsl.select(MIGRATION_ERROR.CREATED_AT)
                .from(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId))
                .fetchOne(MIGRATION_ERROR.CREATED_AT);
        assertNotNull(errorCreatedAt, "the error row records created_at");
        assertTrue(Routines.migrationRunAttemptFailed(
                        dsl.configuration(), runId, errorCreatedAt),
                "created_at equal to the attempt timestamp is inclusive");
        assertFalse(Routines.migrationRunAttemptFailed(
                        dsl.configuration(), runId, errorCreatedAt.plusNanos(1_000)),
                "one microsecond after the error timestamp is not a failure");
    }

    /**
     * The earliest error of an attempt is ordered by created_at and then
     * error_id: two sessions with different transaction start times return the
     * one whose transaction started earlier even if its row was inserted later,
     * and errors with the same created_at use error_id order.
     *
     * @throws Exception if the helper connections fail
     */
    @Test
    void firstErrorUsesCreatedAtThenErrorIdOrder() throws Exception {
        long runId = createRunWithBoundary();
        OffsetDateTime attempt = clockTimestamp();

        try (Connection earlier = openTestConnection();
             Connection later = openTestConnection()) {
            earlier.setAutoCommit(false);
            later.setAutoCommit(false);
            DSLContext earlierTx = DSL.using(earlier, SQLDialect.POSTGRES);
            DSLContext laterTx = DSL.using(later, SQLDialect.POSTGRES);

            // Start the earlier transaction (fixing its now()) before the later
            // one records and commits its error; its insert then gets a larger
            // error_id but an earlier created_at.
            earlierTx.fetchOne("SELECT 1");
            Routines.recordMigrationError(laterTx.configuration(), runId, 0L,
                    "40P01", "later transaction");
            later.commit();
            Routines.recordMigrationError(earlierTx.configuration(), runId, 0L,
                    "22012", "earlier transaction");
            earlier.commit();
        }

        FirstMigrationAttemptError first = Routines.firstMigrationAttemptError(
                dsl.configuration(), runId, attempt);
        assertEquals("22012", first.getOSqlstate(),
                "created_at ordering must win over error_id insertion order");
        assertEquals("earlier transaction", first.getOMessage());

        // Same transaction => same created_at; error_id breaks the tie.
        long tieRunId = createRunWithBoundary();
        try (Connection same = openTestConnection()) {
            same.setAutoCommit(false);
            DSLContext tx = DSL.using(same, SQLDialect.POSTGRES);
            Routines.recordMigrationError(tx.configuration(), tieRunId, 0L,
                    "22023", "first same-time");
            Routines.recordMigrationError(tx.configuration(), tieRunId, 0L,
                    "22023", "second same-time");
            same.commit();
        }
        FirstMigrationAttemptError sameTimeFirst = Routines.firstMigrationAttemptError(
                dsl.configuration(), tieRunId, attempt);
        // The supporting (run_id, created_at, error_id) index also emits ties in
        // error_id order, so this observable result is consistent with the
        // tie-break but does not independently prove the explicit ORDER BY.
        assertEquals("first same-time", sameTimeFirst.getOMessage(),
                "the earliest same-time error is returned");
    }

    /**
     * The clock assumption holds repeatedly: after taking the attempt timestamp,
     * a separate transaction that records an error always has created_at at or
     * after it.
     *
     * @throws Exception if the writer connection fails
     */
    @Test
    void laterRecordedErrorsAreNeverOlderThanTheAttemptTimestamp() throws Exception {
        long runId = createRunWithBoundary();
        OffsetDateTime attempt = clockTimestamp();

        try (Connection writerConnection = openTestConnection()) {
            writerConnection.setAutoCommit(true);
            DSLContext writer = DSL.using(writerConnection, SQLDialect.POSTGRES);
            for (int i = 0; i < 100; i++) {
                Routines.recordMigrationError(writer.configuration(), runId, 0L,
                        "22012", "probe-" + i);
            }
        }

        assertEquals(100, dsl.fetchCount(MIGRATION_ERROR,
                MIGRATION_ERROR.RUN_ID.eq(runId)), "all probe errors were recorded");
        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR,
                        MIGRATION_ERROR.RUN_ID.eq(runId)
                                .and(MIGRATION_ERROR.CREATED_AT.lt(attempt))),
                "no later transaction may have created_at before the attempt timestamp");
    }

    /**
     * Both routines are callable as {@code dml_utils_caller}.
     *
     * @throws Exception if the caller connection fails
     */
    @Test
    void callerCanReadTheAttemptFailureSignal() throws Exception {
        long runId = createRunWithBoundary();
        OffsetDateTime attempt = clockTimestamp();
        Routines.recordMigrationError(dsl.configuration(), runId, 0L,
                "22012", "caller-visible");

        try (Connection callerConnection = openTestConnection()) {
            callerConnection.setAutoCommit(true);
            setRole(callerConnection, "dml_utils_caller");
            DSLContext caller = DSL.using(callerConnection, SQLDialect.POSTGRES);

            assertTrue(Routines.migrationRunAttemptFailed(
                    caller.configuration(), runId, attempt));
            FirstMigrationAttemptError first = Routines.firstMigrationAttemptError(
                    caller.configuration(), runId, attempt);
            assertEquals("22012", first.getOSqlstate());
            assertEquals("caller-visible", first.getOMessage());
        }
    }

    /**
     * The supporting index exists on (run_id, created_at, error_id) and carries
     * its comment.
     */
    @Test
    void attemptFailureIndexHasTheExpectedColumnsAndComment() {
        List<String> columns = dsl.fetch("""
                SELECT a.attname
                FROM pg_catalog.pg_index AS i
                         JOIN pg_catalog.pg_class AS c ON c.oid = i.indexrelid
                         JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                         CROSS JOIN LATERAL pg_catalog.unnest(i.indkey)
                             WITH ORDINALITY AS k(attnum, ordinality)
                         JOIN pg_catalog.pg_attribute AS a
                              ON a.attrelid = i.indrelid AND a.attnum = k.attnum
                WHERE n.nspname = 'dml_utils_data'
                  AND i.indrelid = 'dml_utils_data.migration_error'::regclass
                  AND c.relname = 'migration_error_run_created_error_idx'
                ORDER BY k.ordinality
                """).getValues(0, String.class);
        assertEquals(List.of("run_id", "created_at", "error_id"), columns);

        Record commentRow = dsl.fetchOne("""
                SELECT i.indisvalid,
                       pg_catalog.obj_description(i.indexrelid, 'pg_class') AS comment
                FROM pg_catalog.pg_index AS i
                         JOIN pg_catalog.pg_class AS c ON c.oid = i.indexrelid
                         JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                WHERE n.nspname = 'dml_utils_data'
                  AND i.indrelid = 'dml_utils_data.migration_error'::regclass
                  AND c.relname = 'migration_error_run_created_error_idx'
                """);
        assertNotNull(commentRow, "the attempt failure index must exist");
        assertTrue(commentRow.get("indisvalid", Boolean.class), "the index must be valid");
        String comment = commentRow.get("comment", String.class);
        assertNotNull(comment, "the index must have a comment");
        assertTrue(comment.contains("migration_run_attempt_failed"));
    }

    /**
     * NULL arguments are rejected by the non-null domains with {@code 23514}.
     */
    @Test
    void rejectsNullArgumentsThroughDomains() {
        OffsetDateTime now = OffsetDateTime.now();
        assertDomainViolation(() -> Routines.migrationRunAttemptFailed(
                dsl.configuration(), null, now));
        assertDomainViolation(() -> Routines.migrationRunAttemptFailed(
                dsl.configuration(), 1L, null));
        assertDomainViolation(() -> Routines.firstMigrationAttemptError(
                dsl.configuration(), null, now));
        assertDomainViolation(() -> Routines.firstMigrationAttemptError(
                dsl.configuration(), 1L, null));
    }

    private long createRunWithBoundary() {
        return populateSingleRelationWithLabelPrefix("attempt-failure", 1);
    }

    private OffsetDateTime clockTimestamp() {
        return dsl.fetchOne("SELECT pg_catalog.clock_timestamp()")
                .get(0, OffsetDateTime.class);
    }
}
