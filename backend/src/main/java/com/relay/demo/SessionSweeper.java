package com.relay.demo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically deletes sessions inactive for more than 24 hours (Requirement 9.10-9.11). The
 * access-time guard in {@link DemoSessionService#lookup} already refuses to revive an expired
 * session; this sweep only reclaims its rows. Disabled together with all scheduling via
 * {@code relay.scheduling.enabled=false}.
 */
@Component
@ConditionalOnProperty(name = "relay.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SessionSweeper {

    private static final Logger LOG = LoggerFactory.getLogger(SessionSweeper.class);

    private final DemoSessionService sessions;

    public SessionSweeper(DemoSessionService sessions) {
        this.sessions = sessions;
    }

    @Scheduled(fixedDelayString = "${relay.session.sweep-interval-ms:3600000}",
            initialDelayString = "${relay.session.sweep-initial-delay-ms:60000}")
    public void sweep() {
        try {
            int removed = sessions.sweepExpiredSessions();
            if (removed > 0) {
                LOG.info("Expired {} inactive demo session(s)", removed);
            }
        } catch (RuntimeException e) {
            LOG.warn("Session sweep failed: {}", e.toString());
        }
    }
}
