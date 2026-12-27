package com.relay.payment;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Optional;
import java.util.UUID;

/**
 * Port for the role-scoped per-payment representation. The lifecycle commands store this snapshot
 * as their idempotent outcome; the implementation lives with the workspace assembler in the REST
 * layer so one mapping serves both the workspace list and command responses.
 */
public interface PaymentSnapshotRenderer {

    /** The payment as the given perspective sees it, or empty when it no longer exists. */
    Optional<ObjectNode> render(UUID sessionId, String perspective, long paymentId);
}
