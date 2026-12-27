package com.relay.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.ZoneId;

/**
 * The single business clock. Every business date (due classification, seeded due dates) is
 * derived as {@code LocalDate.now(clock)} in the configured business zone, never in the server's
 * zone. Tests override the bean to fix the business date.
 */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {

    public static final String DEFAULT_BUSINESS_ZONE = "America/Los_Angeles";

    @Bean
    Clock businessClock(@Value("${relay.business-zone:" + DEFAULT_BUSINESS_ZONE + "}") String businessZone) {
        return Clock.system(parseZone(businessZone));
    }

    /** Parses the configured zone id, failing fast with a clear message when it is invalid. */
    static ZoneId parseZone(String zoneId) {
        try {
            return ZoneId.of(zoneId == null ? "" : zoneId.trim());
        } catch (DateTimeException e) {
            throw new IllegalStateException("Invalid relay.business-zone '" + zoneId
                    + "': expected an IANA zone id such as " + DEFAULT_BUSINESS_ZONE, e);
        }
    }
}
