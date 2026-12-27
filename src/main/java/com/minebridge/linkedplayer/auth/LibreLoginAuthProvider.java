package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Authenticates players on offline-mode servers via LibreLogin / LibreLoginNext
 * ({@code LibreLoginApi.find()} / {@code AuthorizationProvider#isAuthorized(Player)}).
 *
 * <p>Uses reflection so LibreLogin remains an optional dependency without bundling its classes.
 */
public final class LibreLoginAuthProvider implements PlayerAuthProvider {
    public static final String LIBRELOGIN_PLUGIN_NAME = "LibreLogin";
    static final String LIBRELOGIN_API_CLASS = "xyz.kyngs.librelogin.api.LibreLoginApi";

    private final LibreLoginBridge bridge;

    public LibreLoginAuthProvider() {
        this(new ReflectiveLibreLoginBridge());
    }

    LibreLoginAuthProvider(LibreLoginBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
    }

    @Override
    public String getId() {
        return "librelogin";
    }

    @Override
    public AvailabilityReport checkAvailability(Server server) {
        if (server == null) {
            return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "Headless mode");
        }
        if (!isPluginInstalled(server)) {
            return new AvailabilityReport(AvailabilityStatus.NOT_INSTALLED,
                "Plugin '" + LIBRELOGIN_PLUGIN_NAME + "' is not installed.");
        }
        if (!bridge.isPluginEnabled(server)) {
            return new AvailabilityReport(AvailabilityStatus.DISABLED,
                "Plugin '" + LIBRELOGIN_PLUGIN_NAME + "' is installed but not enabled.");
        }
        if (!bridge.isApiClassPresent()) {
            return new AvailabilityReport(AvailabilityStatus.API_UNAVAILABLE,
                "LibreLogin API class '" + LIBRELOGIN_API_CLASS + "' or required methods are unavailable.");
        }
        if (!bridge.isApiAvailable()) {
            return new AvailabilityReport(AvailabilityStatus.API_NOT_INITIALIZED,
                "LibreLoginApi.find() is empty (not initialized yet).");
        }
        return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "LibreLogin API is ready.");
    }

    @Override
    public void validateStartup(Server server) {
        if (server == null) {
            return;
        }
        AvailabilityReport report = checkAvailability(server);
        if (!report.isAvailable()) {
            throw new IllegalStateException(
                "auth.mode=LIBRELOGIN requires LibreLogin / LibreLoginNext ["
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
                "Account linking is disabled because LibreLogin is not active.");
        }
        boolean authorized;
        try {
            authorized = bridge.isAuthorized(player);
        } catch (RuntimeException failure) {
            return AuthResult.unknown(
                "Unable to verify your LibreLogin authorization state; failing closed.");
        }
        if (!authorized) {
            return AuthResult.rejected(
                "You must complete LibreLogin authentication before linking your account.");
        }
        UUID uuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(uuid)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }
        return AuthResult.authenticated(uuid);
    }

    @Override
    public String getProviderName() {
        return "LIBRELOGIN (LibreLoginNext)";
    }

    public static boolean isPluginInstalled(Server server) {
        if (server == null) {
            return false;
        }
        PluginManager pm = server.getPluginManager();
        return pm != null && pm.getPlugin(LIBRELOGIN_PLUGIN_NAME) != null;
    }

    interface LibreLoginBridge {
        default boolean isApiClassPresent() {
            return isApiAvailable();
        }

        boolean isApiAvailable();

        boolean isPluginEnabled(Server server);

        boolean isAuthorized(Player player);
    }

    private static final class ReflectiveLibreLoginBridge implements LibreLoginBridge {
        private volatile Method findMethod;
        private volatile Method getAuthorizationProviderMethod;
        private volatile Method isAuthorizedMethod;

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
        public boolean isApiAvailable() {
            try {
                resolveMethods();
                Object optional = findMethod.invoke(null);
                return optional instanceof Optional<?> opt && opt.isPresent();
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
            Plugin plugin = pm.getPlugin(LIBRELOGIN_PLUGIN_NAME);
            return plugin != null && plugin.isEnabled();
        }

        @Override
        public boolean isAuthorized(Player player) {
            try {
                resolveMethods();
                Object optional = findMethod.invoke(null);
                if (!(optional instanceof Optional<?> opt) || opt.isEmpty()) {
                    throw new IllegalStateException("LibreLoginApi.find() is empty");
                }
                Object libreLoginPlugin = opt.get();
                Object authProvider = getAuthorizationProviderMethod.invoke(libreLoginPlugin);
                if (authProvider == null) {
                    throw new IllegalStateException("LibreLogin AuthorizationProvider is null");
                }
                return Boolean.TRUE.equals(isAuthorizedMethod.invoke(authProvider, player));
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("Failed to invoke LibreLogin AuthorizationProvider.isAuthorized", e);
            }
        }

        private void resolveMethods() throws ReflectiveOperationException {
            if (findMethod != null && getAuthorizationProviderMethod != null && isAuthorizedMethod != null) {
                return;
            }
            Class<?> apiClass = Class.forName(LIBRELOGIN_API_CLASS);
            Class<?> pluginClass = Class.forName("xyz.kyngs.librelogin.api.LibreLoginPlugin");
            Class<?> authProviderClass = Class.forName("xyz.kyngs.librelogin.api.authorization.AuthorizationProvider");
            Method find = apiClass.getMethod("find");
            Method getAuthProvider = pluginClass.getMethod("getAuthorizationProvider");
            Method isAuth = authProviderClass.getMethod("isAuthorized", Object.class);
            this.findMethod = find;
            this.getAuthorizationProviderMethod = getAuthProvider;
            this.isAuthorizedMethod = isAuth;
        }
    }
}
