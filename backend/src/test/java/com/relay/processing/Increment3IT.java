package com.relay.processing;

import com.relay.GenerationSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.relay.demo.DemoSessionService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Increment 3 backend (Tasks 3.1, 3.2, 3.3, 3.5) against PostgreSQL 16 with a controlled clock and
 * the scheduler switched off, so each test drives {@link ProcessingService#runDueJobs()} itself:
 * exactly-once settlement and release, uncertain outcomes and verification, outcome-control
 * consumption, reset (including racing an approval and stale commands), and 24-hour expiry.
 * Sessions are the real 27-payment seeded scenario.
 */
@SpringBootTest(properties = "relay.scheduling.enabled=false")
@AutoConfigureMockMvc
class Increment3IT {

    /** A clock the tests advance; starts at real time so DB-side now() values stay comparable. */
    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());

        void advance(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("America/Los_Angeles");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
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
    private static final String APPROVER = "APPROVER";
    private static final String PREPARER = "PREPARER";

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    ProcessingService processing;
    @Autowired
    DemoSessionService sessions;
    @Autowired
    MutableClock clock;

    private record Response(int status, JsonNode body) {
        String code() {
            return body.path("code").asText();
        }
    }

    private record Payment(long id, long revisionId) {
    }

    private String session;

    @BeforeEach
    void freshSession() {
        // runDueJobs is global: drop jobs left by earlier tests so counts only reflect this test.
        jdbc.update("DELETE FROM processing_job");
        session = sessions.createSession().sessionId().toString();
    }

    // ------------------------------------------------------------------ 3.1 settlement and release

    @Test
    void successSettlesExactlyOnceAndLeavesTheBalanceUnchanged() throws Exception {
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        assertEquals(200, approve(session, pacific, null).status());
        assertMoney("34975.00", available());
        assertEquals("PENDING", jobStatus(pacific));

        clock.advance(Duration.ofSeconds(2));
        assertEquals(0, processing.runDueJobs(), "wire is not due before about 3 seconds");
        assertEquals("PROCESSING", status(pacific));

        clock.advance(Duration.ofSeconds(2));
        assertEquals(1, processing.runDueJobs());
        assertEquals("COMPLETED", status(pacific));
        assertEquals("RESOLVED", jobStatus(pacific));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? AND entry_type = 'SETTLEMENT'",
                pacific.id));
        assertMoney("34975.00", available());
        assertMoney("50025.00", jdbc.queryForObject("SELECT amount FROM ledger_entry WHERE payment_id = ? "
                + "AND entry_type = 'SETTLEMENT'", BigDecimal.class, pacific.id));

        assertEquals(0, processing.runDueJobs(), "a resolved job is never picked up again");
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? "
                + "AND entry_type IN ('SETTLEMENT','RELEASE')", pacific.id));
        // The Preparer sees the neutral lifecycle events only.
        String preparerHistory = historyKinds(pacific, PREPARER);
        assertTrue(preparerHistory.contains("COMPLETED"), preparerHistory);
    }

    @Test
    void concurrentPollersFinalizeADueJobExactlyOnce() throws Exception {
        Payment coastal = pending("COASTAL_LOGISTICS");
        assertEquals(200, approve(session, coastal, null).status());
        clock.advance(Duration.ofSeconds(9));
        List<Callable<Integer>> pollers = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            pollers.add(() -> processing.runDueJobs());
        }
        int executed = raceAll(pollers).stream().mapToInt(Integer::intValue).sum();
        assertEquals(1, executed);
        assertEquals("COMPLETED", status(coastal));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? "
                + "AND entry_type IN ('SETTLEMENT','RELEASE')", coastal.id));
    }

    @Test
    void outcomeControlFailureReleasesExactlyOnceAndIsConsumedByTheFirstApprovalOnly() throws Exception {
        assertEquals(200, setMode(session, "FAILURE", null).status());
        assertEquals("FAILURE", workspace(APPROVER).at("/approverSummary/nextOutcome").asText());
        Payment coastal = pending("COASTAL_LOGISTICS");
        assertEquals(200, approve(session, coastal, null).status());
        assertEquals("NORMAL", workspace(APPROVER).at("/approverSummary/nextOutcome").asText());
        assertEquals("FAILURE", jdbc.queryForObject("SELECT outcome FROM processing_job WHERE payment_id = ?",
                String.class, coastal.id));
        assertMoney("54999.50", available());

        clock.advance(Duration.ofSeconds(9));
        assertEquals(1, processing.runDueJobs());
        assertEquals("FAILED", status(coastal));
        assertMoney("85000.00", available());
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? AND entry_type = 'RELEASE'",
                coastal.id));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? AND entry_type = 'SETTLEMENT'",
                coastal.id));

        // The next approval is back to normal processing.
        Payment wcm = pending("WEST_COAST_MATERIALS");
        assertEquals(200, approve(session, wcm, null).status());
        assertEquals("SUCCESS", jdbc.queryForObject("SELECT outcome FROM processing_job WHERE payment_id = ?",
                String.class, wcm.id));
    }

    @Test
    void aDeclinedApprovalLeavesTheOutcomeControlIntact() throws Exception {
        assertEquals(200, approve(session, pending("PACIFIC_EQUIPMENT"), null).status());
        assertEquals(200, approve(session, pending("COASTAL_LOGISTICS"), null).status());
        assertEquals(200, setMode(session, "UNCERTAIN_FAILURE", null).status());
        Payment wcm = pending("WEST_COAST_MATERIALS");
        Response declined = approve(session, wcm, null);
        assertEquals(409, declined.status());
        assertEquals("INSUFFICIENT_FUNDS", declined.code());
        assertEquals("UNCERTAIN_FAILURE", workspace(APPROVER).at("/approverSummary/nextOutcome").asText());
        assertEquals(200, send(session, APPROVER, key(), "/api/demo/deposit", "{}").status());
        assertEquals(200, approve(session, wcm, null).status());
        assertEquals("NORMAL", workspace(APPROVER).at("/approverSummary/nextOutcome").asText());
        assertEquals("UNCERTAIN", jdbc.queryForObject("SELECT outcome FROM processing_job WHERE payment_id = ?",
                String.class, wcm.id));
    }

    // ------------------------------------------------------------------ 3.1 uncertain and verification

    @ParameterizedTest
    @ValueSource(strings = {"SUCCESS", "FAILURE"})
    void uncertainHoldsTheReservationUntilVerificationAppliesThePredeterminedResultOnce(String resolution)
            throws Exception {
        assertEquals(200, setMode(session, "UNCERTAIN_" + resolution, null).status());
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        assertEquals(200, approve(session, pacific, null).status());
        clock.advance(Duration.ofSeconds(4));
        assertEquals(1, processing.runDueJobs());
        assertEquals("UNCERTAIN", status(pacific));
        assertEquals("AWAITING_VERIFICATION", jobStatus(pacific));
        assertMoney("34975.00", available());
        clock.advance(Duration.ofHours(20));
        assertEquals(0, processing.runDueJobs(), "no timer ever resolves an uncertain job");
        assertEquals("UNCERTAIN", status(pacific));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? "
                + "AND entry_type IN ('SETTLEMENT','RELEASE')", pacific.id));

        // The predetermined result is visible only in the Approver's demo panel data.
        JsonNode approver = workspace(APPROVER);
        assertEquals(resolution, approver.at("/demo/pendingResolutions/0/resolution").asText());
        assertEquals(pacific.id, approver.at("/demo/pendingResolutions/0/paymentId").asLong());
        assertFalse(approver.get("payments").toString().contains("pendingResolutions"));
        JsonNode preparer = workspace(PREPARER);
        assertFalse(preparer.toString().contains("pendingResolutions"));
        assertFalse(preparer.toString().contains("nextOutcome"));
        assertFalse(preparer.toString().contains("OUTCOME_UNKNOWN"));
        assertTrue(historyKinds(pacific, APPROVER).contains("OUTCOME_UNKNOWN"));
        assertEquals(403, send(session, PREPARER, key(), "/api/payments/" + pacific.id + "/verify", "{}").status());

        // Several concurrent verifications, distinct keys: exactly one finalizes, the rest are declined.
        List<Callable<Response>> verifies = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            verifies.add(() -> verify(pacific, null));
        }
        List<Response> results = raceAll(verifies);
        assertEquals(1, results.stream().filter(r -> r.status() == 200).count(), results.toString());
        assertTrue(results.stream().filter(r -> r.status() != 200)
                .allMatch(r -> r.status() == 409 && "INVALID_TRANSITION".equals(r.code())));
        boolean success = "SUCCESS".equals(resolution);
        assertEquals(success ? "COMPLETED" : "FAILED", status(pacific));
        assertEquals("RESOLVED", jobStatus(pacific));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? AND entry_type = ?",
                pacific.id, success ? "SETTLEMENT" : "RELEASE"));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? "
                + "AND entry_type IN ('SETTLEMENT','RELEASE')", pacific.id));
        assertMoney(success ? "34975.00" : "85000.00", available());
        assertEquals(27, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session),
                "verification creates no payment");
        assertEquals(1, count("SELECT count(*) FROM processing_job WHERE session_id = ?::uuid", session));
        // A verified payment cannot be verified again.
        assertEquals(409, verify(pacific, null).status());
    }

    @Test
    void verifyReplayReturnsTheStoredOutcomeWithoutReapplying() throws Exception {
        assertEquals(200, setMode(session, "UNCERTAIN_SUCCESS", null).status());
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        assertEquals(200, approve(session, pacific, null).status());
        clock.advance(Duration.ofSeconds(4));
        processing.runDueJobs();
        String k = key();
        Response first = send(session, APPROVER, k, "/api/payments/" + pacific.id + "/verify", "{}");
        Response again = send(session, APPROVER, k, "/api/payments/" + pacific.id + "/verify", "{}");
        assertEquals(200, first.status());
        assertEquals(200, again.status());
        assertTrue(again.body().path("replayed").asBoolean());
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? AND entry_type = 'SETTLEMENT'",
                pacific.id));
    }

    // ------------------------------------------------------------------ 3.3 reset and generations

    @Test
    void resetMidProcessingMakesTheOldJobInertAndRestoresTheScenario() throws Exception {
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        String approveKey = key();
        Response approved = send(session, APPROVER, approveKey, "/api/payments/" + pacific.id + "/review",
                approveBody(pacific, 1));
        assertEquals(200, approved.status());
        assertEquals(1, count("SELECT count(*) FROM processing_job WHERE session_id = ?::uuid", session));
        assertEquals(200, setMode(session, "FAILURE", 1).status());

        String resetKey = key();
        Response reset = send(session, APPROVER, resetKey, "/api/demo/reset", "{\"generation\":1}");
        assertEquals(200, reset.status(), reset.body().toString());
        assertEquals(2, reset.body().get("generation").asInt());
        assertEquals(27, reset.body().at("/workspace/payments").size());
        assertEquals(2, jdbc.queryForObject("SELECT generation FROM demo_session WHERE id = ?::uuid", Integer.class,
                session));
        assertEquals(0, count("SELECT count(*) FROM processing_job WHERE session_id = ?::uuid", session));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid", session));
        assertEquals(0, count("SELECT count(*) FROM outcome_control WHERE session_id = ?::uuid", session));
        assertEquals(27, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
        assertEquals(3, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid "
                + "AND status = 'PENDING_APPROVAL'", session));
        assertMoney("85000.00", available());
        assertEquals("NORMAL", reset.body().at("/workspace/approverSummary/nextOutcome").asText());

        clock.advance(Duration.ofMinutes(1));
        assertEquals(0, processing.runDueJobs(), "the pre-reset timer is inert");
        assertMoney("85000.00", available());
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid "
                + "AND entry_type <> 'OPENING'", session));

        // Idempotency rows survive: the pre-reset approval key replays its stored outcome.
        Response replayed = send(session, APPROVER, approveKey, "/api/payments/" + pacific.id + "/review",
                approveBody(pacific, 1));
        assertEquals(200, replayed.status());
        assertTrue(replayed.body().path("replayed").asBoolean());
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid "
                + "AND entry_type = 'RESERVATION'", session));
        // Replaying the reset key does not reset again; a new key does.
        Response resetReplay = send(session, APPROVER, resetKey, "/api/demo/reset", "{\"generation\":1}");
        assertEquals(200, resetReplay.status());
        assertTrue(resetReplay.body().path("replayed").asBoolean());
        assertEquals(2, resetReplay.body().get("generation").asInt());
        assertEquals(2, jdbc.queryForObject("SELECT generation FROM demo_session WHERE id = ?::uuid", Integer.class,
                session));
        assertEquals(200, send(session, APPROVER, key(), "/api/demo/reset", "{\"generation\":2}").status());
        assertEquals(3, jdbc.queryForObject("SELECT generation FROM demo_session WHERE id = ?::uuid", Integer.class,
                session));
        // A Preparer cannot reset.
        assertEquals(403, send(session, PREPARER, key(), "/api/demo/reset", "{}").status());
    }

    @Test
    void commandsCarryingAnEarlierGenerationAreStaleAndMutateNothing() throws Exception {
        assertEquals(200, send(session, APPROVER, key(), "/api/demo/reset", "{\"generation\":1}").status());
        long before = count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session);
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        Response approve = approve(session, pacific, 1);
        assertEquals(409, approve.status());
        assertEquals("STALE_WORKSPACE", approve.code());
        assertEquals("PENDING_APPROVAL", status(pacific));
        Response deposit = send(session, APPROVER, key(), "/api/demo/deposit", "{\"generation\":1}");
        assertEquals("STALE_WORKSPACE", deposit.code());
        assertEquals("STALE_WORKSPACE", setMode(session, "FAILURE", 1).code());
        String submit = "{\"vendorCode\":\"PACIFIC_EQUIPMENT\",\"invoiceNumber\":\"G-1\",\"amount\":\"10.00\","
                + "\"rail\":\"ACH\",\"dueDate\":\"2030-01-15\",\"generation\":1}";
        assertEquals("STALE_WORKSPACE", send(session, PREPARER, key(), "/api/payments", submit).code());
        assertEquals("STALE_WORKSPACE", send(session, PREPARER, key(),
                "/api/payments/" + pacific.id + "/withdraw",
                "{\"revisionId\":" + pacific.revisionId + ",\"generation\":1}").code());
        assertEquals("STALE_WORKSPACE", send(session, APPROVER, key(), "/api/demo/reset", "{\"generation\":1}").code());
        assertEquals(before, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", session));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid "
                + "AND entry_type <> 'OPENING'", session));
        assertEquals(0, count("SELECT count(*) FROM outcome_control WHERE session_id = ?::uuid", session));
        assertEquals(2, jdbc.queryForObject("SELECT generation FROM demo_session WHERE id = ?::uuid", Integer.class,
                session));
    }

    @Test
    void aJobOfAnEarlierGenerationIsNeverExecuted() throws Exception {
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        assertEquals(200, approve(session, pacific, null).status());
        jdbc.update("UPDATE demo_session SET generation = 2 WHERE id = ?::uuid", session);
        clock.advance(Duration.ofSeconds(10));
        assertEquals(0, processing.runDueJobs());
        assertEquals("PROCESSING", status(pacific));
        assertEquals("PENDING", jobStatus(pacific));
    }

    @Test
    void resetRacingAnApprovalNeverLeavesAReservationInTheNewGeneration() throws Exception {
        for (int round = 0; round < 8; round++) {
            String s = sessions.createSession().sessionId().toString();
            Payment pacific = pendingIn(s, "PACIFIC_EQUIPMENT");
            List<Response> results = raceAll(List.of(
                    () -> send(s, APPROVER, key(), "/api/payments/" + pacific.id + "/review", approveBody(pacific, 1)),
                    () -> send(s, APPROVER, key(), "/api/demo/reset", "{\"generation\":1}")));
            Response approval = results.get(0);
            assertEquals(200, results.get(1).status(), results.get(1).body().toString());
            assertTrue(approval.status() == 200 || "STALE_WORKSPACE".equals(approval.code()),
                    "approval either committed before the reset or was refused as stale: " + approval);
            assertEquals(2, jdbc.queryForObject("SELECT generation FROM demo_session WHERE id = ?::uuid",
                    Integer.class, s));
            assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid "
                    + "AND entry_type <> 'OPENING'", s), "round " + round);
            assertEquals(0, count("SELECT count(*) FROM processing_job WHERE session_id = ?::uuid", s));
            assertEquals(3, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid "
                    + "AND status = 'PENDING_APPROVAL'", s));
        }
    }

    // ------------------------------------------------------------------ 3.5 session expiry

    @Test
    void sessionsExpireAfter24HoursOfUserActivityAndPollingNeverExtendsIt() throws Exception {
        // Just under 24 hours reconnects to the same session.
        clock.advance(Duration.ofHours(23).plusMinutes(59));
        MvcResult back = mvc.perform(get("/api/session").cookie(new Cookie("relay_session", session))).andReturn();
        JsonNode reconnect = JSON.readTree(back.getResponse().getContentAsString());
        assertFalse(reconnect.has("sessionId"), "the session id travels only in the HttpOnly cookie");
        assertFalse(reconnect.get("sessionExpired").asBoolean());
        assertEquals(null, back.getResponse().getHeader("Set-Cookie"));

        // Polling never extends activity: 20 hours of "polling" later the 24h limit still counts from
        // the last user-initiated request, so just over 24h after it the session is expired.
        clock.advance(Duration.ofHours(20));
        Instant lastActivity = activity(session);
        assertEquals(200, mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session", session))
                .header("X-Relay-Perspective", APPROVER)).andReturn().getResponse().getStatus());
        assertEquals(lastActivity, activity(session), "workspace polling must not touch last_activity_at");
        clock.advance(Duration.ofHours(4).plusMinutes(1));
        MvcResult expired = mvc.perform(get("/api/session").cookie(new Cookie("relay_session", session))).andReturn();
        JsonNode fresh = JSON.readTree(expired.getResponse().getContentAsString());
        assertFalse(fresh.has("sessionId"));
        assertTrue(fresh.get("sessionExpired").asBoolean());
        String freshId = expired.getResponse().getCookie("relay_session").getValue();
        assertNotEquals(session, freshId);
        assertEquals(27, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", freshId));
        // Reads and commands on the expired session are 401 SESSION_EXPIRED; commands cannot revive it.
        Instant idleSince = activity(session);
        assertEquals(401, mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session", session))
                .header("X-Relay-Perspective", APPROVER)).andReturn().getResponse().getStatus());
        Response expiredCommand = send(session, APPROVER, key(), "/api/demo/deposit", "{}");
        assertEquals(401, expiredCommand.status());
        assertEquals("SESSION_EXPIRED", expiredCommand.code());
        assertEquals(idleSince, activity(session), "neither the read nor the command may revive the session");
    }


    // ------------------------------------------------------------------ generation is required (H2)
    @ParameterizedTest
    @ValueSource(strings = {"submit", "approve", "reset"})
    void aNewCommandWithoutAPositiveGenerationIsRejectedWithoutConsumingTheKey(String command) throws Exception {
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        String path;
        String perspective;
        String fields;
        String probe;
        switch (command) {
            case "submit" -> {
                path = "/api/payments";
                perspective = PREPARER;
                fields = "\"vendorCode\":\"COASTAL_LOGISTICS\",\"invoiceNumber\":\"H2-1\",\"amount\":\"100.00\","
                        + "\"rail\":\"ACH\",\"dueDate\":\"2030-01-15\"";
                probe = "SELECT count(*) FROM payment_request WHERE session_id = ?::uuid";
            }
            case "approve" -> {
                path = "/api/payments/" + pacific.id + "/review";
                perspective = APPROVER;
                fields = "\"action\":\"APPROVE\",\"revisionId\":" + pacific.revisionId;
                probe = "SELECT count(*) FROM payment_request WHERE session_id = ?::uuid AND status <> 'PENDING_APPROVAL'";
            }
            default -> {
                path = "/api/demo/reset";
                perspective = APPROVER;
                fields = "\"unused\":true";
                probe = "SELECT generation FROM demo_session WHERE id = ?::uuid";
            }
        }
        long before = count(probe, session);
        String reusable = key();
        for (String generation : new String[] {"", ",\"generation\":null", ",\"generation\":0", ",\"generation\":\"x\""}) {
            Response r = sendRaw(session, perspective, reusable, path, "{" + fields + generation + "}");
            assertEquals(400, r.status(), generation + " " + r.body());
            assertEquals("VALIDATION_ERROR", r.code());
            assertTrue(r.body().at("/details/fieldErrors").has("generation"), r.body().toString());
            assertEquals(0, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid "
                    + "AND operation_key = ?", session, reusable));
            assertEquals(before, count(probe, session));
        }
        Response stale = sendRaw(session, perspective, key(), path, "{" + fields + ",\"generation\":7}");
        assertEquals(409, stale.status());
        assertEquals("STALE_WORKSPACE", stale.code());
        assertEquals(before, count(probe, session));
        // The rejected key was never consumed, so it still works with the current generation.
        Response current = sendRaw(session, perspective, reusable, path, "{" + fields + ",\"generation\":1}");
        assertEquals(200, current.status(), current.body().toString());
        assertFalse(current.body().path("replayed").asBoolean());
        assertEquals(1, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid "
                + "AND operation_key = ?", session, reusable));
    }

    @Test
    void storedOutcomesReplayAcrossResetWhateverGenerationTheReplayCarries() throws Exception {
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        String approveKey = key();
        String submitKey = key();
        String resetKey = key();
        String approvePath = "/api/payments/" + pacific.id + "/review";
        String approveFields = "\"action\":\"APPROVE\",\"revisionId\":" + pacific.revisionId;
        String submitFields = "\"vendorCode\":\"COASTAL_LOGISTICS\",\"invoiceNumber\":\"H2-2\",\"amount\":\"100.00\","
                + "\"rail\":\"ACH\",\"dueDate\":\"2030-01-15\"";
        assertEquals(200, sendRaw(session, APPROVER, approveKey, approvePath, "{" + approveFields + ",\"generation\":1}").status());
        assertEquals(200, sendRaw(session, PREPARER, submitKey, "/api/payments", "{" + submitFields + ",\"generation\":1}").status());
        assertEquals(200, sendRaw(session, APPROVER, resetKey, "/api/demo/reset", "{\"generation\":1}").status());
        int rows = (int) count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", session);
        for (String generation : new String[] {"", ",\"generation\":2"}) {
            Response approve = sendRaw(session, APPROVER, approveKey, approvePath, "{" + approveFields + generation + "}");
            assertEquals(200, approve.status(), approve.body().toString());
            assertTrue(approve.body().path("replayed").asBoolean());
            assertEquals("APPROVED", approve.body().path("outcomeCode").asText());
            assertTrue(approve.body().has("current") && approve.body().get("current").isNull(),
                    "the payment no longer exists after reset");
            Response submit = sendRaw(session, PREPARER, submitKey, "/api/payments", "{" + submitFields + generation + "}");
            assertEquals(200, submit.status());
            assertTrue(submit.body().path("replayed").asBoolean());
            Response reset = sendRaw(session, APPROVER, resetKey, "/api/demo/reset", generation.isEmpty() ? "{}" : "{" + generation.substring(1) + "}");
            assertEquals(200, reset.status());
            assertTrue(reset.body().path("replayed").asBoolean());
        }
        assertEquals(rows, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", session));
        assertEquals(2, count("SELECT generation FROM demo_session WHERE id = ?::uuid", session));
    }

    // ------------------------------------------------------------------ session expiry on reads (M1)
    @Test
    void workspaceReadsApplyTheSame24HourRuleAndNeverTouchActivity() throws Exception {
        Instant start = activity(session);
        clock.advance(Duration.ofHours(23).plusMinutes(59));
        MvcResult ok = mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session", session))
                .header("X-Relay-Perspective", PREPARER)).andReturn();
        assertEquals(200, ok.getResponse().getStatus());
        assertEquals(start, activity(session), "reads must not touch last_activity_at");
        clock.advance(Duration.ofMinutes(2));
        MvcResult expired = mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session", session))
                .header("X-Relay-Perspective", PREPARER)).andReturn();
        assertEquals(401, expired.getResponse().getStatus());
        JsonNode body = JSON.readTree(expired.getResponse().getContentAsString());
        assertEquals("SESSION_EXPIRED", body.get("code").asText());
        assertTrue(body.get("message").asText().startsWith("Your demo session expired"));
        assertTrue(body.get("details").isObject());
        assertEquals(start, activity(session));
        // A swept or unknown session id is also expired; no cookie or a malformed cookie is not found.
        assertEquals(401, mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session",
                UUID.randomUUID().toString())).header("X-Relay-Perspective", PREPARER)).andReturn()
                .getResponse().getStatus());
        assertEquals(404, mvc.perform(get("/api/workspace").header("X-Relay-Perspective", PREPARER)).andReturn()
                .getResponse().getStatus());
        assertEquals(404, mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session", "nope"))
                .header("X-Relay-Perspective", PREPARER)).andReturn().getResponse().getStatus());
    }

    @Test
    void userCommandsExtendActivityAndTheSweeperRemovesExpiredSessionsWithTheirIdempotencyRows() throws Exception {
        assertEquals(200, send(session, APPROVER, key(), "/api/demo/deposit", "{}").status());
        String other = sessions.createSession().sessionId().toString();
        clock.advance(Duration.ofHours(23));
        assertEquals(200, send(session, APPROVER, key(), "/api/demo/outcome-control", "{\"mode\":\"NORMAL\"}")
                .status());
        assertEquals(clock.instant().toEpochMilli(), activity(session).toEpochMilli());
        clock.advance(Duration.ofHours(2));
        // `other` has been idle for 25 hours; `session` for 2.
        // Sessions left idle by earlier tests sharing this database and clock are swept too.
        assertTrue(sessions.sweepExpiredSessions() >= 1);
        assertEquals(0, count("SELECT count(*) FROM demo_session WHERE id = ?::uuid", other));
        assertEquals(0, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", other));
        assertEquals(1, count("SELECT count(*) FROM demo_session WHERE id = ?::uuid", session));
        assertEquals(2, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", session));
    }

    // ------------------------------------------------------------------ Task 3.6 additions

    /** Property 17: a reset session equals a freshly seeded one (ignoring ids and timestamps). */
    @Test
    void resetSnapshotEqualsAFreshlySeededSessionAfterMidProcessingActivity() throws Exception {
        String fresh = sessions.createSession().sessionId().toString();
        String expected = snapshot(fresh) + ledger(fresh);

        // Dirty the session: one settled approval, one still processing, a failure control, a deposit and a submission.
        assertEquals(200, approve(session, pending("PACIFIC_EQUIPMENT"), null).status());
        clock.advance(Duration.ofSeconds(4));
        assertEquals(1, processing.runDueJobs());
        assertEquals(200, send(session, APPROVER, key(), "/api/demo/deposit", "{}").status());
        assertEquals(200, approve(session, pending("COASTAL_LOGISTICS"), null).status());
        assertEquals(200, setMode(session, "UNCERTAIN_FAILURE", null).status());
        assertEquals(200, send(session, PREPARER, key(), "/api/payments", "{\"vendorCode\":\"PACIFIC_EQUIPMENT\","
                + "\"invoiceNumber\":\"RT-1\",\"amount\":\"10.00\",\"rail\":\"ACH\",\"dueDate\":\"2030-01-15\"}")
                .status());
        assertNotEquals(expected, snapshot(session) + ledger(session));

        assertEquals(200, send(session, APPROVER, key(), "/api/demo/reset", "{\"generation\":1}").status());
        assertEquals(expected, snapshot(session) + ledger(session));
        assertMoney("85000.00", available());
        JsonNode summary = workspace(APPROVER).get("approverSummary");
        assertMoney("92550.50", summary.get("pendingObligationsTotal").decimalValue());
        assertMoney("7550.50", summary.get("fundingGap").decimalValue());
        assertFalse(summary.at("/expectedInflow/posted").asBoolean());
        assertEquals("NORMAL", summary.get("nextOutcome").asText());
    }

    /** Requirement 6.6: a due PENDING job persisted before a restart is executed exactly once by the next poll. */
    @Test
    void aPendingJobPersistedBeforeARestartIsExecutedOnceByANewPoller() throws Exception {
        Payment pacific = pending("PACIFIC_EQUIPMENT");
        Payment coastal = pending("COASTAL_LOGISTICS");
        assertEquals(200, approve(session, pacific, null).status());
        assertEquals(200, setMode(session, "UNCERTAIN_SUCCESS", null).status());
        assertEquals(200, approve(session, coastal, null).status());
        assertEquals("PENDING", jobStatus(pacific));

        clock.advance(Duration.ofHours(1)); // the process was down; nothing polled meanwhile
        ProcessingScheduler restarted = new ProcessingScheduler(processing);
        restarted.poll();
        assertEquals("COMPLETED", status(pacific));
        assertEquals("UNCERTAIN", status(coastal));
        restarted.poll();
        new ProcessingScheduler(processing).poll();
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? AND entry_type = 'SETTLEMENT'",
                pacific.id));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? "
                + "AND entry_type IN ('SETTLEMENT','RELEASE')", coastal.id));
        assertEquals("AWAITING_VERIFICATION", jobStatus(coastal));
    }

    /** Property 18: concurrent sessions never observe or change each other. */
    @Test
    void concurrentSessionsAreIsolatedIncludingResetOfOne() throws Exception {
        String a = session;
        String b = sessions.createSession().sessionId().toString();
        String idle = sessions.createSession().sessionId().toString();
        String idleBefore = snapshot(idle) + ledger(idle);

        Payment aPacific = pendingIn(a, "PACIFIC_EQUIPMENT");
        Payment bPacific = pendingIn(b, "PACIFIC_EQUIPMENT");
        List<Response> results = raceAll(List.of(
                () -> setMode(a, "FAILURE", null),
                () -> approve(b, bPacific, null),
                () -> send(a, APPROVER, key(), "/api/demo/deposit", "{}")));
        results.forEach(r -> assertEquals(200, r.status(), r.body().toString()));
        assertEquals(200, approve(a, aPacific, null).status());
        clock.advance(Duration.ofSeconds(10));
        assertEquals(2, processing.runDueJobs());

        assertEquals("FAILED", status(aPacific));
        assertEquals("COMPLETED", status(bPacific));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'RELEASE'", a));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'RELEASE'", b));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'SETTLEMENT'", b));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'INFLOW_POSTED'", b));
        assertEquals(0, count("SELECT count(*) FROM outcome_control WHERE session_id = ?::uuid", b));
        assertMoney("125000.00", workspace(a, APPROVER).at("/approverSummary/availableBalance").decimalValue());
        assertMoney("34975.00", workspace(b, APPROVER).at("/approverSummary/availableBalance").decimalValue());
        assertEquals("NORMAL", workspace(b, APPROVER).at("/approverSummary/nextOutcome").asText());
        assertEquals(idleBefore, snapshot(idle) + ledger(idle), "an untouched session never changes");

        // Resetting one session leaves the other (and the idle one) exactly as they were.
        String bBefore = snapshot(b) + ledger(b);
        assertEquals(200, send(a, APPROVER, key(), "/api/demo/reset", "{\"generation\":1}").status());
        assertEquals(bBefore, snapshot(b) + ledger(b));
        assertEquals(idleBefore, snapshot(idle) + ledger(idle));
        assertEquals(1, count("SELECT count(*) FROM processing_job WHERE session_id = ?::uuid", b));
    }

    /** Both perspectives of a session, stripped of ids and timestamps; due dates become day offsets. */
    private String snapshot(String s) throws Exception {
        StringBuilder out = new StringBuilder();
        for (String role : List.of(APPROVER, PREPARER)) {
            JsonNode ws = workspace(s, role);
            java.time.LocalDate today = java.time.LocalDate.parse(ws.get("businessDate").asText());
            List<String> payments = new ArrayList<>();
            ws.get("payments").forEach(p -> payments.add(normalize(p, today)));
            java.util.Collections.sort(payments);
            out.append(role).append(payments).append(normalize(ws.path("approverSummary"), today))
                    .append(normalize(ws.path("statusCounts"), today)).append(normalize(ws.path("demo"), today));
        }
        return out.toString();
    }

    private static final java.util.Set<String> VOLATILE = java.util.Set.of("paymentId", "reference",
            "currentRevisionId", "revisionId", "createdAt", "lastActivityAt", "sessionGeneration");

    private static String normalize(JsonNode n, java.time.LocalDate today) {
        if (n.isObject()) {
            List<String> parts = new ArrayList<>();
            n.fields().forEachRemaining(e -> {
                if (VOLATILE.contains(e.getKey())) {
                    return;
                }
                String value = "dueDate".equals(e.getKey()) && e.getValue().isTextual()
                        ? "T" + java.time.temporal.ChronoUnit.DAYS.between(today,
                                java.time.LocalDate.parse(e.getValue().asText()))
                        : normalize(e.getValue(), today);
                parts.add(e.getKey() + "=" + value);
            });
            java.util.Collections.sort(parts);
            return parts.toString();
        }
        if (n.isArray()) {
            List<String> items = new ArrayList<>();
            n.forEach(i -> items.add(normalize(i, today)));
            return items.toString();
        }
        return n.isNumber() ? n.decimalValue().stripTrailingZeros().toPlainString() : n.asText();
    }

    private String ledger(String s) {
        return jdbc.queryForList("SELECT entry_type || ':' || amount FROM ledger_entry WHERE session_id = ?::uuid "
                + "ORDER BY entry_type, amount", String.class, s).toString()
                + jdbc.queryForList("SELECT status || ':' || outcome FROM processing_job WHERE session_id = ?::uuid "
                + "ORDER BY 1", String.class, s);
    }

    // ------------------------------------------------------------------ helpers

    private Instant activity(String s) {
        Timestamp t = jdbc.queryForObject("SELECT last_activity_at FROM demo_session WHERE id = ?::uuid",
                Timestamp.class, s);
        return t.toInstant().atOffset(ZoneOffset.UTC).toInstant();
    }

    private Payment pending(String vendorCode) throws Exception {
        return pendingIn(session, vendorCode);
    }

    private Payment pendingIn(String s, String vendorCode) throws Exception {
        for (JsonNode p : workspace(s, APPROVER).get("payments")) {
            if (vendorCode.equals(p.get("vendorCode").asText()) && "PENDING_APPROVAL".equals(p.get("status").asText())) {
                return new Payment(p.get("paymentId").asLong(), p.get("currentRevisionId").asLong());
            }
        }
        throw new AssertionError("no pending " + vendorCode);
    }

    private Response approve(String s, Payment p, Integer generation) throws Exception {
        return send(s, APPROVER, key(), "/api/payments/" + p.id + "/review", approveBody(p, generation));
    }

    private static String approveBody(Payment p, Integer generation) {
        return "{\"action\":\"APPROVE\",\"revisionId\":" + p.revisionId
                + (generation == null ? "" : ",\"generation\":" + generation) + "}";
    }

    private Response verify(Payment p, Integer generation) throws Exception {
        return send(session, APPROVER, key(), "/api/payments/" + p.id + "/verify",
                generation == null ? "{}" : "{\"generation\":" + generation + "}");
    }

    private Response setMode(String s, String mode, Integer generation) throws Exception {
        return send(s, APPROVER, key(), "/api/demo/outcome-control", "{\"mode\":\"" + mode + "\""
                + (generation == null ? "" : ",\"generation\":" + generation) + "}");
    }

    /** Sends the body as given when it carries a generation, else with the session's current one. */
    private Response send(String s, String perspective, String key, String path, String body) throws Exception {
        return sendRaw(s, perspective, key, path, GenerationSupport.withGeneration(jdbc, s, body));
    }
    /** Sends the body exactly as given (used to exercise a missing or invalid generation). */
    private Response sendRaw(String s, String perspective, String key, String path, String body) throws Exception {
        MvcResult r = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .cookie(new Cookie("relay_session", s)).header("X-Relay-Perspective", perspective)
                .header("Idempotency-Key", key).content(body)).andReturn();
        return new Response(r.getResponse().getStatus(), JSON.readTree(r.getResponse().getContentAsString()));
    }

    private JsonNode workspace(String perspective) throws Exception {
        return workspace(session, perspective);
    }

    private JsonNode workspace(String s, String perspective) throws Exception {
        MvcResult r = mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session", s))
                .header("X-Relay-Perspective", perspective)).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    private BigDecimal available() throws Exception {
        return workspace(APPROVER).at("/approverSummary/availableBalance").decimalValue();
    }

    private String historyKinds(Payment p, String perspective) throws Exception {
        for (JsonNode payment : workspace(perspective).get("payments")) {
            if (payment.get("paymentId").asLong() == p.id) {
                return payment.get("history").toString();
            }
        }
        throw new AssertionError("payment not found");
    }

    private String status(Payment p) {
        return jdbc.queryForObject("SELECT status FROM payment_request WHERE id = ?", String.class, p.id);
    }

    private String jobStatus(Payment p) {
        return jdbc.queryForObject("SELECT status FROM processing_job WHERE payment_id = ?", String.class, p.id);
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static <T> List<T> raceAll(List<Callable<T>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch ready = new CountDownLatch(calls.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> call : calls) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.call();
                }));
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS));
            go.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) {
                out.add(f.get(60, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }
}
