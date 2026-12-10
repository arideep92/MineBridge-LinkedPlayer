package com.minebridge.linkedplayer.discord;

import com.minebridge.linkedplayer.domain.AuditEvent;
import com.minebridge.linkedplayer.domain.AuditEvents;
import com.minebridge.linkedplayer.domain.AuditLogger;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Applies the configured linked-role grant/removal after link/unlink,
 * with bounded retries for transient gateway failures. UNAVAILABLE is
 * never retried and never reported as success; every terminal outcome is
 * audit-logged. Linking itself is never rolled back because of role sync.
 */
public final class RoleSyncService {
    private final boolean enabled;
    private final long guildId;
    private final long roleId;
    private final boolean removeOnUnlink;
    private final int maxRetries;
    private final long retryDelayMillis;
    private final DiscordRoleGateway gateway;
    private final AuditLogger auditLogger;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;

    public RoleSyncService(
        boolean enabled,
        long guildId,
        long roleId,
        boolean removeOnUnlink,
        int maxRetries,
        long retryDelayMillis,
        DiscordRoleGateway gateway,
        AuditLogger auditLogger,
        Clock clock,
        ScheduledExecutorService scheduler) {
        this.enabled = enabled;
        this.guildId = guildId;
        this.roleId = roleId;
        this.removeOnUnlink = removeOnUnlink;
        this.maxRetries = Math.max(0, maxRetries);
        this.retryDelayMillis = Math.max(0, retryDelayMillis);
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.auditLogger = Objects.requireNonNull(auditLogger, "auditLogger");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    public boolean isEnabled() {
        return enabled;
    }

    public CompletableFuture<RoleSyncResult> grantOnLink(String discordId, String minecraftUuid) {
        if (!enabled) {
            return CompletableFuture.completedFuture(RoleSyncResult.skippedDisabled());
        }
        return attempt(true, discordId, minecraftUuid, 0);
    }

    public CompletableFuture<RoleSyncResult> removeOnUnlink(String discordId, String minecraftUuid) {
        if (!enabled || !removeOnUnlink) {
            return CompletableFuture.completedFuture(RoleSyncResult.skippedDisabled());
        }
        return attempt(false, discordId, minecraftUuid, 0);
    }

    private CompletableFuture<RoleSyncResult> attempt(
        boolean grant, String discordId, String minecraftUuid, int attemptIndex) {
        CompletableFuture<DiscordRoleGateway.Result> call;
        try {
            call = grant
                ? gateway.grantRole(guildId, roleId, discordId)
                : gateway.removeRole(guildId, roleId, discordId);
        } catch (RuntimeException failure) {
            call = CompletableFuture.completedFuture(
                DiscordRoleGateway.Result.failed(failure.getClass().getSimpleName()));
        }
        return call.handle((result, failure) -> {
            DiscordRoleGateway.Result effective = failure != null
                ? DiscordRoleGateway.Result.failed(
                    failure.getClass().getSimpleName())
                : result;
            CompletableFuture<RoleSyncResult> next = new CompletableFuture<>();
            switch (effective.status()) {
                case SUCCESS -> {
                    audit(grant, discordId, minecraftUuid, AuditEvent.SUCCESS,
                        grant ? "role-granted" : "role-removed");
                    next.complete(new RoleSyncResult(
                        grant ? RoleSyncResult.Status.GRANTED : RoleSyncResult.Status.REMOVED,
                        effective.detail()));
                }
                case UNAVAILABLE -> {
                    audit(grant, discordId, minecraftUuid, AuditEvent.UNAVAILABLE,
                        effective.detail());
                    next.complete(new RoleSyncResult(
                        RoleSyncResult.Status.UNAVAILABLE, effective.detail()));
                }
                case FAILED -> {
                    if (attemptIndex < maxRetries) {
                        scheduler.schedule(
                            () -> attempt(grant, discordId, minecraftUuid, attemptIndex + 1)
                                .whenComplete((r, f) -> {
                                    if (f != null) {
                                        next.completeExceptionally(f);
                                    } else {
                                        next.complete(r);
                                    }
                                }),
                            retryDelayMillis, TimeUnit.MILLISECONDS);
                    } else {
                        audit(grant, discordId, minecraftUuid, AuditEvent.FAILED,
                            effective.detail());
                        next.complete(new RoleSyncResult(
                            RoleSyncResult.Status.FAILED, effective.detail()));
                    }
                }
            }
            return next;
        }).thenCompose(future -> future);
    }

    private void audit(
        boolean grant, String discordId, String minecraftUuid, String result, String detail) {
        try {
            auditLogger.record(new AuditEvent(
                AuditEvents.ROLE_SYNC, result, discordId, minecraftUuid,
                "SYSTEM", "role-sync",
                (grant ? "grant:" : "remove:") + detail, clock.instant()));
        } catch (RuntimeException ignored) {
            // Audit failures must not affect linking or role operations.
        }
    }

    public record RoleSyncResult(Status status, String detail) {
        public enum Status {
            GRANTED, REMOVED, SKIPPED_DISABLED, UNAVAILABLE, FAILED
        }

        static RoleSyncResult skippedDisabled() {
            return new RoleSyncResult(Status.SKIPPED_DISABLED, "role sync disabled");
        }
    }
}
