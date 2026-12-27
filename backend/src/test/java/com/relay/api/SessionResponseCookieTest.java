package com.relay.api;

import com.relay.demo.SessionResolution;
import com.relay.demo.SessionResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M2: the session id travels only in the cookie, and the cookie's Secure flag follows the property. */
class SessionResponseCookieTest {

    private static final UUID ID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    /** Resolver that always "creates" a session, so the controller writes the cookie. */
    private static final class CreatingResolver extends SessionResolver {
        CreatingResolver() {
            super(null);
        }

        @Override
        public SessionResolution resolve(String cookieValue) {
            return new SessionResolution(ID, 3, true, true);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cookieIsSecureOnlyWhenConfiguredAndBodyCarriesNoSessionId(boolean secure) throws Exception {
        SessionController controller = new SessionController(new CreatingResolver(), secure);
        HttpServletRequest request = new MockHttpServletRequest("GET", "/api/session");

        ResponseEntity<SessionResponse> response = controller.currentSession(request);

        assertEquals(new SessionResponse(3, true), response.getBody());
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(response.getBody());
        assertEquals("{\"generation\":3,\"sessionExpired\":true}", json);
        assertFalse(json.contains(ID.toString()));
        String cookie = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertTrue(cookie.startsWith("relay_session=" + ID));
        assertTrue(cookie.contains("HttpOnly"));
        assertTrue(cookie.contains("SameSite=Lax"));
        assertTrue(cookie.contains("Path=/"));
        assertTrue(cookie.contains("Max-Age=2592000"));
        assertEquals(secure, cookie.contains("Secure"));
    }
}
