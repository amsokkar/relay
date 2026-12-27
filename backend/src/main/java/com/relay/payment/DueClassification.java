package com.relay.payment;

import java.time.LocalDate;
import java.util.Set;

/**
 * Due-date classification against the current business date (Requirements 1.7, 11.7, 11.12).
 * Overdue: due before today. Due Today: due today. Due Soon: after today up to and including
 * today + 7 days. Everything else, and every non-outstanding payment, is NONE.
 */
public enum DueClassification {
    OVERDUE, DUE_TODAY, DUE_SOON, NONE;

    public static final int DUE_SOON_DAYS = 7;

    /** Statuses still awaiting resolution from the payment-obligation standpoint. */
    public static final Set<String> OUTSTANDING_STATUSES = Set.of("PENDING_APPROVAL", "CHANGES_REQUESTED");

    public static boolean isOutstanding(String status) {
        return OUTSTANDING_STATUSES.contains(status);
    }

    public static DueClassification classify(String status, LocalDate dueDate, LocalDate today) {
        if (!isOutstanding(status)) {
            return NONE;
        }
        if (dueDate.isBefore(today)) {
            return OVERDUE;
        }
        if (dueDate.isEqual(today)) {
            return DUE_TODAY;
        }
        if (!dueDate.isAfter(today.plusDays(DUE_SOON_DAYS))) {
            return DUE_SOON;
        }
        return NONE;
    }
}
