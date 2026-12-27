package com.relay.payment;

import com.relay.GenerationSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Task 1.4 integration tests against PostgreSQL 16 (Flyway V1-V3 applied by the application).
 * Each test creates its own sessions through JDBC and never relies on seeded scenario content.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PaymentSubmissionDuplicateIT {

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

    // ------------------------------------------------------------------ happy path

    @Test
    void submitPersistsPaymentRevisionAndHistoryWithImmutableVendorCapture() throws Exception {
        String session = newSession();
        MvcResult r = submit(session, "PREPARER", key(), draft("PACIFIC_EQUIPMENT", "INV-100", "50000.00", "WIRE", "2030-01-15", "first"));
        assertEquals(200, r.getResponse().getStatus());
        JsonNode body = json(r);
        long paymentId = body.get("paymentId").asLong();
        assertEquals("PENDING_APPROVAL", body.get("status").asText());
        assertEquals(1, body.get("revisionNumber").asInt());
        assertEquals("PACIFIC_EQUIPMENT", body.get("vendorCode").asText());
        assertEquals("Pacific Equipment", body.get("vendorName").asText());
        assertEquals(0, new BigDecimal("50000.00").compareTo(body.get("amount").decimalValue()));
        assertEquals("WIRE", body.get("rail").asText());
        assertEquals("INV-100", body.get("invoiceNumber").asText());
        assertEquals("2030-01-15", body.get("dueDate").asText());
        assertEquals("first", body.get("note").asText());
        assertFalse(body.has("balance") || body.has("availableBalance"));

        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE id = ? AND session_id = ?::uuid AND status = 'PENDING_APPROVAL' AND version = 0", paymentId, session));
        assertEquals(1, count("SELECT count(*) FROM payment_revision r JOIN payment_request p ON p.current_revision_id = r.id "
                + "WHERE p.id = ? AND r.revision_number = 1 AND r.vendor_code = 'PACIFIC_EQUIPMENT' "
                + "AND r.vendor_name = 'Pacific Equipment' AND r.session_id = ?::uuid", paymentId, session));
        assertEquals(1, count("SELECT count(*) FROM history_event WHERE payment_id = ? AND session_id = ?::uuid "
                + "AND kind = 'SUBMITTED' AND actor_role = 'PREPARER' AND detail_json->>'invoiceNumber' = 'INV-100'", paymentId, session));
    }

    // ------------------------------------------------------------------ validation matrix subset

    @Test
    void validationMatrixRejectsInvalidDraftsWithFieldErrors() throws Exception {
        String session = newSession();
        assertFieldError(session, draft("PACIFIC_EQUIPMENT", "V-1", "0", "WIRE", "2030-01-15", null), "amount");
        assertFieldError(session, draft("PACIFIC_EQUIPMENT", "V-2", "-5.00", "WIRE", "2030-01-15", null), "amount");
        assertFieldError(session, draft("PACIFIC_EQUIPMENT", "V-3", "10.123", "WIRE", "2030-01-15", null), "amount");
        assertFieldError(session, draft("PACIFIC_EQUIPMENT", "", "10.00", "WIRE", "2030-01-15", null), "invoiceNumber");
        assertFieldError(session, draft("PACIFIC_EQUIPMENT", "   ", "10.00", "WIRE", "2030-01-15", null), "invoiceNumber");
        assertFieldError(session, draft("PACIFIC_EQUIPMENT", "V-6", "10.00", "CARRIER", "2030-01-15", null), "rail");
        assertFieldError(session, draft("ACME_UNKNOWN", "V-7", "10.00", "ACH", "2030-01-15", null), "vendorCode");
        assertFieldError(session, draft("PACIFIC_EQUIPMENT", "V-8", "10.00", "ACH", "not-a-date", null), "dueDate");
        assertEquals(0, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
    }

    @Test
    void noteOptionalAndOverdueDueDateAccepted() throws Exception {
        String session = newSession();
        MvcResult r = submit(session, "PREPARER", key(), draft("COASTAL_LOGISTICS", "OLD-1", "30000.00", "ACH", "2020-01-01", null));
        assertEquals(200, r.getResponse().getStatus());
        assertTrue(json(r).get("note").isNull());
        assertEquals("2020-01-01", json(r).get("dueDate").asText());
    }

    @Test
    void missingIdempotencyKeyIsValidationError() throws Exception {
        String session = newSession();
        MvcResult r = mvc.perform(base(post("/api/payments"), session, "PREPARER")
                .content(draft("PACIFIC_EQUIPMENT", "K-1", "10.00", "ACH", "2030-01-15", null))).andReturn();
        assertEquals(400, r.getResponse().getStatus());
        assertEquals("VALIDATION_ERROR", json(r).get("code").asText());
        assertTrue(json(r).get("details").get("fieldErrors").has("idempotencyKey"));
    }

    @Test
    void wrongPerspectiveIsForbiddenAndMissingSessionIsNotFound() throws Exception {
        String session = newSession();
        String body = draft("PACIFIC_EQUIPMENT", "R-1", "10.00", "ACH", "2030-01-15", null);
        MvcResult forbidden = submit(session, "APPROVER", key(), body);
        assertEquals(403, forbidden.getResponse().getStatus());
        assertEquals("FORBIDDEN_ROLE", json(forbidden).get("code").asText());
        assertEquals(403, preflight(session, null, body).getResponse().getStatus());
        assertEquals(403, preflight(session, "APPROVER", body).getResponse().getStatus());
        assertEquals(0, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));

        MvcResult noSession = submit(UUID.randomUUID().toString(), "PREPARER", key(), body);
        assertEquals(401, noSession.getResponse().getStatus());
        assertEquals("SESSION_EXPIRED", json(noSession).get("code").asText());
        assertEquals(404, submit(null, "PREPARER", key(), body).getResponse().getStatus());
    }

    // ------------------------------------------------------------------ duplicate preflight

    @Test
    void preflightMatchesNormalizedInvoiceAndPreservesLeadingZerosAndPunctuation() throws Exception {
        String session = newSession();
        long existing = submitOk(session, "WEST_COAST_MATERIALS", "INV-01");

        JsonNode warnings = warnings(preflight(session, "PREPARER", draft("WEST_COAST_MATERIALS", "  inv-01 ", "5.00", "ACH", "2030-01-01", null)));
        assertEquals(1, warnings.size());
        assertEquals(existing, warnings.get(0).get("paymentId").asLong());
        assertEquals("West Coast Materials", warnings.get(0).get("vendorName").asText());
        assertEquals("INV-01", warnings.get(0).get("invoiceNumber").asText());
        assertEquals("PENDING_APPROVAL", warnings.get(0).get("status").asText());

        assertEquals(0, warnings(preflight(session, "PREPARER", draft("WEST_COAST_MATERIALS", "INV-001", "5.00", "ACH", "2030-01-01", null))).size());
        assertEquals(0, warnings(preflight(session, "PREPARER", draft("WEST_COAST_MATERIALS", "INV01", "5.00", "ACH", "2030-01-01", null))).size());
    }

    @Test
    void preflightIsScopedToVendorAndSession() throws Exception {
        String sessionA = newSession();
        String sessionB = newSession();
        submitOk(sessionA, "PACIFIC_EQUIPMENT", "SCOPE-1");
        // Different vendor, same invoice: no warning.
        assertEquals(0, warnings(preflight(sessionA, "PREPARER", draft("COASTAL_LOGISTICS", "SCOPE-1", "5.00", "ACH", "2030-01-01", null))).size());
        // Different session, same vendor and invoice: no warning.
        assertEquals(0, warnings(preflight(sessionB, "PREPARER", draft("PACIFIC_EQUIPMENT", "SCOPE-1", "5.00", "ACH", "2030-01-01", null))).size());
        // Same session and vendor: warning.
        assertEquals(1, warnings(preflight(sessionA, "PREPARER", draft("PACIFIC_EQUIPMENT", "scope-1", "5.00", "ACH", "2030-01-01", null))).size());
    }

    @Test
    void excludePaymentIdSuppressesOwnRevisionsButNotOthers() throws Exception {
        String session = newSession();
        long own = submitOk(session, "PACIFIC_EQUIPMENT", "SELF-1");
        long other = submitOk(session, "PACIFIC_EQUIPMENT", "SELF-1"); // deliberate identical submission (non-blocking)

        String withExclude = draftWithExclude("PACIFIC_EQUIPMENT", "SELF-1", own);
        JsonNode w = warnings(preflight(session, "PREPARER", withExclude));
        assertEquals(1, w.size());
        assertEquals(other, w.get(0).get("paymentId").asLong());
        // Excluding the other payment leaves the first as the only match.
        assertEquals(1, warnings(preflight(session, "PREPARER", draftWithExclude("PACIFIC_EQUIPMENT", "SELF-1", other))).size());
    }

    @Test
    void submissionSucceedsEvenWhenDuplicatesExist() throws Exception {
        String session = newSession();
        long first = submitOk(session, "COASTAL_LOGISTICS", "DUP-1");
        long second = submitOk(session, "COASTAL_LOGISTICS", " dup-1");
        assertTrue(first != second);
        assertEquals(2, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
    }

    @Test
    void preflightCountsPaymentsRegardlessOfStatus() throws Exception {
        String session = newSession();
        long id = submitOk(session, "PACIFIC_EQUIPMENT", "ANY-STATUS");
        jdbc.update("UPDATE payment_request SET status = 'REJECTED' WHERE id = ?", id);
        JsonNode w = warnings(preflight(session, "PREPARER", draft("PACIFIC_EQUIPMENT", "any-status", "5.00", "ACH", "2030-01-01", null)));
        assertEquals(1, w.size());
        assertEquals("REJECTED", w.get(0).get("status").asText());
    }

    @Test
    void preflightReturnsValidationErrorForBadDraft() throws Exception {
        String session = newSession();
        MvcResult r = preflight(session, "PREPARER", draft("PACIFIC_EQUIPMENT", " ", "5.00", "ACH", "2030-01-01", null));
        assertEquals(400, r.getResponse().getStatus());
        assertTrue(json(r).get("details").get("fieldErrors").has("invoiceNumber"));
    }

    // ------------------------------------------------------------------ idempotency

    @Test
    void sameKeySamePayloadCreatesOnePaymentAndReplaysWithCurrent() throws Exception {
        String session = newSession();
        String key = key();
        String body = draft("PACIFIC_EQUIPMENT", "IDEM-1", "50000.00", "WIRE", "2030-01-15", null);
        MvcResult first = submit(session, "PREPARER", key, body);
        // The payment progresses before the retry; replay must not regress it.
        long paymentId = json(first).get("paymentId").asLong();
        jdbc.update("UPDATE payment_request SET status = 'REJECTED' WHERE id = ?", paymentId);
        MvcResult second = submit(session, "PREPARER", key, body);

        assertEquals(200, first.getResponse().getStatus());
        assertEquals(200, second.getResponse().getStatus());
        assertEquals(paymentId, json(second).get("paymentId").asLong());
        assertEquals("PENDING_APPROVAL", json(second).get("status").asText()); // stored outcome verbatim
        assertTrue(json(second).get("replayed").asBoolean());
        assertEquals("REJECTED", json(second).get("current").get("status").asText());
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM payment_revision WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM history_event WHERE session_id = ?::uuid", session));
        assertEquals("SUBMITTED", jdbc.queryForObject("SELECT outcome_code FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?", String.class, session, key));
    }

    @Test
    void sameKeyDifferentPayloadIsConflictWithNoSecondPayment() throws Exception {
        String session = newSession();
        String key = key();
        submit(session, "PREPARER", key, draft("PACIFIC_EQUIPMENT", "IDEM-2", "100.00", "WIRE", "2030-01-15", null));
        MvcResult conflict = submit(session, "PREPARER", key, draft("PACIFIC_EQUIPMENT", "IDEM-2", "200.00", "WIRE", "2030-01-15", null));
        assertEquals(409, conflict.getResponse().getStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", json(conflict).get("code").asText());
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
    }

    @Test
    void distinctKeysWithIdenticalDraftsCreateDistinctPayments() throws Exception {
        String session = newSession();
        String body = draft("PACIFIC_EQUIPMENT", "IDEM-3", "100.00", "WIRE", "2030-01-15", null);
        long a = json(submit(session, "PREPARER", key(), body)).get("paymentId").asLong();
        long b = json(submit(session, "PREPARER", key(), body)).get("paymentId").asLong();
        assertTrue(a != b);
    }

    @Test
    void declinesAreStoredAndReplayedDefinitively() throws Exception {
        String session = newSession();
        String key = key();
        String bad = draft("PACIFIC_EQUIPMENT", "IDEM-4", "10.123", "WIRE", "2030-01-15", null);
        MvcResult first = submit(session, "PREPARER", key, bad);
        MvcResult second = submit(session, "PREPARER", key, bad);
        assertEquals(400, first.getResponse().getStatus());
        assertEquals(400, second.getResponse().getStatus());
        assertEquals(json(first), json(second));
        assertEquals("VALIDATION_ERROR", jdbc.queryForObject("SELECT outcome_code FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?", String.class, session, key));

        // A role decline is never stored: authorization runs before the claim.
        String roleKey = key();
        assertEquals(403, submit(session, "APPROVER", roleKey, bad).getResponse().getStatus());
        assertEquals(0, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?", session, roleKey));
    }

    @Test
    void unauthorizedSubmitNeverConsumesTheKeyAndNeverRevealsAStoredReplay() throws Exception {
        String session = newSession();
        String key = key();
        String body = draft("PACIFIC_EQUIPMENT", "AUTH-1", "10.00", "ACH", "2030-01-15", null);
        for (String role : new String[] {"APPROVER", null, "", "ADMIN"}) {
            MvcResult denied = submit(session, role, key, body);
            assertEquals(403, denied.getResponse().getStatus());
            assertEquals("FORBIDDEN_ROLE", json(denied).get("code").asText());
        }
        assertEquals(0, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?", session, key));
        MvcResult first = submit(session, "PREPARER", key, body);
        assertEquals(200, first.getResponse().getStatus());
        assertTrue(!json(first).has("replayed") || !json(first).get("replayed").asBoolean());
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
        // Unauthorized replay of the stored key, and unauthorized reuse with a different body.
        for (String other : new String[] {body, draft("PACIFIC_EQUIPMENT", "AUTH-2", "11.00", "ACH", "2030-01-15", null)}) {
            MvcResult replay = submit(session, "APPROVER", key, other);
            assertEquals(403, replay.getResponse().getStatus());
            assertEquals("FORBIDDEN_ROLE", json(replay).get("code").asText());
            assertTrue(!replay.getResponse().getContentAsString().contains("paymentId"));
        }
        MvcResult replay = submit(session, "PREPARER", key, body);
        assertEquals(200, replay.getResponse().getStatus());
        assertTrue(json(replay).get("replayed").asBoolean());
    }

    @Test
    void claimRecordsTheSessionsWorkspaceGeneration() throws Exception {
        String session = newSession();
        jdbc.update("UPDATE demo_session SET generation = 7 WHERE id = ?::uuid", session);
        String key = key();
        submit(session, "PREPARER", key, draft("PACIFIC_EQUIPMENT", "GEN-1", "10.00", "ACH", "2030-01-15", null));
        assertEquals(7, jdbc.queryForObject("SELECT generation FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?", Integer.class, session, key));
    }

    // ------------------------------------------------------------------ helpers

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private String newSession() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO demo_session (id, last_activity_at) VALUES (?, now())", id);
        jdbc.update("INSERT INTO cash_position (session_id) VALUES (?)", id);
        return id.toString();
    }

    private static String draft(String vendor, String invoice, String amount, String rail, String due, String note) {
        StringBuilder sb = new StringBuilder("{")
                .append("\"vendorCode\":\"").append(vendor).append("\",")
                .append("\"invoiceNumber\":\"").append(invoice).append("\",")
                .append("\"amount\":\"").append(amount).append("\",")
                .append("\"rail\":\"").append(rail).append("\",")
                .append("\"dueDate\":\"").append(due).append("\"");
        if (note != null) {
            sb.append(",\"note\":\"").append(note).append("\"");
        }
        return sb.append("}").toString();
    }

    private static String draftWithExclude(String vendor, String invoice, long excludePaymentId) {
        String base = draft(vendor, invoice, "5.00", "ACH", "2030-01-01", null);
        return base.substring(0, base.length() - 1) + ",\"excludePaymentId\":" + excludePaymentId + "}";
    }

    private MockHttpServletRequestBuilder base(MockHttpServletRequestBuilder b, String session, String perspective) {
        b.contentType(MediaType.APPLICATION_JSON);
        if (session != null) {
            b.cookie(new Cookie("relay_session", session));
        }
        if (perspective != null) {
            b.header("X-Relay-Perspective", perspective);
        }
        return b;
    }

    private MvcResult submit(String session, String perspective, String key, String body) throws Exception {
        MockHttpServletRequestBuilder b = base(post("/api/payments"), session, perspective)
                .content(GenerationSupport.withGeneration(jdbc, session, body));
        if (key != null) {
            b.header("Idempotency-Key", key);
        }
        return mvc.perform(b).andReturn();
    }

    private MvcResult preflight(String session, String perspective, String body) throws Exception {
        return mvc.perform(base(post("/api/payments/duplicate-check"), session, perspective).content(body)).andReturn();
    }

    private long submitOk(String session, String vendor, String invoice) throws Exception {
        MvcResult r = submit(session, "PREPARER", key(), draft(vendor, invoice, "100.00", "ACH", "2030-01-15", null));
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return json(r).get("paymentId").asLong();
    }

    private void assertFieldError(String session, String body, String field) throws Exception {
        MvcResult r = submit(session, "PREPARER", key(), body);
        assertEquals(400, r.getResponse().getStatus(), body);
        JsonNode j = json(r);
        assertEquals("VALIDATION_ERROR", j.get("code").asText());
        assertTrue(j.get("details").get("fieldErrors").has(field), body + " -> " + j);
    }

    private JsonNode warnings(MvcResult r) throws Exception {
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return json(r).get("warnings");
    }

    private static JsonNode json(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }
}
