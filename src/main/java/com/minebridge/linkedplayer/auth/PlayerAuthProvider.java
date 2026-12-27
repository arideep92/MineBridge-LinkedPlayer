package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Verifies that a Minecraft player has a trusted, authenticated identity
 * before account linking operations are permitted.
 */
public interface PlayerAuthProvider {

    enum AuthState {
        AUTHENTICATED,
        NOT_AUTHENTICATED,
        UNKNOWN,
        PROVIDER_UNAVAILABLE
    }

    enum AvailabilityStatus {
        AVAILABLE,
        NOT_INSTALLED,
        DISABLED,
        API_UNAVAILABLE,
        API_NOT_INITIALIZED,
        UNSUPPORTED
    }

    record AvailabilityReport(AvailabilityStatus status, String detail) {
        public boolean isAvailable() {
            return status == AvailabilityStatus.AVAILABLE;
        }
    }

    /**
     * Checks provider plugin and API readiness without throwing.
     *
     * @param server the Bukkit server, or {@code null} in headless unit tests
     * @return precise availability status and diagnostic detail
     */
    default AvailabilityReport checkAvailability(Server server) {
        return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "Available");
    }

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
     * @return {@code true} only when {@link AuthState#AUTHENTICATED}
     */
    default boolean isAuthenticated(Player player) {
        AuthResult result = verify(player);
        return result != null
            && result.state() == AuthState.AUTHENTICATED
            && result.authenticated();
    }

    /**
     * Registers optional provider-specific lifecycle/logout listeners.
     *
     * @param plugin owning plugin
     * @param onSessionInvalidated callback invoked with player UUID on logout/invalidation
     */
    default void registerListeners(JavaPlugin plugin, Consumer<UUID> onSessionInvalidated) {
    }

    /**
     * Unregisters any provider-specific listeners.
     */
    default void unregisterListeners() {
    }

    /**
     * Stable provider key used for configuration and diagnostics.
     *
     * @return lowercase provider key
     */
    default String getId() {
        return getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Human-readable provider identifier for startup logs and diagnostics.
     *
     * @return provider name
     */
    default String getProviderName() {
        return getClass().getSimpleName();
    }

    record AuthResult(
        AuthState state,
        boolean authenticated,
        UUID identityUuid,
        String failureReason
    ) {
        public AuthResult(boolean authenticated, UUID identityUuid, String failureReason) {
            this(
                authenticated ? AuthState.AUTHENTICATED : AuthState.NOT_AUTHENTICATED,
                authenticated,
                identityUuid,
                failureReason
            );
        }

        public static AuthResult authenticated(UUID uuid) {
            return new AuthResult(AuthState.AUTHENTICATED, true, uuid, null);
        }

        public static AuthResult rejected(String reason) {
            return new AuthResult(AuthState.NOT_AUTHENTICATED, false, null, reason);
        }

        public static AuthResult unknown(String reason) {
            return new AuthResult(AuthState.UNKNOWN, false, null, reason);
        }

        public static AuthResult unavailable(String reason) {
            return new AuthResult(AuthState.PROVIDER_UNAVAILABLE, false, null, reason);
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
