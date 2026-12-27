package com.relay.ledger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Insert-only access to the shared session-scoped {@code ledger_entry} table (Requirement 5.3).
 * Amounts are positive magnitudes; the entry type carries the meaning. No method updates or
 * deletes a row: a reservation is finalized purely by inserting its SETTLEMENT or RELEASE row.
 * The V1 partial unique indexes enforce one reservation per payment, one finalization per payment
 * (settlement and release are mutually exclusive), and one posted inflow per session.
 *
 * <p>Every method except the read-only queries must run inside a command transaction that already
 * holds the session's cash-position lock ({@link #lockCashPosition}).
 */
@Repository
public class LedgerRepository {

    /**
     * available = OPENING + INFLOW_POSTED - SETTLEMENT - active RESERVATION, where a reservation is
     * active while its payment has neither a SETTLEMENT nor a RELEASE row. Defined once, here.
     */
    private static final String AVAILABLE_BALANCE = """
            SELECT COALESCE(SUM(CASE
                       WHEN e.entry_type IN ('OPENING', 'INFLOW_POSTED') THEN e.amount
                       WHEN e.entry_type = 'SETTLEMENT' THEN -e.amount
                       WHEN e.entry_type = 'RESERVATION' AND NOT EXISTS (
                            SELECT 1 FROM ledger_entry f
                             WHERE f.session_id = e.session_id AND f.payment_id = e.payment_id
                               AND f.entry_type IN ('SETTLEMENT', 'RELEASE')) THEN -e.amount
                       ELSE 0 END), 0)
              FROM ledger_entry e
             WHERE e.session_id = :session
            """;

    private final JdbcClient jdbc;

    // @Lazy: resolved on first use so the context still loads when no DataSource exists.
    @Autowired
    public LedgerRepository(@Lazy JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Takes the session's cash-position lock (the global lock order's first lock). False when absent. */
    public boolean lockCashPosition(UUID sessionId) {
        return jdbc.sql("SELECT session_id FROM cash_position WHERE session_id = :session FOR UPDATE")
                .param("session", sessionId).query(UUID.class).optional().isPresent();
    }

    /**
     * Shared form of the session lock for commands that need only the payment row: they serialize
     * against reset (which takes the same row FOR UPDATE) without serializing against each other.
     */
    public boolean lockCashPositionShared(UUID sessionId) {
        return jdbc.sql("SELECT session_id FROM cash_position WHERE session_id = :session FOR SHARE")
                .param("session", sessionId).query(UUID.class).optional().isPresent();
    }

    /** True when the payment's reservation already has its SETTLEMENT or RELEASE row. */
    public boolean finalized(UUID sessionId, long paymentId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM ledger_entry WHERE session_id = :session "
                        + "AND payment_id = :payment AND entry_type IN ('SETTLEMENT', 'RELEASE'))")
                .param("session", sessionId).param("payment", paymentId).query(Boolean.class).single();
    }

    public BigDecimal availableBalance(UUID sessionId) {
        return jdbc.sql(AVAILABLE_BALANCE).param("session", sessionId).query(BigDecimal.class).single();
    }

    public boolean inflowPosted(UUID sessionId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM ledger_entry WHERE session_id = :session "
                        + "AND entry_type = 'INFLOW_POSTED')")
                .param("session", sessionId).query(Boolean.class).single();
    }

    public void reserve(UUID sessionId, long paymentId, BigDecimal totalCommitment) {
        insert(sessionId, paymentId, "RESERVATION", totalCommitment);
    }

    public void postInflow(UUID sessionId, BigDecimal amount) {
        insert(sessionId, null, "INFLOW_POSTED", amount);
    }

    /** Finalizes the payment's reservation as a debit; the amount is copied from the reservation row. */
    public void settle(UUID sessionId, long paymentId) {
        finalizeReservation(sessionId, paymentId, "SETTLEMENT");
    }

    /** Finalizes the payment's reservation by returning the funds; copied from the reservation row. */
    public void release(UUID sessionId, long paymentId) {
        finalizeReservation(sessionId, paymentId, "RELEASE");
    }

    private void insert(UUID sessionId, Long paymentId, String type, BigDecimal amount) {
        jdbc.sql("INSERT INTO ledger_entry (session_id, payment_id, entry_type, amount) "
                        + "VALUES (:session, :payment, :type, :amount)")
                .param("session", sessionId).param("payment", paymentId)
                .param("type", type).param("amount", amount).update();
    }

    private void finalizeReservation(UUID sessionId, long paymentId, String type) {
        int inserted = jdbc.sql("""
                        INSERT INTO ledger_entry (session_id, payment_id, entry_type, amount)
                        SELECT session_id, payment_id, :type, amount FROM ledger_entry
                         WHERE session_id = :session AND payment_id = :payment AND entry_type = 'RESERVATION'
                        """)
                .param("session", sessionId).param("payment", paymentId).param("type", type).update();
        if (inserted != 1) {
            throw new IllegalStateException("No reservation to finalize for payment " + paymentId);
        }
    }
}
