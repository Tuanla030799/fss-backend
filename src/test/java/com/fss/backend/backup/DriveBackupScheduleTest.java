package com.fss.backend.backup;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DriveBackupScheduleTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Duration RETRY_AFTER = Duration.ofHours(6);

    @Test
    void runsOnceAWeekFromTheConfiguredHourAndCatchesUpAfterDowntime() {
        assertFalse(due("2026-12-25T02:59", "2026-12-18", null), "too early");
        assertTrue(due("2026-12-25T03:00", "2026-12-18", null));
        assertTrue(due("2026-12-25T03:00", null, null), "never ran before");
        assertFalse(due("2026-12-25T03:15", "2026-12-25", null), "today is done");
        assertFalse(due("2026-12-26T03:00", "2026-12-25", null), "one day later is too soon");
        assertFalse(due("2026-12-31T23:59", "2026-12-25", null), "six days later is too soon");
        assertTrue(due("2027-01-01T03:00", "2026-12-25", null));
        // The app was down at 03:00, or for a few days: the backup still happens as soon as it is back.
        assertTrue(due("2026-12-25T17:40", "2026-12-18", null));
        assertTrue(due("2026-12-25T03:00", "2026-12-10", null));
    }

    @Test
    void anIntervalOfOneDayRunsEveryDay() {
        assertFalse(DriveBackupService.isDue(at("2026-12-25T23:59"), 3, 1, "2026-12-25", null, RETRY_AFTER));
        assertFalse(DriveBackupService.isDue(at("2026-12-26T02:59"), 3, 1, "2026-12-25", null, RETRY_AFTER));
        assertTrue(DriveBackupService.isDue(at("2026-12-26T03:00"), 3, 1, "2026-12-25", null, RETRY_AFTER));
    }

    @Test
    void waitsAfterAFailureInsteadOfRetryingEveryFewMinutes() {
        Instant failedAt = at("2026-12-25T03:00").toInstant();
        assertFalse(due("2026-12-25T03:15", "2026-12-18", failedAt));
        assertFalse(due("2026-12-25T08:59", "2026-12-18", failedAt));
        assertTrue(due("2026-12-25T09:00", "2026-12-18", failedAt));
    }

    private static boolean due(String now, String lastDatabaseDay, Instant lastFailure) {
        return DriveBackupService.isDue(at(now), 3, 7, lastDatabaseDay, lastFailure, RETRY_AFTER);
    }

    private static ZonedDateTime at(String localDateTime) {
        return java.time.LocalDateTime.parse(localDateTime).atZone(ZONE);
    }
}
