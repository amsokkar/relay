package com.relay.payment;

import com.relay.GenerationSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.demo.DemoSessionService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Task 1.8 integration tests for Properties 3, 4, 6 and 7 against PostgreSQL 16 (Flyway V1-V3).
 * Every scenario goes through the real controllers; assertions read state back through JDBC.
 *
 * <ul>
 *   <li>Property 3: duplicate matching is scoped to vendor + session, excludes the submitting
 *       payment through {@code excludePaymentId}, never matches superseded revisions, and
 *       matches regardless of status (parameterized).</li>
 *   <li>Property 4: repeated same-key submissions create one payment; distinct keys with
 *       byte-identical drafts create distinct payments (parameterized; simultaneous same-key calls
 *       are covered in {@link IdempotencyConcurrencyIT}).</li>
 *   <li>Property 6: revision numbers increase strictly across generated resubmission sequences,
 *       prior revisions are immutable and retrievable, exactly one is current, and withdrawal
 *       leaves the ledger rows identical.</li>
 *   <li>Property 7: a decision bound to any non-current revision fails with STALE_REVISION and
 *       leaves the payment row, revision pointer, revisions, history and ledger byte-identical.
 *       Chosen as a parameterized integration test rather than jqwik: each case needs real HTTP
 *       round trips and a database, and the interesting dimension (how many superseded revisions,
 *       which one is replayed, which command) is small and enumerable, so the matrix is exhaustive,
 *       fast and deterministic.</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
class Increment1InvariantsIT {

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
    DemoSessionService demoSessions;

    // ================================================================== Property 3

    @ParameterizedTest(name = "candidate \"{0}\" against stored \"Inv-007\" -> {1} match(es)")
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "inv-007|1", "INV-007|1", "'  Inv-007  '|1", "iNv-007|1",
            "INV-07|0", "INV-0007|0", "INV007|0", "INV-007.|0", "INV_007|0", "0INV-007|0", "INV-007 A|0", "INV-00 7|0"})
    void matchingFollowsTrimAndCaseFoldWhilePreservingZerosAndPunctuation(String candidate, int expected) throws Exception {
        String s = newSession();
        submitOk(s, "UNION_SUPPLY", "Inv-007");
        assertEquals(expected, warnings(s, "UNION_SUPPLY", candidate, null).size(), candidate);
    }

    @Test
    void tabAndNewlinePaddingIsTrimmedBeforeMatching() throws Exception {
        String s = newSession();
        long id = submitOk(s, "UNION_SUPPLY", "Inv-007");
        assertEquals(Set.of(id), paymentIds(warnings(s, "UNION_SUPPLY", "\tINV-007\n", null)));
    }

    @ParameterizedTest(name = "vendorSame={0}, sessionSame={1} -> match={2}")
    @CsvSource({"true,true,true", "false,true,false", "true,false,false", "false,false,false"})
    void matchingIsScopedToTheSameVendorAndTheSameSession(boolean sameVendor, boolean sameSession, boolean expected)
            throws Exception {
        String home = newSession();
        String other = newSession();
        submitOk(home, "CANYON_STEEL", "SCOPE-9");
        String candidateSession = sameSession ? home : other;
        String candidateVendor = sameVendor ? "CANYON_STEEL" : "ATLAS_CRANE";
        assertEquals(expected ? 1 : 0, warnings(candidateSession, candidateVendor, "SCOPE-9", null).size());
    }

    @ParameterizedTest(name = "stored status {0} still matches")
    @ValueSource(strings = {"PENDING_APPROVAL", "CHANGES_REQUESTED", "PROCESSING", "UNCERTAIN", "COMPLETED",
            "FAILED", "REJECTED", "WITHDRAWN"})
    void matchingIgnoresTheStatusOfTheStoredPayment(String status) throws Exception {
        String s = newSession();
        long id = submitOk(s, "MESA_SURVEYING", "ST-1");
        jdbc.update("UPDATE payment_request SET status = ? WHERE id = ?", status, id);
        JsonNode w = warnings(s, "MESA_SURVEYING", "st-1", null);
        assertEquals(1, w.size());
        assertEquals(status, w.get(0).get("status").asText());
        assertEquals(id, w.get(0).get("paymentId").asLong());
    }

    @ParameterizedTest(name = "{0} revision(s): own payment is excluded, others are not")
    @ValueSource(ints = {1, 2, 3, 4})
    void excludePaymentIdSuppressesOnlyTheSubmittingPaymentAcrossItsRevisions(int revisions) throws Exception {
        String s = newSession();
        Payment own = submit(s, "HARBOR_CONCRETE", "OWN-1");
        List<String> invoices = new ArrayList<>(List.of("OWN-1"));
        for (int n = 2; n <= revisions; n++) {
            String invoice = "OWN-" + n;
            own = correct(s, own, invoice, "100.00");
            invoices.add(invoice);
        }
        String currentInvoice = invoices.get(invoices.size() - 1);
        // A different payment of the same vendor that carries the same invoice as own's current revision.
        long other = submitOk(s, "HARBOR_CONCRETE", currentInvoice);

        // The editing flow (excludePaymentId = own) sees only the other payment.
        JsonNode excluded = warnings(s, "HARBOR_CONCRETE", currentInvoice, own.id);
        assertEquals(Set.of(other), paymentIds(excluded));
        // Without the exclusion the submitting payment's current revision matches itself too.
        assertEquals(Set.of(own.id, other), paymentIds(warnings(s, "HARBOR_CONCRETE", currentInvoice, null)));
        // Superseded revisions of own never match anything.
        for (String old : invoices.subList(0, invoices.size() - 1)) {
            assertEquals(Set.of(), paymentIds(warnings(s, "HARBOR_CONCRETE", old, null)), old);
        }
        // Excluding the other payment instead leaves own as the only match.
        assertEquals(Set.of(own.id), paymentIds(warnings(s, "HARBOR_CONCRETE", currentInvoice, other)));
    }

    // ================================================================== Property 4

    @ParameterizedTest(name = "{0} submissions with one key create one payment")
    @ValueSource(ints = {1, 2, 5, 12})
    void repeatedSubmissionsWithOneOperationKeyCreateExactlyOnePayment(int repeats) throws Exception {
        String s = newSession();
        String key = key();
        String body = draft("VISTA_PLUMBING", "P4-A", "321.00", "ACH", null);
        Set<Long> ids = new HashSet<>();
        int replays = 0;
        for (int i = 0; i < repeats; i++) {
            MvcResult r = submitWithKey(s, key, body);
            assertEquals(200, r.getResponse().getStatus());
            ids.add(json(r).get("paymentId").asLong());
            if (json(r).has("replayed") && json(r).get("replayed").asBoolean()) {
                replays++;
            }
        }
        assertEquals(1, ids.size());
        assertEquals(repeats - 1, replays, "only the first execution is an original");
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", s));
        assertEquals(1, count("SELECT count(*) FROM payment_revision WHERE session_id = ?::uuid", s));
        assertEquals(1, count("SELECT count(*) FROM history_event WHERE session_id = ?::uuid AND kind = 'SUBMITTED'", s));
        assertEquals(1, count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", s));
    }

    @ParameterizedTest(name = "{0} distinct keys, identical draft -> {0} distinct payments")
    @ValueSource(ints = {2, 3, 6})
    void distinctOperationKeysWithByteIdenticalDraftsCreateDistinctPayments(int copies) throws Exception {
        String s = newSession();
        String body = draft("VISTA_PLUMBING", "P4-B", "321.00", "ACH", "same");
        Set<Long> ids = new HashSet<>();
        for (int i = 0; i < copies; i++) {
            MvcResult r = submitWithKey(s, key(), body);
            assertEquals(200, r.getResponse().getStatus());
            assertTrue(!json(r).has("replayed") || !json(r).get("replayed").asBoolean());
            assertEquals(1, json(r).get("revisionNumber").asInt());
            ids.add(json(r).get("paymentId").asLong());
        }
        assertEquals(copies, ids.size());
        assertEquals(copies, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", s));
        assertEquals(copies, count("SELECT count(*) FROM history_event WHERE session_id = ?::uuid AND kind = 'SUBMITTED'", s));
        // Deliberate resubmission is never blocked and each copy reports the others as possible duplicates.
        assertEquals(copies, warnings(s, "VISTA_PLUMBING", "P4-B", null).size());
    }

    // ================================================================== Property 6

    @ParameterizedTest(name = "{0} correction cycles, seed {1}")
    @CsvSource({"1,11", "2,22", "3,33", "4,44", "6,66"})
    void revisionNumbersIncreaseStrictlyAndPriorRevisionsStayImmutableAndRetrievable(int cycles, long seed) throws Exception {
        String s = newSession();
        Random random = new Random(seed);
        Payment p = submit(s, "MISSION_GLASS", "P6-" + seed);
        List<Long> revisionIds = new ArrayList<>(List.of(p.revisionId));
        List<String> frozen = new ArrayList<>(List.of(revisionJson(p.revisionId)));
        List<String> amounts = new ArrayList<>(List.of("100.00"));
        for (int c = 0; c < cycles; c++) {
            String amount = BigDecimal.valueOf(1 + random.nextInt(900_000), 2).toPlainString();
            p = correct(s, p, "P6-" + seed, amount);
            assertEquals(c + 2, p.revisionNumber, "new revision number is previous + 1");
            revisionIds.add(p.revisionId);
            amounts.add(amount);
            frozen.add(revisionJson(p.revisionId));
            // Every earlier revision is byte-identical to the moment it was created.
            for (int i = 0; i < revisionIds.size(); i++) {
                assertEquals(frozen.get(i), revisionJson(revisionIds.get(i)), "revision " + (i + 1) + " mutated");
            }
        }
        List<Integer> numbers = jdbc.queryForList(
                "SELECT revision_number FROM payment_revision WHERE payment_id = ? ORDER BY id", Integer.class, p.id);
        for (int i = 0; i < numbers.size(); i++) {
            assertEquals(i + 1, numbers.get(i), "numbers are gapless and strictly increasing in insertion order");
        }
        assertEquals(cycles + 1, numbers.size());
        // Exactly one current revision, and it is the highest numbered one.
        assertEquals(1, count("SELECT count(*) FROM payment_revision r JOIN payment_request pr "
                + "ON pr.current_revision_id = r.id WHERE pr.id = ?", p.id));
        assertEquals(1, count("SELECT count(*) FROM payment_request pr JOIN payment_revision r ON r.id = pr.current_revision_id "
                + "WHERE pr.id = ? AND r.revision_number = (SELECT max(revision_number) FROM payment_revision WHERE payment_id = ?)",
                p.id, p.id));
        assertEquals(1, count("SELECT count(*) FROM payment_request WHERE session_id = ?::uuid", s), "one identity throughout");
        // Prior revisions remain retrievable through the workspace in revision order.
        for (String perspective : List.of(PREPARER, APPROVER)) {
            JsonNode payment = workspacePayment(s, perspective, p.id);
            JsonNode revisions = payment.get("revisions");
            assertEquals(cycles + 1, revisions.size());
            for (int i = 0; i < revisions.size(); i++) {
                assertEquals(i + 1, revisions.get(i).get("revisionNumber").asInt());
                assertEquals(revisionIds.get(i), revisions.get(i).get("revisionId").asLong());
                assertEquals(0, new BigDecimal(amounts.get(i)).compareTo(revisions.get(i).get("amount").decimalValue()));
            }
            assertEquals(p.revisionId, payment.get("currentRevisionId").asLong());
        }
        assertEquals(cycles, count("SELECT count(*) FROM history_event WHERE payment_id = ? AND kind = 'REVISED'", p.id));
    }

    @ParameterizedTest(name = "withdraw after {0} correction cycle(s) leaves the ledger untouched")
    @ValueSource(ints = {0, 1, 3})
    void withdrawalLeavesTheLedgerEntryMultisetIdentical(int cycles) throws Exception {
        // A real seeded session: it has an OPENING ledger entry, so the multiset is non-empty.
        String s = demoSessions.createSession().sessionId().toString();
        Long paymentId = jdbc.queryForObject("SELECT pr.id FROM payment_request pr WHERE pr.session_id = ?::uuid "
                + "AND pr.status = 'PENDING_APPROVAL' ORDER BY pr.id LIMIT 1", Long.class, s);
        Long revisionId = jdbc.queryForObject("SELECT current_revision_id FROM payment_request WHERE id = ?", Long.class, paymentId);
        Payment p = new Payment(paymentId, revisionId, 1);
        for (int c = 0; c < cycles; c++) {
            assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Fix " + c, p.revisionId).getResponse().getStatus());
            String vendor = jdbc.queryForObject("SELECT vendor_code FROM payment_revision WHERE id = ?", String.class, p.revisionId);
            String invoice = jdbc.queryForObject("SELECT invoice_number FROM payment_revision WHERE id = ?", String.class, p.revisionId);
            MvcResult r = command(s, PREPARER, key(), "/api/payments/" + p.id + "/revisions",
                    draftWithBase(vendor, invoice, "777.00", p.revisionId));
            assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
            p = new Payment(p.id, json(r).get("currentRevisionId").asLong(), json(r).get("revisionNumber").asInt());
        }
        String ledgerBefore = ledgerJson(s);
        assertEquals(1, count("SELECT count(*) FROM ledger_entry WHERE session_id = ?::uuid", s));
        MvcResult w = command(s, PREPARER, key(), "/api/payments/" + p.id + "/withdraw", "{\"revisionId\":" + p.revisionId + "}");
        assertEquals(200, w.getResponse().getStatus(), w.getResponse().getContentAsString());
        assertEquals("WITHDRAWN", json(w).get("status").asText());
        assertEquals(ledgerBefore, ledgerJson(s), "withdrawal creates, changes or deletes no ledger entry");
        assertEquals(0, count("SELECT count(*) FROM ledger_entry WHERE payment_id = ?", p.id));
        assertEquals(0, count("SELECT count(*) FROM processing_job WHERE session_id = ?::uuid", s));
    }

    // ================================================================== Property 7

    static Stream<org.junit.jupiter.params.provider.Arguments> staleDecisionMatrix() {
        List<org.junit.jupiter.params.provider.Arguments> out = new ArrayList<>();
        for (int revisions : new int[] {2, 3, 4}) {
            for (String command : List.of("REJECT", "REQUEST_CHANGES", "WITHDRAW", "RESUBMIT")) {
                out.add(org.junit.jupiter.params.provider.Arguments.of(revisions, command));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0} revisions, stale {1} against every non-current revision")
    @MethodSource("staleDecisionMatrix")
    void decisionsBoundToAnyNonCurrentRevisionAreStaleAndMutateNothing(int revisions, String command) throws Exception {
        String s = newSession();
        Payment p = submit(s, "NORTHSTAR_ELECTRIC", "P7-" + command);
        List<Long> superseded = new ArrayList<>();
        for (int n = 2; n <= revisions; n++) {
            superseded.add(p.revisionId);
            p = correct(s, p, "P7-" + command, n + "00.00");
        }
        // RESUBMIT needs CHANGES_REQUESTED so its staleness check is reachable; other commands need PENDING_APPROVAL.
        if (command.equals("RESUBMIT")) {
            assertEquals(200, review(s, APPROVER, key(), p.id, "REQUEST_CHANGES", "Again.", p.revisionId).getResponse().getStatus());
        }
        Payment other = submit(s, "NORTHSTAR_ELECTRIC", "P7-OTHER-" + command);
        List<Long> staleTokens = new ArrayList<>(superseded);
        staleTokens.add(p.revisionId + 1_000_000L); // a revision id that never existed
        staleTokens.add(other.revisionId);          // another payment's current revision
        String before = fullState(s, p.id);
        long idempotentRowsBefore = count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", s);

        for (long token : staleTokens) {
            String key = key();
            MvcResult r = switch (command) {
                case "REJECT", "REQUEST_CHANGES" -> review(s, APPROVER, key, p.id, command, "Based on an old version.", token);
                case "WITHDRAW" -> command(s, PREPARER, key, "/api/payments/" + p.id + "/withdraw", "{\"revisionId\":" + token + "}");
                default -> command(s, PREPARER, key, "/api/payments/" + p.id + "/revisions",
                        draftWithBase("NORTHSTAR_ELECTRIC", "P7-RESUBMIT-NEW", "999.00", token));
            };
            assertEquals(409, r.getResponse().getStatus(), r.getResponse().getContentAsString());
            JsonNode body = json(r);
            assertEquals("STALE_REVISION", body.get("code").asText());
            assertEquals(p.revisionId, body.get("details").get("currentRevisionId").asLong());
            assertEquals(revisions, body.get("details").get("currentRevisionNumber").asInt());
            assertEquals(before, fullState(s, p.id), "payment row, pointer, revisions, history and ledger are untouched");
        }
        // Only the idempotency records of the stored declines were added.
        assertEquals(idempotentRowsBefore + staleTokens.size(),
                count("SELECT count(*) FROM idempotent_operation WHERE session_id = ?::uuid", s));
    }

    @Test
    void theSameDecisionBoundToTheCurrentRevisionSucceedsAfterTheStaleOnesFailed() throws Exception {
        String s = newSession();
        Payment p = submit(s, "NORTHSTAR_ELECTRIC", "P7-OK");
        Payment current = correct(s, p, "P7-OK", "200.00");
        assertEquals(409, review(s, APPROVER, key(), p.id, "REJECT", "Old.", p.revisionId).getResponse().getStatus());
        MvcResult ok = review(s, APPROVER, key(), p.id, "REJECT", "Current.", current.revisionId);
        assertEquals(200, ok.getResponse().getStatus());
        assertEquals("REJECTED", json(ok).get("status").asText());
        assertNotEquals(p.revisionId, current.revisionId);
    }

    // ------------------------------------------------------------------ helpers

    private record Payment(long id, long revisionId, int revisionNumber) {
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

    private static String draft(String vendor, String invoice, String amount, String rail, String note) {
        ObjectNode n = JSON.createObjectNode();
        n.put("vendorCode", vendor).put("invoiceNumber", invoice).put("amount", amount).put("rail", rail)
                .put("dueDate", "2030-01-15");
        if (note != null) {
            n.put("note", note);
        }
        return n.toString();
    }

    private static String draftWithBase(String vendor, String invoice, String amount, long baseRevisionId) {
        ObjectNode n = (ObjectNode) parse(draft(vendor, invoice, amount, "ACH", null));
        n.put("baseRevisionId", baseRevisionId);
        return n.toString();
    }

    private static JsonNode parse(String text) {
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private MockHttpServletRequestBuilder base(MockHttpServletRequestBuilder b, String session, String perspective) {
        b.contentType(MediaType.APPLICATION_JSON).cookie(new Cookie("relay_session", session));
        if (perspective != null) {
            b.header("X-Relay-Perspective", perspective);
        }
        return b;
    }

    private MvcResult submitWithKey(String session, String key, String body) throws Exception {
        return mvc.perform(base(post("/api/payments"), session, PREPARER).header("Idempotency-Key", key)
                .content(GenerationSupport.withGeneration(jdbc, session, body))).andReturn();
    }

    private Payment submit(String session, String vendor, String invoice) throws Exception {
        MvcResult r = submitWithKey(session, key(), draft(vendor, invoice, "100.00", "ACH", null));
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return new Payment(json(r).get("paymentId").asLong(), json(r).get("revisionId").asLong(), 1);
    }

    private long submitOk(String session, String vendor, String invoice) throws Exception {
        return submit(session, vendor, invoice).id;
    }

    private MvcResult command(String session, String perspective, String key, String path, String body) throws Exception {
        return mvc.perform(base(post(path), session, perspective).header("Idempotency-Key", key)
                .content(GenerationSupport.withGeneration(jdbc, session, body))).andReturn();
    }

    private MvcResult review(String session, String perspective, String key, long id, String action, String reason,
                             long revisionId) throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("action", action).put("reason", reason).put("revisionId", revisionId);
        return command(session, perspective, key, "/api/payments/" + id + "/review", body.toString());
    }

    /** One full correction cycle: the Approver requests changes, the Preparer resubmits with a new invoice and amount. */
    private Payment correct(String session, Payment p, String invoice, String amount) throws Exception {
        assertEquals(200, review(session, APPROVER, key(), p.id, "REQUEST_CHANGES", "Please correct.", p.revisionId)
                .getResponse().getStatus());
        MvcResult r = command(session, PREPARER, key(), "/api/payments/" + p.id + "/revisions",
                draftWithBase(vendorOf(p.revisionId), invoice, amount, p.revisionId));
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return new Payment(p.id, json(r).get("currentRevisionId").asLong(), json(r).get("revisionNumber").asInt());
    }

    private String vendorOf(long revisionId) {
        return jdbc.queryForObject("SELECT vendor_code FROM payment_revision WHERE id = ?", String.class, revisionId);
    }

    private JsonNode warnings(String session, String vendor, String invoice, Long exclude) throws Exception {
        ObjectNode n = (ObjectNode) parse(draft(vendor, invoice, "5.00", "ACH", null));
        if (exclude != null) {
            n.put("excludePaymentId", exclude);
        }
        MvcResult r = mvc.perform(base(post("/api/payments/duplicate-check"), session, PREPARER).content(n.toString())).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return json(r).get("warnings");
    }

    private static Set<Long> paymentIds(JsonNode warnings) {
        Set<Long> ids = new HashSet<>();
        warnings.forEach(w -> ids.add(w.get("paymentId").asLong()));
        return ids;
    }

    private JsonNode workspacePayment(String session, String perspective, long paymentId) throws Exception {
        MvcResult r = mvc.perform(get("/api/workspace").cookie(new Cookie("relay_session", session))
                .header("X-Relay-Perspective", perspective)).andReturn();
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        for (JsonNode p : json(r).get("payments")) {
            if (p.get("paymentId").asLong() == paymentId) {
                return p;
            }
        }
        throw new AssertionError("payment " + paymentId + " missing from the " + perspective + " workspace");
    }

    private String revisionJson(long revisionId) {
        return jdbc.queryForObject("SELECT to_jsonb(r)::text FROM payment_revision r WHERE r.id = ?", String.class, revisionId);
    }

    private String ledgerJson(String session) {
        return jdbc.queryForObject("SELECT coalesce(jsonb_agg(to_jsonb(l) ORDER BY l.id), '[]'::jsonb)::text "
                + "FROM ledger_entry l WHERE l.session_id = ?::uuid", String.class, session);
    }

    /** Payment row, every revision, the whole history and the session ledger, as one comparable string. */
    private String fullState(String session, long paymentId) {
        return jdbc.queryForObject("""
                SELECT jsonb_build_object(
                  'payment', (SELECT to_jsonb(p) FROM payment_request p WHERE p.id = ?),
                  'revisions', (SELECT coalesce(jsonb_agg(to_jsonb(r) ORDER BY r.id), '[]'::jsonb)
                                  FROM payment_revision r WHERE r.payment_id = ?),
                  'history', (SELECT coalesce(jsonb_agg(to_jsonb(h) ORDER BY h.id), '[]'::jsonb)
                                FROM history_event h WHERE h.payment_id = ?),
                  'ledger', (SELECT coalesce(jsonb_agg(to_jsonb(l) ORDER BY l.id), '[]'::jsonb)
                               FROM ledger_entry l WHERE l.session_id = ?::uuid))::text
                """, String.class, paymentId, paymentId, paymentId, session);
    }

    private static JsonNode json(MvcResult r) throws Exception {
        return JSON.readTree(r.getResponse().getContentAsString());
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }
}
