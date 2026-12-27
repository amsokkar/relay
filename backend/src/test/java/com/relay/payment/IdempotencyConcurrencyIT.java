package com.relay.payment;

import com.relay.GenerationSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.RepeatedTest;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Task 1.8 concurrency and unresolved-retry coverage (Requirements 2.6, 2.7, 3.7; Property 4's
 * simultaneous same-key leg and the decision-versus-decision races of the design's Testing
 * strategy). Real threads, released together by a latch, call the real controllers against a
 * PostgreSQL 16 container, so the conflict-safe claim ({@code INSERT ... ON CONFLICT DO NOTHING}
 * under READ COMMITTED) is exercised by the database, not simulated.
 */
@SpringBootTest
@AutoConfigureMockMvc
class IdempotencyConcurrencyIT {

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
    private static final int THREADS = 8;

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PaymentSubmissionService submissionService;

    /** What one racing caller observed. */
    private record Response(int status, JsonNode body) {
        boolean replayed() {
            return body.has("replayed") && body.get("replayed").asBoolean();
        }
    }

    // ------------------------------------------------------------------ (a) simultaneous same-key submissions

    @RepeatedTest(5)
    void simultaneousSubmissionsWithOneKeyCreateExactlyOnePayment() throws Exception {
        String session = newSession();
        String key = key();
        String body = draft("PACIFIC_EQUIPMENT", "RACE-1", "1234.50", "WIRE");

        List<Response> responses = raceAll(THREADS, () -> submit(session, key, body));

        assertEquals(THREADS, responses.size());
        for (Response r : responses) {
            assertEquals(200, r.status(), "no 5xx and no IDEMPOTENCY_CONFLICT: " + r.body());
            assertFalse(r.body().has("code"), r.body().toString());
        }
        Set<Long> ids = new HashSet<>();
        responses.forEach(r -> ids.add(r.body().get("paymentId").asLong()));
        assertEquals(1, ids.size(), "every caller sees the same payment");
        assertEquals(1, responses.stream().filter(r -> !r.replayed()).count(), "exactly one original execution");
        assertEquals(THREADS - 1, responses.stream().filter(Response::replayed).count(), "all others are replays");
        for (Response r : responses) {
            if (r.replayed()) {
                assertEquals(ids.iterator().next(), r.body().get("current").get("paymentId").asLong());
            }
        }
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM payment_revision WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM history_event h JOIN payment_request p ON p.id = h.payment_id "
                + "WHERE p.session_id = ?::uuid AND h.kind = 'SUBMITTED'", session));
        assertEquals(1, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?",
                session, key));
        assertEquals("SUBMITTED", jdbc.queryForObject(
                "SELECT outcome_code FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?",
                String.class, session, key));
    }

    @Test
    void simultaneousSubmissionsWithDistinctKeysAndIdenticalDraftsCreateOnePaymentEach() throws Exception {
        String session = newSession();
        String body = draft("PACIFIC_EQUIPMENT", "RACE-2", "10.00", "ACH");
        List<Response> responses = raceAll(THREADS, () -> submit(session, key(), body));
        Set<Long> ids = new HashSet<>();
        for (Response r : responses) {
            assertEquals(200, r.status(), r.body().toString());
            assertFalse(r.replayed());
            ids.add(r.body().get("paymentId").asLong());
        }
        assertEquals(THREADS, ids.size());
        assertEquals(THREADS, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
    }

    @Test
    void simultaneousSameKeyCallsWithADifferentBodyYieldOneWinnerAndConflictsForTheRest() throws Exception {
        String session = newSession();
        String key = key();
        List<Callable<Response>> calls = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            String body = draft("PACIFIC_EQUIPMENT", "RACE-3", (100 + i) + ".00", "ACH");
            calls.add(() -> submit(session, key, body));
        }
        List<Response> responses = race(calls);
        long winners = responses.stream().filter(r -> r.status() == 200).count();
        assertEquals(1, winners, "exactly one body wins the key");
        for (Response r : responses) {
            assertTrue(r.status() == 200 || (r.status() == 409 && "IDEMPOTENCY_CONFLICT".equals(r.body().get("code").asText())),
                    r.status() + " " + r.body());
        }
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
    }

    // ------------------------------------------------------------------ (b) unresolved retry after a lost response

    @Test
    void retryAfterALostControllerResponseReplaysTheOriginalPayment() throws Exception {
        String session = newSession();
        String key = key();
        String body = draft("COASTAL_LOGISTICS", "LOST-1", "250.00", "ACH");

        // The request commits server-side; the client never reads the response.
        mvc.perform(request(session, PREPARER, key).content(GenerationSupport.withGeneration(jdbc, session, body)));

        MvcResult retry = mvc.perform(request(session, PREPARER, key).content(GenerationSupport.withGeneration(jdbc, session, body))).andReturn();
        assertReplayOfTheOnlyPayment(session, retry, key);
        long originalId = jdbc.queryForObject("SELECT id FROM payment_request WHERE session_id = ?::uuid", Long.class, session);
        assertEquals(originalId, json(retry).get("paymentId").asLong());

        // A retry that differs only in formatting (whitespace, amount scale, rail case) is the same request.
        String reformatted = draft("COASTAL_LOGISTICS", "  LOST-1 ", "250", "ach");
        MvcResult retryAgain = mvc.perform(request(session, PREPARER, key).content(GenerationSupport.withGeneration(jdbc, session, reformatted))).andReturn();
        assertEquals(200, retryAgain.getResponse().getStatus(), retryAgain.getResponse().getContentAsString());
        assertEquals(originalId, json(retryAgain).get("paymentId").asLong());
        assertTrue(json(retryAgain).get("replayed").asBoolean());
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
    }

    @Test
    void retryAfterACommittedServiceCallWhoseResultWasDroppedReplaysTheOriginalPayment() throws Exception {
        String session = newSession();
        String key = key();
        String body = draft("COASTAL_LOGISTICS", "LOST-2", "250.00", "WIRE");

        // Commit through the service and drop the outcome: the response is lost in transit.
        PaymentSubmissionService.Outcome lost = submissionService.submit(UUID.fromString(session), PREPARER, key,
                GenerationSupport.withGeneration(jdbc, session, body));
        long originalId = lost.body().get("paymentId").asLong();
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));

        MvcResult retry = mvc.perform(request(session, PREPARER, key).content(GenerationSupport.withGeneration(jdbc, session, body))).andReturn();
        assertReplayOfTheOnlyPayment(session, retry, key);
        assertEquals(originalId, json(retry).get("paymentId").asLong());
        assertEquals("PENDING_APPROVAL", json(retry).get("current").get("status").asText());
    }

    @Test
    void retryWithTheOriginalKeyButAChangedBodyIsAConflictAndCreatesNothing() throws Exception {
        String session = newSession();
        String key = key();
        mvc.perform(request(session, PREPARER, key).content(GenerationSupport.withGeneration(jdbc, session, draft("COASTAL_LOGISTICS", "LOST-3", "250.00", "ACH"))));
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));

        for (String changed : List.of(
                draft("COASTAL_LOGISTICS", "LOST-3", "251.00", "ACH"),
                draft("COASTAL_LOGISTICS", "LOST-3-B", "250.00", "ACH"),
                draft("COASTAL_LOGISTICS", "LOST-3", "250.00", "WIRE"),
                draft("ATLAS_CRANE", "LOST-3", "250.00", "ACH"))) {
            MvcResult conflict = mvc.perform(request(session, PREPARER, key).content(GenerationSupport.withGeneration(jdbc, session, changed))).andReturn();
            assertEquals(409, conflict.getResponse().getStatus(), changed);
            assertEquals("IDEMPOTENCY_CONFLICT", json(conflict).get("code").asText());
            assertFalse(conflict.getResponse().getContentAsString().contains("paymentId"));
        }
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM payment_revision WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", session));
    }

    // ------------------------------------------------------------------ (c) concurrent decisions

    @RepeatedTest(3)
    void simultaneousSameKeyDecisionsProduceOneHistoryEventAndOneStateChange() throws Exception {
        String session = newSession();
        long[] p = submitPayment(session, "PACIFIC_EQUIPMENT", "RACE-4");
        String key = key();
        String body = reviewBody("REJECT", "Not payable.", p[1]);

        List<Response> responses = raceAll(THREADS, () -> send(session, APPROVER, key, "/api/payments/" + p[0] + "/review", body));

        for (Response r : responses) {
            assertEquals(200, r.status(), r.body().toString());
            assertEquals("REJECTED", r.body().get("status").asText());
        }
        assertEquals(1, responses.stream().filter(r -> !r.replayed()).count());
        assertEquals(1, count("SELECT count(*) FROM history_event WHERE payment_id = ? AND kind = 'REJECTED'", p[0]));
        assertEquals("REJECTED", jdbc.queryForObject("SELECT status FROM payment_request WHERE id = ?", String.class, p[0]));
        assertEquals(1, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?", session, key));
    }

    @RepeatedTest(3)
    void simultaneousConflictingDecisionsWithDifferentKeysConvergeToOneSerialOutcome() throws Exception {
        String session = newSession();
        long[] p = submitPayment(session, "PACIFIC_EQUIPMENT", "RACE-5");
        List<Callable<Response>> calls = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            String action = i % 2 == 0 ? "REJECT" : "REQUEST_CHANGES";
            String body = reviewBody(action, "Decision " + i, p[1]);
            calls.add(() -> send(session, APPROVER, key(), "/api/payments/" + p[0] + "/review", body));
        }
        List<Response> responses = race(calls);

        assertEquals(1, responses.stream().filter(r -> r.status() == 200).count(), "exactly one decision wins");
        for (Response r : responses) {
            assertTrue(r.status() == 200 || (r.status() == 409 && "INVALID_TRANSITION".equals(r.body().get("code").asText())),
                    r.status() + " " + r.body());
        }
        assertEquals(1, count("SELECT count(*) FROM history_event WHERE payment_id = ? "
                + "AND kind IN ('REJECTED', 'CHANGES_REQUESTED')", p[0]));
        String status = jdbc.queryForObject("SELECT status FROM payment_request WHERE id = ?", String.class, p[0]);
        assertTrue(Set.of("REJECTED", "CHANGES_REQUESTED").contains(status));
    }

    // ------------------------------------------------------------------ harness

    private List<Response> raceAll(int threads, Callable<Response> call) throws Exception {
        List<Callable<Response>> calls = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            calls.add(call);
        }
        return race(calls);
    }

    /** Runs every call on its own thread, released simultaneously, and collects every result. */
    private List<Response> race(List<Callable<Response>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch ready = new CountDownLatch(calls.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Response>> futures = new ArrayList<>();
            for (Callable<Response> call : calls) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.call();
                }));
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS), "all threads started");
            go.countDown();
            List<Response> out = new ArrayList<>();
            for (Future<Response> f : futures) {
                out.add(f.get(60, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ helpers

    private Response submit(String session, String key, String body) throws Exception {
        return send(session, PREPARER, key, "/api/payments", body);
    }

    private Response send(String session, String perspective, String key, String path, String body) throws Exception {
        MvcResult r = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .cookie(new Cookie("relay_session", session)).header("X-Relay-Perspective", perspective)
                .header("Idempotency-Key", key).content(GenerationSupport.withGeneration(jdbc, session, body))).andReturn();
        return new Response(r.getResponse().getStatus(), JSON.readTree(r.getResponse().getContentAsString()));
    }

    private MockHttpServletRequestBuilder request(String session, String perspective, String key) {
        return post("/api/payments").contentType(MediaType.APPLICATION_JSON)
                .cookie(new Cookie("relay_session", session)).header("X-Relay-Perspective", perspective)
                .header("Idempotency-Key", key);
    }

    private void assertReplayOfTheOnlyPayment(String session, MvcResult retry, String key) throws Exception {
        assertEquals(200, retry.getResponse().getStatus(), retry.getResponse().getContentAsString());
        JsonNode body = json(retry);
        assertTrue(body.get("replayed").asBoolean());
        assertEquals(body.get("paymentId").asLong(), body.get("current").get("paymentId").asLong());
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM payment_revision WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM history_event h JOIN payment_request p ON p.id = h.payment_id "
                + "WHERE p.session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid AND operation_key = ?",
                session, key));
    }

    private long[] submitPayment(String session, String vendor, String invoice) throws Exception {
        Response r = submit(session, key(), draft(vendor, invoice, "100.00", "ACH"));
        assertEquals(200, r.status(), r.body().toString());
        return new long[] {r.body().get("paymentId").asLong(), r.body().get("revisionId").asLong()};
    }

    private static String reviewBody(String action, String reason, long revisionId) {
        ObjectNode n = JSON.createObjectNode();
        n.put("action", action).put("reason", reason).put("revisionId", revisionId);
        return n.toString();
    }

    private static String draft(String vendor, String invoice, String amount, String rail) {
        ObjectNode n = JSON.createObjectNode();
        n.put("vendorCode", vendor).put("invoiceNumber", invoice).put("amount", amount).put("rail", rail)
                .put("dueDate", "2030-01-15");
        return n.toString();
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

    private static JsonNode json(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }
}
