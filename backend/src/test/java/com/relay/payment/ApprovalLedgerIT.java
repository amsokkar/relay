package com.relay.payment;

import com.relay.GenerationSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.ledger.LedgerRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Task 2.1-2.3 integration tests against PostgreSQL 16 with Flyway: ledger-derived balance,
 * approval reservation, insufficient-funds declines and their replay, deposit exactly-once,
 * stale revision and workspace generation, and concurrent approvals (Requirements 5.1-5.3, 6.1-6.9,
 * 9.3-9.4, 4.2-4.4). Sessions are built through JDBC with the real seeded money figures; payments
 * come from the real submit endpoint. Settlement is simulated through the ledger repository
 * because the scheduler arrives in Increment 3.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ApprovalLedgerIT {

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
    LedgerRepository ledger;

    private record Payment(long id, long revisionId) {
    }

    private record Response(int status, JsonNode body) {
        String code() {
            return body.path("code").asText();
        }
    }

    // ------------------------------------------------------------------ (a) fixed regression

    @Test
    void wireApprovalDeductsTotalCommitmentOnceAndSettlementOrReleaseBehavesAsDefined() throws Exception {
        String s = newSession();
        Payment pacific = submit(s, "PACIFIC_EQUIPMENT", "REG-1", "50000.00", "WIRE");
        assertMoney("85000.00", availableFromApi(s));
        assertEquals(200, approve(s, key(), pacific, null).status());
        assertMoney("34975.00", availableFromApi(s));
        assertMoney("34975.00", reference(s));

        ledger.settle(UUID.fromString(s), pacific.id);
        assertMoney("34975.00", availableFromApi(s));
        assertMoney("34975.00", reference(s));
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? AND entry_type = 'SETTLEMENT'",
                pacific.id));

        // A released reservation returns exactly its funds; settlement and release are exclusive.
        Payment coastal = submit(s, "COASTAL_LOGISTICS", "REG-2", "30000.00", "ACH");
        assertEquals(200, approve(s, key(), coastal, null).status());
        assertMoney("4974.50", availableFromApi(s));
        ledger.release(UUID.fromString(s), coastal.id);
        assertMoney("34975.00", availableFromApi(s));
        assertMoney("34975.00", reference(s));
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> ledger.settle(UUID.fromString(s), coastal.id));
    }

    // ------------------------------------------------------------------ (b) atomic reserve

    @Test
    void approvalReservesAmountPlusFeeWithPendingJobAndProcessingStatus() throws Exception {
        String s = newSession();
        Payment p = submit(s, "PACIFIC_EQUIPMENT", "ATOM-1", "50000.00", "WIRE");
        Response r = approve(s, key(), p, null);
        assertEquals(200, r.status(), r.body().toString());
        assertEquals("PROCESSING", r.body().get("status").asText());
        assertEquals("APPROVED", r.body().get("outcomeCode").asText());
        assertEquals("PROCESSING", statusOf(p.id));

        Map<String, Object> reservation = jdbc.queryForMap(
                "SELECT amount FROM ledger_entry WHERE payment_id = ? AND entry_type = 'RESERVATION'", p.id);
        assertMoney("50025.00", (BigDecimal) reservation.get("amount"));
        Map<String, Object> job = jdbc.queryForMap("SELECT status, outcome, resolution, rail, generation, "
                + "ready_at > now() + interval '1 second' AND ready_at < now() + interval '4 seconds' AS timed "
                + "FROM processing_job WHERE payment_id = ?", p.id);
        assertEquals("PENDING", job.get("status"));
        assertEquals("SUCCESS", job.get("outcome"));
        assertEquals(null, job.get("resolution"));
        assertEquals("WIRE", job.get("rail"));
        assertEquals(1, ((Number) job.get("generation")).intValue());
        assertEquals(true, job.get("timed"), "wire job is ready about three seconds after approval");
        Map<String, Object> event = jdbc.queryForMap(
                "SELECT actor_role, detail_json->>'reservedAmount' AS reserved FROM history_event "
                        + "WHERE payment_id = ? AND kind = 'APPROVED'", p.id);
        assertEquals("APPROVER", event.get("actor_role"));
        assertEquals("50025.00", event.get("reserved"));

        // The Preparer sees the lifecycle kind only, without detail.
        JsonNode prep = payment(workspace(s, PREPARER), p.id);
        assertEquals("PROCESSING", prep.get("status").asText());
        JsonNode approved = prep.get("history").get(prep.get("history").size() - 1);
        assertEquals("APPROVED", approved.get("kind").asText());
        assertFalse(approved.has("detail"));
    }

    // ------------------------------------------------------------------ (c) insufficient funds

    @Test
    void insufficientFundsLeavesThePaymentPendingWithAnApproverOnlyTraceAndNoMoneyRows() throws Exception {
        String s = newSession();
        Payment first = submit(s, "PACIFIC_EQUIPMENT", "FUND-1", "50000.00", "WIRE");
        Payment big = submit(s, "HARBOR_CONCRETE", "FUND-2", "40000.00", "ACH");
        assertEquals(200, approve(s, key(), first, null).status());
        long ledgerBefore = count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid", s);

        String k = key();
        Response declined = approve(s, k, big, null);
        assertEquals(409, declined.status());
        assertEquals("INSUFFICIENT_FUNDS", declined.code());
        JsonNode details = declined.body().get("details");
        assertEquals("34975.00", details.get("availableBalance").asText());
        assertEquals("40000.50", details.get("totalCommitment").asText());
        assertEquals("5025.50", details.get("shortfall").asText());
        assertEquals("PENDING_APPROVAL", statusOf(big.id));
        assertEquals(ledgerBefore, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid", s));
        assertEquals(0, count("SELECT count(*) FROM processing_job WHERE payment_id = ?", big.id));
        assertEquals("APPROVER", jdbc.queryForObject("SELECT actor_role FROM history_event "
                + "WHERE payment_id = ? AND kind = 'APPROVAL_DECLINED_FUNDS'", String.class, big.id));

        List<String> approverKinds = kinds(payment(workspace(s, APPROVER), big.id));
        assertTrue(approverKinds.contains("APPROVAL_DECLINED_FUNDS"), approverKinds.toString());

        // The Preparer's whole workspace carries no trace of the decline or any financial field.
        JsonNode prepWorkspace = workspace(s, PREPARER);
        JsonNode prep = payment(prepWorkspace, big.id);
        assertEquals("PENDING_APPROVAL", prep.get("status").asText());
        assertEquals(List.of("SUBMITTED"), kinds(prep));
        String lower = prepWorkspace.toString().toLowerCase();
        for (String token : List.of("approversummary", "expectedinflow", "ledger", "reservation", "balance",
                "shortfall", "surplus", "fundinggap", "affordable", "projected", "insufficient", "democontrols",
                "demo", "declined")) {
            assertFalse(lower.contains(token), "forbidden token in Preparer payload: " + token);
        }

        // Authorization precedes the claim, on first execution and on replay: nothing stored, no leak.
        Response preparerFirst = send(s, PREPARER, key(), "/api/payments/" + big.id + "/review", approveBody(big, null));
        assertEquals(403, preparerFirst.status());
        Response preparerReplay = send(s, PREPARER, k, "/api/payments/" + big.id + "/review", approveBody(big, null));
        assertEquals(403, preparerReplay.status());
        assertEquals("FORBIDDEN_ROLE", preparerReplay.code());
        assertFalse(preparerReplay.body().toString().contains("INSUFFICIENT"));
    }

    // ------------------------------------------------------------------ (d) concurrency

    @RepeatedTest(3)
    void collectivelyUnaffordableApprovalsReserveExactlyOne() throws Exception {
        String s = newSession();
        Payment a = submit(s, "PACIFIC_EQUIPMENT", "RACE-A", "50000.00", "WIRE");   // 50025.00
        Payment b = submit(s, "HARBOR_CONCRETE", "RACE-B", "40000.00", "ACH");      // 40000.50
        List<Response> out = race(() -> approve(s, key(), a, null), () -> approve(s, key(), b, null));
        assertEquals(List.of(200, 409), out.stream().map(Response::status).sorted().toList());
        assertEquals("INSUFFICIENT_FUNDS", out.stream().filter(r -> r.status() == 409).findFirst().orElseThrow().code());
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'RESERVATION'", s));
        assertEquals(1, count("SELECT count(*) FROM processing_job WHERE session_id = ?::uuid", s));
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid AND status = 'PROCESSING'", s));
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid AND status = 'PENDING_APPROVAL'", s));
        assertEquals(0, availableFromApi(s).signum() < 0 ? 1 : 0, "balance never goes negative");
        assertMoney(reference(s).toPlainString(), availableFromApi(s));
    }

    @RepeatedTest(3)
    void jointlyAffordableApprovalsBothSucceed() throws Exception {
        String s = newSession();
        Payment a = submit(s, "COASTAL_LOGISTICS", "OK-A", "30000.00", "ACH");        // 30000.50
        Payment b = submit(s, "WEST_COAST_MATERIALS", "OK-B", "12500.00", "WIRE");    // 12525.00
        List<Response> out = race(() -> approve(s, key(), a, null), () -> approve(s, key(), b, null));
        assertEquals(List.of(200, 200), out.stream().map(Response::status).toList());
        assertEquals(2, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'RESERVATION'", s));
        assertMoney("42474.50", availableFromApi(s));
    }

    // ------------------------------------------------------------------ (e) lost-decline replay

    @Test
    void replayedDeclineStaysDeclinedAfterTheDepositAndANewKeyIsRequired() throws Exception {
        String s = newSession();
        Payment big = submit(s, "HARBOR_CONCRETE", "LOST-1", "90000.00", "ACH");   // 90000.50 > 85000
        String k = key();
        Response declined = approve(s, k, big, null);
        assertEquals("INSUFFICIENT_FUNDS", declined.code());
        assertEquals(200, deposit(s, APPROVER, key(), null).status());   // 125000.00 now covers it

        Response replay = approve(s, k, big, null);
        assertEquals(409, replay.status());
        assertEquals("INSUFFICIENT_FUNDS", replay.code());
        assertTrue(replay.body().get("replayed").asBoolean());
        assertEquals("PENDING_APPROVAL", replay.body().get("current").get("status").asText());
        assertEquals(declined.body().get("details"), replay.body().get("details"), "stored decline returned verbatim");
        assertEquals("PENDING_APPROVAL", statusOf(big.id));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ?", big.id));

        Response fresh = approve(s, key(), big, null);
        assertEquals(200, fresh.status(), fresh.body().toString());
        assertEquals("PROCESSING", statusOf(big.id));
        assertMoney("34999.50", availableFromApi(s));

        // Same key reused for a different target or a different kind is a conflict that executes nothing.
        Payment other = submit(s, "UNION_SUPPLY", "LOST-2", "100.00", "ACH");
        assertEquals("IDEMPOTENCY_CONFLICT", approve(s, k, other, null).code());
        assertEquals("IDEMPOTENCY_CONFLICT", deposit(s, APPROVER, k, null).code());
        assertEquals("PENDING_APPROVAL", statusOf(other.id));
    }

    // ------------------------------------------------------------------ (f) deposit

    @Test
    void depositPostsOnceAndReplaysWithoutReposting() throws Exception {
        String s = newSession();
        String k = key();
        Response first = deposit(s, APPROVER, k, null);
        assertEquals(200, first.status(), first.body().toString());
        assertEquals("DEPOSIT_POSTED", first.body().get("outcomeCode").asText());
        assertTrue(first.body().get("posted").asBoolean());
        assertMoney("125000.00", first.body().get("approverSummary").get("availableBalance").decimalValue());

        Response again = deposit(s, APPROVER, key(), null);
        assertEquals(200, again.status());
        assertEquals("DEPOSIT_ALREADY_POSTED", again.body().get("outcomeCode").asText());
        Response replay = deposit(s, APPROVER, k, null);
        assertTrue(replay.body().get("replayed").asBoolean());
        assertEquals("DEPOSIT_POSTED", replay.body().get("outcomeCode").asText());
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'INFLOW_POSTED'", s));
        assertMoney("125000.00", availableFromApi(s));
    }

    @Test
    void concurrentDepositTriggersPostTheInflowExactlyOnce() throws Exception {
        String s = newSession();
        List<Callable<Response>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            calls.add(() -> deposit(s, APPROVER, key(), null));
        }
        List<Response> out = raceAll(calls);
        assertTrue(out.stream().allMatch(r -> r.status() == 200), out.toString());
        assertEquals(1, out.stream().filter(r -> "DEPOSIT_POSTED".equals(r.body().get("outcomeCode").asText())).count());
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'INFLOW_POSTED'", s));
        assertMoney("125000.00", availableFromApi(s));
    }

    @Test
    void preparerDepositIsForbiddenBeforeAnyClaimOnFirstExecutionAndReplay() throws Exception {
        String s = newSession();
        String k = key();
        Response denied = deposit(s, PREPARER, k, null);
        assertEquals(403, denied.status());
        assertEquals("FORBIDDEN_ROLE", denied.code());
        assertEquals(0, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", s));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type = 'INFLOW_POSTED'", s));

        assertEquals(200, deposit(s, APPROVER, k, null).status());
        Response replayAsPreparer = deposit(s, PREPARER, k, null);
        assertEquals(403, replayAsPreparer.status());
        assertFalse(replayAsPreparer.body().has("approverSummary"));
    }

    // ------------------------------------------------------------------ summary figures

    @Test
    void approverSummaryReportsLedgerDerivedFundingFiguresAndProjections() throws Exception {
        String s = newSession();
        Payment pacific = submit(s, "PACIFIC_EQUIPMENT", "SUM-1", "50000.00", "WIRE");
        submit(s, "WEST_COAST_MATERIALS", "SUM-2", "12500.00", "WIRE");
        submit(s, "COASTAL_LOGISTICS", "SUM-3", "30000.00", "ACH");
        JsonNode sum = workspace(s, APPROVER).get("approverSummary");
        assertMoney("85000.00", sum.get("availableBalance").decimalValue());
        assertMoney("92550.50", sum.get("pendingObligationsTotal").decimalValue());
        assertEquals(3, sum.get("pendingCount").asInt());
        assertMoney("7550.50", sum.get("shortfall").decimalValue());
        assertMoney("0.00", sum.get("surplus").decimalValue());
        assertMoney("40000.00", sum.get("expectedInflow").get("amount").decimalValue());
        assertFalse(sum.get("expectedInflow").get("posted").asBoolean());
        JsonNode p = payment(workspace(s, APPROVER), pacific.id);
        assertMoney("34975.00", p.get("projectedAvailableBalance").decimalValue());
        assertTrue(p.get("affordable").asBoolean());

        assertEquals(200, deposit(s, APPROVER, key(), null).status());
        sum = workspace(s, APPROVER).get("approverSummary");
        assertMoney("125000.00", sum.get("availableBalance").decimalValue());
        assertMoney("0.00", sum.get("shortfall").decimalValue());
        assertMoney("32449.50", sum.get("surplus").decimalValue());
        assertTrue(sum.get("expectedInflow").get("posted").asBoolean());
    }

    // ------------------------------------------------------------------ (g) stale revision

    @Test
    void approvingASupersededRevisionIsStaleAndMutatesNothing() throws Exception {
        String s = newSession();
        Payment p = submit(s, "SUMMIT_ELECTRICAL", "STALE-1", "500.00", "ACH");
        assertEquals(200, send(s, APPROVER, key(), "/api/payments/" + p.id + "/review",
                "{\"action\":\"REQUEST_CHANGES\",\"reason\":\"Fix\",\"revisionId\":" + p.revisionId + "}").status());
        ObjectNode draft = (ObjectNode) JSON.readTree(draftBody("SUMMIT_ELECTRICAL", "STALE-1", "500.00", "ACH"));
        draft.put("baseRevisionId", p.revisionId);
        Response revised = send(s, PREPARER, key(), "/api/payments/" + p.id + "/revisions", draft.toString());
        assertEquals(200, revised.status(), revised.body().toString());
        long history = count("SELECT count(*) FROM history_event WHERE payment_id = ?", p.id);

        Response stale = approve(s, key(), p, null);
        assertEquals(409, stale.status());
        assertEquals("STALE_REVISION", stale.code());
        assertEquals("PENDING_APPROVAL", statusOf(p.id));
        assertEquals(history, count("SELECT count(*) FROM history_event WHERE payment_id = ?", p.id));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ?", p.id));
        assertEquals(0, count("SELECT count(*) FROM processing_job WHERE payment_id = ?", p.id));
    }

    // ------------------------------------------------------------------ (h) stale generation

    @Test
    void commandsFromAnEarlierWorkspaceGenerationMutateNothing() throws Exception {
        String s = newSession();
        Payment p = submit(s, "SUMMIT_ELECTRICAL", "GEN-1", "500.00", "ACH");
        jdbc.update("UPDATE demo_session SET generation = 2 WHERE id = ?::uuid", s);

        String k = key();
        Response approve = approve(s, k, p, 1);
        assertEquals(409, approve.status());
        assertEquals("STALE_WORKSPACE", approve.code());
        Response deposit = deposit(s, APPROVER, key(), 1);
        assertEquals("STALE_WORKSPACE", deposit.code());
        Response withdraw = send(s, PREPARER, key(), "/api/payments/" + p.id + "/withdraw",
                "{\"revisionId\":" + p.revisionId + ",\"generation\":1}");
        assertEquals("STALE_WORKSPACE", withdraw.code());
        assertEquals("PENDING_APPROVAL", statusOf(p.id));
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid AND entry_type <> 'OPENING'", s));
        assertEquals(0, count("SELECT count(*) FROM processing_job WHERE session_id = ?::uuid", s));

        // The decline is a stored outcome: an identical retry (same generation field) replays it.
        Response retry = approve(s, k, p, 1);
        assertEquals("STALE_WORKSPACE", retry.code());
        assertTrue(retry.body().get("replayed").asBoolean());

        // The current generation is accepted.
        assertEquals(200, approve(s, key(), p, 2).status());
        assertEquals(2, jdbc.queryForObject("SELECT generation FROM processing_job WHERE payment_id = ?", Integer.class, p.id));
    }

    // ------------------------------------------------------------------ (i) withdraw vs approve

    @RepeatedTest(5)
    void withdrawAndApproveRacingOnOnePaymentHaveExactlyOneWinnerAndTheLedgerMatches() throws Exception {
        String s = newSession();
        Payment p = submit(s, "PACIFIC_EQUIPMENT", "WR-" + UUID.randomUUID(), "1000.00", "ACH");
        List<Response> out = race(() -> approve(s, key(), p, null),
                () -> send(s, PREPARER, key(), "/api/payments/" + p.id + "/withdraw", "{\"revisionId\":" + p.revisionId + "}"));
        assertEquals(List.of(200, 409), out.stream().map(Response::status).sorted().toList());
        assertEquals("INVALID_TRANSITION", out.stream().filter(r -> r.status() == 409).findFirst().orElseThrow().code());
        boolean approved = out.get(0).status() == 200;
        assertEquals(approved ? "PROCESSING" : "WITHDRAWN", statusOf(p.id));
        assertEquals(approved ? 1 : 0, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ?", p.id));
        assertEquals(approved ? 1 : 0, count("SELECT count(*) FROM processing_job WHERE payment_id = ?", p.id));
        assertMoney(approved ? "83999.50" : "85000.00", availableFromApi(s));
    }

    // ------------------------------------------------------------------ helpers

    private static String approveBody(Payment p, Integer generation) {
        ObjectNode n = JSON.createObjectNode();
        n.put("action", "APPROVE").put("revisionId", p.revisionId);
        if (generation != null) {
            n.put("generation", generation);
        }
        return n.toString();
    }

    // ------------------------------------------------------------------ Task 2.5 gap coverage
    /** Property 12: a replayed APPROVED returns the stored outcome after the payment moved on; nothing re-reserves or regresses. */
    @Test
    void replayedApprovalAfterSettlementAndCompletionReturnsStoredOutcomeWithoutRegressing() throws Exception {
        String s = newSession();
        Payment p = submit(s, "PACIFIC_EQUIPMENT", "REPLAY-1", "50000.00", "WIRE");
        String k = key();
        assertEquals(200, approve(s, k, p, null).status());
        ledger.settle(UUID.fromString(s), p.id);
        jdbc.update("UPDATE payment_request SET status = 'COMPLETED' WHERE id = ?", p.id);
        Response replay = approve(s, k, p, null);
        assertEquals(200, replay.status(), replay.body().toString());
        assertTrue(replay.body().get("replayed").asBoolean());
        assertEquals("APPROVED", replay.body().get("outcomeCode").asText());
        assertEquals("COMPLETED", statusOf(p.id), "replay must not regress the status");
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ? AND entry_type = 'RESERVATION'", p.id));
        assertEquals(1, count("SELECT count(*) FROM processing_job WHERE payment_id = ?", p.id));
        assertMoney("34975.00", availableFromApi(s));
        assertMoney("34975.00", reference(s));
    }

    /** Property 8: the Preparer payload carries no financial or demo field after approval, decline and deposit. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"APPROVED", "DECLINED", "DECLINED_THEN_DEPOSITED", "DEPOSITED_THEN_APPROVED"})
    void preparerPayloadStaysFreeOfFinancialFieldsInEveryMoneyState(String state) throws Exception {
        String s = newSession();
        Payment p = submit(s, "HARBOR_CONCRETE", "SCAN-" + Math.abs(state.hashCode()), "90000.00", "ACH");
        switch (state) {
            case "APPROVED" -> {
                Payment small = submit(s, "UNION_SUPPLY", "SCAN-S", "100.00", "ACH");
                assertEquals(200, approve(s, key(), small, null).status());
            }
            case "DECLINED" -> assertEquals("INSUFFICIENT_FUNDS", approve(s, key(), p, null).code());
            case "DECLINED_THEN_DEPOSITED" -> {
                assertEquals("INSUFFICIENT_FUNDS", approve(s, key(), p, null).code());
                assertEquals(200, deposit(s, APPROVER, key(), null).status());
            }
            default -> {
                assertEquals(200, deposit(s, APPROVER, key(), null).status());
                assertEquals(200, approve(s, key(), p, null).status());
            }
        }
        String lower = workspace(s, PREPARER).toString().toLowerCase();
        for (String token : List.of("approversummary", "expectedinflow", "ledger", "reservation", "balance",
                "shortfall", "surplus", "fundinggap", "affordable", "projected", "insufficient", "democontrols",
                "demo", "declined", "reserved")) {
            assertFalse(lower.contains(token), state + ": forbidden token in Preparer payload: " + token);
        }
    }

    private Response approve(String s, String key, Payment p, Integer generation) throws Exception {
        return send(s, APPROVER, key, "/api/payments/" + p.id + "/review", approveBody(p, generation));
    }

    private Response deposit(String s, String perspective, String key, Integer generation) throws Exception {
        return send(s, perspective, key, "/api/demo/deposit", generation == null ? "{}" : "{\"generation\":" + generation + "}");
    }

    private Response send(String session, String perspective, String key, String path, String body) throws Exception {
        MvcResult r = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                .cookie(new Cookie("relay_session", session)).header("X-Relay-Perspective", perspective)
                .header("Idempotency-Key", key).content(GenerationSupport.withGeneration(jdbc, session, body))).andReturn();
        return new Response(r.getResponse().getStatus(), JSON.readTree(r.getResponse().getContentAsString()));
    }

    private JsonNode workspace(String session, String perspective) throws Exception {
        MvcResult r = mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session", session))
                .header("X-Relay-Perspective", perspective)).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    private static JsonNode payment(JsonNode workspace, long id) {
        for (JsonNode p : workspace.get("payments")) {
            if (p.get("paymentId").asLong() == id) {
                return p;
            }
        }
        throw new AssertionError("payment " + id + " not in workspace");
    }

    private static List<String> kinds(JsonNode payment) {
        List<String> kinds = new ArrayList<>();
        payment.get("history").forEach(h -> kinds.add(h.get("kind").asText()));
        return kinds;
    }

    private BigDecimal availableFromApi(String s) throws Exception {
        return workspace(s, APPROVER).get("approverSummary").get("availableBalance").decimalValue();
    }

    /** Reference fold over the raw entries: independent of the SQL derivation under test. */
    private BigDecimal reference(String s) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT entry_type, payment_id, amount FROM ledger_entry WHERE session_id = ?::uuid ORDER BY id", s);
        java.util.Set<Object> finalized = new java.util.HashSet<>();
        rows.stream().filter(r -> List.of("SETTLEMENT", "RELEASE").contains(r.get("entry_type")))
                .forEach(r -> finalized.add(r.get("payment_id")));
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> r : rows) {
            BigDecimal amount = (BigDecimal) r.get("amount");
            switch ((String) r.get("entry_type")) {
                case "OPENING", "INFLOW_POSTED" -> total = total.add(amount);
                case "SETTLEMENT" -> total = total.subtract(amount);
                case "RESERVATION" -> {
                    if (!finalized.contains(r.get("payment_id"))) {
                        total = total.subtract(amount);
                    }
                }
                default -> { }
            }
        }
        return total;
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    private String statusOf(long paymentId) {
        return jdbc.queryForObject("SELECT status FROM payment_request WHERE id = ?", String.class, paymentId);
    }

    private Payment submit(String session, String vendor, String invoice, String amount, String rail) throws Exception {
        Response r = send(session, PREPARER, key(), "/api/payments", draftBody(vendor, invoice, amount, rail));
        assertEquals(200, r.status(), r.body().toString());
        return new Payment(r.body().get("paymentId").asLong(), r.body().get("revisionId").asLong());
    }

    private static String draftBody(String vendor, String invoice, String amount, String rail) {
        ObjectNode n = JSON.createObjectNode();
        n.put("vendorCode", vendor).put("invoiceNumber", invoice).put("amount", amount).put("rail", rail)
                .put("dueDate", "2030-01-15");
        return n.toString();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    /** A session with the seeded money: $85,000 opening entry and an unposted $40,000 expected inflow. */
    private String newSession() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO demo_session (id, last_activity_at) VALUES (?, now())", id);
        jdbc.update("INSERT INTO cash_position (session_id) VALUES (?)", id);
        jdbc.update("INSERT INTO ledger_entry (session_id, entry_type, amount) VALUES (?, 'OPENING', 85000.00)", id);
        jdbc.update("INSERT INTO expected_inflow (session_id, amount) VALUES (?, 40000.00)", id);
        return id.toString();
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    @SafeVarargs
    private List<Response> race(Callable<Response>... calls) throws Exception {
        return raceAll(List.of(calls));
    }

    private List<Response> raceAll(List<Callable<Response>> calls) throws Exception {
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
            assertTrue(ready.await(30, TimeUnit.SECONDS));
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
}
