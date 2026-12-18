package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils.tables.records.MigrationErrorsRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.records.MigrationErrorRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.udt.records.MigrationKeyRecord;
import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationBoundary.MIGRATION_BOUNDARY;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationError.MIGRATION_ERROR;
import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Verifies {@code dml_utils_lib.record_migration_error}: it inserts an error row for
 * a migration boundary, rejects invalid input, requires an existing boundary,
 * and is removed when the boundary is deleted.
 */
class MigrationErrorTest extends PostgresTestBase {

    /**
     * The error row is recorded with the given run, boundary, SQLSTATE and
     * message.
     */
    @Test
    void recordsTheErrorRow() {
        Long runId = insertRunWithBoundary();

        Routines.recordMigrationError(
                dsl.configuration(), runId, 0L, "22012", "division by zero");

        MigrationErrorRecord error = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId))
                .fetchOne();
        assertNotNull(error, "an error row should be recorded");
        assertEquals(runId, error.getRunId());
        assertEquals(0L, error.getBoundaryNo());
        assertEquals("22012", error.getSqlstate());
        assertEquals("division by zero", error.getMessage());
        assertNotNull(error.getCreatedAt());
        assertNotNull(error.getUpdatedAt());
    }

    /**
     * A worker failure with a NULL sqlstate/message is still recorded, using the
     * generic fallback values.
     */
    @Test
    void recordsAWorkerFailureWithFallbackValues() {
        Long runId = insertRunWithBoundary();

        Routines.recordMigrationWorkerFailure(
                dsl.configuration(), runId, 0L, null, null);

        MigrationErrorRecord error = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(runId))
                .fetchOne();
        assertNotNull(error, "the failure is recorded despite the NULL inputs");
        assertEquals("55000", error.getSqlstate());
        assertEquals("chunk failed without an error message", error.getMessage());
    }

    /**
     * A blank (ASCII-whitespace-only) sqlstate or message is normalized like NULL,
     * so the record is not lost to the non-null domain inside the worker.
     */
    @Test
    void recordsAWorkerFailureWithBlankValuesAsFallbacks() {
        Long blankBoth = insertRunWithBoundary();
        Routines.recordMigrationWorkerFailure(
                dsl.configuration(), blankBoth, 0L, " \t\r\f\013", "\n\r\f\013");

        MigrationErrorRecord both = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(blankBoth))
                .fetchOne();
        assertNotNull(both, "blank inputs still record the failure");
        assertEquals("55000", both.getSqlstate());
        assertEquals("chunk failed without an error message", both.getMessage());

        Long emptyBoth = insertRunWithBoundary();
        Routines.recordMigrationWorkerFailure(
                dsl.configuration(), emptyBoth, 0L, "", "");
        MigrationErrorRecord empty = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(emptyBoth))
                .fetchOne();
        assertNotNull(empty, "empty-string inputs still record the failure");
        assertEquals("55000", empty.getSqlstate());
        assertEquals("chunk failed without an error message", empty.getMessage());

        Long blankMessage = insertRunWithBoundary();
        Routines.recordMigrationWorkerFailure(
                dsl.configuration(), blankMessage, 0L, "22012", "\r\f\013");

        MigrationErrorRecord kept = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(blankMessage))
                .fetchOne();
        assertNotNull(kept, "a blank message still records the failure");
        assertEquals("22012", kept.getSqlstate(), "the sqlstate is kept");
        assertEquals("chunk failed without an error message", kept.getMessage());

        Long emptyMessage = insertRunWithBoundary();
        Routines.recordMigrationWorkerFailure(
                dsl.configuration(), emptyMessage, 0L, "22012", "");
        MigrationErrorRecord keptEmpty = dsl.selectFrom(MIGRATION_ERROR)
                .where(MIGRATION_ERROR.RUN_ID.eq(emptyMessage))
                .fetchOne();
        assertNotNull(keptEmpty, "an empty message still records the failure");
        assertEquals("22012", keptEmpty.getSqlstate(), "the sqlstate is kept");
        assertEquals("chunk failed without an error message", keptEmpty.getMessage());
    }

    /**
     * The worker-failure keys are non-null/non-negative domains.
     */
    @Test
    void rejectsNullWorkerFailureKeys() {
        Long runId = insertRunWithBoundary();
        assertDomainViolation(() -> Routines.recordMigrationWorkerFailure(
                dsl.configuration(), null, 0L, "22012", "boom"));
        assertDomainViolation(() -> Routines.recordMigrationWorkerFailure(
                dsl.configuration(), runId, null, "22012", "boom"));
        assertDomainViolation(() -> Routines.recordMigrationWorkerFailure(
                dsl.configuration(), runId, -1L, "22012", "boom"));
    }

    /**
     * A null or blank SQLSTATE or message is rejected by the non-null text
     * domain.
     */
    @Test
    void rejectsNullAndBlankInputs() {
        Long runId = insertRunWithBoundary();

        assertDomainViolation(() -> Routines.recordMigrationError(
                dsl.configuration(), runId, 0L, null, "boom"));
        assertDomainViolation(() -> Routines.recordMigrationError(
                dsl.configuration(), runId, 0L, "   ", "boom"));
        assertDomainViolation(() -> Routines.recordMigrationError(
                dsl.configuration(), runId, 0L, "22012", null));
        assertDomainViolation(() -> Routines.recordMigrationError(
                dsl.configuration(), runId, 0L, "22012", "   "));
    }

    /**
     * Recording an error for a boundary that does not exist fails with a
     * foreign-key violation.
     */
    @Test
    void rejectsAnUnknownBoundary() {
        Long runId = insertRunWithBoundary(0L);

        assertSqlState("23503", () -> Routines.recordMigrationError(
                dsl.configuration(), runId, 999L, "22012", "boom"));
    }

    /**
     * The boundary foreign key is composite {@code (run_id, boundary_no)}: an
     * unknown run id, and a boundary number that exists only under another run,
     * are both rejected with a foreign-key violation.
     */
    @Test
    void rejectsAnUnknownRunOrAnotherRunsBoundary() {
        Long runId = insertRunWithBoundary(0L);
        insertRunWithBoundary(5L);

        assertSqlState("23503", () -> Routines.recordMigrationError(
                dsl.configuration(), -1L, 0L, "22012", "boom"));
        assertSqlState("23503", () -> Routines.recordMigrationError(
                dsl.configuration(), runId, 5L, "22012", "boom"));
    }

    /**
     * Deleting the boundary cascades to its own error rows only: the parent run
     * remains and another run's boundary and error survive.
     */
    @Test
    void cascadesWhenTheBoundaryIsDeleted() {
        Long runId = insertRunWithBoundary(0L);
        Routines.recordMigrationError(dsl.configuration(), runId, 0L, "22012", "boom");
        Long otherRunId = insertRunWithBoundary(0L);
        Routines.recordMigrationError(dsl.configuration(), otherRunId, 0L, "22012", "keep");

        dsl.deleteFrom(MIGRATION_BOUNDARY)
                .where(MIGRATION_BOUNDARY.RUN_ID.eq(runId))
                .and(MIGRATION_BOUNDARY.BOUNDARY_NO.eq(0L))
                .execute();

        assertEquals(0, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(runId)),
                "the deleted boundary's error should be cascaded");
        assertEquals(1, dsl.fetchCount(MIGRATION_RUN, MIGRATION_RUN.RUN_ID.eq(runId)),
                "the parent run should remain");
        assertEquals(1, dsl.fetchCount(MIGRATION_ERROR, MIGRATION_ERROR.RUN_ID.eq(otherRunId)),
                "another run's error should survive");
    }

    /**
     * The public listing returns only the requested run's errors, in error-id
     * order, with the recorded columns, and an unknown run yields no rows.
     */
    @Test
    void listsTheRunsErrorsInErrorOrder() {
        Long runId = insertRunWithBoundary();
        Long otherRunId = insertRunWithBoundary();
        // Insert the first error with the larger explicit error_id so physical
        // insertion order differs from error_id order.
        dsl.execute("INSERT INTO dml_utils_data.migration_error"
                        + " (error_id, run_id, boundary_no, sqlstate, message)"
                        + " OVERRIDING SYSTEM VALUE"
                        + " VALUES (1000, ?, 0, '22012', 'first')", runId);
        dsl.execute("INSERT INTO dml_utils_data.migration_error"
                        + " (error_id, run_id, boundary_no, sqlstate, message)"
                        + " OVERRIDING SYSTEM VALUE"
                        + " VALUES (500, ?, 0, '23505', 'second')", runId);
        Routines.recordMigrationError(dsl.configuration(), otherRunId, 0L, "42P01", "elsewhere");

        List<MigrationErrorsRecord> errors =
                io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines.migrationErrors(
                        dsl.configuration(), runId);

        assertEquals(List.of("23505", "22012"),
                errors.stream().map(MigrationErrorsRecord::getSqlstate).toList(),
                "only this run's errors, ordered by error id");
        assertEquals(List.of("second", "first"),
                errors.stream().map(MigrationErrorsRecord::getMessage).toList());
        assertEquals(0L, errors.getFirst().getBoundaryNo());
        assertNotNull(errors.getFirst().getErrorId());
        assertNotNull(errors.getFirst().getCreatedAt());

        assertEquals(0, io.github.eyupmiduck.dmlutils.jooq.dml_utils.Routines
                        .migrationErrors(dsl.configuration(), Long.MAX_VALUE).size(),
                "an unknown run has no errors");
    }

    private Long insertRunWithBoundary() {
        return insertRunWithBoundary(0L);
    }

    private Long insertRunWithBoundary(long boundaryNo) {
        Long runId = dsl.insertInto(MIGRATION_RUN)
                .columns(MIGRATION_RUN.LABEL, MIGRATION_RUN.SQL_TEXT, MIGRATION_RUN.CHUNK_SIZE,
                        MIGRATION_RUN.THREADS,
                        MIGRATION_RUN.DRIVING_TABLE_SCHEMA_NAME, MIGRATION_RUN.DRIVING_TABLE_NAME)
                .values("migration-error-test-" + UUID.randomUUID(), "SELECT 1", 1, 1,
                        PUBLIC_SCHEMA, "migration_error_source")
                .returningResult(MIGRATION_RUN.RUN_ID)
                .fetchOne(MIGRATION_RUN.RUN_ID);
        dsl.insertInto(MIGRATION_BOUNDARY)
                .columns(MIGRATION_BOUNDARY.RUN_ID, MIGRATION_BOUNDARY.BOUNDARY_NO,
                        MIGRATION_BOUNDARY.BOUNDARY_ID)
                .values(runId, boundaryNo, new MigrationKeyRecord(new Long[]{1L}, null, null, null, null))
                .execute();
        return runId;
    }
}
