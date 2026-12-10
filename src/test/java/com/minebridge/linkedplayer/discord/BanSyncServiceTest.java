package com.minebridge.linkedplayer.discord;

import com.minebridge.linkedplayer.domain.AuditLogger;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.domain.SlidingWindowRateLimiter;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import com.minebridge.linkedplayer.storage.SyncedBanRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gateway tests with a fake Minecraft ban gateway. These do NOT prove real
 * Discord ban events reach the extension in production: MineBridge Core
 * exposes no guild-ban event API, so no events are delivered at runtime.
 */
class BanSyncServiceTest {
    private static final String DISCORD_ID = "100000000000000001";
    private static final long GUILD_ID = 100000000000000999L;

    @TempDir
    Path tempDir;

    private static final class FakeBanGateway implements MinecraftBanGateway {
        final Set<UUID> banned = new HashSet<>();
        int banCalls;
        int unbanCalls;
        Result banResult = Result.success();
        Result unbanResult = Result.success();
        volatile CompletableFuture<Result> pendingBan;
        final CountDownLatch banRequested = new CountDownLatch(1);

        @Override
        public CompletableFuture<Result> banByUuid(UUID uuid, String playerName,
                                                   String reason, String source) {
            banCalls++;
            banRequested.countDown();
            if (pendingBan != null) {
                return pendingBan.thenApply(result -> {
                    if (result.status() == Result.Status.SUCCESS) {
                        banned.add(uuid);
                    }
                    return result;
                });
            }
            if (banResult.status() == Result.Status.SUCCESS) {
                banned.add(uuid);
            }
            return CompletableFuture.completedFuture(banResult);
        }

        @Override
        public CompletableFuture<Result> unbanByUuid(UUID uuid) {
            unbanCalls++;
            if (unbanResult.status() == Result.Status.SUCCESS) {
                banned.remove(uuid);
            }
            return CompletableFuture.completedFuture(unbanResult);
        }

        @Override
        public CompletableFuture<Boolean> isBannedByUuid(UUID uuid) {
            return CompletableFuture.completedFuture(banned.contains(uuid));
        }
    }

    private record Fixture(DatabaseManager db, BanSyncService service,
                           FakeBanGateway gateway, SyncedBanRepository syncedBans,
                           UUID mcUuid) {
    }

    private Fixture newFixture(String name, boolean enabled, boolean autoUnban,
                               boolean linked) throws Exception {
        DatabaseManager db = new DatabaseManager(tempDir.resolve(name + ".db"));
        db.initialize();
        Clock clock = Clock.systemUTC();
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve(name + ".key")).secret());
        LinkingService service = new LinkingService(
            new LinkAttemptRepository(db), hmac, new LinkingCodeGenerator(), clock,
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock));
        UUID mcUuid = UUID.randomUUID();
        if (linked) {
            var started = service.startLinkingFromMinecraft(mcUuid, "BannedPlayer")
                .get(5, TimeUnit.SECONDS);
            var entered = service.enterCodeFromDiscord(started.rawCode(), DISCORD_ID)
                .get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.ENTERED, entered.result());
            assertEquals(LinkingService.ConfirmResult.CONFIRMED,
                service.confirmLinkingAttempt(entered.attemptId(), DISCORD_ID)
                    .get(5, TimeUnit.SECONDS));
        }
        FakeBanGateway gateway = new FakeBanGateway();
        SyncedBanRepository synced = new SyncedBanRepository(db);
        BanSyncService banSync = new BanSyncService(enabled, GUILD_ID, autoUnban,
            service, synced, gateway, AuditLogger.NOOP, clock);
        return new Fixture(db, banSync, gateway, synced, mcUuid);
    }

    @Test
    void linkedUserBanSyncsByUuidAndRecordsOwnership() throws Exception {
        Fixture f = newFixture("ban-linked", true, false, true);
        try (DatabaseManager _db = f.db()) {
            var result = f.service().handleGuildBan(new GuildBanEvent(GUILD_ID, DISCORD_ID, "spam"))
                .get(5, TimeUnit.SECONDS);
            assertEquals(BanSyncService.BanSyncResult.Status.BANNED, result.status());
            assertTrue(f.gateway().banned.contains(f.mcUuid()));
            assertTrue(f.syncedBans().findActive(DISCORD_ID, f.mcUuid().toString(),
                Long.toString(GUILD_ID)).get(5, TimeUnit.SECONDS).isPresent());
        }
    }

    @Test
    void unlinkedUserAndWrongGuildAndDisabledNeverBan() throws Exception {
        Fixture unlinked = newFixture("ban-unlinked", true, false, false);
        try (DatabaseManager _db = unlinked.db()) {
            var result = unlinked.service()
                .handleGuildBan(new GuildBanEvent(GUILD_ID, DISCORD_ID, "spam"))
                .get(5, TimeUnit.SECONDS);
            assertEquals(BanSyncService.BanSyncResult.Status.NO_LINKED_ACCOUNT, result.status());
            assertEquals(0, unlinked.gateway().banCalls);
        }
        Fixture wrongGuild = newFixture("ban-wrong-guild", true, false, true);
        try (DatabaseManager _db = wrongGuild.db()) {
            var result = wrongGuild.service()
                .handleGuildBan(new GuildBanEvent(42L, DISCORD_ID, "spam"))
                .get(5, TimeUnit.SECONDS);
            assertEquals(BanSyncService.BanSyncResult.Status.IGNORED_WRONG_GUILD, result.status());
            assertEquals(0, wrongGuild.gateway().banCalls);
        }
        Fixture disabled = newFixture("ban-disabled", false, false, true);
        try (DatabaseManager _db = disabled.db()) {
            var result = disabled.service()
                .handleGuildBan(new GuildBanEvent(GUILD_ID, DISCORD_ID, "spam"))
                .get(5, TimeUnit.SECONDS);
            assertEquals(BanSyncService.BanSyncResult.Status.SKIPPED_DISABLED, result.status());
            assertEquals(0, disabled.gateway().banCalls);
        }
    }

    @Test
    void gatewayFailureIsNotReportedAsBanSuccess() throws Exception {
        Fixture f = newFixture("ban-failure", true, false, true);
        try (DatabaseManager _db = f.db()) {
            f.gateway().banResult = MinecraftBanGateway.Result.failed("db down");
            var result = f.service().handleGuildBan(new GuildBanEvent(GUILD_ID, DISCORD_ID, null))
                .get(5, TimeUnit.SECONDS);
            assertEquals(BanSyncService.BanSyncResult.Status.FAILED, result.status());
            assertFalse(f.gateway().banned.contains(f.mcUuid()));
            assertTrue(f.syncedBans().findActive(DISCORD_ID, f.mcUuid().toString(),
                Long.toString(GUILD_ID)).get(5, TimeUnit.SECONDS).isEmpty());
        }
    }

    @Test
    void preExistingMinecraftBanIsNeverClaimedAsExtensionOwned() throws Exception {
        Fixture f = newFixture("ban-preexisting", true, true, true);
        try (DatabaseManager _db = f.db()) {
            f.gateway().banned.add(f.mcUuid());

            var result = f.service().handleGuildBan(
                new GuildBanEvent(GUILD_ID, DISCORD_ID, "duplicate event"))
                .get(5, TimeUnit.SECONDS);

            assertEquals(BanSyncService.BanSyncResult.Status.ALREADY_BANNED, result.status());
            assertEquals(0, f.gateway().banCalls);
            assertTrue(f.syncedBans().findActive(DISCORD_ID, f.mcUuid().toString(),
                Long.toString(GUILD_ID)).get(5, TimeUnit.SECONDS).isEmpty());
        }
    }

    @Test
    void databaseFailureAfterBanTriggersCompensationAndDoesNotReportSuccess()
        throws Exception {
        Fixture f = newFixture("ban-persistence-failure", true, true, true);
        f.gateway().pendingBan = new CompletableFuture<>();
        CompletableFuture<BanSyncService.BanSyncResult> operation =
            f.service().handleGuildBan(new GuildBanEvent(GUILD_ID, DISCORD_ID, null));
        assertTrue(f.gateway().banRequested.await(5, TimeUnit.SECONDS));

        f.db().shutdown();
        f.gateway().pendingBan.complete(MinecraftBanGateway.Result.success());

        var result = operation.get(5, TimeUnit.SECONDS);
        assertEquals(BanSyncService.BanSyncResult.Status.FAILED, result.status());
        assertFalse(f.gateway().banned.contains(f.mcUuid()));
    }

    @Test
    void autoUnbanOnlyRemovesExtensionOwnedBans() throws Exception {
        Fixture f = newFixture("ban-unban", true, true, true);
        try (DatabaseManager _db = f.db()) {
            // Manual Minecraft ban (not via sync): must never be removed.
            f.gateway().banned.add(f.mcUuid());
            var notOwned = f.service().handleGuildUnban(new GuildUnbanEvent(GUILD_ID, DISCORD_ID))
                .get(5, TimeUnit.SECONDS);
            assertEquals(BanSyncService.BanSyncResult.Status.NOT_OWNED, notOwned.status());
            assertEquals(0, f.gateway().unbanCalls);
            assertTrue(f.gateway().banned.contains(f.mcUuid()));

            // Extension-owned synced ban: removed on unban when enabled.
            f.gateway().banned.remove(f.mcUuid());
            assertEquals(BanSyncService.BanSyncResult.Status.BANNED,
                f.service().handleGuildBan(new GuildBanEvent(GUILD_ID, DISCORD_ID, null))
                    .get(5, TimeUnit.SECONDS).status());
            var unbanned = f.service().handleGuildUnban(new GuildUnbanEvent(GUILD_ID, DISCORD_ID))
                .get(5, TimeUnit.SECONDS);
            assertEquals(BanSyncService.BanSyncResult.Status.UNBANNED, unbanned.status());
            assertFalse(f.gateway().banned.contains(f.mcUuid()));
            assertTrue(f.syncedBans().findActive(DISCORD_ID, f.mcUuid().toString(),
                Long.toString(GUILD_ID)).get(5, TimeUnit.SECONDS).isEmpty());
        }
    }

    @Test
    void autoUnbanDisabledLeavesSyncedBanInPlace() throws Exception {
        Fixture f = newFixture("ban-unban-off", true, false, true);
        try (DatabaseManager _db = f.db()) {
            f.service().handleGuildBan(new GuildBanEvent(GUILD_ID, DISCORD_ID, null))
                .get(5, TimeUnit.SECONDS);
            var result = f.service().handleGuildUnban(new GuildUnbanEvent(GUILD_ID, DISCORD_ID))
                .get(5, TimeUnit.SECONDS);
            assertEquals(BanSyncService.BanSyncResult.Status.SKIPPED_DISABLED, result.status());
            assertTrue(f.gateway().banned.contains(f.mcUuid()));
            assertEquals(0, f.gateway().unbanCalls);
        }
    }
}
