package com.relay.payment;

import com.relay.GenerationSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Task 1.7 integration tests (Requirements 3.1-3.10 plus 3.11 and 3.15, 1.4; Properties 5-7):
 * request changes, reject, resubmit, and withdraw against PostgreSQL 16 with Flyway V1-V3. Every
 * test builds its own session through JDBC and creates payments through the real submit endpoint.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ReviewRevisionWithdrawIT {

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
    private static final String APPROVER = "APPROVER";
    private static final String PREPARER = "PREPARER";

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;

    // ------------------------------------------------------------------ reasons (3.2, 3.4, 3.11)

    @Test
    void requestChangesAndRejectRequireATrimmedNonBlankReasonOfAtMost500Characters() throws Exception {
        String s = newSession();
        Payment p = submit(s, "SUMMIT_ELECTRICAL", "R-1");
        Snapshot before = snapshot(p.id);
        for (String action : List.of("REQUEST_CHANGES", "REJECT")) {
            for (String reason : new String[] {null, "", "   ", "\n\t "}) {
                assertDecline(review(s, APPROVER, key(), p.id, action, reason, p.revisionId), 400,
                        "VALIDATION_ERROR", "reason");
            }
            assertDecline(review(s, APPROVER, key(), p.id, action, "x".repeat(501), p.revisionId), 400,
                    "VALIDATION_ERROR", "reason");
            // The limit applies to the trimmed text: 501 characters inside whitespace still fail.
            assertDecline(review(s, APPROVER, key(), p.id, action, "  " + "x".repeat(501) + "  ", p.revisionId), 400,
                    "VALIDATION_ERROR", "reason");
        }
        assertEquals(before, snapshot(p.id), "validation declines create no mutation");
    }

    @Test
    void requestChangesMovesToChangesRequestedWithMultilineReasonInHistory() throws Exception {
        String s = newSession();
        Payment p = submit(s, "SUMMIT_ELECTRICAL", "R-2");
        String reason = "x".repeat(480) + "\nSecond line.";
        MvcResult r = review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "  " + reason + "  ", p.revisionId);
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        JsonNode body = json(r);
        assertEquals("CHANGES_REQUESTED", body.get("status").asText());
        assertEquals("CHANGES_REQUESTED", body.get("outcomeCode").asText());
        assertEquals(p.id, body.get("paymentId").asLong());
        assertEquals("RLY-" + p.id, body.get("reference").asText());
        assertEquals(p.revisionId, body.get("currentRevisionId").asLong());
        assertEquals(reason, body.get("latestReviewReason").asText());
        assertEquals("CHANGES_REQUESTED", statusOf(p.id));
        Map<String, Object> event = jdbc.queryForMap("SELECT actor_role, reason, session_id::text AS sid "
                + "FROM history_event WHERE payment_id = ? AND kind = 'CHANGES_REQUESTED'", p.id);
        assertEquals("APPROVER", event.get("actor_role"));
        assertEquals(reason, event.get("reason"));
        assertEquals(s, event.get("sid"));
        assertEquals(0, ledgerRows(s));
    }

    @Test
    void rejectIsTerminalAndFurtherActionsAreInvalidTransitions() throws Exception {
        String s = newSession();
        Payment p = submit(s, "HARBOR_CONCRETE", "R-3");
        MvcResult r = review(s, APPROVER, key(), p.id, "REJECT", "The vendor cancelled this invoice.", p.revisionId);
        assertEquals(200, r.getResponse().getStatus());
        assertEquals("REJECTED", json(r).get("status").asText());
        assertEquals("REJECTED", statusOf(p.id));
        Snapshot rejected = snapshot(p.id);
        for (String action : List.of("REJECT", "REQUEST_CHANGES")) {
            MvcResult again = review(s, APPROVER, key(), p.id, action, "Again", p.revisionId);
            assertInvalidTransition(again, "REJECTED");
        }
        assertInvalidTransition(withdraw(s, PREPARER, key(), p.id, p.revisionId), "REJECTED");
        assertInvalidTransition(revise(s, PREPARER, key(), p.id, draft("HARBOR_CONCRETE", "R-3", p.revisionId)), "REJECTED");
        assertEquals(rejected, snapshot(p.id));
    }

    @Test
    void unknownActionAndMissingRevisionTokenAreValidationDeclines() throws Exception {
        String s = newSession();
        Payment p = submit(s, "HARBOR_CONCRETE", "R-4");
        Snapshot before = snapshot(p.id);
        assertDecline(review(s, APPROVER, key(), p.id, "APPROVE", null, null), 400, "VALIDATION_ERROR", "revisionId");
        assertDecline(review(s, APPROVER, key(), p.id, "FLY", "r", p.revisionId), 400, "VALIDATION_ERROR", "action");
        assertDecline(review(s, APPROVER, key(), p.id, "REJECT", "r", null), 400, "VALIDATION_ERROR", "revisionId");
        assertEquals(before, snapshot(p.id));
        assertEquals("PENDING_APPROVAL", statusOf(p.id));
        assertEquals(0, ledgerRows(s));
    }

    // ------------------------------------------------------------------ stale revision (3.9, 3.10; Property 7)

    @Test
    void staleReviewAfterResubmissionIsRejectedWithNoMutation() throws Exception {
        String s = newSession();
        Payment p = submit(s, "VISTA_PLUMBING", "S-1");
        assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Fix the amount.", p.revisionId)
                .getResponse().getStatus());
        MvcResult revised = revise(s, PREPARER, key(), p.id, draft("VISTA_PLUMBING", "S-1", p.revisionId));
        assertEquals(200, revised.getResponse().getStatus(), revised.getResponse().getContentAsString());
        long revision2 = json(revised).get("currentRevisionId").asLong();
        assertNotEquals(p.revisionId, revision2);
        Snapshot before = snapshot(p.id);
        long ledgerBefore = ledgerRows(s);

        for (String action : List.of("REJECT", "REQUEST_CHANGES")) {
            String key = key();
            MvcResult stale = review(s, APPROVER, key, p.id, action, "Reviewing the old version.", p.revisionId);
            assertEquals(409, stale.getResponse().getStatus());
            JsonNode body = json(stale);
            assertEquals("STALE_REVISION", body.get("code").asText());
            assertEquals(revision2, body.get("details").get("currentRevisionId").asLong());
            assertEquals(2, body.get("details").get("currentRevisionNumber").asInt());
            assertEquals("STALE_REVISION", outcomeCode(s, key), "the stale decline is a stored outcome");
        }
        assertEquals(before, snapshot(p.id), "row, revision pointer, history and revisions are untouched");
        assertEquals(ledgerBefore, ledgerRows(s));
        assertEquals("PENDING_APPROVAL", statusOf(p.id));

        // The decision bound to the current revision succeeds.
        assertEquals(200, review(s, APPROVER, key(), p.id, "REJECT", "Still wrong.", revision2)
                .getResponse().getStatus());
        // Withdraw and resubmit are revision-bound too.
        Payment q = submit(s, "VISTA_PLUMBING", "S-2");
        assertEquals(200, review(s, APPROVER, key(), q.id, "REQUEST_CHANGES", "Fix.", q.revisionId).getResponse().getStatus());
        assertEquals(200, revise(s, PREPARER, key(), q.id, draft("VISTA_PLUMBING", "S-2", q.revisionId)).getResponse().getStatus());
        Snapshot qBefore = snapshot(q.id);
        MvcResult staleWithdraw = withdraw(s, PREPARER, key(), q.id, q.revisionId);
        assertEquals(409, staleWithdraw.getResponse().getStatus());
        assertEquals("STALE_REVISION", json(staleWithdraw).get("code").asText());
        assertEquals(qBefore, snapshot(q.id));
    }

    // ------------------------------------------------------------------ resubmission (3.3)

    @Test
    void resubmissionAppendsRevisionOnTheSamePaymentAndPreservesPriorRevisions() throws Exception {
        String s = newSession();
        Payment p = submit(s, "CANYON_STEEL", "V-1");
        assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Wrong amount.", p.revisionId)
                .getResponse().getStatus());
        String corrected = draft("CANYON_STEEL", "V-1", p.revisionId).replace("\"100.00\"", "\"250.75\"")
                .replace("\"ACH\"", "\"WIRE\"");
        MvcResult r = revise(s, PREPARER, key(), p.id, corrected);
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        JsonNode body = json(r);
        assertEquals(p.id, body.get("paymentId").asLong(), "payment identity is preserved");
        assertEquals("PENDING_APPROVAL", body.get("status").asText());
        assertEquals(2, body.get("revisionNumber").asInt());
        assertEquals("REVISED", body.get("outcomeCode").asText());
        assertEquals(2, body.get("revisions").size());
        assertEquals(1, body.get("revisions").get(0).get("revisionNumber").asInt());
        assertEquals(p.revisionId, body.get("revisions").get(0).get("revisionId").asLong());
        assertEquals(0, new java.math.BigDecimal("100.00").compareTo(body.get("revisions").get(0).get("amount").decimalValue()));
        assertEquals(0, new java.math.BigDecimal("250.75").compareTo(body.get("amount").decimalValue()));
        assertEquals("WIRE", body.get("rail").asText());
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", s));
        assertEquals(2, count("SELECT count(*) FROM payment_revision WHERE payment_id = ?", p.id));
        assertEquals(2, count("SELECT count(*) FROM payment_revision WHERE payment_id = ? AND session_id = ?::uuid", p.id, s));
        assertEquals(body.get("currentRevisionId").asLong(), jdbc.queryForObject(
                "SELECT current_revision_id FROM payment_request WHERE id = ?", Long.class, p.id));
        Map<String, Object> event = jdbc.queryForMap("SELECT actor_role, detail_json->>'revisionNumber' AS n "
                + "FROM history_event WHERE payment_id = ? AND kind = 'REVISED'", p.id);
        assertEquals("PREPARER", event.get("actor_role"));
        assertEquals("2", event.get("n"));
        // Prior revision content is immutable.
        assertEquals(0, new java.math.BigDecimal("100.00").compareTo(jdbc.queryForObject(
                "SELECT amount FROM payment_revision WHERE id = ?", java.math.BigDecimal.class, p.revisionId)));
        // A second correction is Version 3.
        long rev2 = body.get("currentRevisionId").asLong();
        assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Once more.", rev2).getResponse().getStatus());
        MvcResult third = revise(s, PREPARER, key(), p.id, draft("CANYON_STEEL", "V-1", rev2));
        assertEquals(3, json(third).get("revisionNumber").asInt());
    }

    @Test
    void resubmissionRejectsStaleBaseInvalidStateAndInvalidDraftsWithoutMutation() throws Exception {
        String s = newSession();
        Payment p = submit(s, "CANYON_STEEL", "V-2");
        // Not in CHANGES_REQUESTED: invalid transition.
        Snapshot pending = snapshot(p.id);
        assertInvalidTransition(revise(s, PREPARER, key(), p.id, draft("CANYON_STEEL", "V-2", p.revisionId)), "PENDING_APPROVAL");
        assertEquals(pending, snapshot(p.id));

        assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Fix.", p.revisionId).getResponse().getStatus());
        Snapshot changes = snapshot(p.id);
        // Invalid draft: field errors, nothing changes.
        String invalid = draft("CANYON_STEEL", "V-2", p.revisionId).replace("\"100.00\"", "\"0\"");
        assertDecline(revise(s, PREPARER, key(), p.id, invalid), 400, "VALIDATION_ERROR", "amount");
        assertDecline(revise(s, PREPARER, key(), p.id, draft("NOT_A_VENDOR", "V-2", p.revisionId)), 400,
                "VALIDATION_ERROR", "vendorCode");
        String noBase = draft("CANYON_STEEL", "V-2", p.revisionId).replace("\"baseRevisionId\":" + p.revisionId, "\"x\":1");
        assertDecline(revise(s, PREPARER, key(), p.id, noBase), 400, "VALIDATION_ERROR", "baseRevisionId");
        // Stale base revision.
        MvcResult stale = revise(s, PREPARER, key(), p.id, draft("CANYON_STEEL", "V-2", p.revisionId + 999));
        assertEquals(409, stale.getResponse().getStatus());
        assertEquals("STALE_REVISION", json(stale).get("code").asText());
        assertEquals(p.revisionId, json(stale).get("details").get("currentRevisionId").asLong());
        assertEquals(changes, snapshot(p.id));
        assertEquals(1, count("SELECT count(*) FROM payment_revision WHERE payment_id = ?", p.id));
    }

    // ------------------------------------------------------------------ withdrawal (3.5, 3.6; Property 6)

    @Test
    void withdrawFromPendingApprovalIsTerminalAndCreatesNoLedgerEntry() throws Exception {
        String s = newSession();
        Payment p = submit(s, "MESA_SURVEYING", "W-1");
        long ledgerBefore = ledgerRows(s);
        MvcResult r = withdraw(s, PREPARER, key(), p.id, p.revisionId);
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        JsonNode body = json(r);
        assertEquals("WITHDRAWN", body.get("status").asText());
        assertEquals("WITHDRAWN", body.get("outcomeCode").asText());
        assertEquals("WITHDRAWN", statusOf(p.id));
        assertEquals(1, count("SELECT count(*) FROM history_event WHERE payment_id = ? AND kind = 'WITHDRAWN' "
                + "AND actor_role = 'PREPARER'", p.id));
        assertEquals(ledgerBefore, ledgerRows(s));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ?", p.id));
        assertEquals(0, count("SELECT count(*) FROM processing_job WHERE payment_id = ?", p.id));
        // Terminal: nothing further, from either role.
        Snapshot done = snapshot(p.id);
        assertInvalidTransition(withdraw(s, PREPARER, key(), p.id, p.revisionId), "WITHDRAWN");
        assertInvalidTransition(review(s, APPROVER, key(), p.id, "REJECT", "late", p.revisionId), "WITHDRAWN");
        assertInvalidTransition(revise(s, PREPARER, key(), p.id, draft("MESA_SURVEYING", "W-1", p.revisionId)), "WITHDRAWN");
        assertEquals(done, snapshot(p.id));
    }

    @Test
    void withdrawFromChangesRequestedIsAnInvalidTransition() throws Exception {
        String s = newSession();
        Payment p = submit(s, "MESA_SURVEYING", "W-2");
        assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Fix.", p.revisionId).getResponse().getStatus());
        Snapshot before = snapshot(p.id);
        assertInvalidTransition(withdraw(s, PREPARER, key(), p.id, p.revisionId), "CHANGES_REQUESTED");
        assertEquals(before, snapshot(p.id));
        MvcResult missing = withdraw(s, PREPARER, key(), p.id, null);
        assertDecline(missing, 400, "VALIDATION_ERROR", "revisionId");
    }

    // ------------------------------------------------------------------ authorization (3.8)

    @Test
    void wrongPerspectiveIsForbiddenForEveryCommandAndStoresNothing() throws Exception {
        String s = newSession();
        Payment p = submit(s, "UNION_SUPPLY", "A-1");
        Snapshot before = snapshot(p.id);
        long operations = count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", s);
        List<MvcResult> forbidden = new ArrayList<>();
        for (String role : new String[] {PREPARER, null, "", "ADMIN"}) {
            forbidden.add(review(s, role, key(), p.id, "REJECT", "nope", p.revisionId));
        }
        for (String role : new String[] {APPROVER, null, "", "ADMIN"}) {
            forbidden.add(withdraw(s, role, key(), p.id, p.revisionId));
            forbidden.add(revise(s, role, key(), p.id, draft("UNION_SUPPLY", "A-1", p.revisionId)));
        }
        for (MvcResult r : forbidden) {
            assertEquals(403, r.getResponse().getStatus());
            assertEquals("FORBIDDEN_ROLE", json(r).get("code").asText());
        }
        assertEquals(before, snapshot(p.id));
        assertEquals(operations, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", s));
    }

    @Test
    void perspectiveIsRecheckedOnReplayAndNothingIsStored() throws Exception {
        String s = newSession();
        Payment p = submit(s, "UNION_SUPPLY", "A-2");
        String reviewKey = key();
        assertEquals(200, review(s, APPROVER, reviewKey, p.id, "REQUEST_CHANGES", "Fix.", p.revisionId).getResponse().getStatus());
        MvcResult replayAsPreparer = review(s, PREPARER, reviewKey, p.id, "REQUEST_CHANGES", "Fix.", p.revisionId);
        assertEquals(403, replayAsPreparer.getResponse().getStatus());
        assertFalse(replayAsPreparer.getResponse().getContentAsString().contains("latestReviewReason"));
        String withdrawKey = key();
        Payment q = submit(s, "UNION_SUPPLY", "A-3");
        assertEquals(200, withdraw(s, PREPARER, withdrawKey, q.id, q.revisionId).getResponse().getStatus());
        assertEquals(403, withdraw(s, APPROVER, withdrawKey, q.id, q.revisionId).getResponse().getStatus());
    }

    @Test
    void unauthorizedReviewNeverConsumesTheKeyAndNeverRevealsAStoredReplay() throws Exception {
        String s = newSession();
        Payment p = submit(s, "UNION_SUPPLY", "AZ-1");
        String k = key();
        assertEquals(403, review(s, PREPARER, k, p.id, "REQUEST_CHANGES", "Fix.", p.revisionId).getResponse().getStatus());
        assertEquals(0, keyRows(s, k));
        MvcResult first = review(s, APPROVER, k, p.id, "REQUEST_CHANGES", "Fix.", p.revisionId);
        assertEquals(200, first.getResponse().getStatus());
        assertNotReplay(first);
        assertEquals(1, keyRows(s, k));
        assertForbiddenWithoutStoredBody(review(s, PREPARER, k, p.id, "REQUEST_CHANGES", "Fix.", p.revisionId));
        assertTrue(json(review(s, APPROVER, k, p.id, "REQUEST_CHANGES", "Fix.", p.revisionId)).get("replayed").asBoolean());
    }

    @Test
    void unauthorizedRevisionNeverConsumesTheKeyAndNeverRevealsAStoredReplay() throws Exception {
        String s = newSession();
        Payment p = submit(s, "UNION_SUPPLY", "AZ-2");
        assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Fix.", p.revisionId).getResponse().getStatus());
        String k = key();
        String body = draft("UNION_SUPPLY", "AZ-2", p.revisionId);
        assertEquals(403, revise(s, APPROVER, k, p.id, body).getResponse().getStatus());
        assertEquals(0, keyRows(s, k));
        MvcResult first = revise(s, PREPARER, k, p.id, body);
        assertEquals(200, first.getResponse().getStatus());
        assertNotReplay(first);
        assertEquals(1, keyRows(s, k));
        assertForbiddenWithoutStoredBody(revise(s, APPROVER, k, p.id, body));
        assertTrue(json(revise(s, PREPARER, k, p.id, body)).get("replayed").asBoolean());
    }

    @Test
    void unauthorizedWithdrawNeverConsumesTheKeyAndNeverRevealsAStoredReplay() throws Exception {
        String s = newSession();
        Payment p = submit(s, "UNION_SUPPLY", "AZ-3");
        String k = key();
        assertEquals(403, withdraw(s, APPROVER, k, p.id, p.revisionId).getResponse().getStatus());
        assertEquals(0, keyRows(s, k));
        MvcResult first = withdraw(s, PREPARER, k, p.id, p.revisionId);
        assertEquals(200, first.getResponse().getStatus());
        assertNotReplay(first);
        assertEquals(1, keyRows(s, k));
        assertForbiddenWithoutStoredBody(withdraw(s, APPROVER, k, p.id, p.revisionId));
        assertTrue(json(withdraw(s, PREPARER, k, p.id, p.revisionId)).get("replayed").asBoolean());
    }

    // ------------------------------------------------------------------ idempotency (Property 12 semantics)

    @Test
    void identicalReplayReturnsTheStoredOutcomeWithCurrentForEveryCommand() throws Exception {
        String s = newSession();
        Payment p = submit(s, "ATLAS_CRANE", "I-1");

        // review
        String reviewKey = key();
        MvcResult first = review(s, APPROVER, reviewKey, p.id, "REQUEST_CHANGES", "Fix the PO.", p.revisionId);
        assertEquals(200, first.getResponse().getStatus());
        MvcResult replay = review(s, APPROVER, reviewKey, p.id, "REQUEST_CHANGES", "Fix the PO.", p.revisionId);
        assertEquals(200, replay.getResponse().getStatus());
        assertStoredOutcomeEquals(json(first), json(replay));
        assertEquals("CHANGES_REQUESTED", json(replay).get("status").asText());
        assertEquals(1, count("SELECT count(*) FROM history_event WHERE payment_id = ? AND kind = 'CHANGES_REQUESTED'", p.id));

        // revision: replay after the payment has progressed; stored outcome stays, current shows the progress
        String reviseKey = key();
        String draft = draft("ATLAS_CRANE", "I-1", p.revisionId);
        MvcResult revised = revise(s, PREPARER, reviseKey, p.id, draft);
        assertEquals(200, revised.getResponse().getStatus());
        long revision2 = json(revised).get("currentRevisionId").asLong();
        assertEquals(200, review(s, APPROVER, key(), p.id, "REJECT", "No longer needed.", revision2).getResponse().getStatus());
        MvcResult revisedReplay = revise(s, PREPARER, reviseKey, p.id, draft);
        assertEquals(200, revisedReplay.getResponse().getStatus());
        assertStoredOutcomeEquals(json(revised), json(revisedReplay));
        assertEquals("PENDING_APPROVAL", json(revisedReplay).get("status").asText());
        assertEquals("REJECTED", json(revisedReplay).get("current").get("status").asText());
        assertEquals(2, count("SELECT count(*) FROM payment_revision WHERE payment_id = ?", p.id));

        // withdraw
        Payment q = submit(s, "ATLAS_CRANE", "I-2");
        String withdrawKey = key();
        MvcResult withdrawn = withdraw(s, PREPARER, withdrawKey, q.id, q.revisionId);
        MvcResult withdrawnReplay = withdraw(s, PREPARER, withdrawKey, q.id, q.revisionId);
        assertEquals(200, withdrawnReplay.getResponse().getStatus());
        assertStoredOutcomeEquals(json(withdrawn), json(withdrawnReplay));
        assertEquals("WITHDRAWN", json(withdrawnReplay).get("current").get("status").asText());
        assertEquals(1, count("SELECT count(*) FROM history_event WHERE payment_id = ? AND kind = 'WITHDRAWN'", q.id));
    }

    @Test
    void storedDeclinesAreReplayedVerbatimWithCurrent() throws Exception {
        String s = newSession();
        Payment p = submit(s, "MISSION_GLASS", "D-1");
        assertEquals(200, review(s, APPROVER, key(), p.id, "REJECT", "Cancelled.", p.revisionId).getResponse().getStatus());
        for (int i = 0; i < 3; i++) {
            String key = key();
            MvcResult first = review(s, APPROVER, key, p.id, "REQUEST_CHANGES", "Too late.", p.revisionId);
            assertEquals(409, first.getResponse().getStatus());
            MvcResult again = review(s, APPROVER, key, p.id, "REQUEST_CHANGES", "Too late.", p.revisionId);
            assertEquals(409, again.getResponse().getStatus());
            assertStoredOutcomeEquals(json(first), json(again));
            assertEquals("INVALID_TRANSITION", json(again).get("code").asText());
            assertEquals("REJECTED", json(again).get("current").get("status").asText());
        }
        String key = key();
        MvcResult bad = review(s, APPROVER, key, p.id, "REJECT", " ", p.revisionId);
        MvcResult badAgain = review(s, APPROVER, key, p.id, "REJECT", " ", p.revisionId);
        assertEquals(400, badAgain.getResponse().getStatus());
        assertStoredOutcomeEquals(json(bad), json(badAgain));
    }

    @Test
    void reusingAKeyWithADifferentPayloadTargetOrKindIsAConflict() throws Exception {
        String s = newSession();
        Payment p = submit(s, "NORTHSTAR_ELECTRIC", "K-1");
        Payment other = submit(s, "NORTHSTAR_ELECTRIC", "K-2");
        String key = key();
        assertEquals(200, review(s, APPROVER, key, p.id, "REQUEST_CHANGES", "Fix A.", p.revisionId).getResponse().getStatus());
        Snapshot afterFirst = snapshot(p.id);
        Snapshot otherBefore = snapshot(other.id);
        // different reason, different action, different target, different kind
        for (MvcResult r : List.of(
                review(s, APPROVER, key, p.id, "REQUEST_CHANGES", "Fix B.", p.revisionId),
                review(s, APPROVER, key, p.id, "REJECT", "Fix A.", p.revisionId),
                review(s, APPROVER, key, other.id, "REQUEST_CHANGES", "Fix A.", other.revisionId),
                withdraw(s, PREPARER, key, other.id, other.revisionId))) {
            assertEquals(409, r.getResponse().getStatus());
            assertEquals("IDEMPOTENCY_CONFLICT", json(r).get("code").asText());
        }
        assertEquals(afterFirst, snapshot(p.id));
        assertEquals(otherBefore, snapshot(other.id));
        // revise/withdraw payload mismatch
        String wKey = key();
        assertEquals(200, withdraw(s, PREPARER, wKey, other.id, other.revisionId).getResponse().getStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", json(withdraw(s, PREPARER, wKey, other.id, other.revisionId + 1)).get("code").asText());
        String rKey = key();
        assertEquals(200, revise(s, PREPARER, rKey, p.id, draft("NORTHSTAR_ELECTRIC", "K-1", p.revisionId)).getResponse().getStatus());
        String changed = draft("NORTHSTAR_ELECTRIC", "K-1", p.revisionId).replace("\"100.00\"", "\"101.00\"");
        assertEquals("IDEMPOTENCY_CONFLICT", json(revise(s, PREPARER, rKey, p.id, changed)).get("code").asText());
    }

    @Test
    void idempotencyKeyIsRequired() throws Exception {
        String s = newSession();
        Payment p = submit(s, "NORTHSTAR_ELECTRIC", "K-3");
        MvcResult r = mvc.perform(post("/api/payments/" + p.id + "/withdraw").contentType(MediaType.APPLICATION_JSON)
                .cookie(new Cookie("relay_session", s)).header("X-Relay-Perspective", PREPARER)
                .content("{\"revisionId\":" + p.revisionId + "}")).andReturn();
        assertEquals(400, r.getResponse().getStatus());
        assertTrue(json(r).get("details").get("fieldErrors").has("idempotencyKey"));
        assertEquals("PENDING_APPROVAL", statusOf(p.id));
    }

    // ------------------------------------------------------------------ session scoping

    @Test
    void paymentsOutsideTheSessionAreNotFoundForEveryCommand() throws Exception {
        String a = newSession();
        String b = newSession();
        Payment inA = submit(a, "ATLAS_CRANE", "X-1");
        Snapshot before = snapshot(inA.id);
        assertEquals(404, review(b, APPROVER, key(), inA.id, "REJECT", "x", inA.revisionId).getResponse().getStatus());
        assertEquals(404, withdraw(b, PREPARER, key(), inA.id, inA.revisionId).getResponse().getStatus());
        assertEquals(404, revise(b, PREPARER, key(), inA.id, draft("ATLAS_CRANE", "X-1", inA.revisionId)).getResponse().getStatus());
        assertEquals(404, review(b, APPROVER, key(), inA.id + 100000, "REJECT", "x", 1L).getResponse().getStatus());
        assertEquals(401, review(UUID.randomUUID().toString(), APPROVER, key(), inA.id, "REJECT", "x", inA.revisionId)
                .getResponse().getStatus());
        MvcResult nonNumeric = mvc.perform(post("/api/payments/abc/withdraw").contentType(MediaType.APPLICATION_JSON)
                .cookie(new Cookie("relay_session", a)).header("X-Relay-Perspective", PREPARER)
                .header("Idempotency-Key", key()).content("{}")).andReturn();
        assertEquals(404, nonNumeric.getResponse().getStatus());
        assertEquals(before, snapshot(inA.id));
    }

    @Test
    void claimRecordsTheSessionsWorkspaceGeneration() throws Exception {
        String s = newSession();
        Payment p = submit(s, "ATLAS_CRANE", "G-1");
        jdbc.update("UPDATE demo_session SET generation = 5 WHERE id = ?::uuid", s);
        String key = key();
        assertEquals(200, review(s, APPROVER, key, p.id, "REJECT", "gen", p.revisionId).getResponse().getStatus());
        assertEquals(5, jdbc.queryForObject("SELECT generation FROM idempotent_operation "
                + "WHERE session_id = ?::uuid AND operation_key = ?", Integer.class, s, key));
    }

    // ------------------------------------------------------------------ role scoping of responses

    @Test
    void preparerCommandResponsesCarryNoApproverOnlyContent() throws Exception {
        String s = newSession();
        Payment p = submit(s, "ATLAS_CRANE", "P-1");
        Payment dup = submit(s, "ATLAS_CRANE", "P-1");
        assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Fix.", p.revisionId).getResponse().getStatus());
        String text = revise(s, PREPARER, key(), p.id, draft("ATLAS_CRANE", "P-1", p.revisionId))
                .getResponse().getContentAsString();
        assertFalse(text.contains("possibleDuplicates"));
        assertFalse(text.contains("\"detail\""));
        // The Approver's review response is the Approver representation (duplicates are Approver-only).
        MvcResult approver = review(s, APPROVER, key(), dup.id, "REQUEST_CHANGES", "Fix too.", dup.revisionId);
        assertEquals(200, approver.getResponse().getStatus());
        assertEquals("CHANGES_REQUESTED", json(approver).get("status").asText());
    }

    // ------------------------------------------------------------------ helpers

    private record Payment(long id, long revisionId) {
    }

    private record Snapshot(String status, long revisionId, int version, long revisions, long history) {
    }

    private Snapshot snapshot(long paymentId) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, current_revision_id, version FROM payment_request WHERE id = ?", paymentId);
        return new Snapshot((String) row.get("status"), ((Number) row.get("current_revision_id")).longValue(),
                ((Number) row.get("version")).intValue(),
                count("SELECT count(*) FROM payment_revision WHERE payment_id = ?", paymentId),
                count("SELECT count(*) FROM history_event WHERE payment_id = ?", paymentId));
    }

    private String statusOf(long paymentId) {
        return jdbc.queryForObject("SELECT status FROM payment_request WHERE id = ?", String.class, paymentId);
    }

    private long ledgerRows(String session) {
        return count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid", session);
    }

    private String outcomeCode(String session, String key) {
        return jdbc.queryForObject("SELECT outcome_code FROM idempotent_operation WHERE session_id = ?::uuid "
                + "AND operation_key = ?", String.class, session, key);
    }

    private long keyRows(String session, String key) {
        return count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?",
                session, key);
    }

    private static void assertNotReplay(MvcResult r) throws Exception {
        assertTrue(!json(r).has("replayed") || !json(r).get("replayed").asBoolean());
    }

    private static void assertForbiddenWithoutStoredBody(MvcResult r) throws Exception {
        assertEquals(403, r.getResponse().getStatus());
        assertEquals("FORBIDDEN_ROLE", json(r).get("code").asText());
        String text = r.getResponse().getContentAsString();
        assertFalse(text.contains("operationKey") || text.contains("outcomeCode") || text.contains("current"), text);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private String newSession() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO demo_session (id, last_activity_at) VALUES (?, now())", id);
        jdbc.update("INSERT INTO cash_position (session_id) VALUES (?)", id);
        return id.toString();
    }

    /** Draft body for submit or resubmission; {@code baseRevisionId} is ignored by submit. */
    private static String draft(String vendor, String invoice, Long baseRevisionId) {
        return "{\"vendorCode\":\"" + vendor + "\",\"invoiceNumber\":\"" + invoice + "\",\"amount\":\"100.00\","
                + "\"rail\":\"ACH\",\"dueDate\":\"2030-01-15\",\"note\":\"n\""
                + (baseRevisionId == null ? "" : ",\"baseRevisionId\":" + baseRevisionId) + "}";
    }

    private Payment submit(String session, String vendor, String invoice) throws Exception {
        MockHttpServletRequestBuilder b = post("/api/payments").contentType(MediaType.APPLICATION_JSON)
                .cookie(new Cookie("relay_session", session)).header("X-Relay-Perspective", PREPARER)
                .header("Idempotency-Key", key())
                .content(GenerationSupport.withGeneration(jdbc, session, draft(vendor, invoice, null)));
        MvcResult r = mvc.perform(b).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return new Payment(json(r).get("paymentId").asLong(), json(r).get("revisionId").asLong());
    }

    private MvcResult command(String session, String perspective, String key, String path, String body) throws Exception {
        MockHttpServletRequestBuilder b = post(path).contentType(MediaType.APPLICATION_JSON)
                .content(GenerationSupport.withGeneration(jdbc, session, body));
        b.cookie(new Cookie("relay_session", session));
        if (perspective != null) {
            b.header("X-Relay-Perspective", perspective);
        }
        b.header("Idempotency-Key", key);
        return mvc.perform(b).andReturn();
    }

    private MvcResult review(String session, String perspective, String key, long id, String action, String reason,
                             Long revisionId) throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("action", action);
        if (reason != null) {
            body.put("reason", reason);
        }
        if (revisionId != null) {
            body.put("revisionId", revisionId);
        }
        return command(session, perspective, key, "/api/payments/" + id + "/review", body.toString());
    }

    private MvcResult revise(String session, String perspective, String key, long id, String body) throws Exception {
        return command(session, perspective, key, "/api/payments/" + id + "/revisions", body);
    }

    private MvcResult withdraw(String session, String perspective, String key, long id, Long revisionId) throws Exception {
        String body = revisionId == null ? "{}" : "{\"revisionId\":" + revisionId + "}";
        return command(session, perspective, key, "/api/payments/" + id + "/withdraw", body);
    }

    private void assertDecline(MvcResult r, int status, String code, String field) throws Exception {
        assertEquals(status, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        JsonNode j = json(r);
        assertEquals(code, j.get("code").asText());
        assertTrue(j.get("details").get("fieldErrors").has(field), j.toString());
    }

    private void assertInvalidTransition(MvcResult r, String currentStatus) throws Exception {
        assertEquals(409, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        JsonNode j = json(r);
        assertEquals("INVALID_TRANSITION", j.get("code").asText());
        assertEquals(currentStatus, j.get("details").get("currentStatus").asText());
    }

    /** A replay equals the original except for the informational replayed and current members. */
    private static void assertStoredOutcomeEquals(JsonNode original, JsonNode replay) {
        ObjectNode a = original.deepCopy();
        ObjectNode b = replay.deepCopy();
        assertTrue(b.get("replayed").asBoolean());
        assertTrue(b.has("current"));
        b.remove(List.of("replayed", "current"));
        a.remove(List.of("replayed", "current"));
        assertEquals(a, b);
    }

    private static JsonNode json(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }
}
