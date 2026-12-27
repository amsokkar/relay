package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.relay.payment.PaymentErrorEnvelope;
import com.relay.payment.PreapprovedVendorRegistry;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * {@code GET /api/vendors}: the seeded Preapproved Vendor list (Requirements 1.4, 1.9) so clients
 * never hard-code it. Static, read-only data available to both perspectives; the perspective
 * header must still name a valid role.
 */
@RestController
@RequestMapping("/api/vendors")
public class VendorsController {

    public record VendorDto(String vendorCode, String vendorName) {
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> vendors(
            @RequestHeader(value = PaymentsController.PERSPECTIVE_HEADER, required = false) String perspectiveHeader) {
        String perspective = perspectiveHeader == null ? "" : perspectiveHeader.trim();
        if (!WorkspaceAssembler.PREPARER.equals(perspective) && !WorkspaceAssembler.APPROVER.equals(perspective)) {
            JsonNode error = PaymentErrorEnvelope.error("FORBIDDEN_ROLE",
                    "A valid role perspective is required.", null);
            return ResponseEntity.status(403).contentType(MediaType.APPLICATION_JSON).body(error);
        }
        List<VendorDto> list = PreapprovedVendorRegistry.vendors().stream()
                .map(v -> new VendorDto(v.code(), v.name())).toList();
        return ResponseEntity.ok(list);
    }
}
