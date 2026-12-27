package com.relay.payment;

import java.util.Locale;

/**
 * Duplicate-matching normalization (Requirement 2.4): trims surrounding whitespace and folds case
 * for comparison while preserving leading zeros and punctuation exactly (' inv-01 ' matches
 * 'INV-01'; 'INV-01' never matches 'INV-001'). Duplicate matching applies this one function
 * in Java to both the candidate and stored invoice numbers, so the fold has a single definition.
 */
public final class InvoiceNumberNormalizer {

    private InvoiceNumberNormalizer() {
    }

    public static String normalize(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }
}
