package com.relay.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.relay.payment.PaymentErrorEnvelope;
import com.relay.payment.PaymentRepository;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

/** Resolves the {@code relay_session} cookie to an existing, active session id; never creates sessions. */
final class SessionLookup {

    private SessionLookup() {
    }

    /**
     * Outcome of resolving a cookie. {@code id} is set for an active session. Otherwise the cookie
     * was absent or malformed ({@code expired == false}, a 404), or well-formed but pointing at a
     * session that is idle for more than 24 hours or already swept ({@code expired == true}, a 401).
     */
    record Access(UUID id, boolean expired) {
        boolean active() {
            return id != null;
        }

        ResponseEntity<JsonNode> failure() {
            return expired
                    ? ResponseEntity.status(401).contentType(MediaType.APPLICATION_JSON)
                            .body(PaymentErrorEnvelope.error("SESSION_EXPIRED",
                                    "Your demo session expired. Reload to start a new workspace.", null))
                    : ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON)
                            .body(PaymentErrorEnvelope.error("NOT_FOUND", "Resource not found.", null));
        }
    }

    /**
     * Session for a user-initiated mutating command: records activity, but only for a session that
     * is still active (inactive for 24 hours is expired and cannot be revived by a command).
     */
    static Access forCommand(String cookie, PaymentRepository payments) {
        UUID id = parse(cookie);
        if (id == null) {
            return new Access(null, false);
        }
        return payments.touchActiveSession(id) ? new Access(id, false) : new Access(null, true);
    }

    /** Session for a read: same 24h rule as commands, but never refreshes {@code last_activity_at}. */
    static Access forRead(String cookie, PaymentRepository payments) {
        UUID id = parse(cookie);
        if (id == null) {
            return new Access(null, false);
        }
        return payments.sessionActive(id) ? new Access(id, false) : new Access(null, true);
    }

    private static UUID parse(String cookie) {
        if (cookie == null) {
            return null;
        }
        try {
            return UUID.fromString(cookie.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
