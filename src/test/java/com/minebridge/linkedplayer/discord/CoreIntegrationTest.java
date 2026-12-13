package com.minebridge.linkedplayer.discord;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.discord.DiscordGuildBanEvent;
import com.minebridge.api.discord.DiscordGuildEventRegistrar;
import com.minebridge.api.discord.DiscordGuildUnbanEvent;
import com.minebridge.api.discord.DiscordOperationResult;
import com.minebridge.api.discord.DiscordRoleService;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import org.bukkit.Server;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CoreIntegrationTest {
    @TempDir
    Path tempDir;

    @Test
    void coreDiscordRoleGatewayMapsSuccessUnavailableAndFailureStatuses() throws Exception {
        DiscordRoleService coreRoles = mock(DiscordRoleService.class);
        when(coreRoles.grantRole(10L, 20L, 30L))
            .thenReturn(CompletableFuture.completedFuture(DiscordOperationResult.success()));
        when(coreRoles.removeRole(10L, 20L, 30L))
            .thenReturn(CompletableFuture.completedFuture(DiscordOperationResult.unavailable("offline")));
        when(coreRoles.grantRole(10L, 20L, 31L))
            .thenReturn(CompletableFuture.completedFuture(DiscordOperationResult.permissionDenied("hierarchy")));

        CoreDiscordRoleGateway gateway = new CoreDiscordRoleGateway(coreRoles);
        assertEquals(DiscordRoleGateway.Result.Status.SUCCESS,
            gateway.grantRole(10L, 20L, "30").get(5, TimeUnit.SECONDS).status());
        assertEquals(DiscordRoleGateway.Result.Status.UNAVAILABLE,
            gateway.removeRole(10L, 20L, "30").get(5, TimeUnit.SECONDS).status());
        assertEquals(DiscordRoleGateway.Result.Status.FAILED,
            gateway.grantRole(10L, 20L, "31").get(5, TimeUnit.SECONDS).status());
    }

    @Test
    void runtimeBindsCoreRoleAndGuildEventServicesAndUnregistersOnShutdown() throws Exception {
        Path dataDir = Files.createDirectory(tempDir.resolve("core-bind"));
        Server server = mock(Server.class);
        when(server.getOnlineMode()).thenReturn(true);
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(dataDir.toFile());
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));

        LinkedPlayerConfig config = new LinkedPlayerConfig(
            true, LinkedPlayerConfig.AuthMode.PREMIUM, 300, 300,
            "linkedplayer.redeem", "linkedplayer.status", "linkedplayer.unlink",
            5, 5, "linked-player.db", 5000, "hmac.key",
            5, 3, 5,
            true, "100000000000000777", "100000000000000888", true, 0, 90,
            true, "100000000000000777", false);

        LinkedPlayerRuntime runtime = new LinkedPlayerRuntime(plugin, config);
        runtime.start();

        MineBridgeAPI api = mock(MineBridgeAPI.class);
        when(api.getIntegrationMode()).thenReturn(IntegrationMode.BOT);
        DiscordRoleService coreRoles = mock(DiscordRoleService.class);
        when(coreRoles.grantRole(100000000000000777L, 100000000000000888L, 100000000000000555L))
            .thenReturn(CompletableFuture.completedFuture(DiscordOperationResult.success()));

        DiscordGuildEventRegistrar guildEvents = mock(DiscordGuildEventRegistrar.class);
        MineBridgeExtensionContext context = mock(MineBridgeExtensionContext.class);
        when(context.getApi()).thenReturn(api);
        when(context.getSlashCommands()).thenReturn(mock(SlashCommandRegistrar.class));
        when(context.getComponents()).thenReturn(mock(ComponentRegistrar.class));
        when(context.getRoleService()).thenReturn(coreRoles);
        when(context.getGuildEvents()).thenReturn(guildEvents);

        runtime.extensionEnabled(context);

        var roleResult = runtime.roleSyncService()
            .grantOnLink("100000000000000555", UUID.randomUUID().toString())
            .get(5, TimeUnit.SECONDS);
        assertEquals(RoleSyncService.RoleSyncResult.Status.GRANTED, roleResult.status());

        verify(guildEvents).registerBanListener(any());
        verify(guildEvents).registerUnbanListener(any());

        runtime.shutdownOnce();
        verify(guildEvents).unregisterBanListener(any());
        verify(guildEvents).unregisterUnbanListener(any());
    }
}
