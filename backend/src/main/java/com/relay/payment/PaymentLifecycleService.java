package com.relay.payment;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.core.BankingCore;
import com.relay.processing.ProcessingService;
import com.relay.payment.PaymentSubmissionService.Outcome;
import com.relay.payment.TransitionGuard.Command;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Revision and decision commands without money movement (Task 1.7, Requirements 3.1-3.11, 3.15):
 * request changes, reject, resubmit (new revision), and withdraw.
 *
 * <p>Every command runs in one READ COMMITTED transaction in this order: perspective check (a
 * wrong perspective is a 403 that claims and stores nothing, on first execution and on replay
 * alike), conflict-safe idempotency claim, field validation, payment row lock
 * ({@code SELECT ... FOR UPDATE}), guards, mutation, stored outcome. Business declines
 * (validation, stale revision, invalid transition, unknown payment) are committed outcomes stored
 * under the key and replayed verbatim. A stale or invalid decision mutates nothing.
 *
 * <p>Guard order per command: review checks the revision token before the transition table
 * (Requirement 3.10); withdraw and resubmit check the transition first.
 *
 * <p>Approval (Task 2.2) shares the review endpoint. It takes the session cash-position lock
 * first and the payment row second, derives the balance, and either reserves amount plus fee with
 * its processing job and the PROCESSING transition in this one transaction, or records an
 * Approver-only insufficient-funds decline and leaves the payment pending. A stored decline is
 * replayed verbatim and never authorizes anything later (Requirement 6.9).
 *
 * <p>Every command's claim also enforces the workspace-generation binding: a body {@code generation}
 * that differs from the session's current generation is a stored STALE_WORKSPACE decline.
 */
@Service
public class PaymentLifecycleService {

    public static final String KIND_REVIEW = "REVIEW";
    public static final String KIND_REVISE = "REVISE";
    public static final String KIND_WITHDRAW = "WITHDRAW";
    public static final String KIND_VERIFY = "VERIFY";
    public static final int MAX_REASON_LENGTH = 500;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private final PaymentRepository payments;
    private final IdempotencyClaimService claims;
    private final DraftValidator validator;
    private final PaymentSnapshotRenderer renderer;
    private final BankingCore core;
    private final ProcessingService processing;

    @Autowired
    public PaymentLifecycleService(PaymentRepository payments, IdempotencyClaimService claims,
                                   DraftValidator validator, PaymentSnapshotRenderer renderer,
                                   BankingCore core, ProcessingService processing) {
        this.payments = payments;
        this.claims = claims;
        this.validator = validator;
        this.renderer = renderer;
        this.core = core;
        this.processing = processing;
    }

    // ------------------------------------------------------------------ review

    @Transactional
    public Outcome review(UUID sessionId, String perspective, String operationKey, long paymentId, String rawBody) {
        JsonNode body = parse(rawBody);
        String action = canonicalText(text(body, "action")).toUpperCase(Locale.ROOT);
        String reason = canonicalText(text(body, "reason"));
        Long revisionId = id(body, "revisionId");
        ObjectNode canonical = MAPPER.createObjectNode();
        canonical.put("action", action);
        canonical.put("reason", reason);
        canonical.put("revisionId", revisionId == null ? canonicalText(text(body, "revisionId")) : revisionId.toString());
        String hash = IdempotencyClaimService.requestHash(KIND_REVIEW, Long.toString(paymentId), canonical.toString());
        if (!TransitionGuard.APPROVER.equals(perspective)) {
            return forbidden(TransitionGuard.APPROVER);
        }
        Claim claim = claim(sessionId, perspective, operationKey, KIND_REVIEW, hash, paymentId, body);
        if (claim.early() != null) {
            return claim.early();
        }
        if ("APPROVE".equals(action)) {
            return approve(sessionId, perspective, operationKey, paymentId, revisionId, body);
        }
        // Payment-row-only decisions take the session lock shared, so reset (FOR UPDATE) cannot
        // interleave between the generation check and the mutation.
        core.lockCashShared(sessionId);
        Outcome stale = staleUnderLock(sessionId, operationKey, body);
        if (stale != null) {
            return stale;
        }
        Command command = switch (action) {
            case "REQUEST_CHANGES" -> Command.REQUEST_CHANGES;
            case "REJECT" -> Command.REJECT;
            default -> null;
        };
        Map<String, String> errors = new LinkedHashMap<>();
        if (command == null) {
            errors.put("action", "The action must be APPROVE, REQUEST_CHANGES or REJECT.");
        }
        if (command != null) {
            if (reason.isEmpty()) {
                errors.put("reason", "A reason is required.");
            } else if (reason.length() > MAX_REASON_LENGTH) {
                errors.put("reason", "The reason must be at most " + MAX_REASON_LENGTH + " characters.");
            }
        }
        if (revisionId == null) {
            errors.put("revisionId", "The revisionId of the revision being reviewed is required.");
        }
        if (!errors.isEmpty()) {
            return decline(sessionId, operationKey, "VALIDATION_ERROR", 400, validationError(errors));
        }
        Optional<PaymentRepository.LockedPayment> locked = payments.lockPayment(sessionId, paymentId);
        if (locked.isEmpty()) {
            return decline(sessionId, operationKey, "NOT_FOUND", 404, notFoundBody());
        }
        PaymentRepository.LockedPayment payment = locked.get();
        if (revisionId != payment.currentRevisionId()) {
            return decline(sessionId, operationKey, "STALE_REVISION", 409, stale(payment));
        }
        TransitionGuard.Decision decision = TransitionGuard.evaluate(command, perspective, payment.status());
        if (decision instanceof TransitionGuard.Invalid invalid) {
            return decline(sessionId, operationKey, "INVALID_TRANSITION", 409, invalid(invalid));
        }
        String to = ((TransitionGuard.Allowed) decision).to();
        payments.updateStatus(sessionId, paymentId, to);
        ObjectNode detail = MAPPER.createObjectNode();
        detail.put("revisionId", payment.currentRevisionId());
        detail.put("revisionNumber", payment.revisionNumber());
        payments.appendHistory(sessionId, paymentId, "APPROVER", to, reason, detail);
        return succeed(sessionId, perspective, operationKey, paymentId, to);
    }

    // ------------------------------------------------------------------ approval

    /**
     * Approval after the claim. Lock order: cash position first, payment row second. Guards in
     * the review order (revision token, then transition), then the funds decision.
     */
    private Outcome approve(UUID sessionId, String perspective, String key, long paymentId, Long revisionId,
                            JsonNode body) {
        core.lockCash(sessionId);
        Outcome stale = staleUnderLock(sessionId, key, body);
        if (stale != null) {
            return stale;
        }
        // Read under the cash lock: the job is stamped with the generation it was created in.
        int generation = claims.currentGeneration(sessionId);
        if (revisionId == null) {
            return decline(sessionId, key, "VALIDATION_ERROR", 400, validationError(Map.of(
                    "revisionId", "The revisionId of the revision being reviewed is required.")));
        }
        Optional<PaymentRepository.LockedPayment> locked = payments.lockPayment(sessionId, paymentId);
        if (locked.isEmpty()) {
            return decline(sessionId, key, "NOT_FOUND", 404, notFoundBody());
        }
        PaymentRepository.LockedPayment payment = locked.get();
        if (revisionId != payment.currentRevisionId()) {
            return decline(sessionId, key, "STALE_REVISION", 409, stale(payment));
        }
        TransitionGuard.Decision decision = TransitionGuard.evaluate(Command.APPROVE, perspective, payment.status());
        if (decision instanceof TransitionGuard.Invalid invalid) {
            return decline(sessionId, key, "INVALID_TRANSITION", 409, invalid(invalid));
        }
        PaymentDraft draft = payments.findCurrent(sessionId, paymentId).orElseThrow().draft();
        BigDecimal total = PaymentFees.totalCommitment(draft.amount(), draft.rail());
        BankingCore.ReserveResult result = core.reserve(sessionId, paymentId, draft.rail(), total, generation);
        ObjectNode detail = MAPPER.createObjectNode();
        detail.put("revisionId", payment.currentRevisionId());
        detail.put("revisionNumber", payment.revisionNumber());
        if (result instanceof BankingCore.Declined declined) {
            detail.put("availableBalance", declined.available().toPlainString());
            detail.put("totalCommitment", total.toPlainString());
            detail.put("shortfall", declined.shortfall().toPlainString());
            payments.appendHistory(sessionId, paymentId, "APPROVER", "APPROVAL_DECLINED_FUNDS",
                    "Insufficient funds: shortfall of " + declined.shortfall().toPlainString(), detail);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("availableBalance", declined.available().toPlainString());
            extra.put("totalCommitment", total.toPlainString());
            extra.put("shortfall", declined.shortfall().toPlainString());
            return decline(sessionId, key, "INSUFFICIENT_FUNDS", 409, PaymentErrorEnvelope.error(
                    "INSUFFICIENT_FUNDS", "Available funds do not cover this payment. It remains pending approval.",
                    null, extra));
        }
        payments.updateStatus(sessionId, paymentId, ((TransitionGuard.Allowed) decision).to());
        detail.put("reservedAmount", total.toPlainString());
        payments.appendHistory(sessionId, paymentId, "APPROVER", "APPROVED", null, detail);
        return succeed(sessionId, perspective, key, paymentId, "APPROVED");
    }

    // ------------------------------------------------------------------ verification
    /**
     * Verification Action (Requirements 7.7, 8.2-8.4, 8.6): Approver only. Retrieval, not a
     * decision: the client supplies no outcome; the job's predetermined resolution is applied
     * exactly once and no new payment or job is ever created. Lock order: cash, payment, job.
     */
    @Transactional
    public Outcome verify(UUID sessionId, String perspective, String operationKey, long paymentId, String rawBody) {
        JsonNode body = parse(rawBody);
        String hash = IdempotencyClaimService.requestHash(KIND_VERIFY, Long.toString(paymentId), "{}");
        if (!TransitionGuard.APPROVER.equals(perspective)) {
            return forbidden(TransitionGuard.APPROVER);
        }
        Outcome early = claim(sessionId, perspective, operationKey, KIND_VERIFY, hash, paymentId, body).early();
        if (early != null) {
            return early;
        }
        core.lockCash(sessionId);
        Outcome stale = staleUnderLock(sessionId, operationKey, body);
        if (stale != null) {
            return stale;
        }
        Optional<PaymentRepository.LockedPayment> locked = payments.lockPayment(sessionId, paymentId);
        if (locked.isEmpty()) {
            return decline(sessionId, operationKey, "NOT_FOUND", 404, notFoundBody());
        }
        String status = locked.get().status();
        Optional<ProcessingService.Job> job = "UNCERTAIN".equals(status)
                ? processing.lockJob(sessionId, paymentId) : Optional.empty();
        if (job.isEmpty() || !"AWAITING_VERIFICATION".equals(job.get().status()) || job.get().resolution() == null) {
            return decline(sessionId, operationKey, "INVALID_TRANSITION", 409,
                    invalid(new TransitionGuard.Invalid(status)));
        }
        String resolution = job.get().resolution();
        processing.recordVerification(sessionId, paymentId, resolution);
        processing.applyResolution(sessionId, paymentId, resolution, TransitionGuard.APPROVER);
        return succeed(sessionId, perspective, operationKey, paymentId, "VERIFIED");
    }

    // ------------------------------------------------------------------ resubmission

    @Transactional
    public Outcome revise(UUID sessionId, String perspective, String operationKey, long paymentId, String rawBody) {
        JsonNode body = parse(rawBody);
        Long baseRevisionId = id(body, "baseRevisionId");
        String baseCanonical = baseRevisionId == null ? canonicalText(text(body, "baseRevisionId"))
                : baseRevisionId.toString();
        String hash = IdempotencyClaimService.requestHash(KIND_REVISE, Long.toString(paymentId),
                validator.canonicalPayload(body) + "\nbase=" + baseCanonical);
        if (!TransitionGuard.PREPARER.equals(perspective)) {
            return forbidden(TransitionGuard.PREPARER);
        }
        Outcome early = claim(sessionId, perspective, operationKey, KIND_REVISE, hash, paymentId, body).early();
        if (early != null) {
            return early;
        }
        core.lockCashShared(sessionId);
        Outcome stale = staleUnderLock(sessionId, operationKey, body);
        if (stale != null) {
            return stale;
        }
        DraftValidator.Result validation = validator.validate(body);
        Map<String, String> errors = new LinkedHashMap<>(validation.fieldErrors());
        if (baseRevisionId == null) {
            errors.put("baseRevisionId", "The baseRevisionId of the revision being corrected is required.");
        }
        if (!errors.isEmpty()) {
            return decline(sessionId, operationKey, "VALIDATION_ERROR", 400, validationError(errors));
        }
        Optional<PaymentRepository.LockedPayment> locked = payments.lockPayment(sessionId, paymentId);
        if (locked.isEmpty()) {
            return decline(sessionId, operationKey, "NOT_FOUND", 404, notFoundBody());
        }
        PaymentRepository.LockedPayment payment = locked.get();
        TransitionGuard.Decision decision = TransitionGuard.evaluate(Command.RESUBMIT, perspective, payment.status());
        if (decision instanceof TransitionGuard.Invalid invalid) {
            return decline(sessionId, operationKey, "INVALID_TRANSITION", 409, invalid(invalid));
        }
        if (baseRevisionId != payment.currentRevisionId()) {
            return decline(sessionId, operationKey, "STALE_REVISION", 409, stale(payment));
        }
        String to = ((TransitionGuard.Allowed) decision).to();
        PaymentRepository.PaymentView revised = payments.appendRevision(sessionId, paymentId, validation.draft(), to);
        payments.appendHistory(sessionId, paymentId, "PREPARER", "REVISED", null,
                PaymentRepository.snapshotDetail(revised.revisionNumber(), validation.draft()));
        return succeed(sessionId, perspective, operationKey, paymentId, "REVISED");
    }

    // ------------------------------------------------------------------ withdrawal

    @Transactional
    public Outcome withdraw(UUID sessionId, String perspective, String operationKey, long paymentId, String rawBody) {
        JsonNode body = parse(rawBody);
        Long revisionId = id(body, "revisionId");
        ObjectNode canonical = MAPPER.createObjectNode();
        canonical.put("revisionId", revisionId == null ? canonicalText(text(body, "revisionId")) : revisionId.toString());
        String hash = IdempotencyClaimService.requestHash(KIND_WITHDRAW, Long.toString(paymentId), canonical.toString());
        if (!TransitionGuard.PREPARER.equals(perspective)) {
            return forbidden(TransitionGuard.PREPARER);
        }
        Outcome early = claim(sessionId, perspective, operationKey, KIND_WITHDRAW, hash, paymentId, body).early();
        if (early != null) {
            return early;
        }
        core.lockCashShared(sessionId);
        Outcome stale = staleUnderLock(sessionId, operationKey, body);
        if (stale != null) {
            return stale;
        }
        if (revisionId == null) {
            return decline(sessionId, operationKey, "VALIDATION_ERROR", 400, validationError(Map.of(
                    "revisionId", "The revisionId of the revision being withdrawn is required.")));
        }
        Optional<PaymentRepository.LockedPayment> locked = payments.lockPayment(sessionId, paymentId);
        if (locked.isEmpty()) {
            return decline(sessionId, operationKey, "NOT_FOUND", 404, notFoundBody());
        }
        PaymentRepository.LockedPayment payment = locked.get();
        TransitionGuard.Decision decision = TransitionGuard.evaluate(Command.WITHDRAW, perspective, payment.status());
        if (decision instanceof TransitionGuard.Invalid invalid) {
            return decline(sessionId, operationKey, "INVALID_TRANSITION", 409, invalid(invalid));
        }
        if (revisionId != payment.currentRevisionId()) {
            return decline(sessionId, operationKey, "STALE_REVISION", 409, stale(payment));
        }
        String to = ((TransitionGuard.Allowed) decision).to();
        payments.updateStatus(sessionId, paymentId, to);
        ObjectNode detail = MAPPER.createObjectNode();
        detail.put("revisionId", payment.currentRevisionId());
        detail.put("revisionNumber", payment.revisionNumber());
        payments.appendHistory(sessionId, paymentId, "PREPARER", "WITHDRAWN", null, detail);
        return succeed(sessionId, perspective, operationKey, paymentId, "WITHDRAWN");
    }

    // ------------------------------------------------------------------ shared plumbing

    /** Claim result: a finished {@code early} outcome, or null early plus the claimed generation. */
    private record Claim(Outcome early, int generation) {
    }

    /**
     * Claims the operation before any domain mutation. The early outcome is a replay, a conflict,
     * a missing session, or a stored STALE_WORKSPACE decline; null means this transaction owns the
     * operation and must proceed.
     */
    private Claim claim(UUID sessionId, String perspective, String key, String kind, String hash,
                        long paymentId, JsonNode body) {
        IdempotencyClaimService.ClaimResult claim = claims.claim(sessionId, key, kind, hash, body);
        if (claim instanceof IdempotencyClaimService.MissingGeneration missing) {
            return new Claim(new Outcome(400, missing.outcomeBody()), 0);
        }
        if (claim instanceof IdempotencyClaimService.SessionMissing) {
            return new Claim(new Outcome(404, notFoundBody()), 0);
        }
        if (claim instanceof IdempotencyClaimService.Conflict) {
            return new Claim(new Outcome(409, PaymentErrorEnvelope.error("IDEMPOTENCY_CONFLICT",
                    "This operation key was already used with a different request.", null)), 0);
        }
        if (claim instanceof IdempotencyClaimService.Replay replay) {
            return new Claim(replay(sessionId, perspective, paymentId, replay), replay.generation());
        }
        // The generation is deliberately NOT checked here: it is validated under the command's
        // session lock (see staleUnderLock), so a reset cannot interleave between check and mutation.
        return new Claim(null, ((IdempotencyClaimService.Claimed) claim).generation());
    }

    /**
     * Generation check after the command's session lock and before any mutation. Returns the
     * stored STALE_WORKSPACE decline, or null when the client's generation is current.
     */
    private Outcome staleUnderLock(UUID sessionId, String key, JsonNode body) {
        ObjectNode stale = claims.staleUnderLock(sessionId, body);
        return stale == null ? null : decline(sessionId, key, "STALE_WORKSPACE", 409, stale);
    }

    /**
     * Stored outcomes, successes and declines alike, are returned verbatim with {@code replayed}
     * and an informational {@code current} snapshot of the payment's present state.
     */
    private Outcome replay(UUID sessionId, String perspective, long paymentId,
                           IdempotencyClaimService.Replay replay) {
        JsonNode stored = replay.body();
        ObjectNode out = stored.isObject() ? ((ObjectNode) stored).deepCopy() : MAPPER.createObjectNode();
        out.put("replayed", true);
        Optional<ObjectNode> current = renderer.render(sessionId, perspective, paymentId);
        if (current.isPresent()) {
            out.set("current", current.get());
        } else {
            out.putNull("current");
        }
        return new Outcome(replay.status(), out);
    }

    private Outcome succeed(UUID sessionId, String perspective, String key, long paymentId, String outcomeCode) {
        ObjectNode response = renderer.render(sessionId, perspective, paymentId)
                .orElseThrow(() -> new IllegalStateException("Payment vanished inside its own command"));
        response.put("operationKey", key);
        response.put("outcomeCode", outcomeCode);
        claims.complete(sessionId, key, outcomeCode, 200, response);
        return new Outcome(200, response);
    }

    private Outcome decline(UUID sessionId, String key, String code, int status, JsonNode body) {
        claims.complete(sessionId, key, code, status, body);
        return new Outcome(status, body);
    }

    private static Outcome forbidden(String requiredRole) {
        String who = TransitionGuard.APPROVER.equals(requiredRole) ? "Approver" : "Preparer";
        return new Outcome(403, PaymentErrorEnvelope.error("FORBIDDEN_ROLE",
                "This action is available to the " + who + " perspective only.", null));
    }

    private static ObjectNode notFoundBody() {
        return PaymentErrorEnvelope.error("NOT_FOUND", "Resource not found.", null);
    }

    private static ObjectNode validationError(Map<String, String> fieldErrors) {
        return PaymentErrorEnvelope.error("VALIDATION_ERROR",
                "The request has invalid or missing fields.", fieldErrors);
    }

    private static ObjectNode stale(PaymentRepository.LockedPayment payment) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("currentRevisionId", payment.currentRevisionId());
        extra.put("currentRevisionNumber", payment.revisionNumber());
        extra.put("currentStatus", payment.status());
        ObjectNode body = PaymentErrorEnvelope.error("STALE_REVISION",
                "This payment changed after you opened it. Review the current revision (version "
                        + payment.revisionNumber() + ") before deciding.", null, extra);
        return body;
    }

    private static ObjectNode invalid(TransitionGuard.Invalid invalid) {
        return PaymentErrorEnvelope.error("INVALID_TRANSITION",
                "This action is not valid for a payment that is " + invalid.currentStatus() + ".", null,
                Map.of("currentStatus", invalid.currentStatus()));
    }

    private static String canonicalText(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String text(JsonNode body, String field) {
        if (body == null) {
            return null;
        }
        JsonNode node = body.get(field);
        if (node == null || node.isMissingNode() || node.isNull() || !(node.isTextual() || node.isNumber())) {
            return null;
        }
        return node.asText();
    }

    /** A positive integral identifier given as a JSON integer or digit string; otherwise null. */
    private static Long id(JsonNode body, String field) {
        if (body == null) {
            return null;
        }
        JsonNode node = body.get(field);
        if (node == null) {
            return null;
        }
        if (node.isIntegralNumber() && node.canConvertToLong() && node.asLong() > 0) {
            return node.asLong();
        }
        if (node.isTextual() && node.asText().trim().matches("\\d{1,18}")) {
            long value = Long.parseLong(node.asText().trim());
            return value > 0 ? value : null;
        }
        return null;
    }

    private static JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }
}
