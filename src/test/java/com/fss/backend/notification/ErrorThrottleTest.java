package com.fss.backend.notification;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ErrorThrottleTest {
    private static final Instant START = Instant.parse("2026-12-25T00:00:00Z");
    private Instant now = START;
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };

    @Test
    void sameErrorIsAnnouncedOncePerCooldownWithItsRepeatCount() {
        ErrorThrottle throttle = new ErrorThrottle(clock, Duration.ofMinutes(10), 20);

        assertTrue(throttle.check("a").send());
        assertFalse(throttle.check("a").send());
        assertFalse(throttle.check("a").send());
        assertTrue(throttle.check("b").send(), "another error is not held back");

        now = START.plus(Duration.ofMinutes(10));
        ErrorThrottle.Decision next = throttle.check("a");
        assertTrue(next.send());
        assertEquals(2, next.repeats());
        assertNull(next.pausedUntil());
        assertFalse(throttle.check("a").send());
    }

    @Test
    void hourlyLimitSilencesEverythingUntilTheHourEnds() {
        ErrorThrottle throttle = new ErrorThrottle(clock, Duration.ofMinutes(10), 3);

        assertNull(throttle.check("a").pausedUntil());
        assertNull(throttle.check("b").pausedUntil());
        assertEquals(START.plus(Duration.ofHours(1)), throttle.check("c").pausedUntil(), "the last message says so");
        assertFalse(throttle.check("d").send());
        now = START.plus(Duration.ofMinutes(59));
        assertFalse(throttle.check("a").send());

        now = START.plus(Duration.ofHours(1));
        ErrorThrottle.Decision resumed = throttle.check("d");
        assertTrue(resumed.send());
        assertEquals(1, resumed.repeats());
    }

    @Test
    void manyDistinctErrorsDoNotGrowWithoutBound() {
        ErrorThrottle throttle = new ErrorThrottle(clock, Duration.ofMinutes(10), 5);
        for (int i = 0; i < 5_000; i++) throttle.check("key-" + i);
        now = START.plus(Duration.ofHours(2));
        assertTrue(throttle.check("after").send());
    }
}
