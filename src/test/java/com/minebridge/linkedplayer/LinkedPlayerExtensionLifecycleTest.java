package com.minebridge.linkedplayer;

import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LinkedPlayerExtensionLifecycleTest {
    @TempDir
    Path tempDir;

    @Test
    void enableCallbackBeforeRuntimeAttachmentIsAppliedWhenAttached() {
        LinkedPlayerExtension extension = new LinkedPlayerExtension();
        MineBridgeExtensionContext context = mock(MineBridgeExtensionContext.class);
        LinkedPlayerRuntime runtime = mock(LinkedPlayerRuntime.class);

        extension.onExtensionEnable(context);
        assertFalse(extension.isEnabled());
        extension.attachRuntime(runtime);

        verify(runtime).extensionEnabled(context);
        assertTrue(extension.isEnabled());
    }

    @Test
    void runtimeAttachmentBeforeEnableCallbackWaitsForCallback() {
        LinkedPlayerExtension extension = new LinkedPlayerExtension();
        MineBridgeExtensionContext context = mock(MineBridgeExtensionContext.class);
        LinkedPlayerRuntime runtime = mock(LinkedPlayerRuntime.class);

        extension.attachRuntime(runtime);
        verifyNoInteractions(runtime);
        extension.onExtensionEnable(context);

        verify(runtime).extensionEnabled(context);
        assertTrue(extension.isEnabled());
    }

    @Test
    void disableBeforeRuntimeAttachmentClosesTheLaterRuntime() {
        LinkedPlayerExtension extension = new LinkedPlayerExtension();
        LinkedPlayerRuntime runtime = mock(LinkedPlayerRuntime.class);

        extension.onExtensionDisable();
        extension.attachRuntime(runtime);

        verify(runtime).shutdownOnce();
        assertFalse(extension.isEnabled());
    }

    @Test
    void registeredButNeverEnabledRuntimeClosesOnBukkitDisable() {
        LinkedPlayerExtension extension = new LinkedPlayerExtension();
        LinkedPlayerRuntime runtime = mock(LinkedPlayerRuntime.class);
        extension.attachRuntime(runtime);

        extension.onBukkitDisable();

        verify(runtime).shutdownOnce();
        assertFalse(extension.isEnabled());
    }

    @Test
    void repeatedExtensionDisableRequestsShutdownOnlyOnce() {
        LinkedPlayerExtension extension = new LinkedPlayerExtension();
        LinkedPlayerRuntime runtime = mock(LinkedPlayerRuntime.class);
        extension.attachRuntime(runtime);

        extension.onExtensionDisable();
        extension.onExtensionDisable();
        extension.onBukkitDisable();

        verify(runtime).shutdownOnce();
    }

    @Test
    void partialRuntimeStartupFailureShutsDownCreatedDatabaseWriter() throws Exception {
        Path dataDirectory = Files.createDirectory(tempDir.resolve("plugin-data"));
        Files.createDirectory(dataDirectory.resolve("database-is-a-directory"));
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(dataDirectory.toFile());
        LinkedPlayerRuntime runtime = new LinkedPlayerRuntime(plugin,
            new com.minebridge.linkedplayer.config.LinkedPlayerConfig(
                true, 300, 300, "database-is-a-directory", 5000, "hmac.key"));
        LinkedPlayerExtension extension = new LinkedPlayerExtension();
        extension.onExtensionEnable(mock(MineBridgeExtensionContext.class));

        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, runtime::start);
        extension.onRuntimeStartFailed();

        assertNoDatabaseWriterThread();
        assertFalse(extension.isEnabled());
    }

    @Test
    void runtimeShutdownIsIdempotent() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        LinkedPlayerRuntime runtime = new LinkedPlayerRuntime(plugin,
            new com.minebridge.linkedplayer.config.LinkedPlayerConfig(
                true, 300, 300, "linked-player.db", 5000, "hmac.key"));

        runtime.shutdownOnce();
        runtime.shutdownOnce();

        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class, runtime::start);
        assertNoDatabaseWriterThread();
    }

    @Test
    void registerPassesSameInstanceWithAttachedRuntimeToBootstrap() throws Exception {
        LinkedPlayerExtension extension = new LinkedPlayerExtension();
        LinkedPlayerRuntime runtime = mock(LinkedPlayerRuntime.class);
        MineBridgeBootstrap bootstrap = mock(MineBridgeBootstrap.class);
        MineBridgeExtensionContext context = mock(MineBridgeExtensionContext.class);

        extension.attachRuntime(runtime);
        extension.register(bootstrap);

        ArgumentCaptor<MineBridgeExtension> captor = ArgumentCaptor.forClass(MineBridgeExtension.class);
        verify(bootstrap).register(any(ExtensionDescriptor.class), captor.capture(),
            eq(MineBridgeCapability.SLASH_COMMANDS),
            eq(MineBridgeCapability.INTERACTIVE_COMPONENTS),
            eq(MineBridgeCapability.ROLE_MANAGEMENT),
            eq(MineBridgeCapability.GUILD_MODERATION));
        MineBridgeExtension registered = captor.getValue();
        assertSame(extension, registered);

        registered.onExtensionEnable(context);
        verify(runtime).extensionEnabled(context);
        assertTrue(extension.isEnabled());

        registered.onExtensionDisable();
        verify(runtime).shutdownOnce();
        assertFalse(extension.isEnabled());
    }

    @Test
    void failedRegistrationCleansUpRuntimeAndLeavesExtensionDisabledIdempotently() {
        LinkedPlayerExtension extension = new LinkedPlayerExtension();
        LinkedPlayerRuntime runtime = mock(LinkedPlayerRuntime.class);
        MineBridgeBootstrap bootstrap = mock(MineBridgeBootstrap.class);
        doThrow(new IllegalStateException("registration failed"))
            .when(bootstrap).register(any(ExtensionDescriptor.class), any(MineBridgeExtension.class),
                eq(MineBridgeCapability.SLASH_COMMANDS),
                eq(MineBridgeCapability.INTERACTIVE_COMPONENTS),
                eq(MineBridgeCapability.ROLE_MANAGEMENT),
                eq(MineBridgeCapability.GUILD_MODERATION));

        extension.attachRuntime(runtime);
        assertThrows(IllegalStateException.class, () -> extension.register(bootstrap));

        extension.onRuntimeStartFailed();
        extension.onExtensionEnable(mock(MineBridgeExtensionContext.class));
        extension.onExtensionDisable();
        extension.onBukkitDisable();

        verify(runtime).shutdownOnce();
        assertFalse(extension.isEnabled());
    }

    @Test
    void runtimePersistsLinksAcrossCleanShutdownAndRestart() throws Exception {
        Path dataDirectory = Files.createDirectory(tempDir.resolve("restart-data"));
        org.bukkit.Server server = mock(org.bukkit.Server.class);
        when(server.getOnlineMode()).thenReturn(true);
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(dataDirectory.toFile());
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("test"));

        var config = new com.minebridge.linkedplayer.config.LinkedPlayerConfig(
            true, 300, 300, "linked-player.db", 2500, "hmac.key");

        java.util.UUID mcUuid = java.util.UUID.randomUUID();
        String discordId = "100000000000000999";

        LinkedPlayerRuntime first = new LinkedPlayerRuntime(plugin, config);
        first.start();
        var started = first.linkingService().startLinkingFromMinecraft(mcUuid, "Steve")
            .get(5, java.util.concurrent.TimeUnit.SECONDS);
        var entered = first.linkingService().enterCodeFromDiscord(started.rawCode(), discordId)
            .get(5, java.util.concurrent.TimeUnit.SECONDS);
        first.linkingService().confirmLinkingAttempt(entered.attemptId(), discordId)
            .get(5, java.util.concurrent.TimeUnit.SECONDS);
        first.shutdownOnce();
        assertNoDatabaseWriterThread();

        LinkedPlayerRuntime second = new LinkedPlayerRuntime(plugin, config);
        try {
            second.start();
            var status = second.linkingService().statusByMinecraft(mcUuid)
                .get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(com.minebridge.linkedplayer.domain.LinkingService.LinkState.LINKED,
                status.state());
            assertEquals(discordId, status.discordUserId());
        } finally {
            second.shutdownOnce();
            assertNoDatabaseWriterThread();
        }
    }

    private static void assertNoDatabaseWriterThread() {
        assertFalse(Thread.getAllStackTraces().keySet().stream()
            .anyMatch(thread -> thread.isAlive()
                && thread.getName().equals("minebridge-linkedplayer-db")));
    }
}
