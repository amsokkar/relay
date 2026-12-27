package com.relay.payment;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The single, data-driven lifecycle transition table (Requirements 3.1, 3.6-3.8; Property 5).
 * Every lifecycle command is validated here against the actor perspective and the payment's
 * current status before any mutation. Perspective is checked first (403), then state (409).
 *
 * <p>Approval (PENDING_APPROVAL to PROCESSING) is the only edge into PROCESSING. The processing
 * transitions (settlement, failure, uncertain, verification) are absent until Increment 3.
 */
public final class TransitionGuard {

    public static final String PREPARER = "PREPARER";
    public static final String APPROVER = "APPROVER";

    public enum Command { APPROVE, REQUEST_CHANGES, REJECT, WITHDRAW, RESUBMIT }

    /** One permitted edge: command, source status, target status, and the only role that may do it. */
    public record Transition(Command command, String from, String to, String role) {
    }

    public sealed interface Decision permits Allowed, Forbidden, Invalid {
    }

    /** The command may run; {@code to} is the resulting status. */
    public record Allowed(String to) implements Decision {
    }

    /** The perspective may not issue this command at all. */
    public record Forbidden() implements Decision {
    }

    /** The command is not valid for the payment's current status. */
    public record Invalid(String currentStatus) implements Decision {
    }

    private static final List<Transition> TABLE = List.of(
            new Transition(Command.APPROVE, "PENDING_APPROVAL", "PROCESSING", APPROVER),
            new Transition(Command.REQUEST_CHANGES, "PENDING_APPROVAL", "CHANGES_REQUESTED", APPROVER),
            new Transition(Command.REJECT, "PENDING_APPROVAL", "REJECTED", APPROVER),
            new Transition(Command.WITHDRAW, "PENDING_APPROVAL", "WITHDRAWN", PREPARER),
            new Transition(Command.RESUBMIT, "CHANGES_REQUESTED", "PENDING_APPROVAL", PREPARER));

    /** Statuses that permit no further lifecycle action (Requirement 3.6). */
    public static final Set<String> TERMINAL_STATUSES = Set.of("WITHDRAWN", "REJECTED", "COMPLETED", "FAILED");

    private TransitionGuard() {
    }

    public static List<Transition> table() {
        return TABLE;
    }

    public static Decision evaluate(Command command, String perspective, String currentStatus) {
        Optional<String> requiredRole = TABLE.stream().filter(t -> t.command() == command)
                .map(Transition::role).findFirst();
        if (requiredRole.isEmpty() || !requiredRole.get().equals(perspective)) {
            return new Forbidden();
        }
        return TABLE.stream()
                .filter(t -> t.command() == command && t.from().equals(currentStatus))
                .findFirst()
                .<Decision>map(t -> new Allowed(t.to()))
                .orElseGet(() -> new Invalid(currentStatus));
    }

    /** The only role permitted to issue the command. */
    public static String roleFor(Command command) {
        return TABLE.stream().filter(t -> t.command() == command).map(Transition::role).findFirst()
                .orElseThrow();
    }
}
