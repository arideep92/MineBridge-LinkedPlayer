package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticates players on offline-mode servers via nLogin
 * ({@code com.nickuc.login.api.nLoginAPI#isAvailable()} and {@code #isAuthenticated(String)}).
 *
 * <p>Uses reflection so nLogin remains an optional dependency without bundling nLogin classes.
 * Treats unavailable or unready API states as {@link AuthState#PROVIDER_UNAVAILABLE} /
 * {@link AuthState#UNKNOWN}, never as authenticated.
 */
public final class NLoginAuthProvider implements PlayerAuthProvider {
    public static final String NLOGIN_PLUGIN_NAME = "nLogin";
    static final String NLOGIN_API_CLASS = "com.nickuc.login.api.nLoginAPI";

    private final NLoginBridge bridge;

    public NLoginAuthProvider() {
        this(new ReflectiveNLoginBridge());
    }

    NLoginAuthProvider(NLoginBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
    }

    @Override
    public String getId() {
        return "nlogin";
    }

    @Override
    public AvailabilityReport checkAvailability(Server server) {
        if (server == null) {
            return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "Headless mode");
        }
        if (!isPluginInstalled(server)) {
            return new AvailabilityReport(AvailabilityStatus.NOT_INSTALLED,
                "Plugin '" + NLOGIN_PLUGIN_NAME + "' is not installed.");
        }
        if (!bridge.isPluginEnabled(server)) {
            return new AvailabilityReport(AvailabilityStatus.DISABLED,
                "Plugin '" + NLOGIN_PLUGIN_NAME + "' is installed but not enabled.");
        }
        if (!bridge.isApiClassPresent()) {
            return new AvailabilityReport(AvailabilityStatus.API_UNAVAILABLE,
                "nLogin API class '" + NLOGIN_API_CLASS + "' or required methods are unavailable.");
        }
        if (!safeIsAvailable()) {
            return new AvailabilityReport(AvailabilityStatus.API_NOT_INITIALIZED,
                "nLoginAPI.isAvailable() returned false (API not initialized yet).");
        }
        return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "nLogin API is ready.");
    }

    @Override
    public void validateStartup(Server server) {
        if (server == null) {
            return;
        }
        AvailabilityReport report = checkAvailability(server);
        if (!report.isAvailable()) {
            throw new IllegalStateException(
                "auth.mode=NLOGIN requires nLogin (" + NLOGIN_API_CLASS + ") ["
                    + report.status() + "]: " + report.detail() + " Failing closed.");
        }
    }

    @Override
    public AuthResult verify(Player player) {
        if (player == null || !player.isOnline()) {
            return AuthResult.rejected("Player must be online to link.");
        }
        Server server = player.getServer();
        if (server == null || !bridge.isPluginEnabled(server) || !bridge.isApiClassPresent()) {
            return AuthResult.unavailable(
                "Account linking is disabled because nLogin is not active.");
        }
        boolean apiReady;
        try {
            apiReady = bridge.isApiAvailable();
        } catch (RuntimeException failure) {
            return AuthResult.unknown(
                "Unable to check nLogin API readiness; failing closed.");
        }
        if (!apiReady) {
            return AuthResult.unknown(
                "nLogin API is not ready yet; please try again shortly.");
        }
        boolean authenticated;
        try {
            authenticated = bridge.isAuthenticated(player.getName());
        } catch (RuntimeException failure) {
            return AuthResult.unknown(
                "Unable to verify your nLogin authentication state; failing closed.");
        }
        if (!authenticated) {
            return AuthResult.rejected(
                "You must log in with nLogin (/login) before linking your account.");
        }
        UUID uuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(uuid)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }
        return AuthResult.authenticated(uuid);
    }

    @Override
    public String getProviderName() {
        return "NLOGIN (nLogin)";
    }

    public static boolean isPluginInstalled(Server server) {
        if (server == null) {
            return false;
        }
        PluginManager pm = server.getPluginManager();
        return pm != null && pm.getPlugin(NLOGIN_PLUGIN_NAME) != null;
    }

    public boolean isApiReady() {
        return bridge.isApiClassPresent() && safeIsAvailable();
    }

    private boolean safeIsAvailable() {
        try {
            return bridge.isApiAvailable();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    interface NLoginBridge {
        boolean isApiClassPresent();

        boolean isPluginEnabled(Server server);

        boolean isApiAvailable();

        boolean isAuthenticated(String playerName);
    }

    private static final class ReflectiveNLoginBridge implements NLoginBridge {
        private volatile Method getApiMethod;
        private volatile Method isAvailableMethod;
        private volatile Method isAuthenticatedMethod;

        @Override
        public boolean isApiClassPresent() {
            try {
                resolveMethods();
                return true;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }

        @Override
        public boolean isPluginEnabled(Server server) {
            PluginManager pm = server.getPluginManager();
            if (pm == null) {
                return false;
            }
            Plugin plugin = pm.getPlugin(NLOGIN_PLUGIN_NAME);
            return plugin != null && plugin.isEnabled();
        }

        @Override
        public boolean isApiAvailable() {
            try {
                resolveMethods();
                Object api = getApiMethod.invoke(null);
                if (api == null) {
                    return false;
                }
                return Boolean.TRUE.equals(isAvailableMethod.invoke(api));
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("Failed to query nLoginAPI.isAvailable()", e);
            }
        }

        @Override
        public boolean isAuthenticated(String playerName) {
            if (playerName == null || playerName.isBlank()) {
                return false;
            }
            try {
                resolveMethods();
                Object api = getApiMethod.invoke(null);
                if (api == null) {
                    return false;
                }
                return Boolean.TRUE.equals(isAuthenticatedMethod.invoke(api, playerName));
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("Failed to query nLoginAPI.isAuthenticated(String)", e);
            }
        }

        private void resolveMethods() throws ReflectiveOperationException {
            if (getApiMethod != null && isAvailableMethod != null && isAuthenticatedMethod != null) {
                return;
            }
            Class<?> apiClass = Class.forName(NLOGIN_API_CLASS);
            Method getApi = apiClass.getMethod("getApi");
            Method isAvailable = apiClass.getMethod("isAvailable");
            Method isAuth = apiClass.getMethod("isAuthenticated", String.class);
            this.getApiMethod = getApi;
            this.isAvailableMethod = isAvailable;
            this.isAuthenticatedMethod = isAuth;
        }
    }
}
