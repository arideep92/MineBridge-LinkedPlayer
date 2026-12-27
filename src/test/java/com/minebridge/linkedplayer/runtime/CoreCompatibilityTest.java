package com.minebridge.linkedplayer.runtime;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.linkedplayer.LinkedPlayerExtension;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CoreCompatibilityTest {

    @Test
    void rejectsCore160AndOlderApiVersionsWithClearDiagnostics() {
        Plugin core160 = pluginWithVersion("1.6.0");
        MineBridgeAPI api120 = apiWith("1.6.0", new ApiVersion(1, 2, 0));

        IllegalStateException pluginErr = assertThrows(
            IllegalStateException.class,
            () -> CoreCompatibility.requireSupportedCore(core160, null));
        assertTrue(pluginErr.getMessage().contains("1.7.0"));
        assertTrue(pluginErr.getMessage().contains("1.6.0"));

        IllegalStateException apiErr = assertThrows(
            IllegalStateException.class,
            () -> CoreCompatibility.requireSupportedCore(null, api120));
        assertTrue(apiErr.getMessage().contains("1.3.0"));
        assertTrue(apiErr.getMessage().contains("1.2.0"));

        assertThrows(IllegalStateException.class,
            () -> CoreCompatibility.requireSupportedCore(pluginWithVersion("invalid"), null));
        assertThrows(IllegalStateException.class,
            () -> CoreCompatibility.requireSupportedCore(null, apiWith("1.6.0", new ApiVersion(1, 3, 0))));
    }

    @Test
    void acceptsCore170AndNewerWithApi130() {
        assertDoesNotThrow(() -> CoreCompatibility.requireSupportedCore(
            pluginWithVersion("1.7.0"), apiWith("1.7.0", new ApiVersion(1, 3, 0))));
        assertDoesNotThrow(() -> CoreCompatibility.requireSupportedCore(
            pluginWithVersion("1.7.0-SNAPSHOT"), apiWith("1.7.0-SNAPSHOT", new ApiVersion(1, 3, 0))));
        assertDoesNotThrow(() -> CoreCompatibility.requireSupportedCore(
            pluginWithVersion("1.8.2"), apiWith("1.8.2", new ApiVersion(1, 4, 0))));
        assertTrue(CoreCompatibility.isVersionAtLeast("1.7.0", "1.7.0"));
        assertFalse(CoreCompatibility.isVersionAtLeast("1.6.9", "1.7.0"));
    }

    @Test
    void extensionDescriptorRequiresApi130AndPluginHasNoReflectiveCoreAccess() throws Exception {
        AtomicReference<ExtensionDescriptor> captured = new AtomicReference<>();
        MineBridgeBootstrap bootstrap = mock(MineBridgeBootstrap.class);
        when(bootstrap.register(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(com.minebridge.api.extension.MineBridgeCapability[].class)))
            .thenAnswer(inv -> {
                captured.set(inv.getArgument(0));
                return null;
            });

        LinkedPlayerExtension ext = new LinkedPlayerExtension();
        var register = LinkedPlayerExtension.class.getDeclaredMethod("register", MineBridgeBootstrap.class);
        register.setAccessible(true);
        register.invoke(ext, bootstrap);

        assertEquals(new ApiVersion(1, 3, 0), captured.get().getMinimumApiVersion());

        String pluginSource = Files.readString(Path.of(
            "src/main/java/com/minebridge/linkedplayer/LinkedPlayerPlugin.java"));
        assertFalse(pluginSource.contains("getCommandSubsystem"));
        assertFalse(pluginSource.contains("getLifecycleController"));
    }

    private static Plugin pluginWithVersion(String version) {
        Plugin plugin = mock(Plugin.class);
        PluginDescriptionFile desc = mock(PluginDescriptionFile.class);
        when(desc.getVersion()).thenReturn(version);
        when(plugin.getDescription()).thenReturn(desc);
        return plugin;
    }

    private static MineBridgeAPI apiWith(String coreVersion, ApiVersion apiVersion) {
        return new MineBridgeAPI() {
            @Override public ApiVersion getApiVersion() { return apiVersion; }
            @Override public String getCoreVersion() { return coreVersion; }
            @Override public IntegrationMode getIntegrationMode() { return IntegrationMode.BOT; }
        };
    }
}
