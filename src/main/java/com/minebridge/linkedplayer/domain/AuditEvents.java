package com.minebridge.linkedplayer.domain;

/** Canonical audit-log event type names. */
public final class AuditEvents {
    public static final String LINK_STARTED = "LINK_STARTED";
    public static final String CODE_ACCEPTED = "CODE_ACCEPTED";
    public static final String CODE_REJECTED = "CODE_REJECTED";
    public static final String LINK_CONFIRMED = "LINK_CONFIRMED";
    public static final String LINK_CANCELLED = "LINK_CANCELLED";
    public static final String LINK_REMOVED = "LINK_REMOVED";
    public static final String ROLE_SYNC = "ROLE_SYNC";
    public static final String BAN_SYNC = "BAN_SYNC";
    public static final String UNBAN_SYNC = "UNBAN_SYNC";
    public static final String AUTH_FAILURE = "AUTH_FAILURE";
    public static final String ADMIN_ACTION = "ADMIN_ACTION";

    private AuditEvents() {
    }
}
