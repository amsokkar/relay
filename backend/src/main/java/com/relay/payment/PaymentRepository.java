package com.relay.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Session-scoped JDBC access for payment submission and duplicate matching. Every query carries
 * the session id (Requirement 10.1 isolation). Payments are inserted with their pointer set in
 * the same transaction; the deferred ownership foreign keys (V2/V3) are checked at commit.
 */
@Repository
public class PaymentRepository {

    /** A matched existing payment, as presented in preflight warnings. */
    public record DuplicateMatch(long paymentId, String vendorName, String invoiceNumber, String status) {
    }

    /** The payment with its current revision, as returned to the Preparer. */
    public record PaymentView(long paymentId, String status, long revisionId, int revisionNumber,
                              PaymentDraft draft) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcClient jdbc;
    private final Clock clock;

    // @Lazy: resolved on first use so the context still loads when no DataSource exists
    // (RelayApplicationTests excludes the datasource auto-configurations).
    @Autowired
    public PaymentRepository(@Lazy JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** True when the session exists and was active within the last 24 hours. Never refreshes activity. */
    public boolean sessionActive(UUID sessionId) {
        return jdbc.sql("SELECT count(*) FROM demo_session WHERE id = :id AND last_activity_at >= :cutoff")
                .param("id", sessionId)
                .param("cutoff", Timestamp.from(clock.instant().minus(SESSION_INACTIVITY_LIMIT)))
                .query(Long.class).single() > 0;
    }

    /**
     * Records user-initiated activity for a mutating command (never called by polling). Returns
     * false when the session is absent or already inactive for more than 24 hours: an expired
     * session cannot be revived by a command, so the caller treats it as not found.
     */
    public boolean touchActiveSession(UUID sessionId) {
        Instant now = clock.instant();
        return jdbc.sql("UPDATE demo_session SET last_activity_at = :now "
                        + "WHERE id = :id AND last_activity_at >= :cutoff")
                .param("now", Timestamp.from(now))
                .param("cutoff", Timestamp.from(now.minus(SESSION_INACTIVITY_LIMIT)))
                .param("id", sessionId).update() == 1;
    }

    /** Sessions with no user-initiated activity for longer than this are expired (Requirement 9.11). */
    public static final Duration SESSION_INACTIVITY_LIMIT = Duration.ofHours(24);

    /** Creates payment, revision 1, pointer, and the SUBMITTED history event; returns the view. */
    public PaymentView createSubmitted(UUID sessionId, PaymentDraft draft) {
        long paymentId = jdbc.sql("""
                        INSERT INTO payment_request (session_id, status, version)
                        VALUES (:session, 'PENDING_APPROVAL', 0) RETURNING id
                        """)
                .param("session", sessionId).query(Long.class).single();
        long revisionId = jdbc.sql("""
                        INSERT INTO payment_revision
                            (payment_id, session_id, revision_number, vendor_code, vendor_name, amount,
                             rail, invoice_number, due_date, note)
                        VALUES (:payment, :session, 1, :vendorCode, :vendorName, :amount,
                                :rail, :invoice, :due, :note) RETURNING id
                        """)
                .param("payment", paymentId)
                .param("session", sessionId)
                .param("vendorCode", draft.vendorCode())
                .param("vendorName", draft.vendorName())
                .param("amount", draft.amount())
                .param("rail", draft.rail())
                .param("invoice", draft.invoiceNumber())
                .param("due", draft.dueDate())
                .param("note", draft.note())
                .query(Long.class).single();
        jdbc.sql("UPDATE payment_request SET current_revision_id = :rev WHERE id = :id AND session_id = :session")
                .param("rev", revisionId).param("id", paymentId).param("session", sessionId).update();

        ObjectNode detail = snapshotDetail(1, draft);
        jdbc.sql("""
                        INSERT INTO history_event (payment_id, session_id, actor_role, kind, detail_json)
                        VALUES (:payment, :session, 'PREPARER', 'SUBMITTED', CAST(:detail AS jsonb))
                        """)
                .param("payment", paymentId)
                .param("session", sessionId)
                .param("detail", detail.toString())
                .update();
        return new PaymentView(paymentId, "PENDING_APPROVAL", revisionId, 1, draft);
    }

    /** Immutable submitted-content snapshot stored as the detail of SUBMITTED and REVISED events. */
    static ObjectNode snapshotDetail(int revisionNumber, PaymentDraft draft) {
        ObjectNode detail = MAPPER.createObjectNode();
        detail.put("revisionNumber", revisionNumber);
        detail.put("vendorCode", draft.vendorCode());
        detail.put("vendorName", draft.vendorName());
        detail.put("amount", draft.amount());
        detail.put("rail", draft.rail());
        detail.put("invoiceNumber", draft.invoiceNumber());
        detail.put("dueDate", draft.dueDate().toString());
        if (draft.note() == null) {
            detail.putNull("note");
        } else {
            detail.put("note", draft.note());
        }
        return detail;
    }

    /** A payment row locked FOR UPDATE inside the command transaction. */
    public record LockedPayment(long paymentId, String status, long currentRevisionId, int revisionNumber) {
    }

    /**
     * Locks the session's payment row (cross-session ids are indistinguishable from absent ones).
     * Status and revision number are read by later statements so they see the post-lock committed
     * state even when this transaction waited behind a concurrent command.
     */
    public Optional<LockedPayment> lockPayment(UUID sessionId, long paymentId) {
        Optional<Long> locked = jdbc.sql("""
                        SELECT id FROM payment_request
                         WHERE id = :id AND session_id = :session FOR UPDATE
                        """)
                .param("id", paymentId).param("session", sessionId)
                .query(Long.class).optional();
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        return jdbc.sql("""
                        SELECT p.status, p.current_revision_id, r.revision_number
                          FROM payment_request p JOIN payment_revision r ON r.id = p.current_revision_id
                         WHERE p.id = :id AND p.session_id = :session
                        """)
                .param("id", paymentId).param("session", sessionId)
                .query((rs, n) -> new LockedPayment(paymentId, rs.getString(1), rs.getLong(2), rs.getInt(3)))
                .optional();
    }

    public void updateStatus(UUID sessionId, long paymentId, String status) {
        jdbc.sql("UPDATE payment_request SET status = :status, version = version + 1 "
                        + "WHERE id = :id AND session_id = :session")
                .param("status", status).param("id", paymentId).param("session", sessionId).update();
    }

    /**
     * Appends the next immutable revision, advances the current-revision pointer, and sets the
     * status, all on the payment row the caller has locked.
     */
    public PaymentView appendRevision(UUID sessionId, long paymentId, PaymentDraft draft, String newStatus) {
        int number = jdbc.sql("SELECT coalesce(max(revision_number), 0) + 1 FROM payment_revision "
                        + "WHERE payment_id = :id AND session_id = :session")
                .param("id", paymentId).param("session", sessionId).query(Integer.class).single();
        long revisionId = jdbc.sql("""
                        INSERT INTO payment_revision
                            (payment_id, session_id, revision_number, vendor_code, vendor_name, amount,
                             rail, invoice_number, due_date, note)
                        VALUES (:payment, :session, :number, :vendorCode, :vendorName, :amount,
                                :rail, :invoice, :due, :note) RETURNING id
                        """)
                .param("payment", paymentId).param("session", sessionId).param("number", number)
                .param("vendorCode", draft.vendorCode()).param("vendorName", draft.vendorName())
                .param("amount", draft.amount()).param("rail", draft.rail())
                .param("invoice", draft.invoiceNumber()).param("due", draft.dueDate())
                .param("note", draft.note())
                .query(Long.class).single();
        jdbc.sql("UPDATE payment_request SET current_revision_id = :rev, status = :status, "
                        + "version = version + 1 WHERE id = :id AND session_id = :session")
                .param("rev", revisionId).param("status", newStatus)
                .param("id", paymentId).param("session", sessionId).update();
        return new PaymentView(paymentId, newStatus, revisionId, number, draft);
    }

    /** Appends a history event stamped with the wall clock so event order follows commit order. */
    public void appendHistory(UUID sessionId, long paymentId, String actorRole, String kind, String reason,
                              ObjectNode detail) {
        jdbc.sql("""
                        INSERT INTO history_event (payment_id, session_id, actor_role, kind, reason, detail_json,
                                                   created_at)
                        VALUES (:payment, :session, :actor, :kind, :reason, CAST(:detail AS jsonb),
                                clock_timestamp())
                        """)
                .param("payment", paymentId).param("session", sessionId).param("actor", actorRole)
                .param("kind", kind).param("reason", reason)
                .param("detail", detail == null ? null : detail.toString())
                .update();
    }

    /** Current representation of a payment inside the session, if it still exists. */
    public Optional<PaymentView> findCurrent(UUID sessionId, long paymentId) {
        return jdbc.sql("""
                        SELECT p.id, p.status, r.id AS revision_id, r.revision_number, r.vendor_code,
                               r.vendor_name, r.amount, r.rail, r.invoice_number, r.due_date, r.note
                          FROM payment_request p
                          JOIN payment_revision r ON r.id = p.current_revision_id
                         WHERE p.session_id = :session AND p.id = :id
                        """)
                .param("session", sessionId).param("id", paymentId)
                .query((rs, n) -> new PaymentView(rs.getLong("id"), rs.getString("status"),
                        rs.getLong("revision_id"), rs.getInt("revision_number"),
                        new PaymentDraft(rs.getString("vendor_code"), rs.getString("vendor_name"),
                                rs.getBigDecimal("amount"), rs.getString("rail"),
                                rs.getString("invoice_number"), rs.getObject("due_date", java.time.LocalDate.class),
                                rs.getString("note"))))
                .optional();
    }

    /**
     * Current revisions of OTHER payments in the same session and vendor whose normalized invoice
     * number equals the candidate's, regardless of status. Normalization happens in Java via
     * {@link InvoiceNumberNormalizer} so matching uses exactly one definition of the fold.
     * Prior (superseded) revisions never match because only the current-revision pointer is joined,
     * and the submitting payment is excluded by {@code excludePaymentId} (Requirement 2.5).
     */
    public List<DuplicateMatch> findDuplicates(UUID sessionId, String vendorCode, String invoiceNumber,
                                               Long excludePaymentId) {
        String wanted = InvoiceNumberNormalizer.normalize(invoiceNumber);
        return jdbc.sql("""
                        SELECT p.id, p.status, r.vendor_name, r.invoice_number
                          FROM payment_request p
                          JOIN payment_revision r ON r.id = p.current_revision_id
                         WHERE p.session_id = :session AND r.vendor_code = :vendor
                         ORDER BY p.id
                        """)
                .param("session", sessionId).param("vendor", vendorCode)
                .query((rs, n) -> new DuplicateMatch(rs.getLong("id"), rs.getString("vendor_name"),
                        rs.getString("invoice_number"), rs.getString("status")))
                .list().stream()
                .filter(m -> excludePaymentId == null || m.paymentId() != excludePaymentId)
                .filter(m -> InvoiceNumberNormalizer.normalize(m.invoiceNumber()).equals(wanted))
                .toList();
    }
}
