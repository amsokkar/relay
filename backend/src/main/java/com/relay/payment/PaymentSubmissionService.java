package com.relay.payment;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.core.BankingCore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Payment submission (idempotent mutation) and duplicate preflight (read-only, informational).
 *
 * <p>Submission runs in one READ COMMITTED transaction: idempotent claim first, then the domain
 * mutation (payment, immutable revision 1 with captured vendor, history event), then the stored
 * outcome on the claimed row. The perspective check runs first and a 403 stores nothing. Business
 * declines (validation) are committed outcomes stored under the key so replays return the same
 * decline (Requirement 6.9 semantics). Duplicate
 * possibilities never block submission (Requirement 2.3).
 */
@Service
public class PaymentSubmissionService {

    public static final String KIND_SUBMIT = "SUBMIT";
    public static final String PREPARER = "PREPARER";

    /** HTTP-agnostic outcome: status code and JSON body. */
    public record Outcome(int status, JsonNode body) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));

    private final PaymentRepository payments;
    private final IdempotencyClaimService claims;
    private final DraftValidator validator;
    private final BankingCore core;

    @Autowired
    public PaymentSubmissionService(PaymentRepository payments, IdempotencyClaimService claims,
                                    DraftValidator validator, BankingCore core) {
        this.payments = payments;
        this.claims = claims;
        this.validator = validator;
        this.core = core;
    }

    @Transactional
    public Outcome submit(UUID sessionId, String perspective, String operationKey, String rawBody) {
        JsonNode body = parse(rawBody);
        // Authorization precedes any claim, replay lookup, or conflict check: a forbidden attempt
        // stores nothing and never consumes or reveals the operation key.
        if (!PREPARER.equals(perspective)) {
            return forbidden();
        }
        String hash = IdempotencyClaimService.requestHash(KIND_SUBMIT, "", validator.canonicalPayload(body));

        IdempotencyClaimService.ClaimResult claim = claims.claim(sessionId, operationKey, KIND_SUBMIT, hash, body);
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
            return replay(sessionId, replay);
        }

        // Claimed: this transaction owns the operation; no domain mutation has happened yet.
        // Session lock (shared) then the generation check under it, before any mutation: reset holds
        // the same row FOR UPDATE, so it cannot interleave between this check and the insert.
        core.lockCashShared(sessionId);
        ObjectNode stale = claims.staleUnderLock(sessionId, body);
        if (stale != null) {
            return decline(sessionId, operationKey, "STALE_WORKSPACE", 409, stale);
        }
        DraftValidator.Result validation = validator.validate(body);
        if (!validation.valid()) {
            return decline(sessionId, operationKey, "VALIDATION_ERROR", 400,
                    PaymentErrorEnvelope.error("VALIDATION_ERROR",
                            "The payment draft has invalid or missing fields.", validation.fieldErrors()));
        }

        PaymentRepository.PaymentView created = payments.createSubmitted(sessionId, validation.draft());
        ObjectNode response = representation(created);
        response.put("operationKey", operationKey);
        response.put("outcomeCode", "SUBMITTED");
        claims.complete(sessionId, operationKey, "SUBMITTED", 200, response);
        return new Outcome(200, response);
    }

    /**
     * Read-only duplicate preflight (Requirements 2.1-2.5). Always 200 with a warnings array when
     * the draft is well-formed; never a conflict.
     */
    @Transactional(readOnly = true)
    public Outcome duplicateCheck(UUID sessionId, String perspective, String rawBody) {
        if (!PREPARER.equals(perspective)) {
            return forbidden();
        }
        JsonNode body = parse(rawBody);
        DraftValidator.Result validation = validator.validate(body);
        Map<String, String> errors = new LinkedHashMap<>(validation.fieldErrors());
        Long exclude = null;
        JsonNode excludeNode = body == null ? null : body.get("excludePaymentId");
        if (excludeNode != null && !excludeNode.isNull()) {
            if (excludeNode.canConvertToLong() && excludeNode.isIntegralNumber()) {
                exclude = excludeNode.asLong();
            } else if (excludeNode.isTextual() && excludeNode.asText().trim().matches("\\d{1,18}")) {
                exclude = Long.parseLong(excludeNode.asText().trim());
            } else {
                errors.put("excludePaymentId", "excludePaymentId must be a payment identifier.");
            }
        }
        if (!errors.isEmpty()) {
            return new Outcome(400, PaymentErrorEnvelope.error("VALIDATION_ERROR",
                    "The payment draft has invalid or missing fields.", errors));
        }
        PaymentDraft draft = validation.draft();
        List<PaymentRepository.DuplicateMatch> matches = payments.findDuplicates(
                sessionId, draft.vendorCode(), draft.invoiceNumber(), exclude);
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode warnings = root.putArray("warnings");
        for (PaymentRepository.DuplicateMatch m : matches) {
            ObjectNode w = warnings.addObject();
            w.put("paymentId", m.paymentId());
            w.put("vendorName", m.vendorName());
            w.put("invoiceNumber", m.invoiceNumber());
            w.put("status", m.status());
        }
        return new Outcome(200, root);
    }

    private Outcome replay(UUID sessionId, IdempotencyClaimService.Replay replay) {
        JsonNode stored = replay.body();
        if (replay.status() != 200 || !stored.isObject()) {
            // Declines are definitive: returned verbatim.
            return new Outcome(replay.status(), stored);
        }
        ObjectNode out = ((ObjectNode) stored).deepCopy();
        out.put("replayed", true);
        JsonNode paymentId = stored.get("paymentId");
        var current = paymentId == null ? java.util.Optional.<PaymentRepository.PaymentView>empty()
                : payments.findCurrent(sessionId, paymentId.asLong());
        if (current.isPresent()) {
            out.set("current", representation(current.get()));
        } else {
            out.putNull("current");
        }
        return new Outcome(200, out);
    }

    private Outcome decline(UUID sessionId, String key, String code, int status, JsonNode body) {
        claims.complete(sessionId, key, code, status, body);
        return new Outcome(status, body);
    }

    private static Outcome forbidden() {
        return new Outcome(403, PaymentErrorEnvelope.error("FORBIDDEN_ROLE",
                "This action is available to the Preparer perspective only.", null));
    }

    private static Outcome notFound() {
        return new Outcome(404, PaymentErrorEnvelope.error("NOT_FOUND", "Resource not found.", null));
    }

    private static ObjectNode representation(PaymentRepository.PaymentView view) {
        ObjectNode node = MAPPER.createObjectNode();
        PaymentDraft d = view.draft();
        node.put("paymentId", view.paymentId());
        node.put("status", view.status());
        node.put("revisionId", view.revisionId());
        node.put("revisionNumber", view.revisionNumber());
        node.put("vendorCode", d.vendorCode());
        node.put("vendorName", d.vendorName());
        node.put("amount", d.amount());
        node.put("rail", d.rail());
        node.put("invoiceNumber", d.invoiceNumber());
        node.put("dueDate", d.dueDate().toString());
        if (d.note() == null) {
            node.putNull("note");
        } else {
            node.put("note", d.note());
        }
        return node;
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
