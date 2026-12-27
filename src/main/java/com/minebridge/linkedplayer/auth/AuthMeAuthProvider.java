package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticates players on cracked/offline-mode servers via AuthMeReloaded
 * ({@code fr.xephi.authme.api.v3.AuthMeApi#isAuthenticated(Player)}).
 *
 * <p>Uses reflection so AuthMeReloaded remains an optional {@code softdepend}
 * without introducing a hard compile or runtime dependency. Always fails closed
 * if AuthMe is missing, disabled at runtime, or reports the player as
 * unauthenticated.
 */
public final class AuthMeAuthProvider implements PlayerAuthProvider {
    public static final String AUTHME_PLUGIN_NAME = "AuthMe";
    static final String AUTHME_API_CLASS = "fr.xephi.authme.api.v3.AuthMeApi";

    private final AuthMeBridge bridge;

    public AuthMeAuthProvider() {
        this(new ReflectiveAuthMeBridge());
    }

    AuthMeAuthProvider(AuthMeBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
    }

    @Override
    public String getId() {
        return "authme";
    }

    @Override
    public AvailabilityReport checkAvailability(Server server) {
        if (server == null) {
            return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "Headless mode");
        }
        if (!isPluginInstalled(server)) {
            return new AvailabilityReport(AvailabilityStatus.NOT_INSTALLED,
                "Plugin '" + AUTHME_PLUGIN_NAME + "' is not installed.");
        }
        if (!bridge.isPluginEnabled(server)) {
            return new AvailabilityReport(AvailabilityStatus.DISABLED,
                "Plugin '" + AUTHME_PLUGIN_NAME + "' is installed but not enabled.");
        }
        if (!bridge.isApiAvailable()) {
            return new AvailabilityReport(AvailabilityStatus.API_UNAVAILABLE,
                "AuthMe API class '" + AUTHME_API_CLASS + "' or required methods are unavailable.");
        }
        if (!bridge.isApiInitialized()) {
            return new AvailabilityReport(AvailabilityStatus.API_NOT_INITIALIZED,
                "AuthMe API getInstance() returned null (not initialized yet).");
        }
        return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "AuthMeReloaded API is ready.");
    }

    @Override
    public void validateStartup(Server server) {
        if (server == null) {
            return;
        }
        AvailabilityReport report = checkAvailability(server);
        if (!report.isAvailable()) {
            throw new IllegalStateException(
                "auth.mode=AUTHME requires AuthMeReloaded (" + AUTHME_API_CLASS + ") ["
                    + report.status() + "]: " + report.detail() + " Failing closed.");
        }
    }

    @Override
    public AuthResult verify(Player player) {
        if (player == null || !player.isOnline()) {
            return AuthResult.rejected("Player must be online to link.");
        }
        Server server = player.getServer();
        if (server == null || !bridge.isPluginEnabled(server) || !bridge.isApiAvailable()) {
            return AuthResult.unavailable(
                "Account linking is disabled because AuthMeReloaded is not active.");
        }
        boolean authenticated;
        try {
            authenticated = bridge.isAuthenticated(player);
        } catch (RuntimeException failure) {
            return AuthResult.unknown(
                "Unable to verify your AuthMe authentication state; failing closed.");
        }
        if (!authenticated) {
            return AuthResult.rejected(
                "You must log in with AuthMe (/login) before linking your account.");
        }
        UUID uuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(uuid)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }
        return AuthResult.authenticated(uuid);
    }

    @Override
    public String getProviderName() {
        return "AUTHME (AuthMeReloaded)";
    }

    public static boolean isPluginInstalled(Server server) {
        if (server == null) {
            return false;
        }
        PluginManager pm = server.getPluginManager();
        return pm != null && pm.getPlugin(AUTHME_PLUGIN_NAME) != null;
    }

    interface AuthMeBridge {
        boolean isApiAvailable();

        default boolean isApiInitialized() {
            return isApiAvailable();
        }

        boolean isPluginEnabled(Server server);

        boolean isAuthenticated(Player player);
    }

    private static final class ReflectiveAuthMeBridge implements AuthMeBridge {
        private volatile Method getInstanceMethod;
        private volatile Method isAuthenticatedMethod;

        @Override
        public boolean isApiAvailable() {
            try {
                resolveMethods();
                return true;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }

        @Override
        public boolean isApiInitialized() {
            try {
                resolveMethods();
                return getInstanceMethod.invoke(null) != null;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }

        @Override
        public boolean isPluginEnabled(Server server) {
            PluginManager pm = server.getPluginManager();
            return pm != null && pm.isPluginEnabled(AUTHME_PLUGIN_NAME);
        }

        @Override
        public boolean isAuthenticated(Player player) {
            try {
                resolveMethods();
                Object api = getInstanceMethod.invoke(null);
                if (api == null) {
                    return false;
                }
                return Boolean.TRUE.equals(isAuthenticatedMethod.invoke(api, player));
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("AuthMe API invocation failed", e);
            }
        }

        private void resolveMethods() throws ReflectiveOperationException {
            if (getInstanceMethod != null && isAuthenticatedMethod != null) {
                return;
            }
            Class<?> apiClass = Class.forName(AUTHME_API_CLASS);
            Method instance = apiClass.getMethod("getInstance");
            Method auth = apiClass.getMethod("isAuthenticated", Player.class);
            this.getInstanceMethod = instance;
            this.isAuthenticatedMethod = auth;
        }
    }
}
