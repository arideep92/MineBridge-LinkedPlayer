package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Verifies that a Minecraft player has a trusted, authenticated identity
 * before account linking operations are permitted.
 */
public interface PlayerAuthProvider {
    /**
     * Validates provider availability and configuration during plugin startup.
     *
     * @param server the Bukkit server, or {@code null} in headless unit tests
     * @throws IllegalStateException if the provider cannot operate safely
     */
    default void validateStartup(Server server) {
    }

    /**
     * Verifies the player's identity for linking.
     *
     * @param player the online Bukkit player
     * @return authentication verification outcome
     */
    AuthResult verify(Player player);

    record AuthResult(boolean authenticated, UUID identityUuid, String failureReason) {
        public static AuthResult authenticated(UUID uuid) {
            return new AuthResult(true, uuid, null);
        }

        public static AuthResult rejected(String reason) {
            return new AuthResult(false, null, reason);
        }
    }
}
