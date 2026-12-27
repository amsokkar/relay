package com.relay;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Schema-integrity regression tests for the Flyway-managed foundation schema (V1 foundation,
 * V2 integrity, V3 job-outcome and revision-ownership corrections). A PostgreSQL 16 container is
 * migrated programmatically through Flyway's Java API, then raw JDBC attempts every state the
 * integrity review flagged as invalid and asserts the database rejects it, plus seeding-shaped
 * happy paths that commit cleanly.
 */
class SchemaIntegrityIT {

    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"))
                    .withDatabaseName("relay")
                    .withUsername("relay")
                    .withPassword("relay");

    private static Connection conn;

    @BeforeAll
    static void startDatabaseAndMigrate() throws Exception {
        POSTGRES.start();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        conn.setAutoCommit(false);
    }

    @BeforeEach
    void resetTransaction() throws SQLException {
        // Clear any aborted transaction left behind by an earlier failing statement so each test
        // starts from a clean connection state.
        conn.rollback();
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        if (conn != null) {
            conn.close();
        }
        POSTGRES.stop();
    }

    // ------------------------------------------------------------------ H4: ledger binding rules

    @Test
    void H4_paymentBoundLedgerEntriesWithoutPaymentAreRejected() throws Exception {
        String session = seedSession();
        assertRejected("ck_ledger_entry_payment_binding",
                () -> insertLedgerEntry(session, null, "RESERVATION"));
        assertRejected("ck_ledger_entry_payment_binding",
                () -> insertLedgerEntry(session, null, "SETTLEMENT"));
        assertRejected("ck_ledger_entry_payment_binding",
                () -> insertLedgerEntry(session, null, "RELEASE"));
        conn.rollback();
    }

    @Test
    void H4_sessionBoundLedgerEntriesCannotCarryPayment() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        assertRejected("ck_ledger_entry_payment_binding",
                () -> insertLedgerEntry(session, payment, "OPENING"));
        assertRejected("ck_ledger_entry_payment_binding",
                () -> insertLedgerEntry(session, payment, "INFLOW_POSTED"));
        conn.rollback();
    }

    @Test
    void H4_secondReservationForSamePaymentIsRejected() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        insertLedgerEntry(session, payment, "RESERVATION");
        conn.commit();
        assertRejected("ux_ledger_entry_reservation",
                () -> insertLedgerEntry(session, payment, "RESERVATION"));
    }

    @Test
    void H4_settlementAndReleaseAreMutuallyExclusive() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        insertLedgerEntry(session, payment, "RESERVATION");
        insertLedgerEntry(session, payment, "SETTLEMENT");
        conn.commit();
        assertRejected("ux_ledger_entry_finalization",
                () -> insertLedgerEntry(session, payment, "RELEASE"));
    }

    @Test
    void H4_ledgerEntryCannotReferenceAnotherSessionsPayment() throws Exception {
        String sessionA = seedSession();
        String sessionB = seedSession();
        String paymentA = insertPayment(sessionA, null);
        assertRejected("fk_ledger_entry_payment_session",
                () -> insertLedgerEntry(sessionB, paymentA, "RESERVATION"));
    }

    // ------------------------------------------- H4: revision and pointer ownership rules

    @Test
    void H4_revisionCannotReferenceAnotherSessionsPayment() throws Exception {
        String sessionA = seedSession();
        String sessionB = seedSession();
        String paymentA = insertPayment(sessionA, null);
        assertRejected("fk_payment_revision_payment_session",
                () -> insertRevision(paymentA, sessionB, 1));
    }

    @Test
    void H4_currentRevisionPointerMustReferenceExistingRevision() throws Exception {
        String session = seedSession();
        assertRejected("fk_payment_request_current_revision",
                () -> insertPayment(session, "999999"));
    }

    @Test
    void H4_currentRevisionPointerCannotReferenceAnotherSessionsRevision() throws Exception {
        String sessionA = seedSession();
        String sessionB = seedSession();
        String paymentA = insertPayment(sessionA, null);
        String revisionA = insertRevision(paymentA, sessionA, 1);
        conn.commit();
        String paymentB = insertPayment(sessionB, null);
        conn.commit();
        assertRejected("fk_payment_request_current_revision",
                () -> update("UPDATE payment_request SET current_revision_id = " + revisionA
                        + " WHERE id = " + paymentB));
    }

    @Test
    void H4_currentRevisionPointerIsCheckableOnlyAtCommit() throws Exception {
        // The pointer foreign key is DEFERRABLE INITIALLY DEFERRED: pointing at a revision that is
        // inserted later inside the same transaction must commit cleanly.
        String session = seedSession();
        String payment = insertPayment(session, null);
        conn.commit();
        long reservedId = queryLong("SELECT nextval(pg_get_serial_sequence('payment_revision', 'id'))");
        update("UPDATE payment_request SET current_revision_id = " + reservedId
                + " WHERE id = " + payment);
        insertRevisionWithExplicitId(reservedId, payment, session, 1);
        conn.commit();
        assertEquals(reservedId,
                queryLong("SELECT current_revision_id FROM payment_request WHERE id = " + payment));
    }

    @Test
    void H4_currentRevisionPointerCannotReferenceAnotherPaymentInSameSession() throws Exception {
        // V2's session-scoped pointer foreign key allowed this: payment 1 pointing at payment 2's
        // revision within one session. The payment-ownership foreign key added in V3 rejects it.
        String session = seedSession();
        String paymentA = insertPayment(session, null);
        String paymentB = insertPayment(session, null);
        insertRevision(paymentA, session, 1);
        String revisionB = insertRevision(paymentB, session, 1);
        conn.commit();
        assertRejected("fk_payment_request_current_revision_payment",
                () -> update("UPDATE payment_request SET current_revision_id = " + revisionB
                        + " WHERE id = " + paymentA));
    }

    @Test
    void H4_currentRevisionPointerToOwnLaterRevisionCommits() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        insertRevision(payment, session, 1);
        conn.commit();
        String secondRevision = insertRevision(payment, session, 2);
        update("UPDATE payment_request SET current_revision_id = " + secondRevision
                + " WHERE id = " + payment);
        conn.commit();
        assertEquals(Long.parseLong(secondRevision),
                queryLong("SELECT current_revision_id FROM payment_request WHERE id = " + payment));
    }

    @Test
    void H4_historyEventCannotReferenceAnotherSessionsPayment() throws Exception {
        String sessionA = seedSession();
        String sessionB = seedSession();
        String paymentA = insertPayment(sessionA, null);
        assertRejected("fk_history_event_payment_session",
                () -> insertHistoryEvent(paymentA, sessionB));
    }

    @Test
    void H4_processingJobCannotReferenceAnotherSessionsPayment() throws Exception {
        String sessionA = seedSession();
        String sessionB = seedSession();
        String paymentA = insertPayment(sessionA, null);
        assertRejected("fk_processing_job_payment_session",
                () -> insertProcessingJob(paymentA, sessionB, "WIRE", "PENDING", "SUCCESS", null));
    }

    // ------------------------------------------------------------------ M4: job coherence rules

    @Test
    void M4_invalidRailIsRejected() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        assertRejected("ck_processing_job_rail",
                () -> insertProcessingJob(payment, session, "SWIFT", "PENDING", "SUCCESS", null));
    }

    @Test
    void M4_invalidStatusIsRejected() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        assertRejected("processing_job_status_check",
                () -> insertProcessingJob(payment, session, "WIRE", "BOGUS", "SUCCESS", null));
    }

    @Test
    void M4_awaitingVerificationRequiresUncertainOutcome() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        assertRejected("ck_processing_job_awaiting_requires_uncertain",
                () -> insertProcessingJob(payment, session, "WIRE", "AWAITING_VERIFICATION", "SUCCESS", null));
    }

    @Test
    void M4_pendingUncertainJobCarriesPredeterminedResolutionFromCreation() throws Exception {
        // V2's biconditional rejected exactly this row: the job the approval transaction creates
        // is PENDING with the claimed UNCERTAIN outcome and its predetermined resolution stored
        // from creation onward. It must insert and commit.
        String session = seedSession();
        String payment = insertPayment(session, null);
        insertProcessingJob(payment, session, "WIRE", "PENDING", "UNCERTAIN", "SUCCESS");
        conn.commit();
        assertEquals(1, queryLong("SELECT count(*) FROM processing_job WHERE session_id = '" + session
                + "' AND status = 'PENDING' AND outcome = 'UNCERTAIN' AND resolution = 'SUCCESS'"));
    }

    @Test
    void M4_resolvedUncertainJobRetainsPredeterminedResolution() throws Exception {
        // After the Approver's verification the job is RESOLVED while outcome stays UNCERTAIN and
        // the predetermined resolution is retained (never mutated across the lifecycle).
        String session = seedSession();
        String payment = insertPayment(session, null);
        insertProcessingJob(payment, session, "ACH", "RESOLVED", "UNCERTAIN", "FAILURE");
        conn.commit();
        assertEquals(1, queryLong("SELECT count(*) FROM processing_job WHERE session_id = '" + session
                + "' AND status = 'RESOLVED' AND outcome = 'UNCERTAIN' AND resolution = 'FAILURE'"));
    }

    @Test
    void M4_uncertainOutcomeRequiresPredeterminedResolution() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        assertRejected("ck_processing_job_uncertain_needs_resolution",
                () -> insertProcessingJob(payment, session, "WIRE", "AWAITING_VERIFICATION", "UNCERTAIN", null));
    }

    @Test
    void M4_resolvedOutcomeMustNotCarryResolution() throws Exception {
        String session = seedSession();
        String payment = insertPayment(session, null);
        assertRejected("ck_processing_job_resolved_has_no_resolution",
                () -> insertProcessingJob(payment, session, "WIRE", "RESOLVED", "SUCCESS", "SUCCESS"));
    }

    // ------------------------------------------------------------------ happy path

    @Test
    void H4_validSeedingShapedRowsCommit() throws Exception {
        String session = seedSession();
        update("INSERT INTO expected_inflow (session_id, amount) VALUES ('" + session + "', 40000.00)");
        insertLedgerEntry(session, null, "OPENING");
        insertLedgerEntry(session, null, "INFLOW_POSTED");
        String payment = insertPayment(session, null);
        String revision = insertRevision(payment, session, 1);
        update("UPDATE payment_request SET current_revision_id = " + revision
                + " WHERE id = " + payment);
        insertHistoryEvent(payment, session);
        insertLedgerEntry(session, payment, "RESERVATION");
        insertProcessingJob(payment, session, "ACH", "PENDING", "SUCCESS", null);
        String uncertainPayment = insertPayment(session, null);
        insertRevision(uncertainPayment, session, 1);
        insertProcessingJob(uncertainPayment, session, "WIRE", "AWAITING_VERIFICATION", "UNCERTAIN", "FAILURE");
        update("INSERT INTO idempotent_operation (session_id, operation_key, operation_kind, request_hash, generation) "
                + "VALUES ('" + session + "', 'submit-1', 'SUBMIT_PAYMENT', 'abc123', 1)");
        conn.commit();

        assertEquals(1, queryLong("SELECT count(*) FROM ledger_entry WHERE session_id = '" + session
                + "' AND entry_type = 'OPENING'"));
        assertEquals(1, queryLong("SELECT count(*) FROM payment_revision WHERE session_id = '" + session
                + "' AND payment_id = " + payment));
        assertEquals(1, queryLong("SELECT generation FROM idempotent_operation WHERE session_id = '" + session
                + "' AND operation_key = 'submit-1'"));
    }

    // ------------------------------------------------------------------ helpers

    @FunctionalInterface
    private interface SqlWork {
        void run() throws SQLException;
    }

    private static void assertRejected(String constraintFragment, SqlWork work) throws SQLException {
        try {
            work.run();
            conn.commit();
            fail("expected the database to reject the statement, constraint fragment: " + constraintFragment);
        } catch (SQLException e) {
            String message = e.getMessage();
            assertNotNull(message, "rejection carried no message");
            assertTrue(message.contains(constraintFragment),
                    "unexpected rejection message, expected fragment '" + constraintFragment + "': " + message);
            conn.rollback();
        }
    }

    private static String seedSession() throws SQLException {
        String id = UUID.randomUUID().toString();
        update("INSERT INTO demo_session (id, last_activity_at) VALUES ('" + id + "', now())");
        update("INSERT INTO cash_position (session_id) VALUES ('" + id + "')");
        conn.commit();
        return id;
    }

    private static String insertPayment(String sessionId, String currentRevisionId) throws SQLException {
        String pointer = currentRevisionId == null ? "NULL" : currentRevisionId;
        return insertReturningKey("INSERT INTO payment_request (session_id, status, current_revision_id) "
                + "VALUES ('" + sessionId + "', 'PENDING_APPROVAL', " + pointer + ")");
    }

    private static String insertRevision(String paymentId, String sessionId, int revisionNumber)
            throws SQLException {
        return insertReturningKey(revisionInsertSql(null, paymentId, sessionId, revisionNumber));
    }

    private static void insertRevisionWithExplicitId(long id, String paymentId, String sessionId,
                                                     int revisionNumber) throws SQLException {
        update(revisionInsertSql(id, paymentId, sessionId, revisionNumber));
    }

    private static String revisionInsertSql(Long id, String paymentId, String sessionId, int revisionNumber) {
        String columns = "payment_id, session_id, revision_number, vendor_code, vendor_name, amount, "
                + "rail, invoice_number, due_date";
        String values = paymentId + ", '" + sessionId + "', " + revisionNumber
                + ", 'VEND-01', 'Acme Vendor', 1200.50, 'ACH', 'INV-1001', DATE '2026-01-15'";
        if (id == null) {
            return "INSERT INTO payment_revision (" + columns + ") VALUES (" + values + ")";
        }
        return "INSERT INTO payment_revision (id, " + columns + ") OVERRIDING SYSTEM VALUE "
                + "VALUES (" + id + ", " + values + ")";
    }

    private static void insertLedgerEntry(String sessionId, String paymentId, String entryType)
            throws SQLException {
        String payment = paymentId == null ? "NULL" : paymentId;
        update("INSERT INTO ledger_entry (session_id, payment_id, entry_type, amount) "
                + "VALUES ('" + sessionId + "', " + payment + ", '" + entryType + "', 100.00)");
    }

    private static void insertHistoryEvent(String paymentId, String sessionId) throws SQLException {
        update("INSERT INTO history_event (payment_id, session_id, actor_role, kind) "
                + "VALUES (" + paymentId + ", '" + sessionId + "', 'PREPARER', 'SUBMITTED')");
    }

    private static void insertProcessingJob(String paymentId, String sessionId, String rail, String status,
                                            String outcome, String resolution) throws SQLException {
        String resolutionSql = resolution == null ? "NULL" : "'" + resolution + "'";
        update("INSERT INTO processing_job (payment_id, session_id, generation, rail, status, outcome, "
                + "resolution, ready_at) VALUES (" + paymentId + ", '" + sessionId + "', 1, '" + rail
                + "', '" + status + "', '" + outcome + "', " + resolutionSql + ", now())");
    }

    private static void update(String sql) throws SQLException {
        try (Statement statement = conn.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static String insertReturningKey(String sql) throws SQLException {
        try (Statement statement = conn.createStatement()) {
            statement.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = statement.getGeneratedKeys()) {
                assertTrue(keys.next());
                return String.valueOf(keys.getLong(1));
            }
        }
    }

    private static long queryLong(String sql) throws SQLException {
        try (Statement statement = conn.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }
}
