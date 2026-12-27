package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticates players on offline-mode servers via OpeNLogin / OpeNLogin-Reborn
 * ({@code OpenLoginBukkit#getLoginManagement()#isAuthenticated(String)}).
 *
 * <p>Supports both {@code com.olympitech.openlogin.*} and {@code com.nickuc.openlogin.*}
 * package trees without bundling OpeNLogin classes. Separate from {@link NLoginAuthProvider}.
 */
public final class OpenLoginAuthProvider implements PlayerAuthProvider {
    public static final String OPENLOGIN_PLUGIN_NAME = "OpeNLogin";

    private final OpenLoginBridge bridge;

    public OpenLoginAuthProvider() {
        this(new ReflectiveOpenLoginBridge());
    }

    OpenLoginAuthProvider(OpenLoginBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
    }

    @Override
    public String getId() {
        return "openlogin";
    }

    @Override
    public AvailabilityReport checkAvailability(Server server) {
        if (server == null) {
            return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "Headless mode");
        }
        if (!isPluginInstalled(server)) {
            return new AvailabilityReport(AvailabilityStatus.NOT_INSTALLED,
                "Plugin '" + OPENLOGIN_PLUGIN_NAME + "' is not installed.");
        }
        if (!bridge.isPluginEnabled(server)) {
            return new AvailabilityReport(AvailabilityStatus.DISABLED,
                "Plugin '" + OPENLOGIN_PLUGIN_NAME + "' is installed but not enabled.");
        }
        if (!bridge.isApiClassPresent(server)) {
            return new AvailabilityReport(AvailabilityStatus.API_UNAVAILABLE,
                "OpeNLogin getLoginManagement().isAuthenticated(String) is unavailable.");
        }
        if (!bridge.isApiAvailable(server)) {
            return new AvailabilityReport(AvailabilityStatus.API_NOT_INITIALIZED,
                "OpeNLogin LoginManagement returned null (not initialized yet).");
        }
        return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "OpeNLogin LoginManagement is ready.");
    }

    @Override
    public void validateStartup(Server server) {
        if (server == null) {
            return;
        }
        AvailabilityReport report = checkAvailability(server);
        if (!report.isAvailable()) {
            throw new IllegalStateException(
                "auth.mode=OPENLOGIN requires OpeNLogin / OpeNLogin-Reborn ["
                    + report.status() + "]: " + report.detail() + " Failing closed.");
        }
    }

    @Override
    public AuthResult verify(Player player) {
        if (player == null || !player.isOnline()) {
            return AuthResult.rejected("Player must be online to link.");
        }
        Server server = player.getServer();
        if (server == null || !bridge.isPluginEnabled(server) || !bridge.isApiAvailable(server)) {
            return AuthResult.unavailable(
                "Account linking is disabled because OpeNLogin is not active.");
        }
        boolean authenticated;
        try {
            authenticated = bridge.isAuthenticated(server, player.getName());
        } catch (RuntimeException failure) {
            return AuthResult.unknown(
                "Unable to verify your OpeNLogin authentication state; failing closed.");
        }
        if (!authenticated) {
            return AuthResult.rejected(
                "You must log in with OpeNLogin (/login) before linking your account.");
        }
        UUID uuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(uuid)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }
        return AuthResult.authenticated(uuid);
    }

    @Override
    public String getProviderName() {
        return "OPENLOGIN (OpeNLogin)";
    }

    public static boolean isPluginInstalled(Server server) {
        if (server == null) {
            return false;
        }
        PluginManager pm = server.getPluginManager();
        return pm != null && pm.getPlugin(OPENLOGIN_PLUGIN_NAME) != null;
    }

    interface OpenLoginBridge {
        default boolean isApiClassPresent(Server server) {
            return isApiAvailable(server);
        }

        boolean isApiAvailable(Server server);

        boolean isPluginEnabled(Server server);

        boolean isAuthenticated(Server server, String playerName);
    }

    private static final class ReflectiveOpenLoginBridge implements OpenLoginBridge {
        @Override
        public boolean isApiClassPresent(Server server) {
            Plugin plugin = getPlugin(server);
            if (plugin == null) {
                return false;
            }
            try {
                Method getLoginManagement = plugin.getClass().getMethod("getLoginManagement");
                getLoginManagement.getReturnType().getMethod("isAuthenticated", String.class);
                return true;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }

        @Override
        public boolean isApiAvailable(Server server) {
            Plugin plugin = getPlugin(server);
            if (plugin == null) {
                return false;
            }
            try {
                Method getLoginManagement = plugin.getClass().getMethod("getLoginManagement");
                Object loginManagement = getLoginManagement.invoke(plugin);
                if (loginManagement == null) {
                    return false;
                }
                loginManagement.getClass().getMethod("isAuthenticated", String.class);
                return true;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }

        @Override
        public boolean isPluginEnabled(Server server) {
            Plugin plugin = getPlugin(server);
            return plugin != null && plugin.isEnabled();
        }

        @Override
        public boolean isAuthenticated(Server server, String playerName) {
            if (playerName == null || playerName.isBlank()) {
                return false;
            }
            Plugin plugin = getPlugin(server);
            if (plugin == null) {
                throw new IllegalStateException("OpeNLogin plugin instance not found");
            }
            try {
                Object loginManagement = plugin.getClass().getMethod("getLoginManagement").invoke(plugin);
                if (loginManagement == null) {
                    throw new IllegalStateException("OpeNLogin LoginManagement is null");
                }
                Method isAuth = loginManagement.getClass().getMethod("isAuthenticated", String.class);
                return Boolean.TRUE.equals(isAuth.invoke(loginManagement, playerName));
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("Failed to invoke OpeNLogin isAuthenticated", e);
            }
        }

        private static Plugin getPlugin(Server server) {
            if (server == null || server.getPluginManager() == null) {
                return null;
            }
            return server.getPluginManager().getPlugin(OPENLOGIN_PLUGIN_NAME);
        }
    }
}
