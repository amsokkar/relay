package com.relay.demo;

import com.relay.payment.PreapprovedVendorRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Demo session lifecycle: cookie-value resolution against an existing session and atomic
 * creation plus seeding of the demo scenario (Requirements 9.1, 9.2 inputs, 9.9, 9.14-9.16, 10.1).
 *
 * <p>Two transactional operations only. {@link #resolveSession(UUID)} reconnects a returning
 * visitor to their existing session without writing any new domain rows; it refreshes
 * {@code last_activity_at} because it runs on the user-initiated session-resolution path.
 * Background polling must never call this method; polling-exemption semantics are enforced by
 * the Task 3.5 expiry guard and are deliberately not implemented here.
 *
 * <p>{@link #createSession()} performs the whole seed inside one transaction: demo session row
 * (generation 1), the lockable cash-position row, the $85,000 OPENING ledger entry with no
 * payment, the unposted $40,000 expected inflow (no INFLOW_POSTED entry), and 27 payments: the
 * three original PENDING_APPROVAL payments plus 24 historical ones (two CHANGES_REQUESTED, fifteen
 * COMPLETED, three REJECTED, two FAILED, two WITHDRAWN). Each payment has revision 1 capturing
 * vendor and submitted content, its current-revision pointer, and a PREPARER SUBMITTED history
 * event, plus the lifecycle events its status implies.
 *
 * <p><b>Historical-activity boundary.</b> The 24 additional payments are activity that precedes
 * the opening-balance snapshot. The $85,000 OPENING entry is the balance after that history, so
 * they carry no ledger entries and no processing jobs; their outcomes exist only as history
 * events (APPROVED, COMPLETED, FAILED carry {@code {"historical": true}}). Only the three
 * PENDING_APPROVAL payments are active obligations ($92,550.50 including fees).
 *
 * <p>All statements are session-scoped: every query and mutation on session-owned tables takes
 * the session id as an explicit parameter (Requirements 9.1, 10.1). All due dates are offsets from
 * the business date and all timestamps are offsets from the business clock's current instant, so
 * the scenario is deterministic relative to "now".
 */
public class DemoSessionService {

    /** Seeded financial inputs for the scenario and its later obligation arithmetic (Task 2.1). */
    static final BigDecimal OPENING_BALANCE = new BigDecimal("85000.00");
    static final BigDecimal EXPECTED_INFLOW_AMOUNT = new BigDecimal("40000.00");
    static final BigDecimal WIRE_FEE = new BigDecimal("25.00");
    static final BigDecimal ACH_FEE = new BigDecimal("0.50");

    /**
     * One seeded payment. {@code reason} is the Approver's reason for CHANGES_REQUESTED/REJECTED;
     * {@code submittedAgo} positions its SUBMITTED event before the seeding instant.
     */
    private record SeededPayment(String status, String vendorCode, BigDecimal amount, String rail,
                                 String invoiceNumber, LocalDate dueDate, String note, String reason,
                                 Duration submittedAgo) {
    }

    private static SeededPayment payment(String status, String vendorCode, String amount, String rail,
                                         String invoice, LocalDate due, String note, String reason,
                                         Duration ago) {
        return new SeededPayment(status, vendorCode, new BigDecimal(amount), rail, invoice, due, note, reason, ago);
    }

    /** All 27 seeded payments in insertion order; the three originals come first, unchanged. */
    private static List<SeededPayment> seededPayments(LocalDate today) {
        List<SeededPayment> all = new ArrayList<>();
        // The three original Pending Approval payments (Requirement 9.1), content unchanged.
        // Overdue invoice: due before the current business date (Requirement 1.7 signal).
        all.add(payment("PENDING_APPROVAL", "PACIFIC_EQUIPMENT", "50000.00", "WIRE", "PE-2024-0142",
                today.minusDays(3), null, null, Duration.ofMinutes(3)));
        // Due soon: inside the seven days after the current business date.
        all.add(payment("PENDING_APPROVAL", "WEST_COAST_MATERIALS", "12500.00", "WIRE", "WCM-0117",
                today.plusDays(3), null, null, Duration.ofMinutes(2)));
        all.add(payment("PENDING_APPROVAL", "COASTAL_LOGISTICS", "30000.00", "ACH", "CL-3389",
                today.plusDays(21), null, null, Duration.ofMinutes(1)));

        // Two Changes Requested payments with correction reasons.
        all.add(payment("CHANGES_REQUESTED", "SUMMIT_ELECTRICAL", "9946.86", "ACH", "INV-3092",
                today, "Panel upgrade, building B",
                "Please verify the invoice amount against the purchase order. It shows $9,496.86.",
                Duration.ofDays(2)));
        all.add(payment("CHANGES_REQUESTED", "HARBOR_CONCRETE", "11584.17", "ACH", "INV-3091",
                today.plusDays(6), "Foundation pour",
                "Please add the site number to the note.", Duration.ofDays(2).plusHours(3)));

        // Fifteen Completed payments (settled before the opening-balance snapshot).
        Object[][] completed = {
                {"PACIFIC_EQUIPMENT", "18450.00", "WIRE", "PE-2024-0098", -12, "Excavator rental, March"},
                {"WEST_COAST_MATERIALS", "7320.40", "ACH", "WCM-0101", -15, "Lumber order"},
                {"COASTAL_LOGISTICS", "4150.00", "ACH", "CL-3302", -9, "Freight, Port of Long Beach"},
                {"SUMMIT_ELECTRICAL", "6890.25", "ACH", "INV-3075", -20, "Conduit and wiring"},
                {"HARBOR_CONCRETE", "22400.00", "WIRE", "INV-3068", -18, "Slab pour, phase 1"},
                {"VISTA_PLUMBING", "3275.90", "ACH", "VP-5521", -25, null},
                {"CANYON_STEEL", "31250.00", "WIRE", "CS-8810", -30, "Rebar delivery"},
                {"MESA_SURVEYING", "2800.00", "ACH", "MS-1204", -22, "Boundary survey"},
                {"UNION_SUPPLY", "1946.35", "ACH", "US-7733", -8, "Fasteners and anchors"},
                {"ATLAS_CRANE", "14500.00", "WIRE", "AC-0457", -35, "Crane hire, 3 days"},
                {"MISSION_GLASS", "8725.50", "ACH", "MG-2290", -14, "Storefront glazing"},
                {"NORTHSTAR_ELECTRIC", "5410.75", "ACH", "NE-6612", -40, "Lighting fixtures"},
                {"PACIFIC_EQUIPMENT", "9800.00", "ACH", "PE-2024-0111", -45, null},
                {"CANYON_STEEL", "27600.00", "WIRE", "CS-8794", -50, "Structural steel, level 2"},
                {"VISTA_PLUMBING", "1180.00", "ACH", "VP-5498", -60, "Valves and fittings"}};
        int index = 0;
        for (Object[] c : completed) {
            all.add(historical("COMPLETED", c, today, null, ++index));
        }
        // Three Rejected payments, each with a reason.
        all.add(historical("REJECTED", new Object[] {"WEST_COAST_MATERIALS", "5200.00", "ACH", "WCM-0098", -10,
                "Drywall order"}, today, "The vendor cancelled this invoice.", ++index));
        all.add(historical("REJECTED", new Object[] {"UNION_SUPPLY", "3340.00", "ACH", "US-7701", -16, null},
                today, "This invoice duplicates one that was already paid.", ++index));
        all.add(historical("REJECTED", new Object[] {"ATLAS_CRANE", "12000.00", "WIRE", "AC-0449", -21,
                "Crane hire, extra day"}, today, "The amount does not match the signed agreement.", ++index));
        // Two Failed payments.
        all.add(historical("FAILED", new Object[] {"MISSION_GLASS", "6150.00", "WIRE", "MG-2275", -6,
                "Window replacement"}, today, null, ++index));
        all.add(historical("FAILED", new Object[] {"NORTHSTAR_ELECTRIC", "2475.20", "ACH", "NE-6590", -11,
                "Emergency lighting"}, today, null, ++index));
        // Two Withdrawn payments.
        all.add(historical("WITHDRAWN", new Object[] {"MESA_SURVEYING", "1900.00", "ACH", "MS-1190", -5,
                "Topographic survey"}, today, null, ++index));
        all.add(historical("WITHDRAWN", new Object[] {"COASTAL_LOGISTICS", "3600.00", "ACH", "CL-3290", -4,
                "Freight, rescheduled"}, today, null, ++index));
        return all;
    }

    private static SeededPayment historical(String status, Object[] c, LocalDate today, String reason, int index) {
        return payment(status, (String) c[0], (String) c[1], (String) c[2], (String) c[3],
                today.plusDays((Integer) c[4]), (String) c[5], reason,
                Duration.ofDays(3).plusHours(index * 30L));
    }

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public DemoSessionService(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager,
                              Clock businessClock) {
        this.clock = businessClock;
        this.jdbcTemplate = jdbcTemplate;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Resolves the visitor's existing session, if any. Returns the session unchanged on
     * reconnection: no reseeding and no new rows. Refreshes {@code last_activity_at} because this
     * path serves a real user-initiated request; polling-based refresh is out of scope until the
     * Task 3.5 expiry work.
     */
    public Optional<DemoSession> resolveSession(UUID existingSessionId) {
        return lookup(existingSessionId).session();
    }

    /** A session lookup: the live session if any, and whether one existed but had expired. */
    public record Lookup(Optional<DemoSession> session, boolean expired) {
    }

    /** Sessions inactive for longer than this are expired (Requirement 9.11). */
    public static final Duration INACTIVITY_LIMIT = Duration.ofHours(24);

    /**
     * Access-time expiry guard (Requirements 9.10-9.11). A session whose last user-initiated
     * activity is within 24 hours (inclusive) is reconnected and its activity refreshed; one idle
     * longer than that is treated as absent and left for the sweeper, so a stale cookie can never
     * revive it. Uses the injected clock so boundaries are testable.
     */
    public Lookup lookup(UUID existingSessionId) {
        if (existingSessionId == null) {
            return new Lookup(Optional.empty(), false);
        }
        Instant now = clock.instant();
        return transactions.execute(status -> {
            List<Integer> found = jdbcTemplate.queryForList(
                    "SELECT generation FROM demo_session WHERE id = ? AND last_activity_at >= ?",
                    Integer.class, existingSessionId, Timestamp.from(now.minus(INACTIVITY_LIMIT)));
            if (found.isEmpty()) {
                Integer any = jdbcTemplate.queryForList("SELECT generation FROM demo_session WHERE id = ?",
                        Integer.class, existingSessionId).stream().findFirst().orElse(null);
                return new Lookup(Optional.empty(), any != null);
            }
            jdbcTemplate.update("UPDATE demo_session SET last_activity_at = ? WHERE id = ?",
                    Timestamp.from(now), existingSessionId);
            return new Lookup(Optional.of(new DemoSession(existingSessionId, found.get(0))), false);
        });
    }

    /**
     * Deletes sessions idle longer than 24 hours with all their data. Idempotency rows have no
     * cascade (they survive reset by design), so they are deleted explicitly: once the session is
     * gone nothing can replay or reference them. Each session is deleted in its own transaction
     * under the cash lock, re-checking expiry under a row lock so a concurrent touch wins.
     * Returns the number of sessions removed.
     */
    public int sweepExpiredSessions() {
        Instant cutoff = clock.instant().minus(INACTIVITY_LIMIT);
        List<UUID> expired = jdbcTemplate.queryForList(
                "SELECT id FROM demo_session WHERE last_activity_at < ?", UUID.class, Timestamp.from(cutoff));
        int removed = 0;
        for (UUID id : expired) {
            Boolean deleted = transactions.execute(status -> {
                jdbcTemplate.queryForList("SELECT session_id FROM cash_position WHERE session_id = ? FOR UPDATE",
                        UUID.class, id);
                List<UUID> still = jdbcTemplate.queryForList(
                        "SELECT id FROM demo_session WHERE id = ? AND last_activity_at < ? FOR UPDATE",
                        UUID.class, id, Timestamp.from(cutoff));
                if (still.isEmpty()) {
                    return false;
                }
                jdbcTemplate.update("DELETE FROM idempotent_operation WHERE session_id = ?", id);
                jdbcTemplate.update("DELETE FROM demo_session WHERE id = ?", id);
                return true;
            });
            if (Boolean.TRUE.equals(deleted)) {
                removed++;
            }
        }
        return removed;
    }

    /** Creates and fully seeds a fresh isolated demo session in one transaction. */
    public DemoSession createSession() {
        return transactions.execute(status -> {
            UUID sessionId = UUID.randomUUID();
            jdbcTemplate.update(
                    "INSERT INTO demo_session (id, generation, last_activity_at) VALUES (?, 1, ?)",
                    sessionId, Timestamp.from(clock.instant()));
            jdbcTemplate.update("INSERT INTO cash_position (session_id) VALUES (?)", sessionId);
            seedScenario(sessionId);
            return new DemoSession(sessionId, 1);
        });
    }

    /**
     * Writes the exact seeded scenario for an existing session row that currently owns none of it:
     * the OPENING entry, the unposted expected inflow, and the 27 payments. Used by session
     * creation and by reset (which deletes the old scenario first, in the same transaction).
     * Joins the caller's transaction when there is one.
     */
    public void seedScenario(UUID sessionId) {
        jdbcTemplate.update(
                "INSERT INTO ledger_entry (session_id, payment_id, entry_type, amount) "
                        + "VALUES (?, NULL, 'OPENING', ?)", sessionId, OPENING_BALANCE);
        jdbcTemplate.update(
                "INSERT INTO expected_inflow (session_id, amount) VALUES (?, ?)",
                sessionId, EXPECTED_INFLOW_AMOUNT);
        // Business date in the business zone (not the server zone); offsets are relative to it.
        LocalDate today = LocalDate.now(clock);
        Instant now = Instant.now(clock);
        for (SeededPayment payment : seededPayments(today)) {
            seedPayment(sessionId, payment, now);
        }
    }

    private void seedPayment(UUID sessionId, SeededPayment payment, Instant now) {
        PreapprovedVendorRegistry.Vendor vendor = PreapprovedVendorRegistry.byCode(payment.vendorCode())
                .orElseThrow(() -> new IllegalStateException("Seed vendor not in registry: " + payment.vendorCode()));
        Instant submitted = now.minus(payment.submittedAgo());
        long paymentId = insertReturningId(
                "INSERT INTO payment_request (session_id, status, current_revision_id, created_at) "
                        + "VALUES (?, ?, NULL, ?)", sessionId, payment.status(), Timestamp.from(submitted));
        long revisionId = insertReturningId(
                "INSERT INTO payment_revision (payment_id, session_id, revision_number, vendor_code, "
                        + "vendor_name, amount, rail, invoice_number, due_date, note, created_at) "
                        + "VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?)",
                paymentId, sessionId, vendor.code(), vendor.name(), payment.amount(),
                payment.rail(), payment.invoiceNumber(), java.sql.Date.valueOf(payment.dueDate()),
                payment.note(), Timestamp.from(submitted));
        // Deferred ownership foreign keys make payment -> revision -> pointer ordering free inside
        // the transaction; the update stays scoped to this session's payment row.
        jdbcTemplate.update(
                "UPDATE payment_request SET current_revision_id = ? WHERE id = ? AND session_id = ?",
                revisionId, paymentId, sessionId);
        event(sessionId, paymentId, "PREPARER", "SUBMITTED", null, submittedDetail(vendor, payment), submitted);
        switch (payment.status()) {
            case "CHANGES_REQUESTED", "REJECTED" -> event(sessionId, paymentId, "APPROVER", payment.status(),
                    payment.reason(), null, submitted.plus(Duration.ofHours(CHANGES_OR_REJECT_DELAY_HOURS)));
            case "WITHDRAWN" -> event(sessionId, paymentId, "PREPARER", "WITHDRAWN", null, null,
                    submitted.plus(Duration.ofHours(6)));
            case "COMPLETED", "FAILED" -> {
                Instant approved = submitted.plus(Duration.ofHours(4));
                event(sessionId, paymentId, "APPROVER", "APPROVED", null, HISTORICAL, approved);
                event(sessionId, paymentId, "SYSTEM", payment.status(), null, HISTORICAL,
                        approved.plus("WIRE".equals(payment.rail()) ? Duration.ofMinutes(10) : Duration.ofHours(20)));
            }
            default -> {
                // PENDING_APPROVAL: the SUBMITTED event is the whole history.
            }
        }
    }

    private static final long CHANGES_OR_REJECT_DELAY_HOURS = 20;
    private static final String HISTORICAL = "{\"historical\": true}";

    private void event(UUID sessionId, long paymentId, String actor, String kind, String reason, String detail,
                       Instant at) {
        jdbcTemplate.update(
                "INSERT INTO history_event (payment_id, session_id, actor_role, kind, reason, detail_json, "
                        + "created_at) VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)",
                paymentId, sessionId, actor, kind, reason, detail, Timestamp.from(at));
    }

    private static String submittedDetail(PreapprovedVendorRegistry.Vendor vendor, SeededPayment payment) {
        // Small synthetic submitted-draft snapshot; content is role-filtered at serialization later.
        return "{\"revisionNumber\":1,\"vendorCode\":\"" + vendor.code() + "\",\"vendorName\":\""
                + vendor.name() + "\",\"amount\":\"" + payment.amount().toPlainString()
                + "\",\"rail\":\"" + payment.rail() + "\",\"invoiceNumber\":\"" + payment.invoiceNumber()
                + "\",\"dueDate\":\"" + payment.dueDate() + "\"}";
    }

    private long insertReturningId(String sql, Object... parameters) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, new String[] {"id"});
            for (int i = 0; i < parameters.length; i++) {
                if (parameters[i] == null) {
                    statement.setNull(i + 1, java.sql.Types.NULL);
                } else {
                    statement.setObject(i + 1, parameters[i]);
                }
            }
            return statement;
        }, keys);
        return keys.getKey().longValue();
    }
}
