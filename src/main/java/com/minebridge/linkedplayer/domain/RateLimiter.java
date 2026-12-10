package com.minebridge.linkedplayer.domain;

/**
 * Rate-limiting abstraction for identity-scoped linking operations.
 */
@FunctionalInterface
public interface RateLimiter {
    /**
     * Attempts to acquire a permit for the given identity key.
     *
     * @param key non-null identity key
     * @return {@code true} if permitted, {@code false} if rate-limited
     */
    boolean tryAcquire(String key);
}
