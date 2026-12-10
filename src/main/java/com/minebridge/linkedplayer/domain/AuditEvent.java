package com.minebridge.linkedplayer.domain;

import java.time.Instant;
import java.util.Objects;

/**
 * A persistent audit record. {@code detail} must be safe metadata only:
 * never raw linking codes, HMAC secrets, bot tokens, or credentials.
 */
public record AuditEvent(
    String eventType,
    String result,
    String discordId,
    String minecraftUuid,
    String actorType,
    String actorId,
    String detail,
    Instant occurredAt) {

    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
    public static final String REJECTED = "REJECTED";
    public static final String UNAVAILABLE = "UNAVAILABLE";
    public static final String DENIED = "DENIED";

    public AuditEvent {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(actorType, "actorType");
        Objects.requireNonNull(occurredAt, "occurredAt");
        if (detail != null && detail.length() > 500) {
            detail = detail.substring(0, 500);
        }
    }
}
