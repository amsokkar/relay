package com.relay.api;

import com.relay.demo.SessionResolution;
import com.relay.demo.SessionResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/session}: resolves the visitor's demo session from the {@code relay_session}
 * cookie, creating and seeding one only when no valid session resolves (Requirements 9.1, 9.9,
 * 10.1). Perspective-agnostic by design: both roles may call it and the response carries no
 * financial data. The workspace payload itself belongs to a later task.
 *
 * <p>The cookie is written only on the response that created the session, which keeps creation
 * exactly-once per visitor: subsequent requests resolve the existing session and reseed nothing.
 */
@RestController
@RequestMapping("/api/session")
public class SessionController {

    private final SessionResolver sessionResolver;
    private final boolean cookieSecure;

    public SessionController(SessionResolver sessionResolver,
                             @Value("${relay.session.cookie-secure:false}") boolean cookieSecure) {
        this.sessionResolver = sessionResolver;
        this.cookieSecure = cookieSecure;
    }

    @GetMapping
    public ResponseEntity<SessionResponse> currentSession(HttpServletRequest request) {
        SessionResolution resolution = sessionResolver.resolve(extractSessionCookie(request));
        SessionResponse body = new SessionResponse(resolution.generation(), resolution.expired());
        if (!resolution.created()) {
            return ResponseEntity.ok(body);
        }
        ResponseCookie cookie = ResponseCookie
                .from(SessionResolver.SESSION_COOKIE_NAME, resolution.sessionId().toString())
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path("/")
                // Expiry is decided server-side from last activity (24h inactivity, Requirement 9.11).
                // The cookie outlives it so a returning visitor can be told the workspace expired.
                .maxAge(Duration.ofDays(30))
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(body);
    }

    private static String extractSessionCookie(HttpServletRequest request) {
        jakarta.servlet.http.Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (jakarta.servlet.http.Cookie cookie : cookies) {
            if (SessionResolver.SESSION_COOKIE_NAME.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }
}
