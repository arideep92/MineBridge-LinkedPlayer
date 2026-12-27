package com.minebridge.linkedplayer.auth;

import com.minebridge.linkedplayer.auth.FloodgateAuthProvider.FloodgateBridge;
import com.minebridge.linkedplayer.auth.FloodgateAuthProvider.FloodgateIdentity;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider.AuthResult;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider.AuthState;
import com.minebridge.linkedplayer.auth.PlayerAuthProvider.AvailabilityStatus;
import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FloodgateAuthProviderTest {
    private static final UUID BEDROCK_UUID = UUID.fromString("00000000-0000-0000-0009-01f123456789");
    private static final UUID JAVA_UUID = UUID.fromString("12345678-1234-4234-8234-1234567890ab");
    private static final UUID OTHER_UUID = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
    private static final String VALID_XUID = "2535412345678901";

    @TempDir
    Path tempDir;

    @Test
    void reportsNotInstalledWhenPluginAbsent() {
        Server server = serverWith(false, null);
        FloodgateAuthProvider provider = new FloodgateAuthProvider(
            stubBridge(false, false, false, false, null));

        assertEquals(AvailabilityStatus.NOT_INSTALLED, provider.checkAvailability(server).status());
        assertThrows(IllegalStateException.class, () -> provider.validateStartup(server));
        AuthResult result = provider.verify(onlinePlayer(server, ".BedrockUser", BEDROCK_UUID));
        assertEquals(AuthState.PROVIDER_UNAVAILABLE, result.state());
        assertFalse(result.authenticated());
    }

    @Test
    void reportsDisabledWhenPluginPresentButNotEnabled() {
        Plugin fg = mock(Plugin.class);
        when(fg.isEnabled()).thenReturn(false);
        Server server = serverWith(false, fg);
        FloodgateAuthProvider provider = new FloodgateAuthProvider(
            stubBridge(true, true, false, true, validIdentity(BEDROCK_UUID)));

        assertEquals(AvailabilityStatus.DISABLED, provider.checkAvailability(server).status());
        assertThrows(IllegalStateException.class, () -> provider.validateStartup(server));
        assertEquals(AuthState.PROVIDER_UNAVAILABLE,
            provider.verify(onlinePlayer(server, ".BedrockUser", BEDROCK_UUID)).state());
    }

    @Test
    void reportsApiUnavailableWhenClassesMissing() {
        Server server = serverWith(false, enabledPlugin());
        FloodgateAuthProvider provider = new FloodgateAuthProvider(
            stubBridge(false, false, true, false, null));

        assertEquals(AvailabilityStatus.API_UNAVAILABLE, provider.checkAvailability(server).status());
        assertEquals(AuthState.PROVIDER_UNAVAILABLE,
            provider.verify(onlinePlayer(server, ".BedrockUser", BEDROCK_UUID)).state());
    }

    @Test
    void reportsApiNotInitializedWhenGetInstanceReturnsNull() {
        Server server = serverWith(false, enabledPlugin());
        FloodgateAuthProvider provider = new FloodgateAuthProvider(
            stubBridge(true, false, true, true, validIdentity(BEDROCK_UUID)));

        assertEquals(AvailabilityStatus.API_NOT_INITIALIZED, provider.checkAvailability(server).status());
        assertThrows(IllegalStateException.class, () -> provider.validateStartup(server));
        AuthResult result = provider.verify(onlinePlayer(server, ".BedrockUser", BEDROCK_UUID));
        assertEquals(AuthState.UNKNOWN, result.state());
        assertFalse(result.authenticated());
    }

    @Test
    void authenticatesVerifiedBedrockPlayer() {
        Server server = serverWith(false, enabledPlugin());
        FloodgateAuthProvider provider = new FloodgateAuthProvider(
            stubBridge(true, true, true, true, validIdentity(BEDROCK_UUID)));

        provider.validateStartup(server);
        Player bedrock = onlinePlayer(server, ".BedrockUser", BEDROCK_UUID);
        assertTrue(provider.isRecognizedFloodgatePlayer(bedrock));

        AuthResult result = provider.verify(bedrock);
        assertEquals(AuthState.AUTHENTICATED, result.state());
        assertTrue(result.authenticated());
        assertEquals(BEDROCK_UUID, result.identityUuid());
    }

    @Test
    void rejectsJavaPlayerWhenAuthModeIsFloodgate() {
        Server server = serverWith(true, enabledPlugin());
        FloodgateAuthProvider provider = new FloodgateAuthProvider(
            stubBridge(true, true, true, false, null));

        Player javaPlayer = onlinePlayer(server, "JavaUser", JAVA_UUID);
        assertFalse(provider.isRecognizedFloodgatePlayer(javaPlayer));
        AuthResult result = provider.verify(javaPlayer);
        assertEquals(AuthState.NOT_AUTHENTICATED, result.state());
        assertFalse(result.authenticated());
    }

    @Test
    void autoRoutesOnlineModeJavaToPremiumAndBedrockToFloodgate() {
        Server server = serverWith(true, enabledPlugin());
        FloodgateAuthProvider fg = new FloodgateAuthProvider(new FloodgateBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isApiInitialized() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isFloodgatePlayer(UUID uuid) { return BEDROCK_UUID.equals(uuid); }
            @Override public FloodgateIdentity getPlayerIdentity(UUID uuid) {
                return BEDROCK_UUID.equals(uuid) ? validIdentity(BEDROCK_UUID) : null;
            }
        });
        AutoAuthProvider auto = new AutoAuthProvider(
            true, "AUTO", new AuthProviderRegistry(List.of()), true, fg);
        auto.validateStartup(server);

        assertTrue(auto.isAvailable());
        assertNotNull(auto.activeFloodgateProvider());
        assertTrue(auto.resolvedProvider() instanceof PremiumAuthProvider);

        // Java online-mode player -> PREMIUM
        AuthResult javaResult = auto.verify(onlinePlayer(server, "JavaUser", JAVA_UUID));
        assertEquals(AuthState.AUTHENTICATED, javaResult.state());
        assertEquals(JAVA_UUID, javaResult.identityUuid());

        // Bedrock player -> FLOODGATE
        AuthResult bedrockResult = auto.verify(onlinePlayer(server, ".BedrockUser", BEDROCK_UUID));
        assertEquals(AuthState.AUTHENTICATED, bedrockResult.state());
        assertEquals(BEDROCK_UUID, bedrockResult.identityUuid());
    }

    @Test
    void autoOfflineModeCoexistsWithAuthMeAndFloodgateWithoutAmbiguity() {
        Server server = serverWith(false, enabledPlugin());
        PluginManager pm = server.getPluginManager();
        Plugin authMePlugin = enabledPlugin();
        when(pm.getPlugin("AuthMe")).thenReturn(authMePlugin);

        FloodgateAuthProvider fg = new FloodgateAuthProvider(new FloodgateBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isApiInitialized() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isFloodgatePlayer(UUID uuid) { return BEDROCK_UUID.equals(uuid); }
            @Override public FloodgateIdentity getPlayerIdentity(UUID uuid) {
                return BEDROCK_UUID.equals(uuid) ? validIdentity(BEDROCK_UUID) : null;
            }
        });
        PlayerAuthProvider stubAuthMe = new PlayerAuthProvider() {
            @Override public String getId() { return "authme"; }
            @Override public String getProviderName() { return "AuthMeReloaded"; }
            @Override public AuthResult verify(Player player) {
                return "AuthMeUser".equals(player.getName())
                    ? AuthResult.authenticated(player.getUniqueId())
                    : AuthResult.rejected("not logged in");
            }
        };
        AuthProviderRegistry registry = new AuthProviderRegistry(List.of(
            new AuthProviderRegistry.RegisteredProvider("authme", "AuthMe", true, () -> stubAuthMe)
        ));

        AutoAuthProvider auto = new AutoAuthProvider(false, "AUTO", registry, true, fg);
        auto.validateStartup(server);

        // Zero ambiguity: Java resolves to authme, Bedrock routes to floodgate.
        assertTrue(auto.isAvailable());
        assertEquals("authme", auto.resolvedProvider().getId());
        assertNotNull(auto.activeFloodgateProvider());

        assertEquals(AuthState.AUTHENTICATED,
            auto.verify(onlinePlayer(server, "AuthMeUser", JAVA_UUID)).state());
        assertEquals(AuthState.NOT_AUTHENTICATED,
            auto.verify(onlinePlayer(server, "Guest", OTHER_UUID)).state());
        assertEquals(AuthState.AUTHENTICATED,
            auto.verify(onlinePlayer(server, ".BedrockUser", BEDROCK_UUID)).state());
    }

    @Test
    void geyserWithoutFloodgateNeverAuthenticatesAsBedrock() {
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        Plugin geyser = enabledPlugin();
        when(server.getOnlineMode()).thenReturn(false);
        when(server.getPluginManager()).thenReturn(pm);
        when(pm.getPlugin("Geyser-Spigot")).thenReturn(geyser);
        when(pm.getPlugin(FloodgateAuthProvider.FLOODGATE_PLUGIN_NAME)).thenReturn(null);

        FloodgateAuthProvider fg = new FloodgateAuthProvider(
            stubBridge(true, true, false, true, validIdentity(BEDROCK_UUID)));
        assertEquals(AvailabilityStatus.NOT_INSTALLED, fg.checkAvailability(server).status());

        AutoAuthProvider auto = new AutoAuthProvider(
            false, "AUTO", new AuthProviderRegistry(List.of()), true, fg);
        auto.validateStartup(server);
        assertFalse(auto.isAvailable());
        assertNull(auto.activeFloodgateProvider());
        AuthResult result = auto.verify(onlinePlayer(server, ".BedrockUser", BEDROCK_UUID));
        assertEquals(AuthState.PROVIDER_UNAVAILABLE, result.state());
        assertFalse(result.authenticated());
    }

    @Test
    void respectsFloodgateDisabledInConfig() {
        Server server = serverWith(true, enabledPlugin());
        FloodgateAuthProvider fg = new FloodgateAuthProvider(
            stubBridge(true, true, true, true, validIdentity(BEDROCK_UUID)));
        AutoAuthProvider auto = new AutoAuthProvider(
            true, "AUTO", new AuthProviderRegistry(List.of()), false, fg);
        auto.validateStartup(server);

        assertNull(auto.activeFloodgateProvider());
        assertTrue(auto.diagnostics().stream().anyMatch(d -> d.contains("disabled in config")));
        // Verified Floodgate Bedrock player MUST NOT fall through to PREMIUM when disabled in config!
        AuthResult bedrockResult = auto.verify(onlinePlayer(server, ".BedrockUser", BEDROCK_UUID));
        assertEquals(AuthState.PROVIDER_UNAVAILABLE, bedrockResult.state());
        assertFalse(bedrockResult.authenticated());
    }

    @Test
    void acceptsMatchingLinkedJavaUuidAndRejectsMismatch() {
        Server server = serverWith(false, enabledPlugin());

        // Matching linked UUID -> AUTHENTICATED
        FloodgateAuthProvider matching = new FloodgateAuthProvider(
            stubBridge(true, true, true, true,
                new FloodgateIdentity(JAVA_UUID, VALID_XUID, true, JAVA_UUID)));
        AuthResult ok = matching.verify(onlinePlayer(server, "LinkedPlayer", JAVA_UUID));
        assertEquals(AuthState.AUTHENTICATED, ok.state());
        assertEquals(JAVA_UUID, ok.identityUuid());

        // Mismatched linked Java UUID -> NOT_AUTHENTICATED
        FloodgateAuthProvider mismatched = new FloodgateAuthProvider(
            stubBridge(true, true, true, true,
                new FloodgateIdentity(JAVA_UUID, VALID_XUID, true, OTHER_UUID)));
        AuthResult bad = mismatched.verify(onlinePlayer(server, "LinkedPlayer", JAVA_UUID));
        assertEquals(AuthState.NOT_AUTHENTICATED, bad.state());
        assertFalse(bad.authenticated());
    }

    @Test
    void rejectsMissingXuidNullPlayerAndMismatchedCorrectUuid() {
        Server server = serverWith(false, enabledPlugin());
        Player player = onlinePlayer(server, ".BedrockUser", BEDROCK_UUID);

        // Missing / blank XUID -> rejected (and never leaked in message)
        FloodgateAuthProvider blankXuid = new FloodgateAuthProvider(
            stubBridge(true, true, true, true,
                new FloodgateIdentity(BEDROCK_UUID, "   ", false, null)));
        assertEquals(AuthState.NOT_AUTHENTICATED, blankXuid.verify(player).state());

        // Null FloodgatePlayer -> rejected
        FloodgateAuthProvider nullPlayer = new FloodgateAuthProvider(
            stubBridge(true, true, true, true, null));
        assertEquals(AuthState.NOT_AUTHENTICATED, nullPlayer.verify(player).state());

        // getCorrectUniqueId != player.getUniqueId -> rejected
        FloodgateAuthProvider wrongUuid = new FloodgateAuthProvider(
            stubBridge(true, true, true, true, validIdentity(OTHER_UUID)));
        assertEquals(AuthState.NOT_AUTHENTICATED, wrongUuid.verify(player).state());
    }

    @Test
    void failsClosedAsUnknownOnApiExceptionsAndNeverLeaksXuid() {
        Server server = serverWith(false, enabledPlugin());
        Player player = onlinePlayer(server, ".BedrockUser", BEDROCK_UUID);

        FloodgateAuthProvider throwingCheck = new FloodgateAuthProvider(new FloodgateBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isApiInitialized() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isFloodgatePlayer(UUID uuid) { throw new RuntimeException("boom " + VALID_XUID); }
            @Override public FloodgateIdentity getPlayerIdentity(UUID uuid) { return null; }
        });
        AuthResult r1 = throwingCheck.verify(player);
        assertEquals(AuthState.UNKNOWN, r1.state());
        assertFalse(r1.authenticated());
        assertFalse(r1.failureReason().contains(VALID_XUID));

        FloodgateAuthProvider throwingIdentity = new FloodgateAuthProvider(new FloodgateBridge() {
            @Override public boolean isApiClassPresent() { return true; }
            @Override public boolean isApiInitialized() { return true; }
            @Override public boolean isPluginEnabled(Server s) { return true; }
            @Override public boolean isFloodgatePlayer(UUID uuid) { return true; }
            @Override public FloodgateIdentity getPlayerIdentity(UUID uuid) { throw new LinkageError("sig changed"); }
        });
        AuthResult r2 = throwingIdentity.verify(player);
        assertEquals(AuthState.UNKNOWN, r2.state());
        assertFalse(r2.authenticated());
    }

    @Test
    void migratesBedrockAliasToFloodgateInConfig() throws Exception {
        Path configPath = tempDir.resolve("config.yml");
        Files.writeString(configPath, """
            auth:
              mode: BEDROCK
            security:
              require-online-mode: false
            """, StandardCharsets.UTF_8);

        LinkedPlayerConfig loaded = LinkedPlayerConfig.loadFromPath(
            configPath, false, Logger.getLogger("FloodgateConfigTest"), null);
        assertEquals(LinkedPlayerConfig.AuthMode.FLOODGATE, loaded.authMode());
        assertTrue(loaded.isProviderEnabled("floodgate"));
    }

    private static FloodgateIdentity validIdentity(UUID uuid) {
        return new FloodgateIdentity(uuid, VALID_XUID, false, null);
    }

    private static FloodgateBridge stubBridge(
            boolean apiPresent,
            boolean apiInitialized,
            boolean pluginEnabled,
            boolean isBedrock,
            FloodgateIdentity identity) {
        return new FloodgateBridge() {
            @Override public boolean isApiClassPresent() { return apiPresent; }
            @Override public boolean isApiInitialized() { return apiInitialized; }
            @Override public boolean isPluginEnabled(Server s) { return pluginEnabled; }
            @Override public boolean isFloodgatePlayer(UUID uuid) { return isBedrock; }
            @Override public FloodgateIdentity getPlayerIdentity(UUID uuid) { return identity; }
        };
    }

    private static Server serverWith(boolean onlineMode, Plugin floodgatePlugin) {
        Server server = mock(Server.class);
        PluginManager pm = mock(PluginManager.class);
        when(server.getOnlineMode()).thenReturn(onlineMode);
        when(server.getPluginManager()).thenReturn(pm);
        when(pm.getPlugin(FloodgateAuthProvider.FLOODGATE_PLUGIN_NAME)).thenReturn(floodgatePlugin);
        return server;
    }

    private static Plugin enabledPlugin() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        return plugin;
    }

    private static Player onlinePlayer(Server server, String name, UUID uuid) {
        Player player = mock(Player.class);
        when(player.isOnline()).thenReturn(true);
        when(player.getServer()).thenReturn(server);
        when(player.getName()).thenReturn(name);
        when(player.getUniqueId()).thenReturn(uuid);
        return player;
    }
}
