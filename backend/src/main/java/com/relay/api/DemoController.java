package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.relay.payment.PaymentErrorEnvelope;
import com.relay.payment.PaymentRepository;
import com.relay.payment.PaymentSubmissionService.Outcome;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Demo controls, Approver perspective only: {@code POST /api/demo/deposit} (Task 2.2),
 * {@code POST /api/demo/outcome-control} (Task 3.2) and {@code POST /api/demo/reset} (Task 3.3).
 * Each is a user-initiated command, so it records session activity.
 */
@RestController
@RequestMapping("/api/demo")
public class DemoController {

    private static final int MAX_KEY_LENGTH = 64;

    /** One demo command: session, trimmed idempotency key and raw body in, outcome out. */
    private interface Command {
        Outcome run(UUID sessionId, String key);
    }

    private final DepositService deposits;
    private final OutcomeControlService outcomeControl;
    private final ResetService resets;
    private final PaymentRepository payments;

    @Autowired
    public DemoController(DepositService deposits, OutcomeControlService outcomeControl, ResetService resets,
                          PaymentRepository payments) {
        this.deposits = deposits;
        this.outcomeControl = outcomeControl;
        this.resets = resets;
        this.payments = payments;
    }

    @PostMapping(value = "/deposit", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> deposit(
            @CookieValue(value = PaymentsController.SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PaymentsController.PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestHeader(value = PaymentsController.IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        return run(sessionCookie, idempotencyKey, (session, key) -> deposits.deposit(session, perspective, key, body));
    }

    /** Body {@code {mode: NORMAL|FAILURE|UNCERTAIN_SUCCESS|UNCERTAIN_FAILURE, generation}}. */
    @PostMapping(value = "/outcome-control", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> outcomeControl(
            @CookieValue(value = PaymentsController.SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PaymentsController.PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestHeader(value = PaymentsController.IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        return run(sessionCookie, idempotencyKey, (session, key) -> outcomeControl.set(session, perspective, key, body));
    }

    /** Body {@code {generation}}; restores the seeded scenario and returns the fresh Approver workspace. */
    @PostMapping(value = "/reset", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> reset(
            @CookieValue(value = PaymentsController.SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PaymentsController.PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestHeader(value = PaymentsController.IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        return run(sessionCookie, idempotencyKey, (session, key) -> resets.reset(session, perspective, key, body));
    }

    private ResponseEntity<JsonNode> run(String sessionCookie, String idempotencyKey, Command command) {
        SessionLookup.Access access = SessionLookup.forCommand(sessionCookie, payments);
        if (!access.active()) {
            return access.failure();
        }
        UUID sessionId = access.id();
        String key = idempotencyKey == null ? "" : idempotencyKey.trim();
        if (key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            return respond(new Outcome(400, PaymentErrorEnvelope.error("VALIDATION_ERROR",
                    "A valid Idempotency-Key header is required.",
                    Map.of("idempotencyKey", "An Idempotency-Key of 1 to " + MAX_KEY_LENGTH
                            + " characters is required."))));
        }
        return respond(command.run(sessionId, key));
    }

    private static ResponseEntity<JsonNode> respond(Outcome outcome) {
        return ResponseEntity.status(outcome.status()).contentType(MediaType.APPLICATION_JSON)
                .body(outcome.body());
    }
}
