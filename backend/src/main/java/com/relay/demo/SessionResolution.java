package com.relay.demo;

import java.util.UUID;

/**
 * Result of resolving a visitor's session from their cookie: the session that will serve the
 * request plus whether this resolution created it. Creation happens only when no valid session
 * resolved from the cookie (Requirements 9.9, 10.1); the created flag lets the HTTP layer set
 * the session cookie on exactly the response that performed the creation. {@code expired} is true
 * when the visitor presented a well-formed session cookie whose session had expired (inactive for
 * more than 24 hours, or already swept), so the UI can tell them their workspace expired
 * (Requirement 9.11); it implies {@code created}.
 */
public record SessionResolution(UUID sessionId, int generation, boolean created, boolean expired) {
}
