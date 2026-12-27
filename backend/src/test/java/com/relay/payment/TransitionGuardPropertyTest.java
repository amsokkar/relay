package com.relay.payment;

import com.relay.payment.TransitionGuard.Allowed;
import com.relay.payment.TransitionGuard.Command;
import com.relay.payment.TransitionGuard.Decision;
import com.relay.payment.TransitionGuard.Forbidden;
import com.relay.payment.TransitionGuard.Invalid;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Property 5 (Requirements 3.1, 3.6-3.8) over randomly drawn (status, command, perspective)
 * triples, including statuses and perspectives outside the known sets. The oracle is an
 * independently written permitted table; terminal statuses absorb every command; approval is the only edge
 * into PROCESSING.
 */
class TransitionGuardPropertyTest {

    private static final Set<String> PERMITTED = Set.of(
            "APPROVE|APPROVER|PENDING_APPROVAL|PROCESSING",
            "REQUEST_CHANGES|APPROVER|PENDING_APPROVAL|CHANGES_REQUESTED",
            "REJECT|APPROVER|PENDING_APPROVAL|REJECTED",
            "WITHDRAW|PREPARER|PENDING_APPROVAL|WITHDRAWN",
            "RESUBMIT|PREPARER|CHANGES_REQUESTED|PENDING_APPROVAL");

    private static final Set<String> TERMINALS = Set.of("WITHDRAWN", "REJECTED", "COMPLETED", "FAILED");

    @Provide
    Arbitrary<String> statuses() {
        return Arbitraries.oneOf(
                Arbitraries.of("PENDING_APPROVAL", "CHANGES_REQUESTED", "PROCESSING", "UNCERTAIN", "COMPLETED",
                        "FAILED", "REJECTED", "WITHDRAWN"),
                Arbitraries.strings().alpha().numeric().withChars('_').ofMaxLength(12));
    }

    @Provide
    Arbitrary<String> terminalStatuses() {
        return Arbitraries.of(TERMINALS.toArray(String[]::new));
    }

    @Provide
    Arbitrary<String> perspectives() {
        return Arbitraries.oneOf(Arbitraries.of("PREPARER", "APPROVER", "preparer", "approver", "ADMIN", "").injectNull(0.1),
                Arbitraries.strings().alpha().ofMaxLength(10));
    }

    @Provide
    Arbitrary<Command> commands() {
        return Arbitraries.of(Command.values());
    }

    @Property
    void aTripleIsAllowedExactlyWhenItIsInThePermittedTable(@ForAll("statuses") String status,
                                                            @ForAll("commands") Command command,
                                                            @ForAll("perspectives") String perspective) {
        Decision decision = TransitionGuard.evaluate(command, perspective, status);
        String match = PERMITTED.stream().filter(p -> p.startsWith(command + "|" + perspective + "|" + status + "|"))
                .findFirst().orElse(null);
        if (match == null) {
            assertFalse(decision instanceof Allowed, command + "/" + perspective + "/" + status);
        } else {
            Allowed allowed = assertInstanceOf(Allowed.class, decision);
            assertEquals(match.substring(match.lastIndexOf('|') + 1), allowed.to());
        }
    }

    @Property
    void unauthorizedPerspectivesAreForbiddenAndAuthorizedOnesWithTheWrongStateAreInvalid(
            @ForAll("statuses") String status, @ForAll("commands") Command command,
            @ForAll("perspectives") String perspective) {
        Decision decision = TransitionGuard.evaluate(command, perspective, status);
        boolean authorized = TransitionGuard.roleFor(command).equals(perspective);
        if (!authorized) {
            assertInstanceOf(Forbidden.class, decision);
        } else if (!(decision instanceof Allowed)) {
            assertEquals(new Invalid(status), decision);
        }
    }

    @Property
    void terminalStatusesAbsorbEveryCommandFromEveryPerspective(@ForAll("terminalStatuses") String terminal,
                                                                @ForAll("commands") Command command,
                                                                @ForAll("perspectives") String perspective) {
        assertFalse(TransitionGuard.evaluate(command, perspective, terminal) instanceof Allowed);
        // No permitted edge leaves a terminal status.
        assertTrue(TransitionGuard.table().stream().noneMatch(t -> t.from().equals(terminal)));
    }

    @Property
    void noTransitionEverEntersUncertainOrCompletion(@ForAll("statuses") String status,
                                                      @ForAll("commands") Command command,
                                                      @ForAll("perspectives") String perspective) {
        if (TransitionGuard.evaluate(command, perspective, status) instanceof Allowed allowed) {
            assertFalse(Set.of("UNCERTAIN", "COMPLETED", "FAILED").contains(allowed.to()));
        }
    }

    @Property(tries = 100)
    void approvalIsTheOnlyEdgeIntoProcessing() {
        assertTrue(TransitionGuard.table().stream().filter(t -> t.to().equals("PROCESSING"))
                .allMatch(t -> t.command() == Command.APPROVE));
    }
}
