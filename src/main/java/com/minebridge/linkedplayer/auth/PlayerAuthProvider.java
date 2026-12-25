package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.nio.charset.StandardCharsets;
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

    /**
     * Returns whether the player currently has a verified, authenticated identity.
     *
     * @param player the online Bukkit player
     * @return {@code true} only when authenticated by this provider
     */
    default boolean isAuthenticated(Player player) {
        AuthResult result = verify(player);
        return result != null && result.authenticated();
    }

    /**
     * Human-readable provider identifier for startup logs and diagnostics.
     *
     * @return provider name
     */
    default String getProviderName() {
        return getClass().getSimpleName();
    }

    record AuthResult(boolean authenticated, UUID identityUuid, String failureReason) {
        public static AuthResult authenticated(UUID uuid) {
            return new AuthResult(true, uuid, null);
        }

        public static AuthResult rejected(String reason) {
            return new AuthResult(false, null, reason);
        }
    }

    static boolean isZeroUuid(UUID uuid) {
        return uuid == null
            || (uuid.getMostSignificantBits() == 0L && uuid.getLeastSignificantBits() == 0L);
    }

    static boolean isOfflinePlayerUuid(UUID uuid, String playerName) {
        if (uuid == null || playerName == null || playerName.isBlank()) {
            return false;
        }
        UUID offlineUuid = UUID.nameUUIDFromBytes(
            ("OfflinePlayer:" + playerName).getBytes(StandardCharsets.UTF_8));
        return uuid.equals(offlineUuid);
    }
}
