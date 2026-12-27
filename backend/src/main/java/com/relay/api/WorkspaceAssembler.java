package com.relay.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.relay.payment.DueClassification;
import com.relay.payment.InvoiceNumberNormalizer;
import com.relay.payment.PaymentFees;
import com.relay.payment.WorkspaceRepository.HistoryRow;
import com.relay.payment.WorkspaceRepository.InflowRow;
import com.relay.payment.WorkspaceRepository.PendingResolution;
import com.relay.payment.WorkspaceRepository.PaymentRow;
import com.relay.payment.WorkspaceRepository.RevisionRow;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The single place where role-scoped workspace DTOs are assembled (design: Role perspectives,
 * enforcement, and API filtering). Preparer-visible and Approver-only content are separated here
 * and nowhere else. The same per-payment mapping serves the workspace list and the lifecycle
 * command responses.
 *
 * <p>Filter semantics (Requirement 11.8): {@code q}, {@code status}, {@code due}, and {@code rail}
 * narrow only the {@code payments} list, and {@code sort} only orders it. Attention groups,
 * status counts, and the Approver summary always describe the full workspace, so badges and totals
 * do not change while the user searches. The response reports {@code filteredCount} and
 * {@code totalCount}.
 */
final class WorkspaceAssembler {

    static final String PREPARER = "PREPARER";
    static final String APPROVER = "APPROVER";

    /**
     * History kinds a Preparer may see (Requirement 4.9, Property 21). Allow-list: any kind not
     * listed here (declined approval, reservations, settlement, outcome-unknown, resolved, ...) is
     * omitted entirely, so later kinds default to hidden. Preparer entries never carry detail.
     */
    static final Set<String> PREPARER_VISIBLE_HISTORY_KINDS = Set.of(
            "SUBMITTED", "REVISED", "WITHDRAWN", "CHANGES_REQUESTED", "REJECTED",
            "APPROVED", "COMPLETED", "FAILED");

    /** Lifecycle statuses always present in {@code statusCounts}, in display order. */
    static final List<String> STATUS_ORDER = List.of(
            "PENDING_APPROVAL", "CHANGES_REQUESTED", "PROCESSING", "UNCERTAIN",
            "COMPLETED", "REJECTED", "FAILED", "WITHDRAWN");

    static final Set<String> RAILS = Set.of("ACH", "WIRE");
    static final Set<String> SORTS = Set.of("PRIORITY", "NEWEST", "DUE_FIRST", "AMOUNT_DESC", "AMOUNT_ASC");

    record Filters(String q, List<String> status, String due, String rail, String sort) {
    }

    /** {@code detail} is Approver-only: it is null (and omitted) in Preparer payloads. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record HistoryEntry(String kind, String actorRole, String reason, Instant createdAt, JsonNode detail) {
    }

    /** One immutable revision, for the expandable revision history. */
    record RevisionSummary(int revisionNumber, long revisionId, Instant createdAt, String vendorName,
                           String invoiceNumber, BigDecimal amount, String rail, LocalDate dueDate,
                           String note) {
    }

    /** A different payment with the same vendor and normalized invoice number (Approver only). */
    record PossibleDuplicate(long paymentId, String reference, String status) {
    }

    record PaymentDto(long paymentId, String reference, String status, long currentRevisionId,
                      int revisionNumber, String vendorCode, String vendorName, BigDecimal amount,
                      BigDecimal fee, BigDecimal totalCommitment, String rail, String invoiceNumber,
                      LocalDate dueDate, String note, String dueClassification, boolean overdue,
                      int revisionCount, String latestReviewReason, Instant lastActivityAt,
                      List<RevisionSummary> revisions, List<HistoryEntry> history,
                      @JsonInclude(JsonInclude.Include.NON_NULL) List<PossibleDuplicate> possibleDuplicates,
                      @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal projectedAvailableBalance,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean affordable) {
    }

    record AttentionGroups(List<Long> needsAttention, List<Long> awaitingApproval,
                           List<Long> changesRequested, List<Long> overdue, List<Long> dueToday,
                           List<Long> dueSoon, List<Long> dueLater, Map<String, Integer> counts) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ExpectedInflow(BigDecimal amount, boolean posted) {
    }

    /**
     * Approver-only funding summary (Requirements 11.5, 11.27). {@code fundingGap} is pending
     * obligations minus available balance; {@code shortfall} and {@code surplus} are its
     * non-negative positive and negative parts, so the client does no money arithmetic.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ApproverSummary(BigDecimal availableBalance, BigDecimal pendingObligationsTotal, int pendingCount,
                           ExpectedInflow expectedInflow, BigDecimal fundingGap, BigDecimal shortfall,
                           BigDecimal surplus, String nextOutcome) {
    }

    /**
     * Approver-only simulation-panel data (Requirement 9.22): the predetermined result of each
     * payment awaiting verification. Never part of a payment DTO and never sent to the Preparer.
     */
    record DemoPanel(List<PendingResolution> pendingResolutions) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record WorkspaceResponse(String perspective, int sessionGeneration, LocalDate businessDate,
                             String businessZone,
                             Filters filters, int filteredCount, int totalCount,
                             Map<String, Integer> statusCounts,
                             List<PaymentDto> payments,
                             AttentionGroups attentionGroups,
                             ApproverSummary approverSummary,
                             Boolean demoControlsAvailable,
                             DemoPanel demo) {
    }

    private WorkspaceAssembler() {
    }

    static String reference(long paymentId) {
        return "RLY-" + paymentId;
    }

    static WorkspaceResponse assemble(String perspective, int generation, LocalDate today, String businessZone, Filters filters,
                                      List<PaymentRow> rows, List<RevisionRow> revisions,
                                      List<HistoryRow> history, Optional<InflowRow> inflow, BigDecimal available,
                                      String nextOutcome, List<PendingResolution> pendingResolutions) {
        boolean preparer = PREPARER.equals(perspective);
        List<PaymentDto> all = buildPayments(perspective, today, rows, revisions, history, available);
        AttentionGroups groups = preparer ? groups(all) : null;
        List<PaymentDto> filtered = all.stream().filter(p -> matches(p, filters))
                .sorted(comparator(filters.sort(), preparer)).toList();
        ApproverSummary summary = null;
        DemoPanel demo = null;
        if (!preparer) {
            summary = summarize(rows, available, inflow, nextOutcome);
            demo = new DemoPanel(pendingResolutions);
        }
        return new WorkspaceResponse(perspective, generation, today, businessZone, filters, filtered.size(), all.size(),
                statusCounts(all), filtered, groups, summary, preparer ? null : Boolean.TRUE, demo);
    }

    /** The Approver funding summary over the session's payments and its derived available balance. */
    static ApproverSummary summarize(List<PaymentRow> rows, BigDecimal available, Optional<InflowRow> inflow) {
        return summarize(rows, available, inflow, null);
    }

    static ApproverSummary summarize(List<PaymentRow> rows, BigDecimal available, Optional<InflowRow> inflow,
                                     String nextOutcome) {
        List<PaymentRow> pending = rows.stream().filter(r -> "PENDING_APPROVAL".equals(r.status())).toList();
        BigDecimal total = pending.stream().map(r -> PaymentFees.totalCommitment(r.amount(), r.rail()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal gap = total.subtract(available);
        return new ApproverSummary(available, total, pending.size(),
                inflow.map(i -> new ExpectedInflow(i.amount(), i.posted())).orElse(null), gap,
                gap.max(BigDecimal.ZERO).setScale(2), gap.negate().max(BigDecimal.ZERO).setScale(2), nextOutcome);
    }

    /** One payment as the perspective sees it; empty when the id is not among the rows. */
    static Optional<PaymentDto> assemblePayment(String perspective, LocalDate today, long paymentId,
                                                List<PaymentRow> rows, List<RevisionRow> revisions,
                                                List<HistoryRow> history, BigDecimal available) {
        return buildPayments(perspective, today, rows, revisions, history, available).stream()
                .filter(p -> p.paymentId() == paymentId).findFirst();
    }

    private static List<PaymentDto> buildPayments(String perspective, LocalDate today, List<PaymentRow> rows,
                                                  List<RevisionRow> revisions, List<HistoryRow> history,
                                                  BigDecimal available) {
        boolean preparer = PREPARER.equals(perspective);
        Map<Long, List<RevisionSummary>> revisionsByPayment = revisions.stream().collect(
                Collectors.groupingBy(RevisionRow::paymentId, Collectors.mapping(
                        r -> new RevisionSummary(r.revisionNumber(), r.revisionId(), r.createdAt(),
                                r.vendorName(), r.invoiceNumber(), r.amount(), r.rail(), r.dueDate(),
                                r.note()), Collectors.toList())));
        List<HistoryRow> visible = history.stream()
                .filter(h -> !preparer || PREPARER_VISIBLE_HISTORY_KINDS.contains(h.kind())).toList();
        Map<Long, List<HistoryRow>> rawByPayment = visible.stream()
                .collect(Collectors.groupingBy(HistoryRow::paymentId));
        Map<Long, List<HistoryEntry>> historyByPayment = visible.stream()
                .collect(Collectors.groupingBy(HistoryRow::paymentId, Collectors.mapping(
                        h -> new HistoryEntry(h.kind(), h.actorRole(), h.reason(), h.createdAt(),
                                preparer ? null : h.detail()), Collectors.toList())));
        Map<String, List<PaymentRow>> byDuplicateKey = rows.stream().collect(Collectors.groupingBy(
                r -> r.vendorCode() + "\u0000" + InvoiceNumberNormalizer.normalize(r.invoiceNumber())));
        List<PaymentDto> all = new ArrayList<>();
        for (PaymentRow r : rows) {
            DueClassification c = DueClassification.classify(r.status(), r.dueDate(), today);
            List<RevisionSummary> revs = revisionsByPayment.getOrDefault(r.paymentId(), List.of());
            List<HistoryRow> events = rawByPayment.getOrDefault(r.paymentId(), List.of());
            List<PossibleDuplicate> duplicates = null;
            if (!preparer && "PENDING_APPROVAL".equals(r.status())) {
                duplicates = byDuplicateKey.get(r.vendorCode() + "\u0000"
                                + InvoiceNumberNormalizer.normalize(r.invoiceNumber())).stream()
                        .filter(o -> o.paymentId() != r.paymentId())
                        .map(o -> new PossibleDuplicate(o.paymentId(), reference(o.paymentId()), o.status()))
                        .toList();
            }
            BigDecimal total = PaymentFees.totalCommitment(r.amount(), r.rail());
            boolean projected = !preparer && available != null && "PENDING_APPROVAL".equals(r.status());
            BigDecimal projectedBalance = projected ? available.subtract(total) : null;
            all.add(new PaymentDto(r.paymentId(), reference(r.paymentId()), r.status(), r.revisionId(),
                    r.revisionNumber(), r.vendorCode(), r.vendorName(), r.amount(), PaymentFees.feeFor(r.rail()),
                    total, r.rail(), r.invoiceNumber(),
                    r.dueDate(), r.note(), c.name(), c == DueClassification.OVERDUE, r.revisionCount(),
                    latestReviewReason(r.status(), events), lastActivity(events, revs),
                    revs, historyByPayment.getOrDefault(r.paymentId(), List.of()), duplicates,
                    projectedBalance, projected ? projectedBalance.signum() >= 0 : null));
        }
        return all;
    }

    /** Reason of the latest CHANGES_REQUESTED/REJECTED event while the payment sits in that status. */
    private static String latestReviewReason(String status, List<HistoryRow> events) {
        if (!"CHANGES_REQUESTED".equals(status) && !"REJECTED".equals(status)) {
            return null;
        }
        String reason = null;
        for (HistoryRow e : events) {
            if (status.equals(e.kind())) {
                reason = e.reason();
            }
        }
        return reason;
    }

    private static Instant lastActivity(List<HistoryRow> events, List<RevisionSummary> revisions) {
        Instant latest = null;
        for (HistoryRow e : events) {
            if (latest == null || e.createdAt().isAfter(latest)) {
                latest = e.createdAt();
            }
        }
        if (latest == null) {
            for (RevisionSummary r : revisions) {
                if (latest == null || r.createdAt().isAfter(latest)) {
                    latest = r.createdAt();
                }
            }
        }
        return latest;
    }

    private static Map<String, Integer> statusCounts(List<PaymentDto> all) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        STATUS_ORDER.forEach(s -> counts.put(s, 0));
        all.forEach(p -> counts.merge(p.status(), 1, Integer::sum));
        return counts;
    }

    private static Comparator<PaymentDto> comparator(String sort, boolean preparer) {
        Comparator<PaymentDto> byId = Comparator.comparingLong(PaymentDto::paymentId);
        return switch (sort == null ? "PRIORITY" : sort) {
            case "NEWEST" -> Comparator.comparing(PaymentDto::lastActivityAt,
                    Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
                    .thenComparing(byId.reversed());
            case "DUE_FIRST" -> Comparator.comparing(PaymentDto::dueDate).thenComparing(byId);
            case "AMOUNT_DESC" -> Comparator.comparing(PaymentDto::amount, Comparator.<BigDecimal>reverseOrder())
                    .thenComparing(byId);
            case "AMOUNT_ASC" -> Comparator.comparing(PaymentDto::amount).thenComparing(byId);
            default -> preparer ? preparerPriority(byId)
                    : Comparator.comparingInt(WorkspaceAssembler::approverRank)
                            .thenComparing(PaymentDto::dueDate).thenComparing(byId);
        };
    }

    /** Approver Priority: Confirmation pending first, then Pending Approval, then the rest. */
    private static int approverRank(PaymentDto p) {
        if ("UNCERTAIN".equals(p.status())) {
            return 0;
        }
        return "PENDING_APPROVAL".equals(p.status()) ? 1 : 2;
    }

    /**
     * Preparer Priority: Changes Requested first, then other outstanding payments by due date
     * ascending (overdue first naturally), then everything else by most recent activity.
     */
    private static Comparator<PaymentDto> preparerPriority(Comparator<PaymentDto> byId) {
        Comparator<PaymentDto> byDue = Comparator.comparing(PaymentDto::dueDate);
        Comparator<PaymentDto> byActivity = Comparator.comparing(PaymentDto::lastActivityAt,
                Comparator.nullsLast(Comparator.<Instant>reverseOrder()));
        return (a, b) -> {
            int ra = preparerRank(a);
            int rb = preparerRank(b);
            if (ra != rb) {
                return Integer.compare(ra, rb);
            }
            return (ra == 2 ? byActivity : byDue).thenComparing(byId).compare(a, b);
        };
    }

    private static int preparerRank(PaymentDto p) {
        if ("CHANGES_REQUESTED".equals(p.status())) {
            return 0;
        }
        return DueClassification.isOutstanding(p.status()) ? 1 : 2;
    }

    private static boolean matches(PaymentDto p, Filters f) {
        if (f.q() != null) {
            String needle = f.q().toLowerCase();
            if (!p.vendorName().toLowerCase().contains(needle)
                    && !p.invoiceNumber().toLowerCase().contains(needle)
                    && !p.reference().toLowerCase().contains(needle)) {
                return false;
            }
        }
        if (!f.status().isEmpty() && !f.status().contains(p.status())) {
            return false;
        }
        if (f.rail() != null && !f.rail().equals(p.rail())) {
            return false;
        }
        return f.due() == null || switch (f.due()) {
            case "overdue" -> "OVERDUE".equals(p.dueClassification());
            case "due_today" -> "DUE_TODAY".equals(p.dueClassification());
            case "due_soon" -> "DUE_SOON".equals(p.dueClassification());
            default -> false;
        };
    }

    /**
     * Preparer groups over the full workspace. Every outstanding payment lands in exactly one due
     * bucket (overdue, dueToday, dueSoon, dueLater). needsAttention is the union of Changes
     * Requested and overdue outstanding payments, both of which are Sarah's to act on.
     */
    private static AttentionGroups groups(List<PaymentDto> all) {
        List<Long> needs = new ArrayList<>();
        List<Long> awaiting = new ArrayList<>();
        List<Long> changes = new ArrayList<>();
        List<Long> overdue = new ArrayList<>();
        List<Long> today = new ArrayList<>();
        List<Long> soon = new ArrayList<>();
        List<Long> later = new ArrayList<>();
        for (PaymentDto p : all) {
            if (!DueClassification.isOutstanding(p.status())) {
                continue;
            }
            long id = p.paymentId();
            boolean isChanges = "CHANGES_REQUESTED".equals(p.status());
            if (isChanges) {
                changes.add(id);
            } else {
                awaiting.add(id);
            }
            if (isChanges || p.overdue()) {
                needs.add(id);
            }
            switch (DueClassification.valueOf(p.dueClassification())) {
                case OVERDUE -> overdue.add(id);
                case DUE_TODAY -> today.add(id);
                case DUE_SOON -> soon.add(id);
                default -> later.add(id);
            }
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("needsAttention", needs.size());
        counts.put("awaitingApproval", awaiting.size());
        counts.put("changesRequested", changes.size());
        counts.put("overdue", overdue.size());
        counts.put("dueToday", today.size());
        counts.put("dueSoon", soon.size());
        counts.put("dueLater", later.size());
        return new AttentionGroups(needs, awaiting, changes, overdue, today, soon, later, counts);
    }
}
