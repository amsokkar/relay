package com.relay.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Session-scoped read queries for the workspace view (Task 1.5). Read-only. */
@Repository
public class WorkspaceRepository {
    public record PaymentRow(long paymentId, String status, long revisionId, int revisionNumber,
                             String vendorCode, String vendorName, BigDecimal amount, String rail,
                             String invoiceNumber, LocalDate dueDate, String note, int revisionCount) {
    }

    public record RevisionRow(long paymentId, long revisionId, int revisionNumber, Instant createdAt,
                              String vendorName, String invoiceNumber, BigDecimal amount, String rail,
                              LocalDate dueDate, String note) {
    }

    public record HistoryRow(long paymentId, String kind, String actorRole, String reason,
                             JsonNode detail, Instant createdAt) {
    }

    public record InflowRow(BigDecimal amount, boolean posted) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final JdbcClient jdbc;

    @Autowired
    public WorkspaceRepository(@Lazy JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Integer> generation(UUID sessionId) {
        return jdbc.sql("SELECT generation FROM demo_session WHERE id = :s")
                .param("s", sessionId).query(Integer.class).optional();
    }

    public List<PaymentRow> payments(UUID sessionId) {
        return jdbc.sql("""
                        SELECT p.id, p.status, r.id AS rev_id, r.revision_number, r.vendor_code, r.vendor_name,
                               r.amount, r.rail, r.invoice_number, r.due_date, r.note,
                               (SELECT count(*) FROM payment_revision x WHERE x.payment_id = p.id) AS rev_count
                        FROM payment_request p
                        JOIN payment_revision r ON r.id = p.current_revision_id AND r.payment_id = p.id
                        WHERE p.session_id = :s
                        ORDER BY p.id
                        """)
                .param("s", sessionId)
                .query((rs, n) -> new PaymentRow(rs.getLong("id"), rs.getString("status"),
                        rs.getLong("rev_id"), rs.getInt("revision_number"), rs.getString("vendor_code"),
                        rs.getString("vendor_name"), rs.getBigDecimal("amount"), rs.getString("rail"),
                        rs.getString("invoice_number"), rs.getObject("due_date", LocalDate.class),
                        rs.getString("note"), rs.getInt("rev_count")))
                .list();
    }

    public List<RevisionRow> revisions(UUID sessionId) {
        return jdbc.sql("""
                        SELECT payment_id, id, revision_number, created_at, vendor_name, invoice_number, amount,
                               rail, due_date, note
                        FROM payment_revision
                        WHERE session_id = :s ORDER BY payment_id, revision_number
                        """)
                .param("s", sessionId)
                .query((rs, n) -> new RevisionRow(rs.getLong("payment_id"), rs.getLong("id"),
                        rs.getInt("revision_number"), rs.getTimestamp("created_at").toInstant(),
                        rs.getString("vendor_name"), rs.getString("invoice_number"), rs.getBigDecimal("amount"),
                        rs.getString("rail"), rs.getObject("due_date", LocalDate.class), rs.getString("note")))
                .list();
    }

    public List<HistoryRow> history(UUID sessionId) {
        return jdbc.sql("""
                        SELECT payment_id, kind, actor_role, reason, detail_json::text AS detail, created_at
                        FROM history_event WHERE session_id = :s ORDER BY payment_id, created_at, id
                        """)
                .param("s", sessionId)
                .query((rs, n) -> {
                    String detail = rs.getString("detail");
                    JsonNode node = null;
                    if (detail != null) {
                        try {
                            node = MAPPER.readTree(detail);
                        } catch (Exception e) {
                            throw new IllegalStateException("Corrupt history detail", e);
                        }
                    }
                    return new HistoryRow(rs.getLong("payment_id"), rs.getString("kind"),
                            rs.getString("actor_role"), rs.getString("reason"), node,
                            rs.getTimestamp("created_at").toInstant());
                }).list();
    }

    /** A predetermined result still awaiting the Approver's verification (demo panel only). */
    public record PendingResolution(long paymentId, String resolution) {
    }

    /**
     * The Outcome Control as an API mode: NORMAL (no row), FAILURE, UNCERTAIN_SUCCESS or
     * UNCERTAIN_FAILURE ("Lost confirmation" with its predetermined result).
     */
    public String nextOutcome(UUID sessionId) {
        return jdbc.sql("SELECT outcome, resolution FROM outcome_control WHERE session_id = :s")
                .param("s", sessionId)
                .query((rs, n) -> "FAILURE".equals(rs.getString(1)) ? "FAILURE"
                        : "UNCERTAIN_" + rs.getString(2))
                .optional().orElse("NORMAL");
    }

    /** Resolutions of jobs in AWAITING_VERIFICATION, for the Approver's simulation panel only. */
    public List<PendingResolution> pendingResolutions(UUID sessionId) {
        return jdbc.sql("SELECT payment_id, resolution FROM processing_job "
                        + "WHERE session_id = :s AND status = 'AWAITING_VERIFICATION' ORDER BY payment_id")
                .param("s", sessionId)
                .query((rs, n) -> new PendingResolution(rs.getLong(1), rs.getString(2))).list();
    }

    public Optional<InflowRow> expectedInflow(UUID sessionId) {
        return jdbc.sql("""
                        SELECT e.amount, EXISTS (SELECT 1 FROM ledger_entry l
                               WHERE l.session_id = e.session_id AND l.entry_type = 'INFLOW_POSTED') AS posted
                        FROM expected_inflow e WHERE e.session_id = :s
                        """)
                .param("s", sessionId)
                .query((rs, n) -> new InflowRow(rs.getBigDecimal(1), rs.getBoolean(2)))
                .optional();
    }
}
