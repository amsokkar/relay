package com.relay.payment;

import java.math.BigDecimal;

/** Payment Fee rule (Requirement 1.5), defined once: WIRE $25.00, ACH $0.50. */
public final class PaymentFees {
    private static final BigDecimal WIRE_FEE = new BigDecimal("25.00");
    private static final BigDecimal ACH_FEE = new BigDecimal("0.50");

    private PaymentFees() {
    }

    public static BigDecimal feeFor(String rail) {
        return switch (rail) {
            case "WIRE" -> WIRE_FEE;
            case "ACH" -> ACH_FEE;
            default -> throw new IllegalArgumentException("Unknown rail: " + rail);
        };
    }

    public static BigDecimal totalCommitment(BigDecimal amount, String rail) {
        return amount.add(feeFor(rail));
    }
}
