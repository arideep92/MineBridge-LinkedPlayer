package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthProvidersTest {
    @Test
    void trustedProxyFailsClosedWhenOnlineModeOrForwardingConfigInvalid() {
        TrustedProxyAuthProvider provider = new TrustedProxyAuthProvider();

        // online-mode=true is rejected for TRUSTED_PROXY
        Server onlineServer = mock(Server.class);
        when(onlineServer.getOnlineMode()).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> provider.validateStartup(onlineServer));

        // Missing spigot/paper config fails closed
        Server noPaperConfigServer = mockProxyServer(false, null);
        assertThrows(IllegalStateException.class,
            () -> provider.validateStartup(noPaperConfigServer));

        // Legacy BungeeCord without Velocity modern forwarding fails closed
        YamlConfiguration bungeeOnly = new YamlConfiguration();
        bungeeOnly.set("proxies.velocity.enabled", false);
        Server bungeeServer = mockProxyServer(false, bungeeOnly);
        assertThrows(IllegalStateException.class, () -> provider.validateStartup(bungeeServer));

        // Velocity enabled with online-mode=false fails closed
        YamlConfiguration velocityOffline = new YamlConfiguration();
        velocityOffline.set("proxies.velocity.enabled", true);
        velocityOffline.set("proxies.velocity.online-mode", false);
        velocityOffline.set("proxies.velocity.secret", "super-secret");
        Server velocityOfflineServer = mockProxyServer(false, velocityOffline);
        assertThrows(IllegalStateException.class,
            () -> provider.validateStartup(velocityOfflineServer));

        // Velocity enabled with blank secret fails closed
        YamlConfiguration velocityNoSecret = new YamlConfiguration();
        velocityNoSecret.set("proxies.velocity.enabled", true);
        velocityNoSecret.set("proxies.velocity.online-mode", true);
        velocityNoSecret.set("proxies.velocity.secret", "   ");
        Server velocityNoSecretServer = mockProxyServer(false, velocityNoSecret);
        assertThrows(IllegalStateException.class,
            () -> provider.validateStartup(velocityNoSecretServer));

        // verify() also fails closed if player has no server or invalid forwarding
        Player playerWithBadServer = mockPlayer(velocityNoSecretServer, UUID.randomUUID(), "Steve", true);
        assertFalse(provider.verify(playerWithBadServer).authenticated());

        Player playerWithNullServer = mockPlayer(null, UUID.randomUUID(), "Steve", true);
        assertFalse(provider.verify(playerWithNullServer).authenticated());
    }

    @Test
    void trustedProxyAcceptsValidVelocityModernForwardingAndRejectsOfflineUuid() {
        TrustedProxyAuthProvider provider = new TrustedProxyAuthProvider();
        YamlConfiguration validVelocity = new YamlConfiguration();
        validVelocity.set("proxies.velocity.enabled", true);
        validVelocity.set("proxies.velocity.online-mode", true);
        validVelocity.set("proxies.velocity.secret", "shared-velocity-secret");
        Server validServer = mockProxyServer(false, validVelocity);

        provider.validateStartup(validServer);

        UUID onlineUuid = UUID.randomUUID();
        Player validPlayer = mockPlayer(validServer, onlineUuid, "Steve", true);
        PlayerAuthProvider.AuthResult ok = provider.verify(validPlayer);
        assertTrue(ok.authenticated());
        assertEquals(onlineUuid, ok.identityUuid());

        UUID offlineUuid = UUID.nameUUIDFromBytes(
            "OfflinePlayer:Steve".getBytes(StandardCharsets.UTF_8));
        Player spoofedOffline = mockPlayer(validServer, offlineUuid, "Steve", true);
        assertFalse(provider.verify(spoofedOffline).authenticated());
    }

    @Test
    void premiumProviderRejectsOfflinePlayerUuid() {
        PremiumAuthProvider provider = new PremiumAuthProvider();
        Server onlineServer = mock(Server.class);
        when(onlineServer.getOnlineMode()).thenReturn(true);

        UUID offlineUuid = UUID.nameUUIDFromBytes(
            "OfflinePlayer:Alex".getBytes(StandardCharsets.UTF_8));
        Player player = mockPlayer(onlineServer, offlineUuid, "Alex", true);
        assertFalse(provider.verify(player).authenticated());
    }

    @Test
    void authMeProviderAuthenticatesLoggedInCrackedPlayerAndRejectsUnauthenticatedOrDisabled() {
        Server offlineServer = mock(Server.class);
        when(offlineServer.getOnlineMode()).thenReturn(false);
        PluginManager pm = mock(PluginManager.class);
        when(offlineServer.getPluginManager()).thenReturn(pm);

        // Missing AuthMe at startup fails closed
        AuthMeAuthProvider.AuthMeBridge missingBridge = new AuthMeAuthProvider.AuthMeBridge() {
            @Override public boolean isApiAvailable() { return false; }
            @Override public boolean isPluginEnabled(Server server) { return false; }
            @Override public boolean isAuthenticated(Player player) { return false; }
        };
        AuthMeAuthProvider missingProvider = new AuthMeAuthProvider(missingBridge);
        assertThrows(IllegalStateException.class, () -> missingProvider.validateStartup(offlineServer));

        // Present & enabled AuthMe
        when(pm.getPlugin(AuthMeAuthProvider.AUTHME_PLUGIN_NAME)).thenReturn(mock(Plugin.class));
        java.util.concurrent.atomic.AtomicBoolean pluginEnabled =
            new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean loggedIn =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        AuthMeAuthProvider.AuthMeBridge bridge = new AuthMeAuthProvider.AuthMeBridge() {
            @Override public boolean isApiAvailable() { return true; }
            @Override public boolean isPluginEnabled(Server server) { return pluginEnabled.get(); }
            @Override public boolean isAuthenticated(Player player) { return loggedIn.get(); }
        };
        AuthMeAuthProvider provider = new AuthMeAuthProvider(bridge);
        provider.validateStartup(offlineServer);

        UUID crackedUuid = UUID.nameUUIDFromBytes(
            "OfflinePlayer:CrackedSteve".getBytes(StandardCharsets.UTF_8));
        Player player = mockPlayer(offlineServer, crackedUuid, "CrackedSteve", true);

        // Unauthenticated player rejected
        assertFalse(provider.verify(player).authenticated());

        // Authenticated player accepted with verified UUID
        loggedIn.set(true);
        PlayerAuthProvider.AuthResult ok = provider.verify(player);
        assertTrue(ok.authenticated());
        assertEquals(crackedUuid, ok.identityUuid());

        // Logout transitions back to rejected
        loggedIn.set(false);
        assertFalse(provider.verify(player).authenticated());

        // Runtime AuthMe disable fails closed even if loggedIn was true
        loggedIn.set(true);
        pluginEnabled.set(false);
        assertFalse(provider.verify(player).authenticated());
    }

    @Test
    void autoProviderSelectsStrongestProviderAndFailsClosedWithoutTrustedProvider() {
        // 1. Online mode -> PREMIUM
        Server onlineServer = mock(Server.class);
        when(onlineServer.getOnlineMode()).thenReturn(true);
        AutoAuthProvider autoOnline = new AutoAuthProvider(true);
        autoOnline.validateStartup(onlineServer);
        assertTrue(autoOnline.isAvailable());
        assertTrue(autoOnline.resolvedProvider() instanceof PremiumAuthProvider);

        // 2. Offline mode with Velocity modern forwarding -> TRUSTED_PROXY
        YamlConfiguration validVelocity = new YamlConfiguration();
        validVelocity.set("proxies.velocity.enabled", true);
        validVelocity.set("proxies.velocity.online-mode", true);
        validVelocity.set("proxies.velocity.secret", "shared-secret");
        Server velocityServer = mockProxyServer(false, validVelocity);
        AutoAuthProvider autoProxy = new AutoAuthProvider(false);
        autoProxy.validateStartup(velocityServer);
        assertTrue(autoProxy.isAvailable());
        assertTrue(autoProxy.resolvedProvider() instanceof TrustedProxyAuthProvider);

        // 3. Offline mode with no forwarding and no AuthMe -> fail closed
        Server bareOffline = mockProxyServer(false, new YamlConfiguration());
        when(bareOffline.getPluginManager()).thenReturn(mock(PluginManager.class));
        AutoAuthProvider autoNone = new AutoAuthProvider(false);
        autoNone.validateStartup(bareOffline);
        assertFalse(autoNone.isAvailable());
        Player p = mockPlayer(bareOffline, UUID.randomUUID(), "Anyone", true);
        assertFalse(autoNone.verify(p).authenticated());

        // 4. Offline mode when requireOnlineMode=true -> fail closed even if Velocity present
        AutoAuthProvider autoStrict = new AutoAuthProvider(true);
        autoStrict.validateStartup(velocityServer);
        assertFalse(autoStrict.isAvailable());
        assertFalse(autoStrict.verify(p).authenticated());
    }

    @SuppressWarnings("removal")
    private static Server mockProxyServer(boolean onlineMode, YamlConfiguration paperConfig) {
        Server server = mock(Server.class);
        Server.Spigot spigot = mock(Server.Spigot.class);
        when(server.getOnlineMode()).thenReturn(onlineMode);
        when(server.spigot()).thenReturn(spigot);
        when(spigot.getPaperConfig()).thenReturn(paperConfig);
        return server;
    }

    private static Player mockPlayer(Server server, UUID uuid, String name, boolean online) {
        Player player = mock(Player.class);
        when(player.getServer()).thenReturn(server);
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.getName()).thenReturn(name);
        when(player.isOnline()).thenReturn(online);
        return player;
    }
}
