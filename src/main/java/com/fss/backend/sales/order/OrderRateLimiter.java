package com.fss.backend.sales.order;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Caps how many orders one network address may place per hour. Kept in memory: the shop runs a single instance, and a
 * restart only resets the count.
 */
@Component
public class OrderRateLimiter {
    private static final long WINDOW_MILLIS = Duration.ofHours(1).toMillis();
    private static final int MAX_TRACKED_ADDRESSES = 5_000;

    private final int maxPerHour;
    private final LongSupplier clock;
    private final Map<String, ArrayDeque<Long>> recent = new HashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public OrderRateLimiter(@Value("${app.orders.max-per-ip-per-hour:5}") int maxPerHour) {
        this(maxPerHour, System::currentTimeMillis);
    }

    OrderRateLimiter(int maxPerHour, LongSupplier clock) {
        this.maxPerHour = maxPerHour;
        this.clock = clock;
    }

    /** Takes one of the address's slots for this hour; false when none is left. A limit of 0 turns the check off. */
    public synchronized boolean tryAcquire(String address) {
        if (maxPerHour <= 0 || address == null) return true;
        long now = clock.getAsLong();
        if (recent.size() >= MAX_TRACKED_ADDRESSES && !recent.containsKey(address)) {
            recent.values().removeIf(times -> expire(times, now).isEmpty());
            // Still full of live addresses: forget them rather than grow without bound.
            if (recent.size() >= MAX_TRACKED_ADDRESSES) recent.clear();
        }
        ArrayDeque<Long> times = expire(recent.computeIfAbsent(address, key -> new ArrayDeque<>()), now);
        if (times.size() >= maxPerHour) return false;
        times.addLast(now);
        return true;
    }

    /** Gives the slot back when the order was not placed after all (out of stock, invalid coupon, ...). */
    public synchronized void release(String address) {
        if (address == null) return;
        ArrayDeque<Long> times = recent.get(address);
        if (times == null) return;
        times.pollLast();
        if (times.isEmpty()) recent.remove(address);
    }

    private static ArrayDeque<Long> expire(ArrayDeque<Long> times, long now) {
        while (!times.isEmpty() && now - times.peekFirst() >= WINDOW_MILLIS) times.pollFirst();
        return times;
    }
}
