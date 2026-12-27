package com.relay.processing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.relay.core.BankingCore;
import com.relay.ledger.LedgerRepository;
import com.relay.payment.IdempotencyClaimService;
import com.relay.payment.PaymentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Simulated rail execution over the persisted {@code processing_job} rows (Task 3.1,
 * Requirements 6.6, 7.1-7.7, 8.1-8.4).
 *
 * <p><b>Eligibility.</b> Only {@code PENDING} jobs whose generation equals their session's current
 * generation and whose {@code ready_at} has passed are executed. {@code AWAITING_VERIFICATION}
 * jobs belong to the Approver's verification command; {@code RESOLVED} jobs are finished. Because
 * jobs are persisted, restart recovery is the same poll: a due PENDING job left by a crash is
 * simply found and executed.
 *
 * <p><b>Execution</b> runs one transaction per job in the global lock order: cash-position row,
 * payment row, job row. Under those locks it re-checks that the payment is still PROCESSING, the
 * job still PENDING, and the generation still current; anything else is a harmless no-op, so a
 * duplicate trigger, a late timer after reset, or a racing verification changes nothing
 * (Requirement 6.6). The unique ledger finalization index is the last line of defense: a second
 * SETTLEMENT/RELEASE insert would fail and roll the whole transaction back.
 */
@Service
public class ProcessingService {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessingService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int BATCH = 50;

    /** The job row as read under its lock. */
    public record Job(String status, int generation, String outcome, String resolution, Instant readyAt) {
    }

    private final JdbcClient jdbc;
    private final LedgerRepository ledger;
    private final BankingCore core;
    private final PaymentRepository payments;
    private final IdempotencyClaimService claims;
    private final Clock clock;
    private final TransactionTemplate transactions;

    @Autowired
    public ProcessingService(@Lazy JdbcClient jdbc, LedgerRepository ledger, BankingCore core,
                             PaymentRepository payments, IdempotencyClaimService claims, Clock clock,
                             @Lazy PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.core = core;
        this.payments = payments;
        this.claims = claims;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * One scheduler pass: executes every due, eligible job. Safe to call concurrently from several
     * pollers or threads. Returns how many jobs this call actually finalized or moved to
     * AWAITING_VERIFICATION.
     */
    public int runDueJobs() {
        // Candidate selection takes no row locks: the per-job transaction takes the locks in the
        // global order (cash, payment, job) and re-checks eligibility under them.
        List<DueJob> due = jdbc.sql("""
                        SELECT j.session_id, j.payment_id
                          FROM processing_job j
                          JOIN demo_session s ON s.id = j.session_id
                         WHERE j.status = 'PENDING' AND j.generation = s.generation AND j.ready_at <= :now
                         ORDER BY j.ready_at, j.payment_id
                         LIMIT :batch
                        """)
                .param("now", Timestamp.from(clock.instant())).param("batch", BATCH)
                .query((rs, n) -> new DueJob(rs.getObject("session_id", UUID.class), rs.getLong("payment_id")))
                .list();
        int executed = 0;
        for (DueJob job : due) {
            try {
                if (Boolean.TRUE.equals(transactions.execute(status -> executeJob(job.sessionId(), job.paymentId())))) {
                    executed++;
                }
            } catch (RuntimeException e) {
                // One failing job (e.g. the session was swept mid-pass) must not stop the others.
                LOG.warn("Processing job for payment {} failed and was rolled back: {}", job.paymentId(),
                        e.toString());
            }
        }
        return executed;
    }

    private record DueJob(UUID sessionId, long paymentId) {
    }

    /** Executes one due job in the caller's transaction; false when nothing was (or should be) done. */
    boolean executeJob(UUID sessionId, long paymentId) {
        if (!ledger.lockCashPosition(sessionId)) {
            return false; // session gone (expired and swept, or never fully created)
        }
        Optional<PaymentRepository.LockedPayment> payment = payments.lockPayment(sessionId, paymentId);
        if (payment.isEmpty()) {
            return false; // wiped by reset: the old job is inert
        }
        Optional<Job> locked = lockJob(sessionId, paymentId);
        if (locked.isEmpty()) {
            return false;
        }
        Job job = locked.get();
        if (!"PENDING".equals(job.status()) || !"PROCESSING".equals(payment.get().status())
                || job.generation() != claims.currentGeneration(sessionId)
                || job.readyAt().isAfter(clock.instant())) {
            return false;
        }
        switch (job.outcome()) {
            case "SUCCESS" -> applyResolution(sessionId, paymentId, "SUCCESS", "SYSTEM");
            case "FAILURE" -> applyResolution(sessionId, paymentId, "FAILURE", "SYSTEM");
            case "UNCERTAIN" -> {
                // Hold the reservation; only the Approver's verification resolves this job.
                payments.updateStatus(sessionId, paymentId, "UNCERTAIN");
                jdbc.sql("UPDATE processing_job SET status = 'AWAITING_VERIFICATION' WHERE payment_id = :p")
                        .param("p", paymentId).update();
                payments.appendHistory(sessionId, paymentId, "SYSTEM", "OUTCOME_UNKNOWN", null, null);
            }
            default -> throw new IllegalStateException("Unknown job outcome " + job.outcome());
        }
        return true;
    }

    /** Locks the payment's job row (third lock, after cash position and payment). */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Job> lockJob(UUID sessionId, long paymentId) {
        return jdbc.sql("""
                        SELECT status, generation, outcome, resolution, ready_at
                          FROM processing_job WHERE payment_id = :p AND session_id = :s FOR UPDATE
                        """)
                .param("p", paymentId).param("s", sessionId)
                .query((rs, n) -> new Job(rs.getString("status"), rs.getInt("generation"),
                        rs.getString("outcome"), rs.getString("resolution"),
                        rs.getTimestamp("ready_at").toInstant()))
                .optional();
    }

    /**
     * Applies a confirmed result to a payment whose cash and payment locks the caller holds:
     * SUCCESS inserts the SETTLEMENT (amount copied from the reservation) and completes the
     * payment; FAILURE inserts the RELEASE and fails it. The job becomes RESOLVED either way. If
     * the reservation is somehow already finalized only the job is closed (no second entry).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyResolution(UUID sessionId, long paymentId, String result, String actor) {
        boolean success = "SUCCESS".equals(result);
        if (!ledger.finalized(sessionId, paymentId)) {
            if (success) {
                core.settle(sessionId, paymentId);
                payments.updateStatus(sessionId, paymentId, "COMPLETED");
                payments.appendHistory(sessionId, paymentId, actor, "COMPLETED", null, null);
            } else {
                core.release(sessionId, paymentId);
                payments.updateStatus(sessionId, paymentId, "FAILED");
                payments.appendHistory(sessionId, paymentId, actor, "FAILED",
                        "The payment could not be completed.", null);
            }
        }
        jdbc.sql("UPDATE processing_job SET status = 'RESOLVED' WHERE payment_id = :p")
                .param("p", paymentId).update();
    }

    /** Records that the Approver's verification retrieved the predetermined result (Approver-only history). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordVerification(UUID sessionId, long paymentId, String resolution) {
        ObjectNode detail = MAPPER.createObjectNode();
        detail.put("resolution", resolution);
        payments.appendHistory(sessionId, paymentId, "APPROVER", "RESOLVED", null, detail);
    }
}
