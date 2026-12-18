package io.github.eyupmiduck.dmlutils;

import io.github.eyupmiduck.dmlutils.jooq.dml_utils_lib.Routines;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;

import java.sql.Connection;

import static io.github.eyupmiduck.dmlutils.jooq.dml_utils_data.tables.MigrationRun.MIGRATION_RUN;
import static io.github.eyupmiduck.dmlutils.jooqfixtures.tables.TestBigint.TEST_BIGINT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the per-run processing lock and coordinator liveness primitives:
 * the processing key is distinct from the calculation key, acquisition is
 * exclusive per session across commits and disconnects, the liveness check
 * follows the holder pid and sees the bigint key split in {@code pg_locks}, and
 * the caller role can see owner-held advisory locks.
 */
class MigrationRunProcessingLockTest extends PostgresTestBase {

    /**
     * Empties migration runs between tests so labels and locks cannot collide.
     */
    @BeforeEach
    void reset() {
        dsl.deleteFrom(MIGRATION_RUN).execute();
    }

    /**
     * The processing key is deterministic, differs from the calculation key for
     * the same run id across boundary values, and is declared immutable, strict
     * and parallel safe.
     */
    @Test
    void processingKeyDiffersFromCalculationKey() {
        Record attributes = dsl.fetchOne("""
                SELECT p.provolatile, p.proisstrict, p.proparallel
                FROM pg_catalog.pg_proc AS p
                         JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                WHERE n.nspname = 'dml_utils_lib'
                  AND p.proname = 'migration_run_processing_lock_key'
                """);
        assertNotNull(attributes, "the processing lock-key routine must exist");
        assertEquals("i", attributes.get("provolatile", String.class),
                "the key derivation is immutable");
        assertTrue(attributes.get("proisstrict", Boolean.class),
                "STRICT keeps a NULL run id from sharing one key");
        assertEquals("s", attributes.get("proparallel", String.class),
                "the key derivation is parallel safe");

        for (long runId : new long[]{0L, 1L, 1L << 31, (1L << 32) - 1, (1L << 32),
                (1L << 32) + 1}) {
            Long processing = Routines.migrationRunProcessingLockKey(
                    dsl.configuration(), runId);
            Long calculation = Routines.migrationRunCalculationLockKey(
                    dsl.configuration(), runId);
            assertNotNull(processing, "a non-NULL run id yields a processing key");
            assertEquals(processing, Routines.migrationRunProcessingLockKey(
                            dsl.configuration(), runId),
                    "the processing key is deterministic for run " + runId);
            assertNotEquals(processing, calculation,
                    "processing and calculation namespaces must differ for run " + runId);
        }
    }

    /**
     * A second session cannot acquire the run's processing lock: it receives
     * {@code 55006} with a message naming the run, label and holder pid, and a
     * hint naming the holder session.
     *
     * @throws Exception if a connection or statement fails unexpectedly
     */
    @Test
    void acquireRejectsASecondSessionAndReportsTheHolder() throws Exception {
        long runId = insertRun(uniqueLabel("processing-lock"), TEST_BIGINT);
        String label = migrationRun(runId).getLabel();
        try (Connection first = openOwnerConnection();
             Connection second = openOwnerConnection()) {
            int firstPid = backendPid(first);
            DSLContext firstDsl = DSL.using(first, SQLDialect.POSTGRES);
            Routines.acquireMigrationRunProcessingLock(firstDsl.configuration(), runId);

            DSLContext secondDsl = DSL.using(second, SQLDialect.POSTGRES);
            DataAccessException failure = assertThrows(DataAccessException.class,
                    () -> Routines.acquireMigrationRunProcessingLock(
                            secondDsl.configuration(), runId));
            assertEquals("55006", sqlState(failure),
                    "a second coordinator is rejected with object_in_use");
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            String message = cause.getMessage();
            assertNotNull(message, "the failure carries a message");
            assertTrue(message.contains("run " + runId),
                    () -> "the message names the run: " + message);
            assertTrue(message.contains(label),
                    () -> "the message names the label: " + message);
            assertTrue(message.contains("(pid " + firstPid + ")"),
                    () -> "the message names the holder pid: " + message);
            assertInstanceOf(PSQLException.class, cause,
                    "the failure carries the PostgreSQL server error");
            PSQLException pgError = (PSQLException) cause;
            assertNotNull(pgError.getServerErrorMessage(),
                    "the failure carries a server error message");
            String hint = pgError.getServerErrorMessage().getHint();
            assertNotNull(hint, "the failure carries a coordinator hint");
            assertTrue(hint.contains("(pid " + firstPid + ")"),
                    () -> "the hint names the holder pid: " + hint);

            Routines.releaseMigrationRunProcessingLock(firstDsl.configuration(), runId);
        }
    }

    /**
     * After the holder releases the processing lock, a second session acquires it.
     *
     * @throws Exception if a connection or statement fails unexpectedly
     */
    @Test
    void releaseAllowsASecondSessionToAcquire() throws Exception {
        long runId = insertRun(uniqueLabel("processing-release"), TEST_BIGINT);
        try (Connection first = openOwnerConnection();
             Connection second = openOwnerConnection()) {
            DSLContext firstDsl = DSL.using(first, SQLDialect.POSTGRES);
            DSLContext secondDsl = DSL.using(second, SQLDialect.POSTGRES);
            Routines.acquireMigrationRunProcessingLock(firstDsl.configuration(), runId);
            Routines.releaseMigrationRunProcessingLock(firstDsl.configuration(), runId);

            assertDoesNotThrow(() ->
                    Routines.acquireMigrationRunProcessingLock(secondDsl.configuration(), runId));
            Routines.releaseMigrationRunProcessingLock(secondDsl.configuration(), runId);
        }
    }

    /**
     * The session-level processing lock survives a COMMIT in the coordinator.
     *
     * @throws Exception if a connection or statement fails unexpectedly
     */
    @Test
    void lockSurvivesACommit() throws Exception {
        long runId = insertRun(uniqueLabel("processing-commit"), TEST_BIGINT);
        try (Connection first = openOwnerConnection();
             Connection second = openOwnerConnection()) {
            first.setAutoCommit(false);
            DSLContext firstDsl = DSL.using(first, SQLDialect.POSTGRES);
            DSLContext secondDsl = DSL.using(second, SQLDialect.POSTGRES);
            Routines.acquireMigrationRunProcessingLock(firstDsl.configuration(), runId);
            first.commit();

            assertSqlState("55006", () ->
                    Routines.acquireMigrationRunProcessingLock(secondDsl.configuration(), runId));

            Routines.releaseMigrationRunProcessingLock(firstDsl.configuration(), runId);
            first.commit();
        }
    }

    /**
     * Closing a session without releasing its processing lock releases the lock,
     * so another coordinator can acquire it and the old pid is no longer alive.
     *
     * @throws Exception if a connection or statement fails unexpectedly
     */
    @Test
    void closingTheHolderConnectionReleasesTheLock() throws Exception {
        long runId = insertRun(uniqueLabel("processing-disconnect"), TEST_BIGINT);
        int oldPid;
        try (Connection first = openOwnerConnection()) {
            oldPid = backendPid(first);
            DSLContext firstDsl = DSL.using(first, SQLDialect.POSTGRES);
            Routines.acquireMigrationRunProcessingLock(firstDsl.configuration(), runId);
            assertTrue(Routines.migrationRunCoordinatorAlive(
                    dsl.configuration(), runId, oldPid));
        }
        // JDBC close sends Terminate and returns before the server backend has
        // necessarily exited; wait for it to leave pg_stat_activity so the lock
        // release observation is not racing the backend teardown.
        awaitWorkerGone(oldPid, 5000);

        assertFalse(Routines.migrationRunCoordinatorAlive(
                dsl.configuration(), runId, oldPid), "a closed holder is not alive");

        try (Connection second = openOwnerConnection()) {
            DSLContext secondDsl = DSL.using(second, SQLDialect.POSTGRES);
            assertDoesNotThrow(() ->
                    Routines.acquireMigrationRunProcessingLock(secondDsl.configuration(), runId));
            Routines.releaseMigrationRunProcessingLock(secondDsl.configuration(), runId);
        }
    }

    /**
     * Liveness is true only for the pid holding the lock: a different pid is
     * false, release makes the old pid false, and takeover makes the new pid true
     * while the old pid stays false.
     *
     * @throws Exception if a connection or statement fails unexpectedly
     */
    @Test
    void livenessTracksTheHolderPidAndTakeover() throws Exception {
        long runId = insertRun(uniqueLabel("processing-liveness"), TEST_BIGINT);
        try (Connection first = openOwnerConnection();
             Connection second = openOwnerConnection()) {
            int firstPid = backendPid(first);
            int secondPid = backendPid(second);
            DSLContext firstDsl = DSL.using(first, SQLDialect.POSTGRES);
            DSLContext secondDsl = DSL.using(second, SQLDialect.POSTGRES);

            Routines.acquireMigrationRunProcessingLock(firstDsl.configuration(), runId);
            assertTrue(Routines.migrationRunCoordinatorAlive(
                            dsl.configuration(), runId, firstPid),
                    "the holder pid is alive while it holds the lock");
            assertFalse(Routines.migrationRunCoordinatorAlive(
                            dsl.configuration(), runId, secondPid),
                    "a different pid is not the coordinator");

            Routines.releaseMigrationRunProcessingLock(firstDsl.configuration(), runId);
            assertFalse(Routines.migrationRunCoordinatorAlive(
                            dsl.configuration(), runId, firstPid),
                    "release makes the old pid not alive");

            Routines.acquireMigrationRunProcessingLock(secondDsl.configuration(), runId);
            assertTrue(Routines.migrationRunCoordinatorAlive(
                            dsl.configuration(), runId, secondPid),
                    "the new holder pid is alive after takeover");
            assertFalse(Routines.migrationRunCoordinatorAlive(
                            dsl.configuration(), runId, firstPid),
                    "the old pid is not mistaken for the new coordinator");
            Routines.releaseMigrationRunProcessingLock(secondDsl.configuration(), runId);
        }
    }

    /**
     * The liveness check runs as {@code dml_utils_caller} and still sees a lock
     * held by the owner role, proving {@code pg_locks} is not filtered by role;
     * the caller also receives the owner pid when it tries to acquire.
     *
     * @throws Exception if a connection or statement fails unexpectedly
     */
    @Test
    void callerSeesAnOwnerHeldLock() throws Exception {
        long runId = insertRun(uniqueLabel("processing-caller"), TEST_BIGINT);
        try (Connection owner = openOwnerConnection()) {
            int ownerPid = backendPid(owner);
            DSLContext ownerDsl = DSL.using(owner, SQLDialect.POSTGRES);
            Routines.acquireMigrationRunProcessingLock(ownerDsl.configuration(), runId);

            try (Connection callerConnection = openTestConnection()) {
                callerConnection.setAutoCommit(true);
                setRole(callerConnection, "dml_utils_caller");
                DSLContext caller = DSL.using(callerConnection, SQLDialect.POSTGRES);

                assertTrue(Routines.migrationRunCoordinatorAlive(
                                caller.configuration(), runId, ownerPid),
                        "the caller should see the owner-held advisory lock");
                assertFalse(Routines.migrationRunCoordinatorAlive(
                                caller.configuration(), runId, ownerPid + 1),
                        "a different pid is still false for the caller");

                DataAccessException failure = assertThrows(DataAccessException.class,
                        () -> Routines.acquireMigrationRunProcessingLock(
                                caller.configuration(), runId));
                assertEquals("55006", sqlState(failure));
                Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
                String message = cause.getMessage();
                assertNotNull(message, "the failure carries a message");
                assertTrue(message.contains("(pid " + ownerPid + ")"),
                        () -> "the caller should see the owner pid in the error: " + message);
            }

            Routines.releaseMigrationRunProcessingLock(ownerDsl.configuration(), runId);
        }
    }

    /**
     * The bigint processing key is split exactly as PostgreSQL stores a bigint
     * advisory lock: {@code classid} is the high 32 bits, {@code objid} the low
     * 32 bits, and {@code objsubid} is 1, including for a negative key.
     *
     * @throws Exception if a connection or statement fails unexpectedly
     */
    @Test
    void splitsTheBigintKeyIntoPgLocksClassidAndObjid() throws Exception {
        long negativeKeyRunId = -1L;
        Long key = null;
        for (long candidate = 0; candidate < 10_000; candidate++) {
            Long candidateKey = Routines.migrationRunProcessingLockKey(
                    dsl.configuration(), candidate);
            if (candidateKey != null && candidateKey < 0) {
                negativeKeyRunId = candidate;
                key = candidateKey;
                break;
            }
        }
        assertTrue(negativeKeyRunId >= 0 && key != null,
                "a negative processing key should be found among small run ids");

        long expectedClassId = (key >>> 32) & 0xffffffffL;
        long expectedObjId = key & 0xffffffffL;
        try (Connection holder = openOwnerConnection()) {
            int holderPid = backendPid(holder);
            DSLContext holderDsl = DSL.using(holder, SQLDialect.POSTGRES);
            Routines.acquireMigrationRunProcessingLock(
                    holderDsl.configuration(), negativeKeyRunId);

            Record lock = dsl.fetchOne("""
                    SELECT l.classid::bigint AS classid,
                           l.objid::bigint AS objid,
                           l.objsubid::int AS objsubid
                    FROM pg_catalog.pg_locks AS l
                    WHERE l.locktype = 'advisory'
                      AND l.granted
                      AND l.pid = ?
                      AND l.database = (SELECT oid FROM pg_catalog.pg_database
                                        WHERE datname = pg_catalog.current_database())
                      AND l.classid = (((?::bigint >> 32) & 4294967295::bigint)::oid)
                      AND l.objid = ((?::bigint & 4294967295::bigint)::oid)
                    """, holderPid, key, key);
            assertNotNull(lock, "the processing lock should be visible in pg_locks");
            assertEquals(expectedClassId, lock.get("classid", Long.class),
                    "classid is the high 32 bits of the signed bigint key");
            assertEquals(expectedObjId, lock.get("objid", Long.class),
                    "objid is the low 32 bits of the signed bigint key");
            assertEquals(1, lock.get("objsubid", Integer.class),
                    "a 64-bit advisory lock uses objsubid 1");
            assertTrue(Routines.migrationRunCoordinatorAlive(
                            dsl.configuration(), negativeKeyRunId, holderPid),
                    "the liveness check must use the same split");

            Routines.releaseMigrationRunProcessingLock(
                    holderDsl.configuration(), negativeKeyRunId);
        }
    }

    /**
     * Every routine rejects NULL arguments through its domain with {@code 23514}.
     */
    @Test
    void rejectsNullArgumentsThroughDomains() {
        assertDomainViolation(() ->
                Routines.migrationRunProcessingLockKey(dsl.configuration(), null));
        assertDomainViolation(() ->
                Routines.acquireMigrationRunProcessingLock(dsl.configuration(), null));
        assertDomainViolation(() ->
                Routines.releaseMigrationRunProcessingLock(dsl.configuration(), null));
        assertDomainViolation(() ->
                Routines.migrationRunCoordinatorAlive(dsl.configuration(), null, 1));
        assertDomainViolation(() ->
                Routines.migrationRunCoordinatorAlive(dsl.configuration(), 1L, null));
        assertDomainViolation(() ->
                Routines.migrationRunCoordinatorAlive(dsl.configuration(), 1L, 0));
    }
}
