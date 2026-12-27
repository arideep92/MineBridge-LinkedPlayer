package com.minebridge.linkedplayer.config;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.LinkedPlayerPlugin;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider;
import com.minebridge.linkedplayer.domain.AuditLogger;
import com.minebridge.linkedplayer.domain.LinkingService;
import com.minebridge.linkedplayer.minecraft.LinkedPlayerCommand;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConfigRecoveryAndReloadTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesAuthemeTypoAndLibloginAliasAndIsIdempotent() throws Exception {
        Path cfg = tempDir.resolve("config.yml");
        Files.writeString(cfg, """
            security:
              require-online-mode: false
            auth:
              mode: AUTHEME
            """);

        LinkedPlayerConfig first = LinkedPlayerConfig.loadFromPath(
            cfg, false, Logger.getLogger("test"), null);
        assertEquals(LinkedPlayerConfig.AuthMode.AUTHME, first.authMode());
        String saved = Files.readString(cfg);
        assertTrue(saved.contains("AUTHME"));

        // Second load must be idempotent and not create backups
        LinkedPlayerConfig second = LinkedPlayerConfig.loadFromPath(
            cfg, false, Logger.getLogger("test"), null);
        assertEquals(LinkedPlayerConfig.AuthMode.AUTHME, second.authMode());
        try (var stream = Files.list(tempDir)) {
            assertEquals(1, stream.count());
        }

        // LIBLOGIN alias
        Files.writeString(cfg, """
            security:
              require-online-mode: false
            auth:
              mode: liblogin
            """);
        LinkedPlayerConfig libre = LinkedPlayerConfig.loadFromPath(
            cfg, false, Logger.getLogger("test"), null);
        assertEquals(LinkedPlayerConfig.AuthMode.LIBRELOGIN, libre.authMode());
    }

    @Test
    void unknownAuthModeAndCorruptedYamlBackupAndRecoverSafelyToAuto() throws Exception {
        Path cfg = tempDir.resolve("config.yml");
        Files.writeString(cfg, """
            security:
              require-online-mode: true
            auth:
              mode: BOGUS_MODE_XYZ
            """);
        LinkedPlayerConfig recovered = LinkedPlayerConfig.loadFromPath(
            cfg, true, Logger.getLogger("test"), null);
        assertEquals(LinkedPlayerConfig.AuthMode.AUTO, recovered.authMode());
        try (var stream = Files.list(tempDir)) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().startsWith("config.yml.bak.")));
        }

        Path corruptedDir = Files.createDirectory(tempDir.resolve("corrupt"));
        Path corruptedCfg = corruptedDir.resolve("config.yml");
        Files.writeString(corruptedCfg, "auth:\n  mode: [unclosed");
        LinkedPlayerConfig fromCorrupt = LinkedPlayerConfig.loadFromPath(
            corruptedCfg, true, Logger.getLogger("test"), null);
        assertEquals(LinkedPlayerConfig.AuthMode.AUTO, fromCorrupt.authMode());
        try (var stream = Files.list(corruptedDir)) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().startsWith("config.yml.bak.")));
        }
    }

    @Test
    void extensionReloadInvokesReloadHandlerOnceAndPropagatesFailure() throws Exception {
        Server server = mock(Server.class);
        when(server.getOnlineMode()).thenReturn(true);
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(tempDir.resolve("rt").toFile());
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));

        LinkedPlayerConfig cfg = new LinkedPlayerConfig(
            true, 300, 300, "linked-player.db", 2500, "hmac.key");
        LinkedPlayerRuntime runtime = new LinkedPlayerRuntime(plugin, cfg);
        runtime.start();
        try {
            AtomicInteger reloadCalls = new AtomicInteger();
            runtime.setReloadHandler(() -> {
                reloadCalls.incrementAndGet();
                return new LinkedPlayerPlugin.ReloadResult(true, "OK");
            });
            MineBridgeExtensionContext ctx = mock(MineBridgeExtensionContext.class);
            MineBridgeAPI api = mock(MineBridgeAPI.class);
            when(ctx.getApi()).thenReturn(api);
            when(api.getIntegrationMode()).thenReturn(IntegrationMode.BOT);

            runtime.extensionReload(ctx);
            assertEquals(1, reloadCalls.get());

            runtime.setReloadHandler(() -> new LinkedPlayerPlugin.ReloadResult(false, "candidate failed"));
            assertThrows(IllegalStateException.class, () -> runtime.extensionReload(ctx));
        } finally {
            runtime.shutdownOnce();
        }
    }

    @Test
    void linkedPlayerReloadCommandEnforcesAdminPermissionAndConsoleTabComplete() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        LinkedPlayerConfig cfg = new LinkedPlayerConfig(
            true, 300, 300, "linked-player.db", 2500, "hmac.key");
        LinkedPlayerCommand cmd = new LinkedPlayerCommand(
            plugin, cfg, mock(LinkingService.class), mock(PlayerAuthProvider.class),
            () -> true, Runnable::run, null, AuditLogger.NOOP);

        CommandSender nonAdmin = mock(CommandSender.class);
        when(nonAdmin.hasPermission("linkedplayer.admin")).thenReturn(false);
        List<String> nonAdminOut = new ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> nonAdminOut.add(inv.getArgument(0)))
            .when(nonAdmin).sendMessage(org.mockito.ArgumentMatchers.anyString());

        cmd.onCommand(nonAdmin, null, "linkedplayer", new String[]{"reload"});
        assertTrue(nonAdminOut.stream().anyMatch(m -> m.contains("permission")));
        assertTrue(cmd.onTabComplete(nonAdmin, null, "linkedplayer", new String[]{"r"}).isEmpty());

        CommandSender adminConsole = mock(CommandSender.class);
        when(adminConsole.hasPermission("linkedplayer.admin")).thenReturn(true);
        assertEquals(List.of("reload"),
            cmd.onTabComplete(adminConsole, null, "linkedplayer", new String[]{"r"}));
    }

    @Test
    void extensionReportsDisabledStateAndSkipsReplaceWhenDisabled() throws Exception {
        com.minebridge.linkedplayer.LinkedPlayerExtension ext =
            new com.minebridge.linkedplayer.LinkedPlayerExtension();
        ext.onExtensionDisable();
        // Reflection check for package-private isDisabled() and attachRuntime shutdown guard.
        var isDisabled = ext.getClass().getDeclaredMethod("isDisabled");
        isDisabled.setAccessible(true);
        assertTrue((Boolean) isDisabled.invoke(ext));

        Server server = mock(Server.class);
        when(server.getOnlineMode()).thenReturn(true);
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(tempDir.resolve("disabled-rt").toFile());
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));

        LinkedPlayerConfig cfg = new LinkedPlayerConfig(
            true, 300, 300, "linked-player.db", 2500, "hmac.key");
        LinkedPlayerRuntime runtime = new LinkedPlayerRuntime(plugin, cfg);
        runtime.start();
        ext.attachRuntime(runtime);
        // Because extension was already disabled, attachRuntime must shut down the runtime cleanly.
        assertTrue(!runtime.isActive());
    }
}
