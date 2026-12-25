package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;

/**
 * Fail-closed placeholder for Spark Login when {@code auth.mode=SPARK_LOGIN} is
 * configured. Spark Login's public API is not bundled in this MVP, so linking
 * fails closed rather than trusting unauthenticated offline UUIDs.
 */
public final class SparkLoginUnsupportedAuthProvider implements PlayerAuthProvider {
    private static final String ERROR_MESSAGE =
        "auth.mode=SPARK_LOGIN is configured, but Spark Login API integration "
            + "is not available in this MVP build. Failing closed to protect offline UUIDs.";

    @Override
    public void validateStartup(Server server) {
        throw new IllegalStateException(ERROR_MESSAGE);
    }

    @Override
    public AuthResult verify(Player player) {
        return AuthResult.rejected(ERROR_MESSAGE);
    }

    @Override
    public String getProviderName() {
        return "SPARK_LOGIN (Unsupported)";
    }
}
