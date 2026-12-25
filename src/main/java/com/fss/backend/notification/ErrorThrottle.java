package com.fss.backend.notification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Keeps error notifications readable: the same error is announced at most once per cooldown (the next message says how
 * often it repeated), and all errors together at most {@code maxPerHour} times per hour.
 */
final class ErrorThrottle {
    /** {@code pausedUntil} is set on the last message before the hourly limit silences further ones. */
    record Decision(boolean send, int repeats, Instant pausedUntil) {
        private static final Decision SKIP = new Decision(false, 0, null);
    }

    private static final Duration WINDOW = Duration.ofHours(1);
    private static final int MAX_KEYS = 200;

    private static final class State {
        private Instant lastSent;
        private int suppressed;
    }

    private final Clock clock;
    private final Duration cooldown;
    private final int maxPerHour;
    private final Map<String, State> states = new HashMap<>();
    private Instant windowStart;
    private int sentInWindow;

    ErrorThrottle(Clock clock, Duration cooldown, int maxPerHour) {
        this.clock = clock;
        this.cooldown = cooldown;
        this.maxPerHour = Math.max(1, maxPerHour);
    }

    synchronized Decision check(String key) {
        Instant now = clock.instant();
        if (windowStart == null || !now.isBefore(windowStart.plus(WINDOW))) {
            windowStart = now;
            sentInWindow = 0;
        }
        State state = states.get(key);
        if (state == null) {
            forgetIdleKeys(now);
            state = new State();
            states.put(key, state);
        }
        boolean coolingDown = state.lastSent != null && now.isBefore(state.lastSent.plus(cooldown));
        if (coolingDown || sentInWindow >= maxPerHour) {
            state.suppressed++;
            return Decision.SKIP;
        }
        int repeats = state.suppressed;
        state.lastSent = now;
        state.suppressed = 0;
        sentInWindow++;
        return new Decision(true, repeats, sentInWindow == maxPerHour ? windowStart.plus(WINDOW) : null);
    }

    /** Bounds the memory used when errors keep arriving with new keys. */
    private void forgetIdleKeys(Instant now) {
        if (states.size() < MAX_KEYS) return;
        states.values().removeIf(state -> state.suppressed == 0
                && (state.lastSent == null || !now.isBefore(state.lastSent.plus(cooldown))));
        if (states.size() >= MAX_KEYS) states.clear();
    }
}
