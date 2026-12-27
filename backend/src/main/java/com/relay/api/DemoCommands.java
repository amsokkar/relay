package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.payment.IdempotencyClaimService;
import com.relay.payment.PaymentErrorEnvelope;
import com.relay.payment.PaymentSubmissionService.Outcome;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Shared front half of the Approver-only demo commands (outcome control, reset): authorization
 * before any claim, the conflict-safe claim, and verbatim stored-outcome replay. The commands then
 * take the cash lock, validate the generation under it, and mutate.
 */
@Component
class DemoCommands {

    private final IdempotencyClaimService claims;
    private final ObjectMapper mapper;

    @Autowired
    DemoCommands(IdempotencyClaimService claims, ObjectMapper mapper) {
        this.claims = claims;
        // Exact BigDecimals keep amounts such as 85000.00 from collapsing to 8.5E+4.
        this.mapper = mapper.copy().setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    }

    ObjectMapper mapper() {
        return mapper;
    }

    /**
     * Returns a finished outcome (403, 404, 409 conflict, or the stored outcome replayed with
     * {@code replayed: true}) or null when this transaction now owns the operation. A non-Approver
     * perspective is a 403 that claims and stores nothing, on first execution and replay alike.
     */
    Outcome begin(UUID sessionId, String perspective, String key, String kind, String requestHash,
                  Supplier<JsonNode> currentOnReplay, JsonNode body) {
        if (!WorkspaceAssembler.APPROVER.equals(perspective)) {
            return new Outcome(403, PaymentErrorEnvelope.error("FORBIDDEN_ROLE",
                    "This action is available to the Approver perspective only.", null));
        }
        IdempotencyClaimService.ClaimResult claim = claims.claim(sessionId, key, kind, requestHash, body);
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
            if (currentOnReplay != null) {
                out.set("current", currentOnReplay.get());
            }
            return new Outcome(replay.status(), out);
        }
        return null;
    }

    /** Stores and returns a business decline. */
    Outcome decline(UUID sessionId, String key, String code, int status, JsonNode body) {
        claims.complete(sessionId, key, code, status, body);
        return new Outcome(status, body);
    }

    /** Stores and returns the success outcome, stamped with the operation key and outcome code. */
    Outcome succeed(UUID sessionId, String key, String code, ObjectNode body) {
        body.put("operationKey", key);
        body.put("outcomeCode", code);
        claims.complete(sessionId, key, code, 200, body);
        return new Outcome(200, body);
    }

    static Outcome notFound() {
        return new Outcome(404, PaymentErrorEnvelope.error("NOT_FOUND", "Resource not found.", null));
    }

    JsonNode parse(String raw) {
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
