package com.relay.payment;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * A validated payment draft as submitted by the Preparer. Carries the vendor code plus the
 * immutably-captured vendor display name resolved from the Preapproved Vendor registry, the
 * validated positive two-decimal amount, the rail, the trimmed invoice number, the due date
 * (overdue dates are accepted, Requirement 1.7), and the optional note.
 */
public record PaymentDraft(
        String vendorCode,
        String vendorName,
        BigDecimal amount,
        String rail,
        String invoiceNumber,
        LocalDate dueDate,
        String note) {
}
