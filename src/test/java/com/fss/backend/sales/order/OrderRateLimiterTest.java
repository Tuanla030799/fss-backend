package com.fss.backend.sales.order;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderRateLimiterTest {
    private final AtomicLong now = new AtomicLong(1_000_000);

    @Test
    void allowsTheConfiguredNumberPerAddressPerHour() {
        OrderRateLimiter limiter = new OrderRateLimiter(2, now::get);
        assertTrue(limiter.tryAcquire("1.1.1.1"));
        now.addAndGet(Duration.ofMinutes(30).toMillis());
        assertTrue(limiter.tryAcquire("1.1.1.1"));
        assertFalse(limiter.tryAcquire("1.1.1.1"));
        assertTrue(limiter.tryAcquire("2.2.2.2"), "other addresses are counted separately");

        // The first order is now more than an hour old, the second one is not.
        now.addAndGet(Duration.ofMinutes(31).toMillis());
        assertTrue(limiter.tryAcquire("1.1.1.1"));
        assertFalse(limiter.tryAcquire("1.1.1.1"));
    }

    @Test
    void aReleasedSlotCanBeUsedAgain() {
        OrderRateLimiter limiter = new OrderRateLimiter(1, now::get);
        assertTrue(limiter.tryAcquire("1.1.1.1"));
        limiter.release("1.1.1.1");
        limiter.release("1.1.1.1");
        limiter.release("never-seen");
        assertTrue(limiter.tryAcquire("1.1.1.1"));
        assertFalse(limiter.tryAcquire("1.1.1.1"));
    }

    @Test
    void zeroTurnsTheLimitOff() {
        OrderRateLimiter limiter = new OrderRateLimiter(0, now::get);
        for (int i = 0; i < 100; i++) assertTrue(limiter.tryAcquire("1.1.1.1"));
    }

    @Test
    void staysBoundedUnderManyAddresses() {
        OrderRateLimiter limiter = new OrderRateLimiter(1, now::get);
        for (int i = 0; i < 20_000; i++) assertTrue(limiter.tryAcquire("address-" + i));
        assertFalse(limiter.tryAcquire("address-19999"), "recent addresses are still limited");
    }
}
