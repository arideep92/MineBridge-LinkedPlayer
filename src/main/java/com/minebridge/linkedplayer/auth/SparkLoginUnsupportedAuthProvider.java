package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;

/**
 * Fail-closed provider for Spark Login ({@code auth.mode=SPARK_LOGIN}).
 *
 * <p>Inspection of {@code PavitraXD/Spark-Login} shows that it exposes
 * {@code PostJoinAuthManager#isPending(UUID)} and database {@code SessionManager}
 * helpers, but does not expose a public {@code isAuthenticated} API or
 * authentication/logout events across its pre-join and post-join flows. Linking
 * therefore fails closed rather than inferring authentication from the absence
 * of a pending entry.
 */
public final class SparkLoginUnsupportedAuthProvider implements PlayerAuthProvider {
    public static final String SPARK_LOGIN_PLUGIN_NAME = "SparkLogin";

    private static final String ERROR_MESSAGE =
        "auth.mode=SPARK_LOGIN is unsupported because SparkLogin does not expose a reliable "
            + "public authentication-state API across its pre-join and post-join flows. "
            + "Failing closed to protect offline UUIDs.";

    @Override
    public String getId() {
        return "sparklogin";
    }

    @Override
    public AvailabilityReport checkAvailability(Server server) {
        if (server == null || server.getPluginManager() == null
                || server.getPluginManager().getPlugin(SPARK_LOGIN_PLUGIN_NAME) == null) {
            return new AvailabilityReport(AvailabilityStatus.NOT_INSTALLED,
                "Plugin '" + SPARK_LOGIN_PLUGIN_NAME + "' is not installed.");
        }
        return new AvailabilityReport(AvailabilityStatus.UNSUPPORTED, ERROR_MESSAGE);
    }

    @Override
    public void validateStartup(Server server) {
        throw new IllegalStateException(ERROR_MESSAGE);
    }

    @Override
    public AuthResult verify(Player player) {
        return AuthResult.unavailable(ERROR_MESSAGE);
    }

    @Override
    public String getProviderName() {
        return "SPARK_LOGIN (Unsupported)";
    }
}
