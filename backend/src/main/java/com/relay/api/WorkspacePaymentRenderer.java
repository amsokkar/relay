package com.relay.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.ledger.LedgerRepository;
import com.relay.payment.PaymentSnapshotRenderer;
import com.relay.payment.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * Renders one payment through {@link WorkspaceAssembler}'s per-payment mapping, so lifecycle
 * command responses and stored idempotent outcomes have exactly the shape of a workspace payment
 * for the acting perspective (Preparer snapshots carry no Approver-only content).
 */
@Component
class WorkspacePaymentRenderer implements PaymentSnapshotRenderer {

    private final WorkspaceRepository workspace;
    private final LedgerRepository ledger;
    private final Clock clock;
    private final ObjectMapper mapper;

    @Autowired
    WorkspacePaymentRenderer(WorkspaceRepository workspace, LedgerRepository ledger, Clock clock,
                             ObjectMapper mapper) {
        this.workspace = workspace;
        this.ledger = ledger;
        this.clock = clock;
        // Exact BigDecimals: the default node factory strips trailing zeros (100.00 becomes 1E+2).
        this.mapper = mapper.copy().setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));
    }

    @Override
    public Optional<ObjectNode> render(UUID sessionId, String perspective, long paymentId) {
        return WorkspaceAssembler.assemblePayment(perspective, LocalDate.now(clock), paymentId,
                        workspace.payments(sessionId), workspace.revisions(sessionId), workspace.history(sessionId),
                        WorkspaceAssembler.APPROVER.equals(perspective) ? ledger.availableBalance(sessionId) : null)
                .map(dto -> (ObjectNode) mapper.valueToTree(dto));
    }
}
