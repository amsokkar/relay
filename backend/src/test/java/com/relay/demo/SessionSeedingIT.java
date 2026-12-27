package com.relay.demo;

import com.relay.payment.PreapprovedVendorRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration coverage for Task 1.3 (Requirements 9.1, 9.2 seeding inputs, 9.9, 10.1). A
 * PostgreSQL 16 container is migrated through Flyway's classpath V1-V3 migrations, and the
 * real {@link DemoSessionService} runs against it over raw JDBC wiring, with the seeded rows
 * verified by session-scoped SQL. Session-scoped discipline is exercised by construction: every
 * assertion query in this class takes the session id as a parameter.
 */
class SessionSeedingIT {

    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"))
                    .withDatabaseName("relay")
                    .withUsername("relay")
                    .withPassword("relay");

    private static final Clock BUSINESS_CLOCK = Clock.system(ZoneId.of("America/Los_Angeles"));
    private static JdbcTemplate jdbc;
    private static DemoSessionService service;

    @BeforeAll
    static void startDatabaseAndMigrate() {
        POSTGRES.start();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        service = new DemoSessionService(jdbc, new JdbcTransactionManager(dataSource), BUSINESS_CLOCK);
    }

    @AfterAll
    static void stopDatabase() {
        POSTGRES.stop();
    }

    @Test
    void createSessionSeedsTheScenarioExactlyOnce() {
        DemoSession session = service.createSession();
        UUID sessionId = session.sessionId();
        assertEquals(1, session.generation());
        assertEquals(1, count("SELECT generation FROM demo_session WHERE id = ?", sessionId));
        // Cash-position lock row exists; balance stays derived, never stored.
        assertEquals(1, count("SELECT count(*) FROM cash_position WHERE session_id = ?", sessionId));
        // Exactly one OPENING ledger entry of $85,000 with no payment bound; no posted inflow yet.
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ? "
                + "AND entry_type = 'OPENING'", sessionId));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ? "
                + "AND entry_type = 'OPENING' AND amount = 85000.00 AND payment_id IS NULL", sessionId));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ? "
                + "AND entry_type = 'INFLOW_POSTED'", sessionId));
        // The $40,000 expected inflow exists exactly once and remains unposted.
        assertEquals(1, count("SELECT count(*) FROM expected_inflow WHERE session_id = ? "
                + "AND amount = 40000.00", sessionId));
        // Historical-activity boundary (Property 20): the ledger holds only the OPENING entry, and
        // there are no reservations and no processing jobs for any payment.
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?", sessionId));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ? "
                + "AND entry_type IN ('RESERVATION', 'SETTLEMENT', 'RELEASE')", sessionId));
        assertEquals(0, count("SELECT count(*) FROM processing_job WHERE session_id = ?", sessionId));
        assertEquals(0, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?", sessionId));

        // 27 payments with the exact status mix 3 / 2 / 15 / 3 / 2 / 2.
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pr.id, pr.status, pr.version, pr.current_revision_id, rev.payment_id AS revision_payment_id, "
                        + "rev.revision_number, rev.session_id AS revision_session_id, rev.vendor_code, "
                        + "rev.vendor_name, rev.amount, rev.rail, rev.invoice_number, rev.due_date, rev.note "
                        + "FROM payment_request pr "
                        + "JOIN payment_revision rev ON rev.id = pr.current_revision_id "
                        + "WHERE pr.session_id = ? ORDER BY pr.id", sessionId);
        assertEquals(27, rows.size());
        Map<String, Integer> byStatus = new HashMap<>();
        Set<String> registryCodes = new HashSet<>();
        PreapprovedVendorRegistry.vendors().forEach(v -> registryCodes.add(v.code()));
        Set<String> usedVendors = new HashSet<>();
        Set<String> vendorInvoicePairs = new HashSet<>();
        Set<String> rails = new HashSet<>();
        LocalDate today = LocalDate.now(BUSINESS_CLOCK);
        for (Map<String, Object> row : rows) {
            byStatus.merge((String) row.get("status"), 1, Integer::sum);
            assertEquals(0, ((Number) row.get("version")).intValue());
            assertEquals(1, ((Number) row.get("revision_number")).intValue());
            assertEquals(sessionId, UUID.fromString(row.get("revision_session_id").toString()));
            assertEquals(row.get("revision_payment_id"), row.get("id"));
            assertTrue(registryCodes.contains((String) row.get("vendor_code")), "vendor not in registry: " + row);
            assertEquals(PreapprovedVendorRegistry.byCode((String) row.get("vendor_code")).orElseThrow().name(),
                    row.get("vendor_name"));
            usedVendors.add((String) row.get("vendor_code"));
            assertTrue(vendorInvoicePairs.add(row.get("vendor_code") + "|" + row.get("invoice_number")),
                    "duplicate vendor+invoice in seed: " + row);
            rails.add((String) row.get("rail"));
            LocalDate due = ((java.sql.Date) row.get("due_date")).toLocalDate();
            String status = (String) row.get("status");
            if (List.of("COMPLETED", "FAILED", "REJECTED", "WITHDRAWN").contains(status)) {
                assertTrue(due.isBefore(today), "terminal seed payments are past due: " + row);
            }
        }
        assertEquals(Map.of("PENDING_APPROVAL", 3, "CHANGES_REQUESTED", 2, "COMPLETED", 15,
                "REJECTED", 3, "FAILED", 2, "WITHDRAWN", 2), byStatus);
        assertEquals(registryCodes, usedVendors, "every Preapproved Vendor appears in the seed");
        assertEquals(Set.of("ACH", "WIRE"), rails);

        // The three originals are unchanged: vendors, amounts, rails, invoices, due offsets, no note.
        List<Map<String, Object>> originals = rows.stream().filter(r -> "PENDING_APPROVAL".equals(r.get("status"))).toList();
        Set<String> scenarioTriples = new HashSet<>();
        Map<String, LocalDate> dueByInvoice = new HashMap<>();
        for (Map<String, Object> row : originals) {
            assertEquals(null, row.get("note"));
            scenarioTriples.add(row.get("vendor_name") + "|" + row.get("amount") + "|" + row.get("rail"));
            dueByInvoice.put((String) row.get("invoice_number"), ((java.sql.Date) row.get("due_date")).toLocalDate());
        }
        assertEquals(Set.of(
                "Pacific Equipment|50000.00|WIRE",
                "West Coast Materials|12500.00|WIRE",
                "Coastal Logistics|30000.00|ACH"), scenarioTriples);
        assertEquals(Map.of("PE-2024-0142", today.minusDays(3), "WCM-0117", today.plusDays(3),
                "CL-3389", today.plusDays(21)), dueByInvoice);

        // Two Changes Requested payments with their correction reasons and due dates.
        Map<String, Object> summit = changesRequested(sessionId, "INV-3092");
        assertEquals("Summit Electrical", summit.get("vendor_name"));
        assertEquals(new BigDecimal("9946.86"), summit.get("amount"));
        assertEquals("ACH", summit.get("rail"));
        assertEquals(today, ((java.sql.Date) summit.get("due_date")).toLocalDate());
        assertEquals("Please verify the invoice amount against the purchase order. It shows $9,496.86.",
                summit.get("reason"));
        Map<String, Object> harbor = changesRequested(sessionId, "INV-3091");
        assertEquals("Harbor Concrete", harbor.get("vendor_name"));
        assertEquals(new BigDecimal("11584.17"), harbor.get("amount"));
        assertEquals(today.plusDays(6), ((java.sql.Date) harbor.get("due_date")).toLocalDate());
        assertEquals("Please add the site number to the note.", harbor.get("reason"));

        // Reasons are present on every CHANGES_REQUESTED and REJECTED payment's decision event.
        assertEquals(5, count("SELECT count(*) FROM history_event WHERE session_id = ? "
                + "AND kind IN ('CHANGES_REQUESTED', 'REJECTED') AND actor_role = 'APPROVER' "
                + "AND reason IS NOT NULL AND length(trim(reason)) > 0", sessionId));
        assertEquals(5, count("SELECT count(*) FROM payment_request p WHERE p.session_id = ? "
                + "AND p.status IN ('CHANGES_REQUESTED', 'REJECTED') AND EXISTS (SELECT 1 FROM history_event h "
                + "WHERE h.payment_id = p.id AND h.kind = p.status AND h.reason IS NOT NULL)", sessionId));

        // History shape: SUBMITTED for all 27; APPROVED + COMPLETED/FAILED (historical marker) only
        // for the 17 completed/failed payments; WITHDRAWN for the two withdrawn.
        assertEquals(27, count("SELECT count(*) FROM history_event WHERE session_id = ? "
                + "AND kind = 'SUBMITTED' AND actor_role = 'PREPARER' AND reason IS NULL", sessionId));
        assertEquals(17, count("SELECT count(*) FROM history_event WHERE session_id = ? AND kind = 'APPROVED' "
                + "AND actor_role = 'APPROVER' AND detail_json = '{\"historical\": true}'::jsonb", sessionId));
        assertEquals(15, count("SELECT count(*) FROM history_event WHERE session_id = ? AND kind = 'COMPLETED' "
                + "AND actor_role = 'SYSTEM' AND detail_json = '{\"historical\": true}'::jsonb", sessionId));
        assertEquals(2, count("SELECT count(*) FROM history_event WHERE session_id = ? AND kind = 'FAILED' "
                + "AND actor_role = 'SYSTEM' AND detail_json = '{\"historical\": true}'::jsonb", sessionId));
        assertEquals(2, count("SELECT count(*) FROM history_event WHERE session_id = ? AND kind = 'WITHDRAWN' "
                + "AND actor_role = 'PREPARER'", sessionId));
        assertEquals(27 + 17 + 17 + 2 + 5, count("SELECT count(*) FROM history_event WHERE session_id = ?", sessionId));
        // Per payment the history is chronological (submission first).
        assertEquals(0, count("SELECT count(*) FROM history_event h JOIN history_event s ON s.payment_id = h.payment_id "
                + "AND s.kind = 'SUBMITTED' WHERE h.session_id = ? AND h.created_at < s.created_at", sessionId));
    }

    /**
     * Property 20 over several business dates (including a leap day, a month end, and a year
     * boundary): the scenario is exact and its due dates are fixed offsets from the business date,
     * so a session seeded on any date is identical to one seeded on another once dates are
     * expressed as offsets. Seed-then-reset equality itself is verified with Task 3.3, when reset
     * exists; this is its seed-determinism half.
     */
    @ParameterizedTest(name = "business date {0}")
    @ValueSource(strings = {"2024-02-29", "2026-01-01", "2027-06-30", "2030-06-15", "2031-12-31"})
    void seededScenarioIsExactAndDeterministicForAnyBusinessDate(String isoDate) {
        LocalDate businessDate = LocalDate.parse(isoDate);
        ZoneId zone = ZoneId.of("America/Los_Angeles");
        Clock clock = Clock.fixed(businessDate.atTime(12, 0).atZone(zone).toInstant(), zone);
        UUID sessionId = new DemoSessionService(jdbc, new JdbcTransactionManager(jdbc.getDataSource()), clock)
                .createSession().sessionId();

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pr.status, rev.vendor_code, rev.invoice_number, rev.amount, rev.rail, rev.due_date, rev.note "
                        + "FROM payment_request pr JOIN payment_revision rev ON rev.id = pr.current_revision_id "
                        + "WHERE pr.session_id = ? ORDER BY rev.invoice_number", sessionId);
        assertEquals(27, rows.size());
        Map<String, Integer> byStatus = new HashMap<>();
        Set<String> registryCodes = new HashSet<>();
        PreapprovedVendorRegistry.vendors().forEach(v -> registryCodes.add(v.code()));
        BigDecimal pendingCommitment = BigDecimal.ZERO;
        for (Map<String, Object> row : rows) {
            byStatus.merge((String) row.get("status"), 1, Integer::sum);
            assertTrue(registryCodes.contains((String) row.get("vendor_code")), "only Preapproved Vendors: " + row);
            if ("PENDING_APPROVAL".equals(row.get("status"))) {
                BigDecimal fee = "WIRE".equals(row.get("rail")) ? new BigDecimal("25.00") : new BigDecimal("0.50");
                pendingCommitment = pendingCommitment.add((BigDecimal) row.get("amount")).add(fee);
            }
        }
        assertEquals(Map.of("PENDING_APPROVAL", 3, "CHANGES_REQUESTED", 2, "COMPLETED", 15,
                "REJECTED", 3, "FAILED", 2, "WITHDRAWN", 2), byStatus);
        // Only the single $85,000 OPENING entry exists; no reservations, no jobs.
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?", sessionId));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ? AND entry_type = 'OPENING' "
                + "AND amount = 85000.00", sessionId));
        assertEquals(0, count("SELECT count(*) FROM processing_job WHERE session_id = ?", sessionId));
        // Pending obligations are $92,550.50 including fees: a $7,550.50 shortfall against the $85,000 balance.
        assertEquals(new BigDecimal("92550.50"), pendingCommitment);
        assertEquals(new BigDecimal("7550.50"), pendingCommitment.subtract(new BigDecimal("85000.00")));

        // Every SUBMITTED event snapshot carries the payment's own due date (absolute, so excluded from the signature below).
        assertEquals(0, count("SELECT count(*) FROM history_event h JOIN payment_request pr ON pr.id = h.payment_id "
                + "JOIN payment_revision rev ON rev.id = pr.current_revision_id WHERE h.session_id = ? "
                + "AND h.kind = 'SUBMITTED' AND h.detail_json->>'dueDate' <> rev.due_date::text", sessionId));
        // Dates are deterministic offsets: the same scenario, expressed as day offsets, on every date.
        assertEquals(offsetSignature(sessionId, businessDate), offsetSignature(referenceSession(), REFERENCE_DATE));
    }

    private static final LocalDate REFERENCE_DATE = LocalDate.of(2030, 1, 10);
    private static UUID referenceSessionId;

    private static synchronized UUID referenceSession() {
        if (referenceSessionId == null) {
            ZoneId zone = ZoneId.of("America/Los_Angeles");
            Clock clock = Clock.fixed(REFERENCE_DATE.atTime(12, 0).atZone(zone).toInstant(), zone);
            referenceSessionId = new DemoSessionService(jdbc, new JdbcTransactionManager(jdbc.getDataSource()), clock)
                    .createSession().sessionId();
        }
        return referenceSessionId;
    }

    /** The scenario with due dates as day offsets from the business date, plus history kinds and reasons. */
    private static List<String> offsetSignature(UUID sessionId, LocalDate businessDate) {
        List<String> out = new java.util.ArrayList<>();
        jdbc.queryForList("SELECT pr.status, rev.vendor_code, rev.invoice_number, rev.amount, rev.rail, rev.due_date, rev.note, "
                + "(SELECT string_agg(h.kind || ':' || coalesce(h.reason, '') || ':' || coalesce(h.detail_json->>'historical', ''), ',' ORDER BY h.id) "
                + "   FROM history_event h WHERE h.payment_id = pr.id) AS history "
                + "FROM payment_request pr JOIN payment_revision rev ON rev.id = pr.current_revision_id "
                + "WHERE pr.session_id = ? ORDER BY rev.invoice_number", sessionId).forEach(r -> out.add(
                        r.get("status") + "|" + r.get("vendor_code") + "|" + r.get("invoice_number") + "|" + r.get("amount")
                                + "|" + r.get("rail") + "|"
                                + java.time.temporal.ChronoUnit.DAYS.between(businessDate, ((java.sql.Date) r.get("due_date")).toLocalDate())
                                + "|" + r.get("note") + "|" + r.get("history")));
        return out;
    }

    private static Map<String, Object> changesRequested(UUID sessionId, String invoice) {
        return jdbc.queryForMap("SELECT rev.vendor_name, rev.amount, rev.rail, rev.due_date, h.reason "
                + "FROM payment_request p JOIN payment_revision rev ON rev.id = p.current_revision_id "
                + "JOIN history_event h ON h.payment_id = p.id AND h.kind = 'CHANGES_REQUESTED' "
                + "WHERE p.session_id = ? AND p.status = 'CHANGES_REQUESTED' AND rev.invoice_number = ?",
                sessionId, invoice);
    }

    @Test
    void seededDueDatesAreRelativeToTheBusinessDateNotTheUtcDate() {
        // 2030-06-15T03:00Z is 2030-06-14 20:00 in Los Angeles: UTC date and business date differ.
        Clock fixed = Clock.fixed(Instant.parse("2030-06-15T03:00:00Z"), ZoneId.of("America/Los_Angeles"));
        DemoSessionService fixedService = new DemoSessionService(
                jdbc, new JdbcTransactionManager(jdbc.getDataSource()), fixed);
        UUID sessionId = fixedService.createSession().sessionId();
        Map<String, LocalDate> dueByInvoice = new HashMap<>();
        jdbc.queryForList("SELECT rev.invoice_number, rev.due_date FROM payment_revision rev "
                + "WHERE rev.session_id = ?", sessionId).forEach(r -> dueByInvoice.put(
                        (String) r.get("invoice_number"), ((java.sql.Date) r.get("due_date")).toLocalDate()));
        assertEquals(27, dueByInvoice.size());
        assertEquals(LocalDate.of(2030, 6, 11), dueByInvoice.get("PE-2024-0142"));
        assertEquals(LocalDate.of(2030, 6, 17), dueByInvoice.get("WCM-0117"));
        assertEquals(LocalDate.of(2030, 7, 5), dueByInvoice.get("CL-3389"));
        assertEquals(LocalDate.of(2030, 6, 14), dueByInvoice.get("INV-3092"));
        assertEquals(LocalDate.of(2030, 6, 20), dueByInvoice.get("INV-3091"));
        // Timestamps follow the business clock instant too: nothing is dated after it.
        assertEquals(0, count("SELECT count(*) FROM history_event WHERE session_id = ? "
                + "AND created_at > TIMESTAMPTZ '2030-06-15T03:00:00Z'", sessionId));
    }

    @Test
    void resolveSessionReconnectsWithoutReseeding() {
        DemoSession created = service.createSession();
        UUID sessionId = created.sessionId();
        Map<String, Long> before = perTableCounts(sessionId);

        // Backdate activity so the resolution-path refresh is observable.
        jdbc.update("UPDATE demo_session SET last_activity_at = now() - interval '1 hour' WHERE id = ?",
                sessionId);
        Timestamp beforeActivity = jdbc.queryForObject(
                "SELECT last_activity_at FROM demo_session WHERE id = ?", Timestamp.class, sessionId);

        Optional<DemoSession> resolved = service.resolveSession(sessionId);

        assertTrue(resolved.isPresent());
        assertEquals(sessionId, resolved.get().sessionId());
        assertEquals(1, resolved.get().generation());
        assertEquals(before, perTableCounts(sessionId), "reconnection must not write any new rows");
        Timestamp afterActivity = jdbc.queryForObject(
                "SELECT last_activity_at FROM demo_session WHERE id = ?", Timestamp.class, sessionId);
        assertNotNull(afterActivity);
        assertTrue(afterActivity.after(beforeActivity),
                "user-initiated session resolution must refresh last_activity_at");

        // Unknown or absent cookie values resolve to nothing here; creation is the caller's call.
        assertTrue(service.resolveSession(UUID.randomUUID()).isEmpty());
        assertTrue(service.resolveSession(null).isEmpty());
    }

    @Test
    void createSessionTwiceYieldsTwoIsolatedSessions() {
        DemoSession first = service.createSession();
        DemoSession second = service.createSession();

        assertNotEquals(first.sessionId(), second.sessionId());
        Map<String, Long> firstCounts = perTableCounts(first.sessionId());
        Map<String, Long> secondCounts = perTableCounts(second.sessionId());
        assertEquals(firstCounts, secondCounts, "each session owns the full seeded scenario");

        // No seeded row of one session references the other session's payments.
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM payment_revision rev "
                + "JOIN payment_request pr ON pr.id = rev.payment_id "
                + "WHERE rev.session_id = ? AND pr.session_id <> ?", Long.class,
                first.sessionId(), first.sessionId()));
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM ledger_entry le "
                + "JOIN payment_request pr ON pr.id = le.payment_id "
                + "WHERE le.session_id = ? AND (le.payment_id IS NULL OR pr.session_id <> ?)",
                Long.class, second.sessionId(), second.sessionId()));
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM history_event he "
                + "JOIN payment_request pr ON pr.id = he.payment_id "
                + "WHERE he.session_id = ? AND pr.session_id <> ?", Long.class,
                first.sessionId(), first.sessionId()));
        // Reconnecting one session leaves the other's rows untouched.
        service.resolveSession(first.sessionId());
        assertEquals(secondCounts, perTableCounts(second.sessionId()));
    }

    @Test
    void seededObligationArithmeticInputsExistForLaterDerivation() {
        // Task 2.1 owns the derived-balance query; here we only prove the inputs it will read are
        // present and sum to the Requirement 9.2 scenario figures: the three PENDING_APPROVAL
        // payments (the only active obligations) commit $92,550.50 including fees, against an
        // $85,000 available balance that excludes the unposted $40,000 inflow, leaving a $7,550.50
        // shortfall. The 24 historical payments contribute nothing (Requirement 9.16).
        DemoSession session = service.createSession();
        UUID sessionId = session.sessionId();
        BigDecimal opening = jdbc.queryForObject(
                "SELECT amount FROM ledger_entry WHERE session_id = ? AND entry_type = 'OPENING'",
                BigDecimal.class, sessionId);
        BigDecimal postedInflows = jdbc.queryForObject(
                "SELECT coalesce(sum(amount), 0) FROM ledger_entry WHERE session_id = ? "
                        + "AND entry_type = 'INFLOW_POSTED'", BigDecimal.class, sessionId);
        BigDecimal expectedInflow = jdbc.queryForObject(
                "SELECT amount FROM expected_inflow WHERE session_id = ?", BigDecimal.class, sessionId);
        List<Map<String, Object>> pending = jdbc.queryForList(
                "SELECT rev.amount, rev.rail FROM payment_revision rev JOIN payment_request pr "
                        + "ON pr.id = rev.payment_id AND pr.current_revision_id = rev.id "
                        + "WHERE pr.session_id = ? AND pr.status = 'PENDING_APPROVAL'", sessionId);
        assertEquals(new BigDecimal("85000.00"), opening);
        assertEquals(BigDecimal.ZERO, postedInflows);
        assertEquals(new BigDecimal("40000.00"), expectedInflow);
        assertEquals(3, pending.size());
        BigDecimal obligations = BigDecimal.ZERO;
        for (Map<String, Object> p : pending) {
            BigDecimal fee = "WIRE".equals(p.get("rail")) ? new BigDecimal("25.00") : new BigDecimal("0.50");
            obligations = obligations.add((BigDecimal) p.get("amount")).add(fee);
        }
        assertEquals(new BigDecimal("92550.50"), obligations);
        assertEquals(new BigDecimal("7550.50"), obligations.subtract(opening));
    }

    // ------------------------------------------------------------------ helpers

    private static long count(String sql, UUID sessionId) {
        return jdbc.queryForObject(sql, Long.class, sessionId);
    }

    private static Map<String, Long> perTableCounts(UUID sessionId) {
        Map<String, Long> counts = new HashMap<>();
        counts.put("demo_session", count("SELECT count(*) FROM demo_session WHERE id = ?", sessionId));
        counts.put("cash_position", count("SELECT count(*) FROM cash_position WHERE session_id = ?", sessionId));
        counts.put("ledger_entry", count("SELECT count(*) FROM ledger_entry WHERE session_id = ?", sessionId));
        counts.put("expected_inflow", count("SELECT count(*) FROM expected_inflow WHERE session_id = ?", sessionId));
        counts.put("payment_request", count("SELECT count(*) FROM payment_request WHERE session_id = ?", sessionId));
        counts.put("payment_revision", count("SELECT count(*) FROM payment_revision WHERE session_id = ?", sessionId));
        counts.put("history_event", count("SELECT count(*) FROM history_event WHERE session_id = ?", sessionId));
        counts.put("processing_job", count("SELECT count(*) FROM processing_job WHERE session_id = ?", sessionId));
        counts.put("idempotent_operation",
                count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?", sessionId));
        return counts;
    }
}
