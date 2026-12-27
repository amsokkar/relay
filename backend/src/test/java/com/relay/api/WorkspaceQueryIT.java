package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import com.relay.demo.DemoSessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Task 1.5 integration tests (PostgreSQL 16, Flyway V1-V3, fixed business clock). Each test
 * creates its own sessions through JDBC.
 */
@SpringBootTest
@AutoConfigureMockMvc
class WorkspaceQueryIT {
    static final LocalDate TODAY = LocalDate.of(2030, 6, 15);

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        Clock fixedBusinessClock() {
            return Clock.fixed(TODAY.atTime(12, 0).atZone(ZoneId.of("America/Los_Angeles")).toInstant(),
                    ZoneId.of("America/Los_Angeles"));
        }
    }

    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"))
                    .withDatabaseName("relay").withUsername("relay").withPassword("relay");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    DemoSessionService demoSessions;
    @Autowired
    Clock clock;

    // (1) boundaries
    @Test
    void dueClassificationBoundariesAgainstBusinessDate() throws Exception {
        String s = newSession();
        long yesterday = payment(s, "PENDING_APPROVAL", "A", "INV-Y", "100.00", "ACH", TODAY.minusDays(1));
        long today = payment(s, "PENDING_APPROVAL", "A", "INV-T", "100.00", "ACH", TODAY);
        long day7 = payment(s, "CHANGES_REQUESTED", "A", "INV-7", "100.00", "ACH", TODAY.plusDays(7));
        long day8 = payment(s, "PENDING_APPROVAL", "A", "INV-8", "100.00", "ACH", TODAY.plusDays(8));
        long withdrawn = payment(s, "WITHDRAWN", "A", "INV-W", "100.00", "ACH", TODAY.minusDays(30));
        JsonNode body = workspace(s, "PREPARER", "");
        assertEquals("OVERDUE", byId(body, yesterday).get("dueClassification").asText());
        assertTrue(byId(body, yesterday).get("overdue").asBoolean());
        assertEquals("DUE_TODAY", byId(body, today).get("dueClassification").asText());
        assertEquals("DUE_SOON", byId(body, day7).get("dueClassification").asText());
        assertEquals("NONE", byId(body, day8).get("dueClassification").asText());
        assertEquals("NONE", byId(body, withdrawn).get("dueClassification").asText());
        assertFalse(byId(body, withdrawn).get("overdue").asBoolean());
        assertEquals("2030-06-15", body.get("businessDate").asText());
        assertEquals("America/Los_Angeles", body.get("businessZone").asText());
    }

    // (2) totality / exclusivity
    @Test
    void everyOutstandingPaymentLandsInExactlyOneDueBucket() throws Exception {
        String s = newSession();
        Random rnd = new Random(42);
        String[] statuses = {"PENDING_APPROVAL", "CHANGES_REQUESTED", "WITHDRAWN", "REJECTED"};
        Set<Long> outstanding = new HashSet<>();
        for (int i = 0; i < 60; i++) {
            String st = statuses[rnd.nextInt(statuses.length)];
            long id = payment(s, st, "V", "G-" + i, "10.00", "WIRE", TODAY.plusDays(rnd.nextInt(41) - 20));
            if (st.equals("PENDING_APPROVAL") || st.equals("CHANGES_REQUESTED")) {
                outstanding.add(id);
            }
        }
        JsonNode g = workspace(s, "PREPARER", "").get("attentionGroups");
        List<Long> seen = new ArrayList<>();
        for (String bucket : List.of("overdue", "dueToday", "dueSoon", "dueLater")) {
            g.get(bucket).forEach(n -> seen.add(n.asLong()));
        }
        assertEquals(outstanding.size(), seen.size());
        assertEquals(outstanding, new HashSet<>(seen));
        // awaiting + changes partition the outstanding set as well
        List<Long> status = new ArrayList<>();
        g.get("awaitingApproval").forEach(n -> status.add(n.asLong()));
        g.get("changesRequested").forEach(n -> status.add(n.asLong()));
        assertEquals(outstanding, new HashSet<>(status));
        assertEquals(status.size(), new HashSet<>(status).size());
        assertEquals(g.get("overdue").size(), g.get("counts").get("overdue").asInt());
    }

    @Test
    void needsAttentionIsChangesRequestedPlusOverdueOutstanding() throws Exception {
        String s = newSession();
        long changes = payment(s, "CHANGES_REQUESTED", "A", "N-1", "10.00", "ACH", TODAY.plusDays(30));
        long late = payment(s, "PENDING_APPROVAL", "A", "N-2", "10.00", "ACH", TODAY.minusDays(2));
        long fine = payment(s, "PENDING_APPROVAL", "A", "N-3", "10.00", "ACH", TODAY.plusDays(3));
        JsonNode body = workspace(s, "PREPARER", "");
        Set<Long> needs = new HashSet<>();
        body.get("attentionGroups").get("needsAttention").forEach(n -> needs.add(n.asLong()));
        assertEquals(Set.of(changes, late), needs);
        assertEquals(fine, body.get("payments").get(2).get("paymentId").asLong());
    }

    // (3) preparer payload scan
    @Test
    void preparerPayloadContainsNoFinancialOrDemoFields() throws Exception {
        String s = newSession();
        long id = payment(s, "PENDING_APPROVAL", "Pacific Equipment", "INV-9", "50000.00", "WIRE", TODAY.plusDays(2));
        jdbc.update("INSERT INTO expected_inflow (session_id, amount) VALUES (?::uuid, 40000.00)", s);
        history(s, id, "APPROVAL_DECLINED_FUNDS", "APPROVER", "Insufficient funds: shortfall of 7550.50",
                "{\"availableBalance\":\"34975.00\",\"shortfall\":\"7550.50\"}");
        String text = rawWorkspace(s, "PREPARER", "");
        String lower = text.toLowerCase();
        for (String token : List.of("approversummary", "expectedinflow", "ledger", "reservation", "balance",
                "shortfall", "surplus", "fundinggap", "affordable", "projected", "insufficient", "democontrols", "demo")) {
            assertFalse(lower.contains(token), "forbidden token in Preparer payload: " + token);
        }
        JsonNode p = JSON.readTree(text).get("payments").get(0);
        assertEquals(0, new BigDecimal("50000.00").compareTo(p.get("amount").decimalValue()));
        assertEquals(0, new BigDecimal("25.00").compareTo(p.get("fee").decimalValue()));
        assertEquals(0, new BigDecimal("50025.00").compareTo(p.get("totalCommitment").decimalValue()));
        assertEquals("PENDING_APPROVAL", p.get("status").asText());
        // The Approver view of the same workspace does carry it.
        JsonNode approver = workspace(s, "APPROVER", "");
        assertTrue(approver.has("approverSummary"));
        assertTrue(approver.get("demoControlsAvailable").asBoolean());
        assertFalse(approver.has("attentionGroups"));
    }

    // (4) history role filtering
    @Test
    void preparerHistoryOmitsDeclinedApprovalWhileApproverSeesIt() throws Exception {
        String s = newSession();
        long id = payment(s, "PENDING_APPROVAL", "A", "H-1", "10.00", "ACH", TODAY.plusDays(3));
        history(s, id, "APPROVAL_DECLINED_FUNDS", "APPROVER", "Insufficient funds", "{\"shortfall\":\"1.00\"}");
        history(s, id, "RESERVED", "APPROVER", null, "{\"amount\":\"10.50\"}");
        JsonNode prep = byId(workspace(s, "PREPARER", ""), id).get("history");
        assertEquals(1, prep.size());
        assertEquals("SUBMITTED", prep.get(0).get("kind").asText());
        assertFalse(prep.get(0).has("detail"));
        JsonNode appr = byId(workspace(s, "APPROVER", ""), id).get("history");
        List<String> kinds = new ArrayList<>();
        appr.forEach(n -> kinds.add(n.get("kind").asText()));
        assertEquals(List.of("SUBMITTED", "APPROVAL_DECLINED_FUNDS", "RESERVED"), kinds);
        assertEquals("PENDING_APPROVAL", byId(workspace(s, "PREPARER", ""), id).get("status").asText());
    }

    // (5) filters
    @Test
    void searchStatusAndDueFiltersNarrowPaymentsButNotGroups() throws Exception {
        String s = newSession();
        long pacific = payment(s, "PENDING_APPROVAL", "Pacific Equipment", "AB-100", "10.00", "WIRE", TODAY.minusDays(1));
        long coastal = payment(s, "CHANGES_REQUESTED", "Coastal Logistics", "xy-200", "10.00", "ACH", TODAY);
        long other = payment(s, "WITHDRAWN", "Pacific Rim", "ZZ-300", "10.00", "ACH", TODAY.plusDays(1));

        JsonNode q = workspace(s, "PREPARER", "?q=PACIFIC");
        assertEquals(Set.of(pacific, other), ids(q));
        assertEquals(2, q.get("filteredCount").asInt());
        assertEquals(3, q.get("totalCount").asInt());
        assertEquals("PACIFIC", q.get("filters").get("q").asText());
        assertEquals(1, q.get("attentionGroups").get("counts").get("changesRequested").asInt());

        assertEquals(Set.of(coastal), ids(workspace(s, "APPROVER", "?q=XY-2")));
        assertEquals(Set.of(pacific), ids(workspace(s, "PREPARER", "?status=PENDING_APPROVAL")));
        assertEquals(Set.of(pacific, coastal), ids(workspace(s, "PREPARER", "?status=PENDING_APPROVAL&status=CHANGES_REQUESTED")));
        assertEquals(Set.of(pacific, coastal), ids(workspace(s, "PREPARER", "?status=PENDING_APPROVAL,CHANGES_REQUESTED")));
        assertEquals(Set.of(pacific), ids(workspace(s, "PREPARER", "?due=overdue")));
        assertEquals(Set.of(coastal), ids(workspace(s, "PREPARER", "?due=due_today")));
        assertEquals(Set.of(), ids(workspace(s, "PREPARER", "?due=due_soon")));
        assertEquals(Set.of(pacific), ids(workspace(s, "PREPARER", "?q=pacific&status=PENDING_APPROVAL&due=overdue")));
        assertEquals(400, status(s, "PREPARER", "?due=bogus"));
    }

    // (6) envelopes
    @Test
    void missingOrInvalidPerspectiveIs403AndUnknownSessionIs401AndNoCookieIs404() throws Exception {
        String s = newSession();
        for (String p : new String[] {null, "", "ADMIN", "preparer"}) {
            MvcResult r = call(s, p, "");
            assertEquals(403, r.getResponse().getStatus());
            JsonNode j = JSON.readTree(r.getResponse().getContentAsString());
            assertEquals("FORBIDDEN_ROLE", j.get("code").asText());
            assertTrue(j.has("message") && j.has("details"));
        }
        MvcResult none = call(UUID.randomUUID().toString(), "PREPARER", "");
        assertEquals(401, none.getResponse().getStatus());
        assertEquals("SESSION_EXPIRED", JSON.readTree(none.getResponse().getContentAsString()).get("code").asText());
        assertEquals(404, call(null, "PREPARER", "").getResponse().getStatus());
        assertEquals(404, call("not-a-uuid", "APPROVER", "").getResponse().getStatus());
    }

    // (7) isolation
    @Test
    void otherSessionsPaymentsNeverAppear() throws Exception {
        String a = newSession();
        String b = newSession();
        long pa = payment(a, "PENDING_APPROVAL", "A", "ISO-A", "10.00", "ACH", TODAY);
        long pb = payment(b, "PENDING_APPROVAL", "B", "ISO-B", "20.00", "WIRE", TODAY);
        history(b, pb, "APPROVAL_DECLINED_FUNDS", "APPROVER", "x", null);
        for (String role : List.of("PREPARER", "APPROVER")) {
            JsonNode w = workspace(a, role, "");
            assertEquals(Set.of(pa), ids(w));
            assertEquals(1, w.get("totalCount").asInt());
            assertFalse(w.toString().contains("ISO-B"));
        }
        assertEquals(0, new BigDecimal("10.50").compareTo(
                workspace(a, "APPROVER", "").get("approverSummary").get("pendingObligationsTotal").decimalValue()));
    }

    // (8) fees + approver summary
    @Test
    void feesAndTotalCommitmentFollowRailAndApproverSummaryAggregates() throws Exception {
        String s = newSession();
        long wire = payment(s, "PENDING_APPROVAL", "Pacific Equipment", "F-1", "50000.00", "WIRE", TODAY.plusDays(30));
        long ach = payment(s, "PENDING_APPROVAL", "Coastal Logistics", "F-2", "30000.00", "ACH", TODAY.plusDays(30));
        payment(s, "WITHDRAWN", "Coastal Logistics", "F-3", "999.00", "ACH", TODAY.plusDays(30));
        jdbc.update("INSERT INTO expected_inflow (session_id, amount) VALUES (?::uuid, 40000.00)", s);
        JsonNode w = workspace(s, "APPROVER", "");
        assertEquals(0, new BigDecimal("25.00").compareTo(byId(w, wire).get("fee").decimalValue()));
        assertEquals(0, new BigDecimal("50025.00").compareTo(byId(w, wire).get("totalCommitment").decimalValue()));
        assertEquals(0, new BigDecimal("0.50").compareTo(byId(w, ach).get("fee").decimalValue()));
        assertEquals(0, new BigDecimal("30000.50").compareTo(byId(w, ach).get("totalCommitment").decimalValue()));
        JsonNode sum = w.get("approverSummary");
        assertEquals(0, new BigDecimal("80025.50").compareTo(sum.get("pendingObligationsTotal").decimalValue()));
        assertEquals(2, sum.get("pendingCount").asInt());
        assertFalse(sum.get("expectedInflow").get("posted").asBoolean());
        jdbc.update("INSERT INTO ledger_entry (session_id, entry_type, amount) VALUES (?::uuid, 'INFLOW_POSTED', 40000.00)", s);
        assertTrue(workspace(s, "APPROVER", "").get("approverSummary").get("expectedInflow").get("posted").asBoolean());
    }

    // (9) v3.1 additions: counts, reference, review reason, revisions, activity
    @Test
    void statusCountsReferenceAndLatestReviewReasonAreExposedToBothPerspectives() throws Exception {
        String s = newSession();
        long pending = payment(s, "PENDING_APPROVAL", "A", "C-1", "10.00", "ACH", TODAY.plusDays(3));
        long changes = payment(s, "CHANGES_REQUESTED", "A", "C-2", "10.00", "ACH", TODAY.plusDays(3));
        long rejected = payment(s, "REJECTED", "A", "C-3", "10.00", "ACH", TODAY.minusDays(3));
        long resubmitted = payment(s, "PENDING_APPROVAL", "A", "C-4", "10.00", "ACH", TODAY.plusDays(3));
        payment(s, "COMPLETED", "A", "C-5", "10.00", "ACH", TODAY.minusDays(3));
        payment(s, "COMPLETED", "A", "C-6", "10.00", "ACH", TODAY.minusDays(3));
        history(s, changes, "CHANGES_REQUESTED", "APPROVER", "Please fix the PO number.", null);
        history(s, rejected, "REJECTED", "APPROVER", "Cancelled by the vendor.", null);
        history(s, resubmitted, "CHANGES_REQUESTED", "APPROVER", "Old reason.", null);
        history(s, resubmitted, "REVISED", "PREPARER", null, null);
        for (String role : List.of("PREPARER", "APPROVER")) {
            JsonNode w = workspace(s, role, "");
            JsonNode counts = w.get("statusCounts");
            assertEquals(2, counts.get("PENDING_APPROVAL").asInt());
            assertEquals(1, counts.get("CHANGES_REQUESTED").asInt());
            assertEquals(1, counts.get("REJECTED").asInt());
            assertEquals(2, counts.get("COMPLETED").asInt());
            assertEquals(0, counts.get("FAILED").asInt());
            assertEquals(0, counts.get("WITHDRAWN").asInt());
            // Counts describe the whole workspace even when the list is filtered.
            assertEquals(counts, workspace(s, role, "?status=COMPLETED").get("statusCounts"));
            assertEquals("RLY-" + pending, byId(w, pending).get("reference").asText());
            assertTrue(byId(w, pending).get("latestReviewReason").isNull());
            assertEquals("Please fix the PO number.", byId(w, changes).get("latestReviewReason").asText());
            assertEquals("Cancelled by the vendor.", byId(w, rejected).get("latestReviewReason").asText());
            // A payment that left CHANGES_REQUESTED no longer carries the old reason.
            assertTrue(byId(w, resubmitted).get("latestReviewReason").isNull());
            assertTrue(byId(w, changes).has("lastActivityAt"));
        }
    }

    @Test
    void revisionsListCarriesEveryRevisionsContent() throws Exception {
        String s = newSession();
        long id = payment(s, "PENDING_APPROVAL", "Pacific Equipment", "REV-1", "100.00", "ACH", TODAY.plusDays(2));
        Long rev1 = jdbc.queryForObject("SELECT current_revision_id FROM payment_request WHERE id = ?", Long.class, id);
        Long rev2 = jdbc.queryForObject("""
                INSERT INTO payment_revision (payment_id, session_id, revision_number, vendor_code, vendor_name,
                    amount, rail, invoice_number, due_date, note)
                VALUES (?, ?::uuid, 2, 'PACIFIC_EQUIPMENT', 'Pacific Equipment', 125.00, 'WIRE', 'REV-1', ?, 'fixed')
                RETURNING id
                """, Long.class, id, s, TODAY.plusDays(5));
        jdbc.update("UPDATE payment_request SET current_revision_id = ? WHERE id = ?", rev2, id);
        for (String role : List.of("PREPARER", "APPROVER")) {
            JsonNode p = byId(workspace(s, role, ""), id);
            assertEquals(2, p.get("revisionCount").asInt());
            assertEquals(rev2.longValue(), p.get("currentRevisionId").asLong());
            JsonNode revisions = p.get("revisions");
            assertEquals(2, revisions.size());
            assertEquals(1, revisions.get(0).get("revisionNumber").asInt());
            assertEquals(rev1.longValue(), revisions.get(0).get("revisionId").asLong());
            assertEquals("Pacific Equipment", revisions.get(0).get("vendorName").asText());
            assertEquals("REV-1", revisions.get(0).get("invoiceNumber").asText());
            assertEquals(0, new BigDecimal("100.00").compareTo(revisions.get(0).get("amount").decimalValue()));
            assertEquals("ACH", revisions.get(0).get("rail").asText());
            assertEquals(TODAY.plusDays(2).toString(), revisions.get(0).get("dueDate").asText());
            assertTrue(revisions.get(0).has("createdAt") && revisions.get(0).has("note"));
            assertEquals(2, revisions.get(1).get("revisionNumber").asInt());
            assertEquals("fixed", revisions.get(1).get("note").asText());
            assertEquals("WIRE", revisions.get(1).get("rail").asText());
        }
    }

    // (10) possible duplicates are Approver-only (Requirements 2.2, 2.10)
    @Test
    void possibleDuplicatesAreApproverOnlyAndPendingOnly() throws Exception {
        String s = newSession();
        String other = newSession();
        long first = payment(s, "PENDING_APPROVAL", "Pacific Equipment", "DUP-1", "10.00", "ACH", TODAY);
        long second = payment(s, "PENDING_APPROVAL", "Pacific Equipment", "  dup-1 ", "10.00", "ACH", TODAY);
        long done = payment(s, "COMPLETED", "Pacific Equipment", "DUP-1", "10.00", "ACH", TODAY.minusDays(9));
        long differentVendor = payment(s, "PENDING_APPROVAL", "Coastal Logistics", "DUP-1", "10.00", "ACH", TODAY);
        long unique = payment(s, "PENDING_APPROVAL", "Pacific Equipment", "DUP-2", "10.00", "ACH", TODAY);
        payment(other, "PENDING_APPROVAL", "Pacific Equipment", "DUP-1", "10.00", "ACH", TODAY);
        JsonNode approver = workspace(s, "APPROVER", "");
        JsonNode firstDup = byId(approver, first).get("possibleDuplicates");
        assertEquals(Set.of(second, done), refIds(firstDup));
        assertEquals("RLY-" + second, firstDup.get(0).get("reference").asText());
        assertTrue(firstDup.get(0).has("status"));
        assertEquals(Set.of(first, done), refIds(byId(approver, second).get("possibleDuplicates")));
        assertEquals(0, byId(approver, differentVendor).get("possibleDuplicates").size());
        assertEquals(0, byId(approver, unique).get("possibleDuplicates").size());
        assertFalse(byId(approver, done).has("possibleDuplicates"), "only Pending Approval payments carry matches");
        assertFalse(rawWorkspace(s, "PREPARER", "").contains("possibleDuplicates"));
    }

    // (11) list controls
    @Test
    void railFilterSortOrdersAndReferenceSearch() throws Exception {
        String s = newSession();
        long a = payment(s, "PENDING_APPROVAL", "Pacific Equipment", "L-1", "300.00", "WIRE", TODAY.plusDays(9));
        long b = payment(s, "PENDING_APPROVAL", "Coastal Logistics", "L-2", "100.00", "ACH", TODAY.plusDays(2));
        long c = payment(s, "PENDING_APPROVAL", "Pacific Rim", "L-3", "200.00", "ACH", TODAY.plusDays(5));
        long d = payment(s, "COMPLETED", "Pacific Rim", "L-4", "50.00", "WIRE", TODAY.minusDays(5));
        for (String role : List.of("PREPARER", "APPROVER")) {
            assertEquals(Set.of(a, d), ids(workspace(s, role, "?rail=WIRE")));
            assertEquals(Set.of(b, c), ids(workspace(s, role, "?rail=ach")));
            assertEquals(Set.of(b), ids(workspace(s, role, "?rail=ACH&q=coastal")));
            assertEquals("WIRE", workspace(s, role, "?rail=wire").get("filters").get("rail").asText());
            assertEquals("PRIORITY", workspace(s, role, "").get("filters").get("sort").asText());
            assertEquals(List.of(d, b, c, a), order(workspace(s, role, "?sort=DUE_FIRST"), d, b, c, a));
            assertEquals(List.of(a, c, b, d), order(workspace(s, role, "?sort=AMOUNT_DESC"), a, c, b, d));
            assertEquals(List.of(d, b, c, a), order(workspace(s, role, "?sort=AMOUNT_ASC"), d, b, c, a));
            // Reference search: exact reference, case-insensitively, and by number fragment.
            assertEquals(Set.of(b), ids(workspace(s, role, "?q=rly-" + b)));
            assertEquals(Set.of(b), ids(workspace(s, role, "?q=RLY-" + b)));
        }
        assertEquals(400, status(s, "PREPARER", "?rail=SWIFT"));
        assertEquals(400, status(s, "PREPARER", "?sort=RANDOM"));
        // Newest first follows the latest history event; touch payment b last.
        history(s, c, "CHANGES_REQUESTED", "APPROVER", "later", null);
        history(s, b, "CHANGES_REQUESTED", "APPROVER", "latest", null);
        assertEquals(List.of(b, c), order(workspace(s, "APPROVER", "?sort=NEWEST"), b, c).subList(0, 2));
        // Priority (default) for the Approver lists Pending Approval first, then due date.
        assertEquals(b, workspace(s, "APPROVER", "").get("payments").get(0).get("paymentId").asLong());
    }

    @Test
    void preparerPriorityPutsChangesRequestedFirstThenOutstandingByDueThenRecentActivity() throws Exception {
        String s = newSession();
        // Created in scrambled order; history timestamps ascend with creation order.
        long doneOld = payment(s, "COMPLETED", "A", "PP-1", "10.00", "ACH", TODAY.minusDays(40));
        long soon = payment(s, "PENDING_APPROVAL", "A", "PP-2", "10.00", "ACH", TODAY.plusDays(3));
        long overdueLate = payment(s, "PENDING_APPROVAL", "A", "PP-3", "10.00", "ACH", TODAY.minusDays(2));
        long changes = payment(s, "CHANGES_REQUESTED", "A", "PP-4", "10.00", "ACH", TODAY.plusDays(30));
        long later = payment(s, "PENDING_APPROVAL", "A", "PP-5", "10.00", "ACH", TODAY.plusDays(20));
        long overdueEarly = payment(s, "PENDING_APPROVAL", "A", "PP-6", "10.00", "ACH", TODAY.minusDays(9));
        long withdrawnNew = payment(s, "WITHDRAWN", "A", "PP-7", "10.00", "ACH", TODAY.minusDays(60));
        long rejected = payment(s, "REJECTED", "A", "PP-8", "10.00", "ACH", TODAY.plusDays(1));
        List<Long> expected = List.of(changes, overdueEarly, overdueLate, soon, later, rejected, withdrawnNew, doneOld);
        JsonNode defaultSort = workspace(s, "PREPARER", "");
        assertEquals(expected, order(defaultSort, doneOld, soon, overdueLate, changes, later, overdueEarly,
                withdrawnNew, rejected));
        assertEquals(expected, order(workspace(s, "PREPARER", "?sort=PRIORITY"), doneOld, soon, overdueLate,
                changes, later, overdueEarly, withdrawnNew, rejected));
        // The attention groups are unchanged: overdue outstanding payments still need attention.
        Set<Long> needs = new HashSet<>();
        defaultSort.get("attentionGroups").get("needsAttention").forEach(n -> needs.add(n.asLong()));
        assertEquals(Set.of(changes, overdueEarly, overdueLate), needs);
        // Other sorts are unaffected (Due first is ascending by due date).
        assertEquals(List.of(withdrawnNew, doneOld, overdueEarly, overdueLate, rejected, soon, later, changes),
                order(workspace(s, "PREPARER", "?sort=DUE_FIRST"), doneOld, soon, overdueLate, changes, later,
                        overdueEarly, withdrawnNew, rejected));
        // The Approver keeps Pending Approval first, then due date.
        assertEquals(List.of(overdueEarly, overdueLate, soon, later, withdrawnNew, doneOld, rejected, changes),
                order(workspace(s, "APPROVER", ""), doneOld, soon, overdueLate, changes, later, overdueEarly,
                        withdrawnNew, rejected));
        // Approver Priority puts Confirmation pending (UNCERTAIN) before everything, whatever its due date;
        // the Preparer order is unchanged by it.
        long uncertain = payment(s, "UNCERTAIN", "A", "PP-9", "10.00", "ACH", TODAY.plusDays(90));
        assertEquals(uncertain, workspace(s, "APPROVER", "").get("payments").get(0).get("paymentId").asLong());
        assertEquals(overdueEarly, workspace(s, "APPROVER", "").get("payments").get(1).get("paymentId").asLong());
        assertEquals(changes, workspace(s, "PREPARER", "").get("payments").get(0).get("paymentId").asLong());
    }

    // (12) Preparer history allow-list (Requirement 4.9, Property 21)
    @Test
    void preparerHistoryAllowListCoversLifecycleKindsWithoutDetailAndHidesFinancialKinds() throws Exception {
        String s = newSession();
        long id = payment(s, "COMPLETED", "A", "AL-1", "10.00", "ACH", TODAY.minusDays(2));
        String historical = "{\"historical\": true}";
        history(s, id, "APPROVED", "APPROVER", null, historical);
        history(s, id, "RESERVED", "APPROVER", null, "{\"amount\":\"10.50\"}");
        history(s, id, "SETTLED", "SYSTEM", null, "{\"amount\":\"10.50\"}");
        history(s, id, "RELEASED", "SYSTEM", null, null);
        history(s, id, "OUTCOME_UNKNOWN", "SYSTEM", null, null);
        history(s, id, "RESOLVED", "APPROVER", null, null);
        history(s, id, "COMPLETED", "SYSTEM", null, historical);
        history(s, id, "FAILED", "SYSTEM", null, historical);
        history(s, id, "REVISED", "PREPARER", null, "{\"revisionNumber\":2}");
        JsonNode prep = byId(workspace(s, "PREPARER", ""), id).get("history");
        List<String> kinds = new ArrayList<>();
        prep.forEach(n -> {
            kinds.add(n.get("kind").asText());
            assertFalse(n.has("detail"), "Preparer entries never carry a detail payload");
        });
        assertEquals(List.of("SUBMITTED", "APPROVED", "COMPLETED", "FAILED", "REVISED"), kinds);
        JsonNode appr = byId(workspace(s, "APPROVER", ""), id).get("history");
        assertEquals(10, appr.size());
        assertTrue(appr.get(1).get("detail").get("historical").asBoolean());
        String raw = rawWorkspace(s, "PREPARER", "").toLowerCase();
        for (String token : List.of("reserved", "settled", "released", "outcome_unknown", "resolved", "historical")) {
            assertFalse(raw.contains(token), token);
        }
    }

    // (12b) Property 21 over the real seeded scenario and an in-session scenario matrix
    private static final Set<String> PREPARER_KINDS = Set.of("SUBMITTED", "REVISED", "WITHDRAWN",
            "CHANGES_REQUESTED", "REJECTED", "APPROVED", "COMPLETED", "FAILED");

    @Test
    void seededSessionPreparerHistoryUsesOnlyTheAllowListWithoutDetailWhileTheApproverKeepsEverything() throws Exception {
        String s = demoSessions.createSession().sessionId().toString();
        JsonNode prep = workspace(s, "PREPARER", "");
        JsonNode appr = workspace(s, "APPROVER", "");
        assertEquals(27, prep.get("payments").size());
        Set<String> seenKinds = new HashSet<>();
        int events = 0;
        for (JsonNode payment : prep.get("payments")) {
            for (JsonNode event : payment.get("history")) {
                String kind = event.get("kind").asText();
                seenKinds.add(kind);
                assertTrue(PREPARER_KINDS.contains(kind), "kind outside the allow-list: " + kind);
                assertFalse(event.has("detail"), "no detail payload for the Preparer: " + event);
                events++;
            }
        }
        assertTrue(seenKinds.containsAll(Set.of("SUBMITTED", "WITHDRAWN", "CHANGES_REQUESTED", "REJECTED", "APPROVED",
                "COMPLETED", "FAILED")), seenKinds.toString());
        assertEquals(27 + 17 + 17 + 2 + 5, events);
        assertFalse(rawWorkspace(s, "PREPARER", "").toLowerCase().contains("historical"));
        // The Approver keeps the detail payload of historical events.
        int withDetail = 0;
        for (JsonNode payment : appr.get("payments")) {
            for (JsonNode event : payment.get("history")) {
                if (event.has("detail") && event.get("detail").path("historical").asBoolean()) {
                    withDetail++;
                }
            }
        }
        assertEquals(17 + 17, withDetail);
    }

    static java.util.stream.Stream<Arguments> historyScenarios() {
        return java.util.stream.Stream.of(
                Arguments.of("in-session approval and completion",
                        List.of("APPROVED", "RESERVED", "SETTLED", "COMPLETED"), "COMPLETED"),
                Arguments.of("in-session approval and confirmed failure",
                        List.of("APPROVED", "RESERVED", "RELEASED", "FAILED"), "FAILED"),
                Arguments.of("declined approval then rejection",
                        List.of("APPROVAL_DECLINED_FUNDS", "REJECTED"), "REJECTED"),
                Arguments.of("uncertain outcome verified",
                        List.of("APPROVED", "RESERVED", "OUTCOME_UNKNOWN", "RESOLVED", "SETTLED", "COMPLETED"), "COMPLETED"),
                Arguments.of("correction loop",
                        List.of("CHANGES_REQUESTED", "REVISED", "WITHDRAWN"), "WITHDRAWN"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("historyScenarios")
    void preparerHistoryIsExactlyTheAllowListedSubsequenceWithNoDetail(String name, List<String> kinds, String status)
            throws Exception {
        String s = newSession();
        long id = payment(s, status, "A", "P21-" + Math.abs(name.hashCode()), "10.00", "ACH", TODAY.minusDays(1));
        for (String kind : kinds) {
            String role = Set.of("SETTLED", "RELEASED", "COMPLETED", "FAILED", "OUTCOME_UNKNOWN").contains(kind)
                    ? "SYSTEM" : (Set.of("REVISED", "WITHDRAWN").contains(kind) ? "PREPARER" : "APPROVER");
            history(s, id, kind, role, kind.equals("REJECTED") || kind.equals("CHANGES_REQUESTED") ? "Reason text." : null,
                    "{\"amount\":\"77.77\",\"historical\":false}");
        }
        List<String> expectedPreparer = new ArrayList<>(List.of("SUBMITTED"));
        kinds.stream().filter(PREPARER_KINDS::contains).forEach(expectedPreparer::add);

        List<String> actual = new ArrayList<>();
        byId(workspace(s, "PREPARER", ""), id).get("history").forEach(e -> {
            actual.add(e.get("kind").asText());
            assertFalse(e.has("detail"), name + ": " + e);
        });
        assertEquals(expectedPreparer, actual);

        List<String> approverKinds = new ArrayList<>();
        byId(workspace(s, "APPROVER", ""), id).get("history").forEach(e -> approverKinds.add(e.get("kind").asText()));
        List<String> expectedApprover = new ArrayList<>(List.of("SUBMITTED"));
        expectedApprover.addAll(kinds);
        assertEquals(expectedApprover, approverKinds, "the Approver's history retains every kind");

        String raw = rawWorkspace(s, "PREPARER", "").toLowerCase();
        for (String hidden : List.of("reserved", "settled", "released", "outcome_unknown", "resolved", "declined", "77.77")) {
            assertFalse(raw.contains(hidden), name + ": " + hidden);
        }
    }

    // (13) vendors
    @Test
    void vendorsEndpointListsTheTwelvePreapprovedVendorsForBothPerspectives() throws Exception {
        for (String role : List.of("PREPARER", "APPROVER")) {
            MvcResult r = mvc.perform(get("/api/vendors").header("X-Relay-Perspective", role)).andReturn();
            assertEquals(200, r.getResponse().getStatus());
            JsonNode list = JSON.readTree(r.getResponse().getContentAsString());
            assertEquals(12, list.size());
            assertEquals("PACIFIC_EQUIPMENT", list.get(0).get("vendorCode").asText());
            assertEquals("Pacific Equipment", list.get(0).get("vendorName").asText());
            assertEquals("WEST_COAST_MATERIALS", list.get(1).get("vendorCode").asText());
            assertEquals("COASTAL_LOGISTICS", list.get(2).get("vendorCode").asText());
            Set<String> names = new HashSet<>();
            list.forEach(v -> names.add(v.get("vendorName").asText()));
            assertEquals(Set.of("Pacific Equipment", "West Coast Materials", "Coastal Logistics", "Summit Electrical",
                    "Harbor Concrete", "Vista Plumbing", "Canyon Steel", "Mesa Surveying", "Union Supply",
                    "Atlas Crane", "Mission Glass", "Northstar Electric"), names);
            assertEquals(12, list.findValuesAsText("vendorCode").stream().distinct().count());
        }
        assertEquals(403, mvc.perform(get("/api/vendors")).andReturn().getResponse().getStatus());
    }

    // ------------------------------------------------------------------ helpers
    private static Set<Long> refIds(JsonNode matches) {
        Set<Long> out = new HashSet<>();
        matches.forEach(m -> out.add(m.get("paymentId").asLong()));
        return out;
    }

    /** Ids of the listed payments in the order the workspace returned them. */
    private static List<Long> order(JsonNode body, long... interesting) {
        Set<Long> wanted = new HashSet<>();
        for (long id : interesting) {
            wanted.add(id);
        }
        List<Long> out = new ArrayList<>();
        body.get("payments").forEach(p -> {
            if (wanted.contains(p.get("paymentId").asLong())) {
                out.add(p.get("paymentId").asLong());
            }
        });
        return out;
    }

    private String newSession() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO demo_session (id, generation, last_activity_at) VALUES (?, 1, ?)", id,
                java.sql.Timestamp.from(clock.instant()));
        return id.toString();
    }

    private long payment(String session, String status, String vendorName, String invoice, String amount,
                         String rail, LocalDate due) {
        UUID sid = UUID.fromString(session);
        Long pid = jdbc.queryForObject(
                "INSERT INTO payment_request (session_id, status) VALUES (?, ?) RETURNING id", Long.class, sid, status);
        Long rid = jdbc.queryForObject("""
                INSERT INTO payment_revision (payment_id, session_id, revision_number, vendor_code, vendor_name,
                    amount, rail, invoice_number, due_date) VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, pid, sid, vendorName.toUpperCase().replace(' ', '_'), vendorName,
                new BigDecimal(amount), rail, invoice, due);
        jdbc.update("UPDATE payment_request SET current_revision_id = ? WHERE id = ?", rid, pid);
        history(session, pid, "SUBMITTED", "PREPARER", null, null);
        return pid;
    }

    private void history(String session, long paymentId, String kind, String role, String reason, String detail) {
        jdbc.update("INSERT INTO history_event (payment_id, session_id, actor_role, kind, reason, detail_json, created_at) "
                        + "VALUES (?, ?::uuid, ?, ?, ?, ?::jsonb, ?)", paymentId, session, role, kind, reason, detail,
                java.sql.Timestamp.from(Instant.now().plusMillis(historySeq++)));
    }

    private long historySeq = 0;

    private MvcResult call(String session, String perspective, String query) throws Exception {
        MockHttpServletRequestBuilder b = get("/api/workspace" + query);
        if (session != null) {
            b.cookie(new Cookie("relay_session", session));
        }
        if (perspective != null) {
            b.header("X-Relay-Perspective", perspective);
        }
        return mvc.perform(b).andReturn();
    }

    private int status(String session, String perspective, String query) throws Exception {
        return call(session, perspective, query).getResponse().getStatus();
    }

    private String rawWorkspace(String session, String perspective, String query) throws Exception {
        MvcResult r = call(session, perspective, query);
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return r.getResponse().getContentAsString();
    }

    private JsonNode workspace(String session, String perspective, String query) throws Exception {
        return JSON.readTree(rawWorkspace(session, perspective, query));
    }

    private static JsonNode byId(JsonNode body, long id) {
        for (JsonNode p : body.get("payments")) {
            if (p.get("paymentId").asLong() == id) {
                return p;
            }
        }
        throw new AssertionError("payment " + id + " not in payload");
    }

    private static Set<Long> ids(JsonNode body) {
        Set<Long> out = new HashSet<>();
        body.get("payments").forEach(p -> out.add(p.get("paymentId").asLong()));
        return out;
    }
}
