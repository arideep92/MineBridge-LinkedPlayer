package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Authenticates players on online-mode (Mojang-authenticated) servers.
 */
public final class PremiumAuthProvider implements PlayerAuthProvider {
    @Override
    public void validateStartup(Server server) {
        if (server != null && !server.getOnlineMode()) {
            throw new IllegalStateException(
                "auth.mode=PREMIUM requires server online-mode=true. "
                    + "Enable online-mode=true, or configure auth.mode=TRUSTED_PROXY "
                    + "only behind authenticated proxy forwarding and network isolation.");
        }
    }

    @Override
    public AuthResult verify(Player player) {
        if (player == null || !player.isOnline()) {
            return AuthResult.rejected("Player must be online to link.");
        }
        Server server = player.getServer();
        if (server != null && !server.getOnlineMode()) {
            return AuthResult.rejected(
                "Account linking is disabled because the server is not in online-mode.");
        }
        UUID uuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(uuid)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }
        if (PlayerAuthProvider.isOfflinePlayerUuid(uuid, player.getName())) {
            return AuthResult.rejected(
                "Offline-mode UUIDs cannot be linked. Ensure online-mode=true is active.");
        }
        return AuthResult.authenticated(uuid);
    }

    @Override
    public String getProviderName() {
        return "PREMIUM (Online-Mode)";
    }
}
