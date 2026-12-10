package com.minebridge.linkedplayer.discord;

import com.minebridge.linkedplayer.domain.AuditEvent;
import com.minebridge.linkedplayer.domain.AuditEvents;
import com.minebridge.linkedplayer.domain.AuditLogger;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.storage.SyncedBanRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Synchronizes Discord guild bans to the linked authenticated Minecraft
 * UUID. Safety invariants:
 *
 * <ul>
 *   <li>Only the explicitly configured guild id is honored.</li>
 *   <li>Only Discord users with a permanent link are acted on; unlinked
 *       users are never banned (and never matched by username).</li>
 *   <li>Gateway failures are reported as FAILED/UNAVAILABLE, never success.</li>
 *   <li>Automatic unban only removes bans recorded in {@link SyncedBanRepository}
 *       as created by this extension; manual Minecraft bans are untouched.</li>
 * </ul>
 *
 * MineBridge Core currently delivers no guild-ban events to extensions, so
 * in production this service receives no events (the runtime logs a startup
 * warning when ban sync is enabled). Unit tests drive it with fake events.
 */
public final class BanSyncService {
    private static final Logger LOG = LoggerFactory.getLogger(BanSyncService.class);

    public static final String BAN_REASON =
        "Your linked Discord account was banned from the community Discord server.";
    public static final String BAN_SOURCE = "MineBridge-LinkedPlayer (Discord ban sync)";

    private final boolean enabled;
    private final long guildId;
    private final boolean autoUnban;
    private final LinkingService linkingService;
    private final SyncedBanRepository syncedBans;
    private final MinecraftBanGateway banGateway;
    private final AuditLogger auditLogger;
    private final Clock clock;

    public BanSyncService(
        boolean enabled,
        long guildId,
        boolean autoUnban,
        LinkingService linkingService,
        SyncedBanRepository syncedBans,
        MinecraftBanGateway banGateway,
        AuditLogger auditLogger,
        Clock clock) {
        this.enabled = enabled;
        this.guildId = guildId;
        this.autoUnban = autoUnban;
        this.linkingService = Objects.requireNonNull(linkingService, "linkingService");
        this.syncedBans = Objects.requireNonNull(syncedBans, "syncedBans");
        this.banGateway = Objects.requireNonNull(banGateway, "banGateway");
        this.auditLogger = Objects.requireNonNull(auditLogger, "auditLogger");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public boolean isEnabled() {
        return enabled;
    }

    public CompletableFuture<BanSyncResult> handleGuildBan(GuildBanEvent event) {
        Objects.requireNonNull(event, "event");
        if (!enabled) {
            return CompletableFuture.completedFuture(BanSyncResult.skippedDisabled());
        }
        if (event.guildId() != guildId) {
            return CompletableFuture.completedFuture(
                new BanSyncResult(BanSyncResult.Status.IGNORED_WRONG_GUILD, "guild mismatch"));
        }
        String discordId = event.discordUserId();
        return linkingService.linkedAccountByDiscord(discordId)
            .thenCompose(link -> {
                if (link.isEmpty()) {
                    audit(AuditEvents.BAN_SYNC, AuditEvent.REJECTED, discordId, null,
                        "no-linked-account");
                    return CompletableFuture.completedFuture(new BanSyncResult(
                        BanSyncResult.Status.NO_LINKED_ACCOUNT, "discord user is not linked"));
                }
                LinkingService.LinkedAccount account = link.get();
                String reason = "You are banned from this Minecraft server.\n"
                    + "Reason: " + BAN_REASON
                    + "\nIf you believe this is a mistake, contact the server administration team.";
                return banGateway.banByUuid(
                        account.minecraftUuid(), account.playerName(), reason, BAN_SOURCE)
                    .thenCompose(result -> switch (result.status()) {
                        case SUCCESS -> syncedBans.recordBan(
                                discordId, account.minecraftUuid().toString(),
                                Long.toString(guildId), BAN_REASON, BAN_SOURCE, clock.instant())
                            .thenApply(ignored -> {
                                audit(AuditEvents.BAN_SYNC, AuditEvent.SUCCESS, discordId,
                                    account.minecraftUuid().toString(), "discord-ban-sync");
                                return new BanSyncResult(
                                    BanSyncResult.Status.BANNED, result.detail());
                            });
                        case UNAVAILABLE -> {
                            audit(AuditEvents.BAN_SYNC, AuditEvent.UNAVAILABLE, discordId,
                                account.minecraftUuid().toString(), result.detail());
                            yield CompletableFuture.completedFuture(new BanSyncResult(
                                BanSyncResult.Status.UNAVAILABLE, result.detail()));
                        }
                        case FAILED -> {
                            audit(AuditEvents.BAN_SYNC, AuditEvent.FAILED, discordId,
                                account.minecraftUuid().toString(), result.detail());
                            yield CompletableFuture.completedFuture(new BanSyncResult(
                                BanSyncResult.Status.FAILED, result.detail()));
                        }
                    });
            });
    }

    public CompletableFuture<BanSyncResult> handleGuildUnban(GuildUnbanEvent event) {
        Objects.requireNonNull(event, "event");
        if (!enabled) {
            return CompletableFuture.completedFuture(BanSyncResult.skippedDisabled());
        }
        if (event.guildId() != guildId) {
            return CompletableFuture.completedFuture(
                new BanSyncResult(BanSyncResult.Status.IGNORED_WRONG_GUILD, "guild mismatch"));
        }
        if (!autoUnban) {
            return CompletableFuture.completedFuture(new BanSyncResult(
                BanSyncResult.Status.SKIPPED_DISABLED, "auto-unban disabled"));
        }
        String discordId = event.discordUserId();
        return linkingService.linkedAccountByDiscord(discordId)
            .thenCompose(link -> {
                if (link.isEmpty()) {
                    return CompletableFuture.completedFuture(new BanSyncResult(
                        BanSyncResult.Status.NO_LINKED_ACCOUNT, "discord user is not linked"));
                }
                UUID uuid = link.get().minecraftUuid();
                return syncedBans.findActive(discordId, uuid.toString(), Long.toString(guildId))
                    .thenCompose(owned -> {
                        if (owned.isEmpty()) {
                            // Never remove a ban this extension did not create.
                            audit(AuditEvents.UNBAN_SYNC, AuditEvent.REJECTED, discordId,
                                uuid.toString(), "ban-not-owned-by-extension");
                            return CompletableFuture.completedFuture(new BanSyncResult(
                                BanSyncResult.Status.NOT_OWNED,
                                "no synchronized ban owned by this extension"));
                        }
                        return banGateway.unbanByUuid(uuid)
                            .thenCompose(result -> switch (result.status()) {
                                case SUCCESS -> syncedBans.markRemoved(
                                        discordId, uuid.toString(),
                                        Long.toString(guildId), clock.instant())
                                    .thenApply(ignored -> {
                                        audit(AuditEvents.UNBAN_SYNC, AuditEvent.SUCCESS,
                                            discordId, uuid.toString(), "discord-unban-sync");
                                        return new BanSyncResult(
                                            BanSyncResult.Status.UNBANNED, result.detail());
                                    });
                                case UNAVAILABLE -> {
                                    audit(AuditEvents.UNBAN_SYNC, AuditEvent.UNAVAILABLE,
                                        discordId, uuid.toString(), result.detail());
                                    yield CompletableFuture.completedFuture(new BanSyncResult(
                                        BanSyncResult.Status.UNAVAILABLE, result.detail()));
                                }
                                case FAILED -> {
                                    audit(AuditEvents.UNBAN_SYNC, AuditEvent.FAILED,
                                        discordId, uuid.toString(), result.detail());
                                    yield CompletableFuture.completedFuture(new BanSyncResult(
                                        BanSyncResult.Status.FAILED, result.detail()));
                                }
                            });
                    });
            });
    }

    private void audit(String eventType, String result, String discordId,
                       String minecraftUuid, String detail) {
        try {
            auditLogger.record(new AuditEvent(eventType, result, discordId, minecraftUuid,
                "SYSTEM", "ban-sync", detail, clock.instant()));
        } catch (RuntimeException failure) {
            LOG.warn("ban-sync audit failed", failure);
        }
    }

    public record BanSyncResult(Status status, String detail) {
        public enum Status {
            BANNED, UNBANNED, SKIPPED_DISABLED, IGNORED_WRONG_GUILD,
            NO_LINKED_ACCOUNT, NOT_OWNED, FAILED, UNAVAILABLE
        }

        static BanSyncResult skippedDisabled() {
            return new BanSyncResult(Status.SKIPPED_DISABLED, "ban sync disabled");
        }
    }
}
