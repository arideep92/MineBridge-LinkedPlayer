package com.minebridge.linkedplayer.storage;

import com.minebridge.linkedplayer.domain.AuditEvent;
import com.minebridge.linkedplayer.domain.AuditLogger;

import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Persists audit events asynchronously. Failures are logged and swallowed:
 * audit logging must never corrupt or partially commit linking transactions.
 */
public final class DatabaseAuditLogger implements AuditLogger {
    private final AuditLogRepository repository;
    private final Logger logger;

    public DatabaseAuditLogger(AuditLogRepository repository, Logger logger) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Override
    public void record(AuditEvent event) {
        Objects.requireNonNull(event, "event");
        try {
            repository.append(
                event.eventType(), event.result(), event.discordId(),
                event.minecraftUuid(), event.actorType(), event.actorId(),
                event.detail(), event.occurredAt())
                .whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        logger.log(Level.WARNING,
                            "Failed to persist audit event " + event.eventType(), failure);
                    }
                });
        } catch (RuntimeException failure) {
            logger.log(Level.WARNING,
                "Failed to persist audit event " + event.eventType(), failure);
        }
    }
}
