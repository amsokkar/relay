package com.relay.core;

import com.relay.ledger.LedgerRepository;
import com.relay.payment.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Simulated banking core: the money-moving operations that command transactions call after they
 * have taken the locks. Global lock order: {@link #lockCash} (session cash-position row) FIRST,
 * then the payment row. All methods require the caller's transaction (MANDATORY) and, for writes,
 * the cash lock, so the balance check and the reservation insert share one lock and one commit.
 */
@Component
public class BankingCore {

    /** Reservation and job were written; {@code availableAfter} is the derived balance after reserving. */
    public sealed interface ReserveResult permits Reserved, Declined {
    }

    public record Reserved(BigDecimal availableAfter) implements ReserveResult {
    }

    /** Available balance did not cover the commitment; nothing was written. */
    public record Declined(BigDecimal available, BigDecimal shortfall) implements ReserveResult {
    }

    private static final Duration WIRE_DELAY = Duration.ofSeconds(3);
    private static final Duration ACH_DELAY = Duration.ofSeconds(8);

    private final LedgerRepository ledger;
    private final WorkspaceRepository workspace;
    private final JdbcClient jdbc;
    private final Clock clock;

    @Autowired
    public BankingCore(LedgerRepository ledger, WorkspaceRepository workspace, @Lazy JdbcClient jdbc, Clock clock) {
        this.ledger = ledger;
        this.workspace = workspace;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void lockCash(UUID sessionId) {
        if (!ledger.lockCashPosition(sessionId)) {
            throw new IllegalStateException("Session " + sessionId + " has no cash-position row");
        }
    }

    /** Shared cash lock for payment-row-only commands; serializes them against reset (FOR UPDATE). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockCashShared(UUID sessionId) {
        if (!ledger.lockCashPositionShared(sessionId)) {
            throw new IllegalStateException("Session " + sessionId + " has no cash-position row");
        }
    }

    /** Finalizes the payment's reservation as a debit (balance unchanged). Requires the cash lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void settle(UUID sessionId, long paymentId) {
        ledger.settle(sessionId, paymentId);
    }

    /** Finalizes the payment's reservation by returning the funds. Requires the cash lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void release(UUID sessionId, long paymentId) {
        ledger.release(sessionId, paymentId);
    }

    /**
     * Atomically reserves the total commitment when affordable and creates the PENDING processing
     * job in the same transaction; otherwise writes nothing. Requires the cash lock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ReserveResult reserve(UUID sessionId, long paymentId, String rail, BigDecimal totalCommitment,
                                 int generation) {
        BigDecimal available = ledger.availableBalance(sessionId);
        if (available.compareTo(totalCommitment) < 0) {
            return new Declined(available, totalCommitment.subtract(available));
        }
        ledger.reserve(sessionId, paymentId, totalCommitment);
        // Compare-and-set consumption of the Outcome Control: only reached on this successful branch
        // and under the cash lock, so a declined approval leaves the control intact (Requirement 9.6).
        Optional<String[]> control = jdbc.sql("DELETE FROM outcome_control WHERE session_id = :session "
                        + "RETURNING outcome, resolution")
                .param("session", sessionId)
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).optional();
        String outcome = control.map(c -> c[0]).orElse("SUCCESS");
        String resolution = control.map(c -> c[1]).orElse(null);
        Duration delay = "WIRE".equals(rail) ? WIRE_DELAY : ACH_DELAY;
        jdbc.sql("""
                        INSERT INTO processing_job (payment_id, session_id, generation, rail, status, outcome,
                                                    resolution, ready_at)
                        VALUES (:payment, :session, :generation, :rail, 'PENDING', :outcome, :resolution, :readyAt)
                        """)
                .param("payment", paymentId).param("session", sessionId).param("generation", generation)
                .param("rail", rail).param("outcome", outcome).param("resolution", resolution)
                .param("readyAt", Timestamp.from(clock.instant().plus(delay)))
                .update();
        return new Reserved(available.subtract(totalCommitment));
    }

    /**
     * Posts the session's expected inflow exactly once. Requires the cash lock. Returns the amount
     * posted by this call, or empty when it was already posted or no inflow is expected (the unique
     * index on INFLOW_POSTED backs the once-only rule).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<BigDecimal> postExpectedInflow(UUID sessionId) {
        if (ledger.inflowPosted(sessionId)) {
            return Optional.empty();
        }
        Optional<WorkspaceRepository.InflowRow> expected = workspace.expectedInflow(sessionId);
        expected.ifPresent(e -> ledger.postInflow(sessionId, e.amount()));
        return expected.map(WorkspaceRepository.InflowRow::amount);
    }
}
