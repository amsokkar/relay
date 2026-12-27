package com.relay.payment;

import com.relay.payment.TransitionGuard.Allowed;
import com.relay.payment.TransitionGuard.Command;
import com.relay.payment.TransitionGuard.Decision;
import com.relay.payment.TransitionGuard.Forbidden;
import com.relay.payment.TransitionGuard.Invalid;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** Property 5 for the commands available through Increment 2: exact table, absorbing terminals, roles. */
class TransitionGuardTest {

    private static final List<String> STATUSES = List.of("PENDING_APPROVAL", "CHANGES_REQUESTED", "PROCESSING",
            "UNCERTAIN", "COMPLETED", "FAILED", "REJECTED", "WITHDRAWN");
    private static final List<String> ROLES = List.of("PREPARER", "APPROVER");

    @Test
    void permitsExactlyTheDocumentedTransitions() {
        Set<String> permitted = new HashSet<>();
        for (Command command : Command.values()) {
            for (String role : ROLES) {
                for (String status : STATUSES) {
                    if (TransitionGuard.evaluate(command, role, status) instanceof Allowed allowed) {
                        permitted.add(command + ":" + role + ":" + status + "->" + allowed.to());
                    }
                }
            }
        }
        assertEquals(Set.of(
                "APPROVE:APPROVER:PENDING_APPROVAL->PROCESSING",
                "REQUEST_CHANGES:APPROVER:PENDING_APPROVAL->CHANGES_REQUESTED",
                "REJECT:APPROVER:PENDING_APPROVAL->REJECTED",
                "WITHDRAW:PREPARER:PENDING_APPROVAL->WITHDRAWN",
                "RESUBMIT:PREPARER:CHANGES_REQUESTED->PENDING_APPROVAL"), permitted);
    }

    @Test
    void terminalStatesAcceptNothingFromAnyRole() {
        for (String terminal : TransitionGuard.TERMINAL_STATUSES) {
            for (Command command : Command.values()) {
                for (String role : ROLES) {
                    Decision d = TransitionGuard.evaluate(command, role, terminal);
                    assertEquals(false, d instanceof Allowed, command + " " + role + " " + terminal);
                }
            }
        }
    }

    @Test
    void wrongRoleIsForbiddenRegardlessOfStateAndRightRoleWrongStateIsInvalid() {
        for (String status : STATUSES) {
            assertInstanceOf(Forbidden.class, TransitionGuard.evaluate(Command.REJECT, "PREPARER", status));
            assertInstanceOf(Forbidden.class, TransitionGuard.evaluate(Command.WITHDRAW, "APPROVER", status));
            assertInstanceOf(Forbidden.class, TransitionGuard.evaluate(Command.RESUBMIT, null, status));
        }
        assertEquals(new Invalid("REJECTED"), TransitionGuard.evaluate(Command.REJECT, "APPROVER", "REJECTED"));
        assertEquals(new Invalid("PENDING_APPROVAL"),
                TransitionGuard.evaluate(Command.RESUBMIT, "PREPARER", "PENDING_APPROVAL"));
    }
}
