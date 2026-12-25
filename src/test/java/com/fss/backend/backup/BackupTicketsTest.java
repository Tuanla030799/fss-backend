package com.fss.backend.backup;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BackupTicketsTest {
    private Instant now = Instant.parse("2026-12-25T00:00:00Z");
    private final BackupTickets tickets = new BackupTickets(new Clock() {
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
    });

    @Test
    void ticketWorksOnceBeforeItExpires() {
        UUID admin = UUID.randomUUID();
        String ticket = tickets.issue(BackupType.IMAGES, "2026-12", admin);
        now = now.plus(BackupTickets.TTL).minusMillis(1);

        BackupTickets.Grant grant = tickets.redeem(ticket);
        assertEquals(BackupType.IMAGES, grant.type());
        assertEquals("2026-12", grant.month());
        assertEquals(admin, grant.adminId());
        assertNull(tickets.redeem(ticket), "already used");
        assertNull(tickets.redeem("unknown"));
    }

    @Test
    void expiredTicketIsRejected() {
        String ticket = tickets.issue(BackupType.DATABASE, null, UUID.randomUUID());
        now = now.plus(BackupTickets.TTL).plus(Duration.ofMillis(1));
        assertNull(tickets.redeem(ticket));
    }
}
