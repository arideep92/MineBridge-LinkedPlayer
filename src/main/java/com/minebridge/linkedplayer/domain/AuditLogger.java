package com.minebridge.linkedplayer.domain;

/**
 * Receives audit events. Implementations must never throw into linking
 * operations: a logging failure must not corrupt or partially commit a
 * linking transaction.
 */
@FunctionalInterface
public interface AuditLogger {
    void record(AuditEvent event);

    AuditLogger NOOP = event -> {
    };
}
