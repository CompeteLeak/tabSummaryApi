package com.competeleak.summarizer.service;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory sliding-window limiter: allows at most {@code max} hits per key within {@code window}.
 *
 * State lives in this process only, which is fine for a single Railway replica. If the service is
 * ever scaled to more than one replica, each replica will enforce its own limit.
 */
@Component
public class RequestThrottle {

    /** Above this many tracked keys, expired ones are swept so memory can't grow without bound. */
    private static final int SWEEP_THRESHOLD = 10_000;

    private final Map<String, Deque<Instant>> hits = new ConcurrentHashMap<>();
    private final Clock clock;

    public RequestThrottle() {
        this(Clock.systemUTC());
    }

    RequestThrottle(Clock clock) {
        this.clock = clock;
    }

    /** Records a hit and returns true if it is within the limit; returns false (and records nothing) otherwise. */
    public boolean tryAcquire(String key, int max, Duration window) {
        Instant now = clock.instant();
        Instant cutoff = now.minus(window);
        boolean[] allowed = {false};

        hits.compute(key, (k, timestamps) -> {
            Deque<Instant> q = timestamps != null ? timestamps : new ArrayDeque<>();
            while (!q.isEmpty() && !q.peekFirst().isAfter(cutoff)) {
                q.pollFirst();
            }
            if (q.size() < max) {
                q.addLast(now);
                allowed[0] = true;
            }
            return q;
        });

        if (hits.size() > SWEEP_THRESHOLD) {
            sweep(cutoff);
        }
        return allowed[0];
    }

    private void sweep(Instant cutoff) {
        hits.entrySet().removeIf(e -> {
            Instant last = e.getValue().peekLast();
            return last == null || !last.isAfter(cutoff);
        });
    }

    int trackedKeys() {
        return hits.size();
    }
}
