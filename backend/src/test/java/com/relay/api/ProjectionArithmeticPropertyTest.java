package com.relay.api;

import com.relay.api.WorkspaceAssembler.ApproverSummary;
import com.relay.api.WorkspaceAssembler.PaymentDto;
import com.relay.payment.PaymentFees;
import com.relay.payment.WorkspaceRepository.PaymentRow;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Projection arithmetic for the Approver summary and per-payment projections (Requirements 5.1, 6.1, 11.5, 11.27). */
class ProjectionArithmeticPropertyTest {
    private static final LocalDate TODAY = LocalDate.of(2025, 1, 15);

    @Provide
    Arbitrary<BigDecimal> money() {
        return Arbitraries.longs().between(0, 20_000_000).map(c -> new BigDecimal(c).movePointLeft(2));
    }

    @Provide
    Arbitrary<List<PaymentRow>> rows() {
        Arbitrary<PaymentRow> row = Arbitraries.longs().between(1, 6_000_000).flatMap(c ->
                Arbitraries.of("PENDING_APPROVAL", "PROCESSING", "COMPLETED", "REJECTED").flatMap(st ->
                        Arbitraries.of("ACH", "WIRE").map(rail -> new PaymentRow(0, st, 1, 1, "V", "Vendor",
                                new BigDecimal(c).movePointLeft(2), rail, "INV", TODAY, null, 1))));
        return row.list().ofMaxSize(8).map(list -> {
            List<PaymentRow> out = new ArrayList<>();
            for (PaymentRow r : list) {
                out.add(new PaymentRow(out.size() + 1, r.status(), r.revisionId(), r.revisionNumber(), r.vendorCode(),
                        r.vendorName(), r.amount(), r.rail(), r.invoiceNumber(), r.dueDate(), r.note(), r.revisionCount()));
            }
            return out;
        });
    }

    @Property(tries = 100)
    void projectionsAndFundingGapAreConsistent(@ForAll("rows") List<PaymentRow> rows,
                                               @ForAll("money") BigDecimal available) {
        ApproverSummary s = WorkspaceAssembler.summarize(rows, available, Optional.empty());
        BigDecimal pending = BigDecimal.ZERO;
        int count = 0;
        for (PaymentRow r : rows) {
            if (!"PENDING_APPROVAL".equals(r.status())) {
                continue;
            }
            count++;
            BigDecimal total = r.amount().add(PaymentFees.feeFor(r.rail()));
            pending = pending.add(total);
            PaymentDto dto = WorkspaceAssembler.assemblePayment("APPROVER", TODAY, r.paymentId(), rows, List.of(),
                    List.of(), available).orElseThrow();
            assertEquals(0, available.subtract(total).compareTo(dto.projectedAvailableBalance()));
            assertEquals(dto.projectedAvailableBalance().signum() >= 0, dto.affordable());
        }
        assertEquals(count, s.pendingCount());
        assertEquals(0, pending.compareTo(s.pendingObligationsTotal()));
        assertEquals(0, pending.subtract(available).compareTo(s.fundingGap()));
        assertTrue(s.shortfall().signum() >= 0 && s.surplus().signum() >= 0);
        assertEquals(0, s.shortfall().subtract(s.surplus()).compareTo(s.fundingGap()));
        assertTrue(s.shortfall().signum() == 0 || s.surplus().signum() == 0);
        assertEquals(s.fundingGap().signum() > 0, s.shortfall().signum() > 0);
    }
}
