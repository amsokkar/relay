package com.relay.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * The single REST error envelope used by the payment surface:
 * { "code", "message", "details" } with field errors under details.fieldErrors (design, Error
 * Handling). Shared by the controllers for request-shape declines and by the services for stored
 * business declines.
 */
public final class PaymentErrorEnvelope {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PaymentErrorEnvelope() {
    }

    public static ObjectNode error(String code, String message, Map<String, String> fieldErrors) {
        return error(code, message, fieldErrors, null);
    }

    /** As above, with extra members merged into {@code details} (e.g. currentStatus). */
    public static ObjectNode error(String code, String message, Map<String, String> fieldErrors,
                                   Map<String, Object> extraDetails) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("code", code);
        root.put("message", message);
        ObjectNode details = root.putObject("details");
        ObjectNode fieldErrorsNode = details.putObject("fieldErrors");
        if (fieldErrors != null) {
            fieldErrors.forEach(fieldErrorsNode::put);
        }
        if (extraDetails != null) {
            extraDetails.forEach((k, v) -> details.set(k, MAPPER.valueToTree(v)));
        }
        return root;
    }
}
