package com.minebridge.linkedplayer.minecraft;

import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.auth.PremiumAuthProvider;
import com.minebridge.linkedplayer.auth.SparkLoginUnsupportedAuthProvider;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.domain.SlidingWindowRateLimiter;
import com.minebridge.linkedplayer.security.HmacDigestService;
import com.minebridge.linkedplayer.security.HmacSecretFile;
import com.minebridge.linkedplayer.security.LinkingCodeGenerator;
import com.minebridge.linkedplayer.storage.DatabaseManager;
import com.minebridge.linkedplayer.storage.LinkAttemptRepository;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LinkedPlayerCommandTest {
    @TempDir
    Path tempDir;

    @Test
    void consoleAndPermissionDeniedAreRejectedBeforeService() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-perms.db"))) {
            db.initialize();
            LinkingService service = newService(db);
            LinkedPlayerConfig config = defaultConfig();
            JavaPlugin plugin = mockPlugin(mock(Server.class));
            LinkedPlayerCommand cmd = new LinkedPlayerCommand(
                plugin, config, service, new PremiumAuthProvider(), () -> true, Runnable::run);

            CommandSender console = mock(CommandSender.class);
            cmd.onCommand(console, mock(Command.class), "linkedplayer", new String[] { "redeem", "ABCD" });
            verify(console).sendMessage("This command can only be executed by an online player.");

            Player noPerm = mock(Player.class);
            when(noPerm.hasPermission("linkedplayer.redeem")).thenReturn(false);
            cmd.onCommand(noPerm, mock(Command.class), "linkedplayer", new String[] { "redeem", "ABCD" });
            verify(noPerm).sendMessage("You do not have permission to redeem a linking code.");
        }
    }

    @Test
    void validRedemptionInvalidCodeAndDisconnectAreHandledAsynchronously() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-redeem.db"))) {
            db.initialize();
            LinkingService service = newService(db);
            LinkedPlayerConfig config = defaultConfig();
            Server server = mock(Server.class);
            when(server.getOnlineMode()).thenReturn(true);
            JavaPlugin plugin = mockPlugin(server);

            List<Runnable> mainThreadQueue = new ArrayList<>();
            CountDownLatch scheduled = new CountDownLatch(1);
            LinkedPlayerCommand cmd = new LinkedPlayerCommand(
                plugin, config, service, new PremiumAuthProvider(), () -> true,
                task -> {
                    mainThreadQueue.add(task);
                    scheduled.countDown();
                });

            LinkingService.StartLinkResult started =
                service.startLinking("100000000000000777").get(5, TimeUnit.SECONDS);

            UUID mcUuid = UUID.randomUUID();
            Player player = mockOnlinePlayer(server, mcUuid, "Steve", true);
            when(server.getPlayer(mcUuid)).thenReturn(player);

            // onCommand returns immediately without blocking on SQLite.
            assertTrue(cmd.onCommand(player, mock(Command.class), "linkedplayer",
                new String[] { "redeem", started.rawCode() }));
            assertTrue(scheduled.await(5, TimeUnit.SECONDS));
            mainThreadQueue.forEach(Runnable::run);
            verify(player).sendMessage("Code accepted! Return to Discord and run /link confirm to finish linking.");

            // Invalid code returns generic message.
            mainThreadQueue.clear();
            CountDownLatch invalidScheduled = new CountDownLatch(1);
            LinkedPlayerCommand cmd2 = new LinkedPlayerCommand(
                plugin, config, service, new PremiumAuthProvider(), () -> true,
                task -> {
                    mainThreadQueue.add(task);
                    invalidScheduled.countDown();
                });
            cmd2.onCommand(player, mock(Command.class), "linkedplayer",
                new String[] { "redeem", "BAD" });
            assertTrue(invalidScheduled.await(5, TimeUnit.SECONDS));
            mainThreadQueue.forEach(Runnable::run);
            verify(player).sendMessage("That linking code is invalid, expired, or unavailable.");

            // Disconnected player before async callback completes receives no message.
            mainThreadQueue.clear();
            CountDownLatch disconnectScheduled = new CountDownLatch(1);
            UUID disconnectedUuid = UUID.randomUUID();
            Player disconnecting = mockOnlinePlayer(server, disconnectedUuid, "Alex", true);
            when(server.getPlayer(disconnectedUuid)).thenReturn(null);
            LinkedPlayerCommand cmd3 = new LinkedPlayerCommand(
                plugin, config, service, new PremiumAuthProvider(), () -> true,
                task -> {
                    mainThreadQueue.add(task);
                    disconnectScheduled.countDown();
                });
            cmd3.onCommand(disconnecting, mock(Command.class), "linkedplayer",
                new String[] { "status" });
            assertTrue(disconnectScheduled.await(5, TimeUnit.SECONDS));
            mainThreadQueue.forEach(Runnable::run);
            verify(disconnecting, never()).sendMessage(anyString());
        }
    }

    @Test
    void offlineServerUnderPremiumAndSparkLoginFailClosed() {
        Server offlineServer = mock(Server.class);
        when(offlineServer.getOnlineMode()).thenReturn(false);

        PremiumAuthProvider premium = new PremiumAuthProvider();
        assertThrows(IllegalStateException.class, () -> premium.validateStartup(offlineServer));

        Player player = mock(Player.class);
        when(player.isOnline()).thenReturn(true);
        when(player.getServer()).thenReturn(offlineServer);
        PlayerAuthProvider.AuthResult offlineResult = premium.verify(player);
        assertFalse(offlineResult.authenticated());

        SparkLoginUnsupportedAuthProvider spark = new SparkLoginUnsupportedAuthProvider();
        assertThrows(IllegalStateException.class, () -> spark.validateStartup(offlineServer));
        assertFalse(spark.verify(player).authenticated());
    }

    @Test
    void authenticationProviderFailureFailsClosedAndDoesNotEscapeCommand() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("auth-provider-failure.db"))) {
            db.initialize();
            Server server = mock(Server.class);
            when(server.getOnlineMode()).thenReturn(true);
            JavaPlugin plugin = mockPlugin(server);
            UUID uuid = UUID.randomUUID();
            Player player = mockOnlinePlayer(server, uuid, "Steve", true);
            PlayerAuthProvider failingProvider = new PlayerAuthProvider() {
                @Override
                public AuthResult verify(Player ignored) {
                    throw new IllegalStateException("authentication provider unavailable");
                }
            };
            LinkedPlayerCommand command = new LinkedPlayerCommand(
                plugin, defaultConfig(), newService(db), failingProvider, () -> true, Runnable::run);

            assertTrue(command.onCommand(player, mock(Command.class), "linkedplayer",
                new String[] { "link" }));

            verify(player).sendMessage(
                "Unable to process your linking request right now. Please try again later.");
        }
    }


    @Test
    void linkShowsPrivateSixDigitCodeUsableInDiscord() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-link.db"))) {
            db.initialize();
            LinkingService service = newService(db);
            Server server = mock(Server.class);
            when(server.getOnlineMode()).thenReturn(true);
            JavaPlugin plugin = mockPlugin(server);
            List<Runnable> queue = new ArrayList<>();
            CountDownLatch scheduled = new CountDownLatch(1);
            LinkedPlayerCommand cmd = new LinkedPlayerCommand(
                plugin, defaultConfig(), service, new PremiumAuthProvider(), () -> true,
                task -> { queue.add(task); scheduled.countDown(); });

            UUID mcUuid = UUID.randomUUID();
            Player player = mockOnlinePlayer(server, mcUuid, "Steve", true);
            when(server.getPlayer(mcUuid)).thenReturn(player);

            assertTrue(cmd.onCommand(player, mock(Command.class), "linkedplayer",
                new String[] { "link" }));
            assertTrue(scheduled.await(5, TimeUnit.SECONDS));
            queue.forEach(Runnable::run);

            org.mockito.ArgumentCaptor<String> captor =
                org.mockito.ArgumentCaptor.forClass(String.class);
            verify(player, org.mockito.Mockito.atLeastOnce()).sendMessage(captor.capture());
            String message = captor.getAllValues().stream()
                .filter(m -> m.contains("Your linking code is:"))
                .findFirst().orElseThrow();
            String code = message.split("Your linking code is: ")[1].split("\\n")[0].trim();
            assertTrue(code.matches("[0-9]{6}"), code);
            assertTrue(message.contains("Discord DM"));
            assertTrue(message.contains("expires"));

            // The privately shown code is the real MC-first code.
            var entered = service.enterCodeFromDiscord(code, "100000000000000555")
                .get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.EnterCodeResult.ENTERED, entered.result());
        }
    }

    @Test
    void disconnectBeforePrivateCodeDeliveryCancelsTheUndeliveredAttempt() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-link-disconnect.db"))) {
            db.initialize();
            LinkingService service = newService(db);
            Server server = mock(Server.class);
            when(server.getOnlineMode()).thenReturn(true);
            JavaPlugin plugin = mockPlugin(server);
            UUID uuid = UUID.randomUUID();
            Player player = mockOnlinePlayer(server, uuid, "Disconnecting", true);
            when(server.getPlayer(uuid)).thenReturn(null);
            CountDownLatch callbackFinished = new CountDownLatch(1);
            LinkedPlayerCommand command = new LinkedPlayerCommand(
                plugin, defaultConfig(), service, new PremiumAuthProvider(), () -> true,
                runnable -> {
                    runnable.run();
                    callbackFinished.countDown();
                });

            assertTrue(command.onCommand(player, mock(Command.class), "linkedplayer",
                new String[] { "link" }));
            assertTrue(callbackFinished.await(5, TimeUnit.SECONDS));

            assertEquals(LinkingService.LinkState.UNLINKED,
                service.statusByMinecraft(uuid).get(5, TimeUnit.SECONDS).state());
            verify(player, never()).sendMessage(anyString());
        }
    }

    @Test
    void linkReportsAlreadyLinkedPendingAndCooldown() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-link-conflicts.db"))) {
            db.initialize();
            LinkingService service = newService(db);
            Server server = mock(Server.class);
            when(server.getOnlineMode()).thenReturn(true);
            JavaPlugin plugin = mockPlugin(server);
            LinkedPlayerCommand cmd = new LinkedPlayerCommand(
                plugin, defaultConfig(), service, new PremiumAuthProvider(), () -> true,
                Runnable::run);

            // Pending attempt -> second /link conflicts (no new code).
            UUID pendingUuid = UUID.randomUUID();
            service.startLinkingFromMinecraft(pendingUuid, "Pending").get(5, TimeUnit.SECONDS);
            Player pendingPlayer = mockOnlinePlayer(server, pendingUuid, "Pending", true);
            when(server.getPlayer(pendingUuid)).thenReturn(pendingPlayer);
            cmd.onCommand(pendingPlayer, mock(Command.class), "linkedplayer",
                new String[] { "link" });
            Thread.sleep(300);
            verify(pendingPlayer).sendMessage(org.mockito.ArgumentMatchers.contains("already linked"));

            // Already linked -> /link conflicts.
            UUID linkedUuid = UUID.randomUUID();
            var started = service.startLinkingFromMinecraft(linkedUuid, "Linked")
                .get(5, TimeUnit.SECONDS);
            var entered = service.enterCodeFromDiscord(started.rawCode(), "100000000000000556")
                .get(5, TimeUnit.SECONDS);
            service.confirmLinkingAttempt(entered.attemptId(), "100000000000000556")
                .get(5, TimeUnit.SECONDS);
            Player linkedPlayer = mockOnlinePlayer(server, linkedUuid, "Linked", true);
            when(server.getPlayer(linkedUuid)).thenReturn(linkedPlayer);
            cmd.onCommand(linkedPlayer, mock(Command.class), "linkedplayer",
                new String[] { "link" });
            Thread.sleep(300);
            verify(linkedPlayer).sendMessage(org.mockito.ArgumentMatchers.contains("already linked"));

            // Help lists the primary workflow.
            cmd.onCommand(linkedPlayer, mock(Command.class), "linkedplayer",
                new String[] { "help" });
            verify(linkedPlayer).sendMessage(org.mockito.ArgumentMatchers.contains("/linkedplayer link"));
        }
    }

    @Test
    void linkCooldownAndDatabaseFailureAndAuthFailureAreHandled() throws Exception {
        // Cooldown: minecraft-start limiter of 1/minute.
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-link-cooldown.db"))) {
            db.initialize();
            HmacDigestService hmac = new HmacDigestService(
                HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-cooldown.key")).secret());
            Clock clock = Clock.systemUTC();
            LinkingService limited = new LinkingService(
                new LinkAttemptRepository(db), hmac, new LinkingCodeGenerator(), clock,
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                Duration.ofMinutes(5), Duration.ofMinutes(5),
                new SlidingWindowRateLimiter(1, Duration.ofMinutes(1), clock),
                new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
                5, 3, com.minebridge.linkedplayer.domain.AuditLogger.NOOP);
            Server server = mock(Server.class);
            when(server.getOnlineMode()).thenReturn(true);
            JavaPlugin plugin = mockPlugin(server);
            java.util.List<com.minebridge.linkedplayer.domain.AuditEvent> audits =
                new java.util.ArrayList<>();
            LinkedPlayerCommand cmd = new LinkedPlayerCommand(
                plugin, defaultConfig(), limited, new PremiumAuthProvider(), () -> true,
                Runnable::run, null, audits::add);

            UUID mcUuid = UUID.randomUUID();
            Player player = mockOnlinePlayer(server, mcUuid, "Steve", true);
            when(server.getPlayer(mcUuid)).thenReturn(player);
            cmd.onCommand(player, mock(Command.class), "linkedplayer", new String[] { "link" });
            Thread.sleep(300);
            cmd.onCommand(player, mock(Command.class), "linkedplayer", new String[] { "link" });
            Thread.sleep(300);
            verify(player).sendMessage(org.mockito.ArgumentMatchers.contains("too quickly"));

            // Auth failure: offline-mode server under PREMIUM fails closed and
            // is audit-logged with the command name.
            when(server.getOnlineMode()).thenReturn(false);
            cmd.onCommand(player, mock(Command.class), "linkedplayer", new String[] { "link" });
            assertTrue(audits.stream().anyMatch(e ->
                e.eventType().equals("AUTH_FAILURE") && e.detail().contains("command=link")));
        }

        // Database failure -> generic message, no exception escapes.
        DatabaseManager failingDb = new DatabaseManager(tempDir.resolve("mc-link-dbfail.db"));
        failingDb.initialize();
        LinkingService failingService = newService(failingDb);
        Server server = mock(Server.class);
        when(server.getOnlineMode()).thenReturn(true);
        JavaPlugin plugin = mockPlugin(server);
        LinkedPlayerCommand cmd = new LinkedPlayerCommand(
            plugin, defaultConfig(), failingService, new PremiumAuthProvider(), () -> true,
            Runnable::run);
        failingDb.shutdown();
        failingDb.close();
        UUID mcUuid = UUID.randomUUID();
        Player player = mockOnlinePlayer(server, mcUuid, "Steve", true);
        when(server.getPlayer(mcUuid)).thenReturn(player);
        cmd.onCommand(player, mock(Command.class), "linkedplayer", new String[] { "link" });
        Thread.sleep(500);
        verify(player).sendMessage(
            "Unable to process your linking request right now. Please try again later.");
    }

    @Test
    void statusWhenLinkedFormatsHumanReadableUtcTimestampWithoutDiscordMarkdown() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-status-fmt.db"))) {
            db.initialize();
            LinkingService service = newService(db);
            Server server = mock(Server.class);
            when(server.getOnlineMode()).thenReturn(true);
            JavaPlugin plugin = mockPlugin(server);
            CountDownLatch delivered = new CountDownLatch(1);
            LinkedPlayerCommand cmd = new LinkedPlayerCommand(
                plugin, defaultConfig(), service, new PremiumAuthProvider(), () -> true,
                task -> {
                    task.run();
                    delivered.countDown();
                });

            UUID mcUuid = UUID.randomUUID();
            Player player = mockOnlinePlayer(server, mcUuid, "Steve", true);
            when(server.getPlayer(mcUuid)).thenReturn(player);

            var started = service.startLinkingFromMinecraft(mcUuid, "Steve").get(5, TimeUnit.SECONDS);
            var entered = service.enterCodeFromDiscord(started.rawCode(), "100000000000000888")
                .get(5, TimeUnit.SECONDS);
            service.confirmLinkingAttempt(entered.attemptId(), "100000000000000888")
                .get(5, TimeUnit.SECONDS);

            cmd.onCommand(player, mock(Command.class), "linkedplayer", new String[] { "status" });
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            org.mockito.ArgumentCaptor<String> msgCaptor =
                org.mockito.ArgumentCaptor.forClass(String.class);
            verify(player).sendMessage(msgCaptor.capture());
            String msg = msgCaptor.getValue();
            assertTrue(msg.contains("currently linked to a Discord account since "));
            assertTrue(msg.contains("UTC."));
            assertFalse(msg.contains("<t:"));
        }
    }

    @Test
    void authMeLogoutCancelsActiveAttemptAndBlocksInFlightCodeDelivery() throws Exception {
        try (DatabaseManager db = new DatabaseManager(tempDir.resolve("mc-authme-logout.db"))) {
            db.initialize();
            LinkingService service = newService(db);
            Server server = mock(Server.class);
            when(server.getOnlineMode()).thenReturn(false);
            JavaPlugin plugin = mockPlugin(server);

            java.util.concurrent.atomic.AtomicBoolean loggedIn =
                new java.util.concurrent.atomic.AtomicBoolean(true);
            PlayerAuthProvider authProvider = player -> loggedIn.get()
                ? PlayerAuthProvider.AuthResult.authenticated(player.getUniqueId())
                : PlayerAuthProvider.AuthResult.rejected("You must log in with AuthMe.");

            List<Runnable> mainThreadQueue = new ArrayList<>();
            CountDownLatch scheduled = new CountDownLatch(1);
            LinkedPlayerCommand cmd = new LinkedPlayerCommand(
                plugin, defaultConfig(), service, authProvider, () -> true,
                task -> {
                    mainThreadQueue.add(task);
                    scheduled.countDown();
                });

            UUID mcUuid = UUID.randomUUID();
            Player player = mockOnlinePlayer(server, mcUuid, "CrackedUser", true);
            when(server.getPlayer(mcUuid)).thenReturn(player);

            assertTrue(cmd.onCommand(player, mock(Command.class), "linkedplayer",
                new String[] { "link" }));
            assertTrue(scheduled.await(5, TimeUnit.SECONDS));

            // Player logs out of AuthMe before main-thread delivery executes
            loggedIn.set(false);
            mainThreadQueue.forEach(Runnable::run);
            verify(player, never()).sendMessage(anyString());

            // Undelivered attempt must be cancelled
            Thread.sleep(100);
            assertEquals(LinkingService.LinkState.UNLINKED,
                service.statusByMinecraft(mcUuid).get(5, TimeUnit.SECONDS).state());

            // Explicit AuthMeSessionListener logout also cancels active attempts
            loggedIn.set(true);
            var started = service.startLinkingFromMinecraft(mcUuid, "CrackedUser")
                .get(5, TimeUnit.SECONDS);
            assertEquals(LinkingService.StartLinkStatus.CREATED, started.status());
            AuthMeSessionListener listener = new AuthMeSessionListener(plugin, service);
            listener.onAuthMeLogout(player);
            Thread.sleep(100);
            assertEquals(LinkingService.LinkState.UNLINKED,
                service.statusByMinecraft(mcUuid).get(5, TimeUnit.SECONDS).state());
        }
    }

    private LinkingService newService(DatabaseManager db) throws Exception {
        HmacDigestService hmac = new HmacDigestService(
            HmacSecretFile.loadOrCreate(tempDir.resolve("hmac-" + UUID.randomUUID() + ".key")).secret());
        Clock clock = Clock.systemUTC();
        return new LinkingService(
            new LinkAttemptRepository(db), hmac, new LinkingCodeGenerator(), clock,
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock),
            new SlidingWindowRateLimiter(10, Duration.ofMinutes(1), clock));
    }

    private static LinkedPlayerConfig defaultConfig() {
        return new LinkedPlayerConfig(
            true, 300, 300, "linked-player.db", 5000, "hmac.key");
    }

    private static JavaPlugin mockPlugin(Server server) {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
        return plugin;
    }

    private static Player mockOnlinePlayer(Server server, UUID uuid, String name, boolean perm) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.getName()).thenReturn(name);
        when(player.isOnline()).thenReturn(true);
        when(player.getServer()).thenReturn(server);
        when(player.hasPermission(anyString())).thenReturn(perm);
        return player;
    }
}
