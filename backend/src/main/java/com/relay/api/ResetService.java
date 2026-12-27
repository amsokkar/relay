package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.core.BankingCore;
import com.relay.demo.DemoSessionService;
import com.relay.ledger.LedgerRepository;
import com.relay.payment.IdempotencyClaimService;
import com.relay.payment.PaymentSubmissionService.Outcome;
import com.relay.payment.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Reset (Task 3.3, Requirements 9.7, 9.8, 9.15, 9.21): restores the exact seeded 27-payment
 * scenario in ONE transaction. Order: Approver authorization, claim, cash-position lock FOR UPDATE
 * (the lock every other command takes, shared or exclusive, before checking the generation), then
 * the generation check, the generation bump, deletion of the session's scenario rows, and re-seed.
 *
 * <p>Idempotency rows are kept: a pre-reset key replays its stored outcome, the reset's own key
 * replays the stored reset outcome without resetting again, and a new key resets again (bumping
 * the generation again). Because the bump and the deletion happen under the lock, an in-flight
 * command either committed first (and is wiped) or waits and then fails its generation check; a
 * late scheduler pass finds no job or a job of an older generation and does nothing.
 */
@Service
public class ResetService {

    static final String KIND = "RESET";

    private final DemoCommands commands;
    private final IdempotencyClaimService claims;
    private final BankingCore core;
    private final DemoSessionService sessions;
    private final WorkspaceRepository workspace;
    private final LedgerRepository ledger;
    private final Clock clock;
    private final JdbcClient jdbc;

    @Autowired
    ResetService(DemoCommands commands, IdempotencyClaimService claims, BankingCore core,
                 DemoSessionService sessions, WorkspaceRepository workspace, LedgerRepository ledger,
                 Clock clock, @Lazy JdbcClient jdbc) {
        this.commands = commands;
        this.claims = claims;
        this.core = core;
        this.sessions = sessions;
        this.workspace = workspace;
        this.ledger = ledger;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    @Transactional
    public Outcome reset(UUID sessionId, String perspective, String key, String rawBody) {
        JsonNode body = commands.parse(rawBody);
        String hash = IdempotencyClaimService.requestHash(KIND, "", "{}");
        Outcome early = commands.begin(sessionId, perspective, key, KIND, hash, null, body);
        if (early != null) {
            return early;
        }
        core.lockCash(sessionId);
        ObjectNode stale = claims.staleUnderLock(sessionId, body);
        if (stale != null) {
            return commands.decline(sessionId, key, "STALE_WORKSPACE", 409, stale);
        }
        int generation = jdbc.sql("UPDATE demo_session SET generation = generation + 1 WHERE id = :s "
                        + "RETURNING generation").param("s", sessionId).query(Integer.class).single();
        // Delete the session's scenario rows explicitly, children first. Ledger rows are removed
        // wholesale (never compensated) and idempotent_operation is deliberately left alone.
        for (String table : List.of("processing_job", "history_event", "ledger_entry")) {
            jdbc.sql("DELETE FROM " + table + " WHERE session_id = :s").param("s", sessionId).update();
        }
        jdbc.sql("DELETE FROM payment_request WHERE session_id = :s").param("s", sessionId).update(); // revisions cascade
        jdbc.sql("DELETE FROM expected_inflow WHERE session_id = :s").param("s", sessionId).update();
        jdbc.sql("DELETE FROM outcome_control WHERE session_id = :s").param("s", sessionId).update();
        sessions.seedScenario(sessionId);

        ObjectNode response = commands.mapper().createObjectNode();
        response.put("generation", generation);
        response.set("workspace", commands.mapper().valueToTree(approverWorkspace(sessionId, generation)));
        return commands.succeed(sessionId, key, "RESET", response);
    }

    /** The freshly seeded Approver workspace with default filters, as GET /api/workspace would return it. */
    private WorkspaceAssembler.WorkspaceResponse approverWorkspace(UUID sessionId, int generation) {
        return WorkspaceAssembler.assemble(WorkspaceAssembler.APPROVER, generation, LocalDate.now(clock),
                clock.getZone().getId(),
                new WorkspaceAssembler.Filters(null, List.of(), null, null, "PRIORITY"),
                workspace.payments(sessionId), workspace.revisions(sessionId), workspace.history(sessionId),
                workspace.expectedInflow(sessionId), ledger.availableBalance(sessionId),
                workspace.nextOutcome(sessionId), workspace.pendingResolutions(sessionId));
    }
}
