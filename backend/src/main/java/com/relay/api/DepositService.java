package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.core.BankingCore;
import com.relay.ledger.LedgerRepository;
import com.relay.payment.IdempotencyClaimService;
import com.relay.payment.PaymentErrorEnvelope;
import com.relay.payment.PaymentSubmissionService.Outcome;
import com.relay.payment.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * The deposit control (Task 2.2/2.3, Requirements 9.3-9.4, 9.18-9.19): posts the session's expected
 * inflow exactly once. Same command discipline as the payment commands: Approver authorization
 * first (a Preparer is a 403 that claims and stores nothing, on replay too), conflict-safe claim,
 * generation binding, then the cash-position lock, one INFLOW_POSTED insert (backed by the unique
 * index), and the stored outcome. A repeat under a new key finds the inflow posted and returns the
 * current state without inserting. Lives in the api package because the stored outcome is the
 * Approver funding summary assembled by {@link WorkspaceAssembler}.
 */
@Service
public class DepositService {

    static final String KIND_DEPOSIT = "DEPOSIT";

    private final IdempotencyClaimService claims;
    private final BankingCore core;
    private final LedgerRepository ledger;
    private final WorkspaceRepository workspace;
    private final ObjectMapper mapper;

    @Autowired
    public DepositService(IdempotencyClaimService claims, BankingCore core, LedgerRepository ledger,
                   WorkspaceRepository workspace, ObjectMapper mapper) {
        this.claims = claims;
        this.core = core;
        this.ledger = ledger;
        this.workspace = workspace;
        // Exact BigDecimals keep 85000.00 from collapsing to 8.5E+4.
        this.mapper = mapper.copy().setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    }

    @Transactional
    public Outcome deposit(UUID sessionId, String perspective, String operationKey, String rawBody) {
        if (!WorkspaceAssembler.APPROVER.equals(perspective)) {
            return new Outcome(403, PaymentErrorEnvelope.error("FORBIDDEN_ROLE",
                    "This action is available to the Approver perspective only.", null));
        }
        String hash = IdempotencyClaimService.requestHash(KIND_DEPOSIT, "", "{}");
        IdempotencyClaimService.ClaimResult claim = claims.claim(sessionId, operationKey, KIND_DEPOSIT, hash, parse(rawBody));
        if (claim instanceof IdempotencyClaimService.MissingGeneration missing) {
            return new Outcome(400, missing.outcomeBody());
        }
        if (claim instanceof IdempotencyClaimService.SessionMissing) {
            return notFound();
        }
        if (claim instanceof IdempotencyClaimService.Conflict) {
            return new Outcome(409, PaymentErrorEnvelope.error("IDEMPOTENCY_CONFLICT",
                    "This operation key was already used with a different request.", null));
        }
        if (claim instanceof IdempotencyClaimService.Replay replay) {
            ObjectNode out = replay.body().isObject() ? ((ObjectNode) replay.body()).deepCopy()
                    : mapper.createObjectNode();
            out.put("replayed", true);
            out.set("current", state(sessionId));
            return new Outcome(replay.status(), out);
        }
        core.lockCash(sessionId);
        // Generation is validated under the cash lock reset also takes, never at claim time.
        ObjectNode stale = claims.staleUnderLock(sessionId, parse(rawBody));
        if (stale != null) {
            return decline(sessionId, operationKey, "STALE_WORKSPACE", 409, stale);
        }
        boolean posted = core.postExpectedInflow(sessionId).isPresent();
        if (!posted && !ledger.inflowPosted(sessionId)) {
            return decline(sessionId, operationKey, "NOT_FOUND", 404, PaymentErrorEnvelope.error(
                    "NOT_FOUND", "No expected deposit exists for this workspace.", null));
        }
        String code = posted ? "DEPOSIT_POSTED" : "DEPOSIT_ALREADY_POSTED";
        ObjectNode response = state(sessionId);
        response.put("operationKey", operationKey);
        response.put("outcomeCode", code);
        claims.complete(sessionId, operationKey, code, 200, response);
        return new Outcome(200, response);
    }

    /** {@code {posted, approverSummary}}: the Approver financial state after (or independent of) a deposit. */
    private ObjectNode state(UUID sessionId) {
        var inflow = workspace.expectedInflow(sessionId);
        ObjectNode out = mapper.createObjectNode();
        out.put("posted", inflow.map(WorkspaceRepository.InflowRow::posted).orElse(false));
        out.set("approverSummary", mapper.valueToTree(WorkspaceAssembler.summarize(
                workspace.payments(sessionId), ledger.availableBalance(sessionId), inflow,
                workspace.nextOutcome(sessionId))));
        return out;
    }

    private Outcome decline(UUID sessionId, String key, String code, int status, JsonNode body) {
        claims.complete(sessionId, key, code, status, body);
        return new Outcome(status, body);
    }

    private static Outcome notFound() {
        return new Outcome(404, PaymentErrorEnvelope.error("NOT_FOUND", "Resource not found.", null));
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }
}
