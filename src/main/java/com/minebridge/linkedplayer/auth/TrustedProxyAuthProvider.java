package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Trusts the player UUID provided by Velocity modern forwarding when
 * {@code security.require-online-mode=false} and
 * {@code auth.mode=TRUSTED_PROXY} are explicitly configured.
 *
 * <p>Verifies via Paper's {@link Server.Spigot#getPaperConfig()} that
 * {@code proxies.velocity.enabled=true}, {@code proxies.velocity.online-mode=true},
 * and a non-blank {@code proxies.velocity.secret} are configured, and that
 * the server itself is in {@code online-mode=false}. Legacy BungeeCord
 * forwarding is rejected because it lacks cryptographic forwarding
 * authentication. Backend network isolation (firewall/private network) is
 * still required and cannot be independently verified by this plugin.
 */
public final class TrustedProxyAuthProvider implements PlayerAuthProvider {
    @Override
    public void validateStartup(Server server) {
        if (server == null) {
            return;
        }
        String failure = checkForwardingTrust(server);
        if (failure != null) {
            throw new IllegalStateException(failure);
        }
    }

    @Override
    public AuthResult verify(Player player) {
        if (player == null || !player.isOnline()) {
            return AuthResult.rejected("Player must be online to link.");
        }
        Server server = player.getServer();
        if (server == null) {
            return AuthResult.rejected(
                "Unable to verify proxy forwarding configuration; failing closed.");
        }
        String failure = checkForwardingTrust(server);
        if (failure != null) {
            return AuthResult.rejected(
                "Account linking is disabled because trusted proxy forwarding is not verified.");
        }
        UUID uuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(uuid)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }
        if (PlayerAuthProvider.isOfflinePlayerUuid(uuid, player.getName())) {
            return AuthResult.rejected(
                "Offline-mode UUIDs cannot be linked. Ensure Velocity modern forwarding "
                    + "is configured with online-mode=true.");
        }
        return AuthResult.authenticated(uuid);
    }

    @Override
    public String getProviderName() {
        return "TRUSTED_PROXY (Velocity Modern Forwarding)";
    }

    public static boolean isTrustedVelocityForwarding(Server server) {
        return server != null && checkForwardingTrust(server) == null;
    }

    // Paper 1.21.4 API exposes paper-global.yml via Server.spigot().getPaperConfig().
    @SuppressWarnings("removal")
    private static String checkForwardingTrust(Server server) {
        if (server.getOnlineMode()) {
            return "auth.mode=TRUSTED_PROXY is for backend servers with server online-mode=false "
                + "behind Velocity modern forwarding. For standalone online-mode=true servers, "
                + "use auth.mode=PREMIUM.";
        }
        Server.Spigot spigot = server.spigot();
        if (spigot == null) {
            return "Unable to inspect Paper proxy forwarding configuration "
                + "(Server.spigot() unavailable). Failing closed.";
        }
        YamlConfiguration paperConfig = spigot.getPaperConfig();
        if (paperConfig == null) {
            return "Unable to inspect Paper global configuration (paper-global.yml). "
                + "Failing closed.";
        }
        boolean velocityEnabled = paperConfig.getBoolean("proxies.velocity.enabled", false);
        boolean velocityOnlineMode = paperConfig.getBoolean("proxies.velocity.online-mode", false);
        String velocitySecret = paperConfig.getString("proxies.velocity.secret", "");
        if (!velocityEnabled || !velocityOnlineMode
            || velocitySecret == null || velocitySecret.isBlank()) {
            return "auth.mode=TRUSTED_PROXY requires Paper Velocity modern forwarding "
                + "(proxies.velocity.enabled=true, proxies.velocity.online-mode=true, and a "
                + "non-empty proxies.velocity.secret in paper-global.yml). Legacy BungeeCord "
                + "forwarding is not accepted. Backend network isolation is still required "
                + "and cannot be verified by the plugin.";
        }
        return null;
    }
}
