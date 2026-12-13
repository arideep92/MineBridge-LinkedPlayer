package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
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
