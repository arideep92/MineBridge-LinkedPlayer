package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.util.Objects;

/**
 * Automatically selects the strongest verified identity provider for the current
 * server environment, failing closed when an offline-mode server has neither
 * Velocity modern forwarding nor AuthMeReloaded.
 */
public final class AutoAuthProvider implements PlayerAuthProvider {
    private static final String NO_TRUSTED_PROVIDER_MESSAGE =
        "Account linking is disabled: this offline-mode server has no trusted "
            + "authentication provider (configure Velocity modern forwarding or install "
            + "AuthMeReloaded).";

    private final boolean requireOnlineMode;
    private volatile PlayerAuthProvider resolved;

    public AutoAuthProvider() {
        this(false);
    }

    public AutoAuthProvider(boolean requireOnlineMode) {
        this.requireOnlineMode = requireOnlineMode;
    }

    @Override
    public void validateStartup(Server server) {
        if (server == null) {
            resolved = new PremiumAuthProvider();
            return;
        }
        if (server.getOnlineMode()) {
            PremiumAuthProvider premium = new PremiumAuthProvider();
            premium.validateStartup(server);
            resolved = premium;
            return;
        }
        if (requireOnlineMode) {
            resolved = new UnavailableOfflineProvider(
                "Account linking is disabled: server is in offline-mode while "
                    + "security.require-online-mode=true.");
            return;
        }
        if (TrustedProxyAuthProvider.isTrustedVelocityForwarding(server)) {
            TrustedProxyAuthProvider proxy = new TrustedProxyAuthProvider();
            proxy.validateStartup(server);
            resolved = proxy;
            return;
        }
        if (AuthMeAuthProvider.isPluginInstalled(server)) {
            AuthMeAuthProvider authMe = new AuthMeAuthProvider();
            try {
                authMe.validateStartup(server);
                resolved = authMe;
                return;
            } catch (IllegalStateException unavailable) {
                // Fall through to fail-closed unavailable provider.
            }
        }
        resolved = new UnavailableOfflineProvider(NO_TRUSTED_PROVIDER_MESSAGE);
    }

    @Override
    public AuthResult verify(Player player) {
        PlayerAuthProvider delegate = resolved;
        if (delegate == null) {
            return AuthResult.rejected(NO_TRUSTED_PROVIDER_MESSAGE);
        }
        return delegate.verify(player);
    }

    public boolean isAvailable() {
        PlayerAuthProvider delegate = resolved;
        return delegate != null && !(delegate instanceof UnavailableOfflineProvider);
    }

    public PlayerAuthProvider resolvedProvider() {
        return resolved;
    }

    @Override
    public String getProviderName() {
        PlayerAuthProvider delegate = resolved;
        return delegate == null ? "AUTO (Unresolved)" : "AUTO -> " + delegate.getProviderName();
    }

    private static final class UnavailableOfflineProvider implements PlayerAuthProvider {
        private final String message;

        private UnavailableOfflineProvider(String message) {
            this.message = message;
        }

        @Override
        public AuthResult verify(Player player) {
            return AuthResult.rejected(message);
        }

        @Override
        public String getProviderName() {
            return "NONE (Offline-Mode Linking Disabled)";
        }
    }
}
