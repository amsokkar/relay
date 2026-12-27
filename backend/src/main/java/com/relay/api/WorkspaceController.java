package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.relay.ledger.LedgerRepository;
import com.relay.payment.PaymentErrorEnvelope;
import com.relay.payment.PaymentRepository;
import com.relay.payment.WorkspaceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@code GET /api/workspace}: the role-scoped workspace payload (Requirements 4.2, 4.4, 4.5,
 * 11.7, 11.8, 11.12). Both roles read the same session workspace; the perspective header only
 * selects the DTO shape. A missing or malformed cookie is {@code 404 NOT_FOUND};
 * an expired (idle over 24 hours) or swept session is {@code 401 SESSION_EXPIRED}.
 *
 * <p>Activity: this endpoint deliberately does not touch {@code last_activity_at}. The same
 * endpoint serves background polling, which must never extend a session (design, Activity and
 * expiry). Task 3.5 owns the explicit user-initiated-load activity semantics.
 */
@RestController
@RequestMapping("/api/workspace")
public class WorkspaceController {
    private static final Set<String> DUE_FILTERS = Set.of("overdue", "due_today", "due_soon");

    private final PaymentRepository payments;
    private final WorkspaceRepository workspace;
    private final LedgerRepository ledger;
    private final Clock clock;

    @Autowired
    public WorkspaceController(PaymentRepository payments, WorkspaceRepository workspace,
                               LedgerRepository ledger, Clock clock) {
        this.payments = payments;
        this.workspace = workspace;
        this.ledger = ledger;
        this.clock = clock;
    }

    // One snapshot for payments, history, and the ledger-derived balance, so summaries stay consistent.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> get(
            @CookieValue(value = PaymentsController.SESSION_COOKIE, required = false) String sessionCookie,
            @RequestHeader(value = PaymentsController.PERSPECTIVE_HEADER, required = false) String perspectiveHeader,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "status", required = false) List<String> status,
            @RequestParam(value = "due", required = false) String due,
            @RequestParam(value = "rail", required = false) String rail,
            @RequestParam(value = "sort", required = false) String sort) {
        SessionLookup.Access access = SessionLookup.forRead(sessionCookie, payments);
        if (!access.active()) {
            return access.failure();
        }
        UUID sessionId = access.id();
        String perspective = perspectiveHeader == null ? "" : perspectiveHeader.trim();
        if (!WorkspaceAssembler.PREPARER.equals(perspective) && !WorkspaceAssembler.APPROVER.equals(perspective)) {
            return error(403, "FORBIDDEN_ROLE", "A valid role perspective is required.", null);
        }
        String dueFilter = due == null || due.isBlank() ? null : due.trim().toLowerCase();
        if (dueFilter != null && !DUE_FILTERS.contains(dueFilter)) {
            return error(400, "VALIDATION_ERROR", "Invalid filter.",
                    Map.of("due", "Must be one of overdue, due_today, due_soon."));
        }
        String railFilter = rail == null || rail.isBlank() ? null : rail.trim().toUpperCase();
        if (railFilter != null && !WorkspaceAssembler.RAILS.contains(railFilter)) {
            return error(400, "VALIDATION_ERROR", "Invalid filter.", Map.of("rail", "Must be ACH or WIRE."));
        }
        String sortOrder = sort == null || sort.isBlank() ? "PRIORITY" : sort.trim().toUpperCase();
        if (!WorkspaceAssembler.SORTS.contains(sortOrder)) {
            return error(400, "VALIDATION_ERROR", "Invalid sort.", Map.of("sort",
                    "Must be one of PRIORITY, NEWEST, DUE_FIRST, AMOUNT_DESC, AMOUNT_ASC."));
        }
        List<String> statuses = status == null ? List.of() : status.stream()
                .map(String::trim).filter(s -> !s.isEmpty()).map(String::toUpperCase).distinct().toList();
        String query = q == null ? null : q.trim();
        WorkspaceAssembler.Filters filters = new WorkspaceAssembler.Filters(
                query == null || query.isEmpty() ? null : query, statuses, dueFilter, railFilter, sortOrder);

        Integer generation = workspace.generation(sessionId).orElse(null);
        if (generation == null) {
            return error(404, "NOT_FOUND", "Resource not found.", null);
        }
        return ResponseEntity.ok(WorkspaceAssembler.assemble(perspective, generation, LocalDate.now(clock),
                clock.getZone().getId(),
                filters, workspace.payments(sessionId), workspace.revisions(sessionId),
                workspace.history(sessionId),
                WorkspaceAssembler.APPROVER.equals(perspective)
                        ? workspace.expectedInflow(sessionId) : Optional.empty(),
                WorkspaceAssembler.APPROVER.equals(perspective) ? ledger.availableBalance(sessionId) : null,
                WorkspaceAssembler.APPROVER.equals(perspective) ? workspace.nextOutcome(sessionId) : null,
                WorkspaceAssembler.APPROVER.equals(perspective) ? workspace.pendingResolutions(sessionId) : List.of()));
    }

    private static ResponseEntity<JsonNode> error(int status, String code, String message,
                                                  Map<String, String> fieldErrors) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(PaymentErrorEnvelope.error(code, message, fieldErrors));
    }
}
