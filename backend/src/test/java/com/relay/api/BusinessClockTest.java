package com.relay.api;

import com.relay.payment.DueClassification;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Business-zone date derivation and configuration (no database). */
class BusinessClockTest {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");

    private static LocalDate businessDate(String instant) {
        return LocalDate.now(Clock.fixed(Instant.parse(instant), LA));
    }

    @Test
    void businessDateIsTheLosAngelesDateNotTheUtcDate() {
        assertEquals(LocalDate.of(2030, 6, 14), businessDate("2030-06-15T02:30:00Z")); // PDT
        assertEquals(LocalDate.of(2030, 6, 15), businessDate("2030-06-15T08:30:00Z"));
        assertEquals(LocalDate.of(2030, 1, 14), businessDate("2030-01-15T07:30:00Z")); // PST
    }

    @Test
    void dueTodayInLosAngelesWouldHaveBeenOverdueUnderUtc() {
        Instant instant = Instant.parse("2030-06-15T02:30:00Z");
        LocalDate due = LocalDate.of(2030, 6, 14);
        assertEquals(DueClassification.DUE_TODAY, DueClassification.classify(
                "PENDING_APPROVAL", due, LocalDate.now(Clock.fixed(instant, LA))));
        assertEquals(DueClassification.OVERDUE, DueClassification.classify(
                "PENDING_APPROVAL", due, LocalDate.now(Clock.fixed(instant, ZoneOffset.UTC))));
    }

    @Test
    void defaultZoneIsLosAngeles() {
        new ApplicationContextRunner().withUserConfiguration(ClockConfig.class).run(ctx ->
                assertEquals(LA, ctx.getBean(Clock.class).getZone()));
    }

    @Test
    void configuredZoneIsUsed() {
        new ApplicationContextRunner().withUserConfiguration(ClockConfig.class)
                .withPropertyValues("relay.business-zone=Europe/Paris").run(ctx ->
                        assertEquals(ZoneId.of("Europe/Paris"), ctx.getBean(Clock.class).getZone()));
    }

    @Test
    void invalidZoneFailsFastWithClearMessage() {
        new ApplicationContextRunner().withUserConfiguration(ClockConfig.class)
                .withPropertyValues("relay.business-zone=Not/AZone").run(ctx -> {
                    Throwable root = ctx.getStartupFailure();
                    assertTrue(root != null);
                    while (root.getCause() != null && !(root instanceof IllegalStateException
                            && String.valueOf(root.getMessage()).startsWith("Invalid relay.business-zone"))) {
                        root = root.getCause();
                    }
                    assertTrue(root.getMessage().contains("Invalid relay.business-zone 'Not/AZone'"));
                });
        assertThrows(IllegalStateException.class, () -> ClockConfig.parseZone("bogus zone"));
    }
}
