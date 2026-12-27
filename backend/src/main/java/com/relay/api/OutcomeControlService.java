package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.core.BankingCore;
import com.relay.payment.IdempotencyClaimService;
import com.relay.payment.PaymentErrorEnvelope;
import com.relay.payment.PaymentSubmissionService.Outcome;
import com.relay.payment.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Outcome Control endpoint (Task 3.2, Requirements 9.5, 9.6, 9.20): sets what happens to the next
 * successfully approved payment. {@code mode} is NORMAL (clears the setting), FAILURE (Payment
 * failure), UNCERTAIN_SUCCESS (Lost confirmation, succeeded) or UNCERTAIN_FAILURE (Lost
 * confirmation, failed). Approver only; command order is authorization, claim, cash lock,
 * generation check, then the upsert or delete. Approval consumes the row (see BankingCore.reserve).
 */
@Service
public class OutcomeControlService {

    static final String KIND = "OUTCOME_CONTROL";
    static final Set<String> MODES = Set.of("NORMAL", "FAILURE", "UNCERTAIN_SUCCESS", "UNCERTAIN_FAILURE");

    private final DemoCommands commands;
    private final IdempotencyClaimService claims;
    private final BankingCore core;
    private final WorkspaceRepository workspace;
    private final JdbcClient jdbc;

    @Autowired
    OutcomeControlService(DemoCommands commands, IdempotencyClaimService claims, BankingCore core,
                          WorkspaceRepository workspace, @Lazy JdbcClient jdbc) {
        this.commands = commands;
        this.claims = claims;
        this.core = core;
        this.workspace = workspace;
        this.jdbc = jdbc;
    }

    @Transactional
    public Outcome set(UUID sessionId, String perspective, String key, String rawBody) {
        JsonNode body = commands.parse(rawBody);
        JsonNode modeNode = body == null ? null : body.get("mode");
        String mode = modeNode != null && modeNode.isTextual() ? modeNode.asText().trim().toUpperCase(Locale.ROOT) : "";
        String hash = IdempotencyClaimService.requestHash(KIND, "", mode);
        Outcome early = commands.begin(sessionId, perspective, key, KIND, hash, () -> state(sessionId), body);
        if (early != null) {
            return early;
        }
        core.lockCash(sessionId);
        ObjectNode stale = claims.staleUnderLock(sessionId, body);
        if (stale != null) {
            return commands.decline(sessionId, key, "STALE_WORKSPACE", 409, stale);
        }
        if (!MODES.contains(mode)) {
            return commands.decline(sessionId, key, "VALIDATION_ERROR", 400, PaymentErrorEnvelope.error(
                    "VALIDATION_ERROR", "The request has invalid or missing fields.",
                    Map.of("mode", "Must be one of NORMAL, FAILURE, UNCERTAIN_SUCCESS, UNCERTAIN_FAILURE.")));
        }
        if ("NORMAL".equals(mode)) {
            jdbc.sql("DELETE FROM outcome_control WHERE session_id = :s").param("s", sessionId).update();
        } else {
            boolean uncertain = mode.startsWith("UNCERTAIN_");
            jdbc.sql("""
                            INSERT INTO outcome_control (session_id, outcome, resolution)
                            VALUES (:s, :outcome, :resolution)
                            ON CONFLICT (session_id) DO UPDATE
                               SET outcome = EXCLUDED.outcome, resolution = EXCLUDED.resolution,
                                   created_at = now()
                            """)
                    .param("s", sessionId).param("outcome", uncertain ? "UNCERTAIN" : "FAILURE")
                    .param("resolution", uncertain ? mode.substring("UNCERTAIN_".length()) : null).update();
        }
        return commands.succeed(sessionId, key, "OUTCOME_CONTROL_SET", state(sessionId));
    }

    /** The current setting: {@code {nextOutcome: NORMAL|FAILURE|UNCERTAIN_SUCCESS|UNCERTAIN_FAILURE}}. */
    private ObjectNode state(UUID sessionId) {
        ObjectNode out = commands.mapper().createObjectNode();
        out.put("nextOutcome", workspace.nextOutcome(sessionId));
        return out;
    }
}
