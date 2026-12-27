package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.relay.payment.PaymentErrorEnvelope;
import com.relay.payment.PaymentLifecycleService;
import com.relay.payment.PaymentRepository;
import com.relay.payment.PaymentSubmissionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Payment command endpoints: submission and duplicate preflight (Task 1.4) and the lifecycle
 * commands review, revisions, and withdraw (Task 1.7). The session is read from the
 * {@code relay_session} cookie and must resolve to an existing session row; a missing, malformed,
 * session is {@code 404 NOT_FOUND}, an expired or swept one {@code 401 SESSION_EXPIRED}, and a payment
 * id outside the session is {@code 404 NOT_FOUND} (isolation-safe). Session creation and reseeding belong to the demo module, not here.
 */
@RestController
@RequestMapping("/api/payments")
public class PaymentsController {

    static final String SESSION_COOKIE = "relay_session";
    static final String PERSPECTIVE_HEADER = "X-Relay-Perspective";
    static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
    private static final int MAX_KEY_LENGTH = 64;

    private final PaymentSubmissionService service;
    private final PaymentLifecycleService lifecycle;
    private final PaymentRepository payments;

    @Autowired
    public PaymentsController(PaymentSubmissionService service, PaymentLifecycleService lifecycle,
                              PaymentRepository payments) {
        this.service = service;
        this.lifecycle = lifecycle;
        this.payments = payments;
    }

    @PostMapping(value = "/duplicate-check", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> duplicateCheck(
            @CookieValue(value = SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestBody(required = false) String body) {
        SessionLookup.Access access = SessionLookup.forCommand(sessionCookie, payments);
        if (!access.active()) {
            return access.failure();
        }
        UUID sessionId = access.id();
        return respond(service.duplicateCheck(sessionId, perspective, body));
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> submit(
            @CookieValue(value = SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        SessionLookup.Access access = SessionLookup.forCommand(sessionCookie, payments);
        if (!access.active()) {
            return access.failure();
        }
        UUID sessionId = access.id();
        String key = usableKey(idempotencyKey);
        if (key == null) {
            return missingKey();
        }
        return respond(service.submit(sessionId, perspective, key, body));
    }

    /** Approver decision: {@code {action: REQUEST_CHANGES|REJECT, reason, revisionId}}. */
    @PostMapping(value = "/{id}/review", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> review(
            @CookieValue(value = SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @PathVariable("id") String id,
            @RequestBody(required = false) String body) {
        SessionLookup.Access access = SessionLookup.forCommand(sessionCookie, payments);
        if (!access.active()) {
            return access.failure();
        }
        UUID sessionId = access.id();
        Long paymentId = parseId(id);
        if (paymentId == null) {
            return notFound();
        }
        String key = usableKey(idempotencyKey);
        if (key == null) {
            return missingKey();
        }
        return respond(lifecycle.review(sessionId, perspective, key, paymentId, body));
    }

    /**
     * Approver verification of an uncertain outcome (Requirements 8.2-8.6): retrieves and applies the
     * stored result exactly once. Body is optional {@code {generation}}; no outcome is accepted.
     */
    @PostMapping(value = "/{id}/verify", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> verify(
            @CookieValue(value = SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @PathVariable("id") String id,
            @RequestBody(required = false) String body) {
        SessionLookup.Access access = SessionLookup.forCommand(sessionCookie, payments);
        if (!access.active()) {
            return access.failure();
        }
        UUID sessionId = access.id();
        Long paymentId = parseId(id);
        if (paymentId == null) {
            return notFound();
        }
        String key = usableKey(idempotencyKey);
        if (key == null) {
            return missingKey();
        }
        return respond(lifecycle.verify(sessionId, perspective, key, paymentId, body));
    }

    /** Preparer resubmission: full draft fields plus {@code baseRevisionId}. */
    @PostMapping(value = "/{id}/revisions", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> revise(
            @CookieValue(value = SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @PathVariable("id") String id,
            @RequestBody(required = false) String body) {
        SessionLookup.Access access = SessionLookup.forCommand(sessionCookie, payments);
        if (!access.active()) {
            return access.failure();
        }
        UUID sessionId = access.id();
        Long paymentId = parseId(id);
        if (paymentId == null) {
            return notFound();
        }
        String key = usableKey(idempotencyKey);
        if (key == null) {
            return missingKey();
        }
        return respond(lifecycle.revise(sessionId, perspective, key, paymentId, body));
    }

    /** Preparer withdrawal: {@code {revisionId}}. */
    @PostMapping(value = "/{id}/withdraw", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> withdraw(
            @CookieValue(value = SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PERSPECTIVE_HEADER, required = false) String perspective,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false) String idempotencyKey,
            @PathVariable("id") String id,
            @RequestBody(required = false) String body) {
        SessionLookup.Access access = SessionLookup.forCommand(sessionCookie, payments);
        if (!access.active()) {
            return access.failure();
        }
        UUID sessionId = access.id();
        Long paymentId = parseId(id);
        if (paymentId == null) {
            return notFound();
        }
        String key = usableKey(idempotencyKey);
        if (key == null) {
            return missingKey();
        }
        return respond(lifecycle.withdraw(sessionId, perspective, key, paymentId, body));
    }

    private static Long parseId(String raw) {
        if (raw == null || !raw.matches("\\d{1,18}")) {
            return null;
        }
        return Long.parseLong(raw);
    }

    /** The trimmed Idempotency-Key, or null when absent or longer than the column allows. */
    private static String usableKey(String header) {
        String key = header == null ? "" : header.trim();
        return key.isEmpty() || key.length() > MAX_KEY_LENGTH ? null : key;
    }

    private static ResponseEntity<JsonNode> missingKey() {
        // No usable operation identity, so nothing can be claimed or stored.
        return respond(new PaymentSubmissionService.Outcome(400, PaymentErrorEnvelope.error(
                "VALIDATION_ERROR", "A valid Idempotency-Key header is required.",
                Map.of("idempotencyKey", "An Idempotency-Key of 1 to " + MAX_KEY_LENGTH
                        + " characters is required."))));
    }

    private static ResponseEntity<JsonNode> notFound() {
        return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON)
                .body(PaymentErrorEnvelope.error("NOT_FOUND", "Resource not found.", null));
    }

    private static ResponseEntity<JsonNode> respond(PaymentSubmissionService.Outcome outcome) {
        return ResponseEntity.status(outcome.status()).contentType(MediaType.APPLICATION_JSON)
                .body(outcome.body());
    }
}
