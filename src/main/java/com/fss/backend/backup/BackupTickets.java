package com.fss.backend.backup;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One-time, short-lived download tickets. The browser downloads a backup by plain navigation (so hundreds of MB are
 * written straight to disk), which cannot carry the Authorization header; the ticket replaces it for that one request.
 * Kept in memory: the app runs on a single instance, and a restart only means clicking the button again.
 */
final class BackupTickets {
    static final Duration TTL = Duration.ofSeconds(60);

    /** {@code month}: the only month of an image backup, {@code null} for everything. */
    record Grant(BackupType type, String month, UUID adminId, Instant expiresAt) {}

    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;

    BackupTickets(Clock clock) {
        this.clock = clock;
    }

    String issue(BackupType type, String month, UUID adminId) {
        Instant now = clock.instant();
        grants.values().removeIf(grant -> !grant.expiresAt().isAfter(now));
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        grants.put(ticket, new Grant(type, month, adminId, now.plus(TTL)));
        return ticket;
    }

    /** Consumes the ticket; {@code null} when it is unknown, already used or expired. */
    Grant redeem(String ticket) {
        Grant grant = grants.remove(ticket);
        return grant == null || !grant.expiresAt().isAfter(clock.instant()) ? null : grant;
    }
}
