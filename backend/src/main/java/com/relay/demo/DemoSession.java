package com.relay.demo;

import java.util.UUID;

/**
 * An existing demo session resolved from persistence: its opaque identity and current workspace
 * generation. Carries no workspace state itself; every query touching session-owned data takes
 * the session id as an explicit filter (Requirement 10.1).
 */
public record DemoSession(UUID sessionId, int generation) {
}
