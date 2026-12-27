package com.relay;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * Mutating commands must carry the workspace generation. Test helpers pass their request bodies
 * through here so that a body without a {@code generation} member sends the session's current one;
 * tests that exercise a missing, null, or stale generation put the member in the body themselves.
 */
public final class GenerationSupport {

    private GenerationSupport() {
    }

    public static String withGeneration(JdbcTemplate jdbc, String session, String body) {
        if (body == null || body.contains("\"generation\"")) {
            return body;
        }
        String trimmed = body.stripLeading();
        if (!trimmed.startsWith("{")) {
            return body;
        }
        List<Integer> generation;
        try {
            generation = jdbc.queryForList("SELECT generation FROM demo_session WHERE id = ?::uuid",
                    Integer.class, session);
        } catch (RuntimeException notASessionId) {
            return body;
        }
        if (generation.isEmpty()) {
            return body;
        }
        String rest = trimmed.substring(1).stripLeading();
        return "{\"generation\":" + generation.get(0) + (rest.startsWith("}") ? "" : ",") + rest;
    }
}
