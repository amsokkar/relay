package com.relay.api;

/**
 * Body of {@code GET /api/session}. Carries no workspace or financial data and no session id (the
 * HttpOnly cookie is the only carrier). {@code sessionExpired} is true when the visitor's cookie
 * pointed at an expired or swept session and a fresh one was created (Requirement 9.11).
 */
public record SessionResponse(int generation, boolean sessionExpired) {
}
