package com.minebridge.linkedplayer.domain;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;

/**
 * Thread-safe, bounded in-memory sliding-window rate limiter.
 *
 * <p><strong>Scope:</strong> This limiter is process-local and in-memory only;
 * it does not persist across server restarts or synchronize across distributed
 * nodes.
 *
 * <p><strong>Capacity-exhaustion policy:</strong> When the number of tracked
 * keys reaches {@code maxTrackedKeys}, expired keys are evicted first. If
 * {@code maxTrackedKeys} active keys are still present, new unknown keys are
 * rejected (fail-closed, returning {@code false}) rather than discarding active
 * rate-limit history.
 */
public final class SlidingWindowRateLimiter implements RateLimiter {
    private final int maxAttempts;
    private final Duration window;
    private final Clock clock;
    private final int maxTrackedKeys;
    private final Map<String, Deque<Instant>> buckets = new HashMap<>();

    public SlidingWindowRateLimiter(int maxAttempts, Duration window, Clock clock) {
        this(maxAttempts, window, clock, 10_000);
    }

    public SlidingWindowRateLimiter(
        int maxAttempts,
        Duration window,
        Clock clock,
        int maxTrackedKeys) {
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }
        Objects.requireNonNull(window, "window");
        if (window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("window must be positive");
        }
        this.maxAttempts = maxAttempts;
        this.window = window;
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxTrackedKeys <= 0) {
            throw new IllegalArgumentException("maxTrackedKeys must be positive");
        }
        this.maxTrackedKeys = maxTrackedKeys;
    }

    @Override
    public synchronized boolean tryAcquire(String key) {
        Objects.requireNonNull(key, "key");
        Instant now = clock.instant();
        Instant cutoff = now.minus(window);

        Deque<Instant> timestamps = buckets.get(key);
        if (timestamps == null) {
            if (buckets.size() >= maxTrackedKeys) {
                evictExpired(cutoff);
            }
            if (buckets.size() >= maxTrackedKeys) {
                return false;
            }
            timestamps = new ArrayDeque<>();
            buckets.put(key, timestamps);
        } else {
            while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
                timestamps.removeFirst();
            }
        }

        if (timestamps.size() >= maxAttempts) {
            return false;
        }
        timestamps.addLast(now);
        return true;
    }

    synchronized int trackedKeyCount() {
        return buckets.size();
    }

    private void evictExpired(Instant cutoff) {
        Iterator<Map.Entry<String, Deque<Instant>>> iterator = buckets.entrySet().iterator();
        while (iterator.hasNext()) {
            Deque<Instant> timestamps = iterator.next().getValue();
            while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
                timestamps.removeFirst();
            }
            if (timestamps.isEmpty()) {
                iterator.remove();
            }
        }
    }
}
