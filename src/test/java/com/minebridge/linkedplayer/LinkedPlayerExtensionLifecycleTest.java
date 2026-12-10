package com.minebridge.linkedplayer;

import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.linkedplayer.runtime.LinkedPlayerRuntime;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    private static void assertNoDatabaseWriterThread() {
        assertFalse(Thread.getAllStackTraces().keySet().stream()
            .anyMatch(thread -> thread.isAlive()
                && thread.getName().equals("minebridge-linkedplayer-db")));
    }
}
