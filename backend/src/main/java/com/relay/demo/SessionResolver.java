package com.relay.demo;

import java.util.UUID;

/**
 * Resolves the visitor's demo session from the opaque {@code relay_session} cookie value
 * (Requirements 9.9, 9.10 basis). A valid existing cookie value reconnects the visitor to their
 * session state; an absent, malformed, or unknown value yields creation of a fresh seeded
 * session. HTTP concerns stop here: the cookie itself is written only by the session endpoint
 * and only on the response that created the session.
 */
public class SessionResolver {

    /** Opaque HttpOnly cookie carrying the demo session id, scoped to the single origin. */
    public static final String SESSION_COOKIE_NAME = "relay_session";

    private final DemoSessionService demoSessionService;

    public SessionResolver(DemoSessionService demoSessionService) {
        this.demoSessionService = demoSessionService;
    }

    /**
     * Resolves the session for a request carrying the given raw {@code relay_session} cookie
     * value, creating and seeding a new session only when no valid session resolves from it.
     */
    public SessionResolution resolve(String cookieValue) {
        UUID existingSessionId = parseCookieValue(cookieValue);
        DemoSessionService.Lookup lookup = demoSessionService.lookup(existingSessionId);
        if (lookup.session().isPresent()) {
            DemoSession session = lookup.session().get();
            return new SessionResolution(session.sessionId(), session.generation(), false, false);
        }
        DemoSession created = demoSessionService.createSession();
        // A well-formed cookie that no longer resolves to a live session means the workspace expired.
        return new SessionResolution(created.sessionId(), created.generation(), true,
                existingSessionId != null);
    }

    private static UUID parseCookieValue(String cookieValue) {
        if (cookieValue == null || cookieValue.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(cookieValue.trim());
        } catch (IllegalArgumentException invalidOpaqueValue) {
            return null;
        }
    }
}
