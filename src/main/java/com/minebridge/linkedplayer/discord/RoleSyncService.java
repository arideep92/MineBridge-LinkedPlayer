package com.minebridge.linkedplayer.discord;

import com.minebridge.linkedplayer.domain.AuditEvent;
import com.minebridge.linkedplayer.domain.AuditEvents;
import com.minebridge.linkedplayer.domain.AuditLogger;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Applies the configured linked-role grant/removal after link/unlink,
 * with bounded retries for transient gateway failures. UNAVAILABLE is
 * never retried and never reported as success; every terminal outcome is
 * audit-logged. Linking itself is never rolled back because of role sync.
 */
public final class RoleSyncService {
    private static final Logger LOGGER = Logger.getLogger(RoleSyncService.class.getName());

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
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Map<CompletableFuture<RoleSyncResult>, PendingRoleOperation> inFlight =
        new ConcurrentHashMap<>();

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
        return track(attempt(true, discordId, minecraftUuid, 0),
            new PendingRoleOperation(true, discordId, minecraftUuid));
    }

    public CompletableFuture<RoleSyncResult> removeOnUnlink(String discordId, String minecraftUuid) {
        if (!enabled || !removeOnUnlink) {
            return CompletableFuture.completedFuture(RoleSyncResult.skippedDisabled());
        }
        return track(attempt(false, discordId, minecraftUuid, 0),
            new PendingRoleOperation(false, discordId, minecraftUuid));
    }

    public void shutdown() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (Map.Entry<CompletableFuture<RoleSyncResult>, PendingRoleOperation> entry
            : inFlight.entrySet()) {
            if (inFlight.remove(entry.getKey(), entry.getValue())) {
                audit(entry.getValue().grant(), entry.getValue().discordId(),
                    entry.getValue().minecraftUuid(), AuditEvent.FAILED,
                    "operation-stopped-during-shutdown");
                entry.getKey().complete(new RoleSyncResult(
                    RoleSyncResult.Status.FAILED, "role sync stopped during shutdown"));
            }
        }
    }

    private CompletableFuture<RoleSyncResult> attempt(
        boolean grant, String discordId, String minecraftUuid, int attemptIndex) {
        if (closed.get()) {
            return CompletableFuture.completedFuture(new RoleSyncResult(
                RoleSyncResult.Status.FAILED, "role sync is shutting down"));
        }
        CompletableFuture<DiscordRoleGateway.Result> call;
        try {
            call = grant
                ? gateway.grantRole(guildId, roleId, discordId)
                : gateway.removeRole(guildId, roleId, discordId);
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING,
                "Discord role gateway invocation failed [operation="
                    + (grant ? "grant" : "remove") + ", actorId=" + discordId + "]",
                failure);
            call = CompletableFuture.completedFuture(
                DiscordRoleGateway.Result.failed(failure.getClass().getSimpleName()));
        }
        if (call == null) {
            call = CompletableFuture.failedFuture(
                new IllegalStateException("Discord role gateway returned no future"));
        }
        return call.handle((result, failure) -> {
            if (failure != null) {
                LOGGER.log(Level.WARNING,
                    "Discord role gateway failed [operation="
                        + (grant ? "grant" : "remove") + ", actorId=" + discordId + "]",
                    failure);
            }
            DiscordRoleGateway.Result effective = failure != null || result == null
                ? DiscordRoleGateway.Result.failed(
                    failure == null ? "gateway returned no result" : failure.getClass().getSimpleName())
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
                        if (closed.get()) {
                            audit(grant, discordId, minecraftUuid, AuditEvent.FAILED,
                                "retry-skipped-during-shutdown");
                            next.complete(new RoleSyncResult(
                                RoleSyncResult.Status.FAILED,
                                "role sync stopped before retry"));
                            break;
                        }
                        track(next,
                            new PendingRoleOperation(grant, discordId, minecraftUuid));
                        try {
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
                        } catch (RejectedExecutionException rejection) {
                            LOGGER.log(Level.WARNING,
                                "Discord role retry could not be scheduled [operation="
                                    + (grant ? "grant" : "remove")
                                    + ", actorId=" + discordId + "]", rejection);
                            audit(grant, discordId, minecraftUuid, AuditEvent.FAILED,
                                "retry-scheduler-rejected");
                            next.complete(new RoleSyncResult(
                                RoleSyncResult.Status.FAILED, "role sync retry unavailable"));
                        }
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

    private CompletableFuture<RoleSyncResult> track(
        CompletableFuture<RoleSyncResult> operation, PendingRoleOperation metadata) {
        inFlight.put(operation, metadata);
        operation.whenComplete((ignored, failure) -> inFlight.remove(operation, metadata));
        if (closed.get() && inFlight.remove(operation, metadata)) {
            audit(metadata.grant(), metadata.discordId(), metadata.minecraftUuid(),
                AuditEvent.FAILED, "operation-stopped-during-shutdown");
            operation.complete(new RoleSyncResult(
                RoleSyncResult.Status.FAILED, "role sync stopped during shutdown"));
        }
        return operation;
    }

    private record PendingRoleOperation(
        boolean grant, String discordId, String minecraftUuid) {
    }

    private void audit(
        boolean grant, String discordId, String minecraftUuid, String result, String detail) {
        try {
            auditLogger.record(new AuditEvent(
                AuditEvents.ROLE_SYNC, result, discordId, minecraftUuid,
                "SYSTEM", "role-sync",
                (grant ? "grant:" : "remove:") + detail, clock.instant()));
        } catch (RuntimeException failure) {
            LOGGER.log(Level.WARNING,
                "Role-sync audit sink failed [eventType=" + AuditEvents.ROLE_SYNC + "]", failure);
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
