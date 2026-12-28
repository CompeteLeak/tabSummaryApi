package com.competeleak.summarizer.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class RequestThrottleTest {

    /** A clock the test can move forward. */
    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-28T12:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void advance(Duration d) { now = now.plus(d); }
    }

    private final MutableClock clock = new MutableClock();
    private final RequestThrottle throttle = new RequestThrottle(clock);
    private static final Duration HOUR = Duration.ofHours(1);

    @Test
    void allowsUpToMax_thenBlocks() {
        assertTrue(throttle.tryAcquire("k", 3, HOUR));
        assertTrue(throttle.tryAcquire("k", 3, HOUR));
        assertTrue(throttle.tryAcquire("k", 3, HOUR));
        assertFalse(throttle.tryAcquire("k", 3, HOUR));
    }

    @Test
    void keysAreIndependent() {
        assertTrue(throttle.tryAcquire("a", 1, HOUR));
        assertFalse(throttle.tryAcquire("a", 1, HOUR));
        assertTrue(throttle.tryAcquire("b", 1, HOUR));
    }

    @Test
    void allowsAgainOnceWindowPasses() {
        assertTrue(throttle.tryAcquire("k", 1, HOUR));
        clock.advance(Duration.ofMinutes(59));
        assertFalse(throttle.tryAcquire("k", 1, HOUR));
        clock.advance(Duration.ofMinutes(1));
        assertTrue(throttle.tryAcquire("k", 1, HOUR));
    }

    @Test
    void blockedAttemptsDoNotExtendTheWindow() {
        assertTrue(throttle.tryAcquire("k", 1, HOUR));
        clock.advance(Duration.ofMinutes(30));
        assertFalse(throttle.tryAcquire("k", 1, HOUR)); // rejected, not recorded
        clock.advance(Duration.ofMinutes(30));
        assertTrue(throttle.tryAcquire("k", 1, HOUR));
    }

    @Test
    void expiredKeysAreSweptWhenManyAreTracked() {
        for (int i = 0; i <= 10_000; i++) {
            throttle.tryAcquire("old-" + i, 1, HOUR);
        }
        clock.advance(Duration.ofHours(2));
        throttle.tryAcquire("fresh", 1, HOUR);
        assertEquals(1, throttle.trackedKeys());
    }
}
