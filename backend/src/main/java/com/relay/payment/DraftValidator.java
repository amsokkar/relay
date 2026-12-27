package com.relay.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Draft validation for payment submission and duplicate preflight (Requirements 1.1-1.3, 1.7,
 * 1.8): positive amounts with at most two decimal places parsed strictly as decimals, non-blank
 * invoice numbers after trimming, a valid ISO due date (overdue dates are accepted), rails limited
 * to ACH and WIRE, an optional bounded note, and vendor codes restricted to the Preapproved
 * Vendor registry. Field errors are reported per field under details.fieldErrors so the client
 * can preserve the Preparer's entered values.
 */
@Component
public class DraftValidator {

    /** Validation outcome: either an empty error map with a built draft, or per-field errors. */
    public record Result(Map<String, String> fieldErrors, PaymentDraft draft) {

        public boolean valid() {
            return fieldErrors.isEmpty();
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000000");

    public Result validate(JsonNode body) {
        Map<String, String> errors = new LinkedHashMap<>();

        String vendorCodeRaw = text(body, "vendorCode");
        String vendorCode = vendorCodeRaw == null ? null : vendorCodeRaw.trim();
        PreapprovedVendorRegistry.Vendor vendor = vendorCode == null || vendorCode.isEmpty()
                ? null
                : PreapprovedVendorRegistry.byCode(vendorCode).orElse(null);
        if (vendor == null) {
            errors.put("vendorCode", "A vendor code from the seeded Preapproved Vendor list is required.");
        }

        String invoiceRaw = text(body, "invoiceNumber");
        String invoiceNumber = invoiceRaw == null ? null : invoiceRaw.trim();
        if (invoiceNumber == null || invoiceNumber.isEmpty()) {
            errors.put("invoiceNumber", "An invoice number that is not blank is required.");
        } else if (invoiceNumber.length() > 100) {
            errors.put("invoiceNumber", "The invoice number must be at most 100 characters.");
        }

        BigDecimal amount = null;
        JsonNode amountNode = body == null ? null : body.get("amount");
        if (amountNode == null || amountNode.isNull()) {
            errors.put("amount", "A positive amount is required.");
        } else {
            try {
                BigDecimal candidate = amountNode.isNumber()
                        ? amountNode.decimalValue()
                        : new BigDecimal(amountNode.asText().trim());
                if (candidate.signum() <= 0) {
                    errors.put("amount", "The amount must be a positive value.");
                } else if (candidate.scale() > 2) {
                    errors.put("amount", "The amount must have at most two decimal places.");
                } else if (candidate.compareTo(MAX_AMOUNT) >= 0) {
                    errors.put("amount", "The amount is outside the supported range.");
                } else {
                    amount = candidate.setScale(2);
                }
            } catch (NumberFormatException e) {
                errors.put("amount", "The amount must be a decimal value.");
            }
        }

        String railRaw = text(body, "rail");
        String rail = railRaw == null ? null : railRaw.trim().toUpperCase(Locale.ROOT);
        if (!"ACH".equals(rail) && !"WIRE".equals(rail)) {
            errors.put("rail", "The payment rail must be ACH or WIRE.");
        }

        String dueRaw = text(body, "dueDate");
        LocalDate dueDate = null;
        if (dueRaw == null || dueRaw.isBlank()) {
            errors.put("dueDate", "An invoice due date is required.");
        } else {
            try {
                // Overdue dates are accepted here by design (Requirements 1.7-1.8): the due date is
                // informational and never schedules execution.
                dueDate = LocalDate.parse(dueRaw.trim());
            } catch (DateTimeParseException e) {
                errors.put("dueDate", "The due date must be a valid ISO date (YYYY-MM-DD).");
            }
        }

        String noteRaw = text(body, "note");
        String note = noteRaw == null || noteRaw.isBlank() ? null : noteRaw.trim();
        if (noteRaw != null && noteRaw.trim().length() > 500) {
            errors.put("note", "The note must be at most 500 characters.");
        }

        if (errors.isEmpty()) {
            return new Result(Map.of(), new PaymentDraft(vendor.code(), vendor.name(), amount, rail,
                    invoiceNumber, dueDate, note));
        }
        return new Result(Map.copyOf(errors), null);
    }

    /**
     * Canonical payload projection of a (possibly invalid) request body, used for the idempotent
     * request hash: fixed key order, trimmed textual values, and amounts normalized to their
     * validated scale-independent textual form. Two semantically identical submissions hash
     * identically, so a transport retry replays rather than conflicts.
     */
    public String canonicalPayload(JsonNode body) {
        ObjectNode canonical = MAPPER.createObjectNode();
        canonical.put("amount", canonicalAmount(body == null ? null : body.get("amount")));
        canonical.put("dueDate", canonicalText(text(body, "dueDate")));
        canonical.put("invoiceNumber", canonicalText(text(body, "invoiceNumber")));
        String note = text(body, "note");
        if (note == null || note.isBlank()) {
            canonical.putNull("note");
        } else {
            canonical.put("note", note.trim());
        }
        String rail = text(body, "rail");
        canonical.put("rail", rail == null ? "" : rail.trim().toUpperCase(Locale.ROOT));
        canonical.put("vendorCode", canonicalText(text(body, "vendorCode")));
        return canonical.toString();
    }

    private static String canonicalAmount(JsonNode amountNode) {
        if (amountNode == null || amountNode.isNull()) {
            return "";
        }
        try {
            BigDecimal candidate = amountNode.isNumber()
                    ? amountNode.decimalValue()
                    : new BigDecimal(amountNode.asText().trim());
            // Scale-independent so "10.0" and "10.00" hash identically; never throws on 10.123.
            return candidate.signum() == 0 ? "0" : candidate.stripTrailingZeros().toPlainString();
        } catch (NumberFormatException e) {
            return amountNode.asText("");
        }
    }

    private static String canonicalText(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String text(JsonNode body, String field) {
        if (body == null) {
            return null;
        }
        JsonNode node = body.get(field);
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.asText();
    }
}
