package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Authenticates players on offline-mode servers via LoginSecurity
 * ({@code LoginSecurity.getSessionManager().getPlayerSession(player)}).
 *
 * <p>Verifies {@code session.isLoggedIn()} (requiring both {@code AuthMode.AUTHENTICATED}
 * and a registered password, never inferring authentication from registration alone).
 * Also subscribes to {@code AuthModeChangedEvent} to cancel pending linking attempts if
 * the player's session transitions out of {@code AUTHENTICATED}.
 */
public final class LoginSecurityAuthProvider implements PlayerAuthProvider, Listener {
    public static final String LOGINSECURITY_PLUGIN_NAME = "LoginSecurity";
    static final String LOGINSECURITY_MAIN_CLASS = "com.lenis0012.bukkit.loginsecurity.LoginSecurity";
    static final String AUTH_MODE_CHANGED_EVENT =
        "com.lenis0012.bukkit.loginsecurity.events.AuthModeChangedEvent";

    private final LoginSecurityBridge bridge;
    private volatile Listener registeredListener;

    public LoginSecurityAuthProvider() {
        this(new ReflectiveLoginSecurityBridge());
    }

    LoginSecurityAuthProvider(LoginSecurityBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
    }

    @Override
    public String getId() {
        return "loginsecurity";
    }

    @Override
    public AvailabilityReport checkAvailability(Server server) {
        if (server == null) {
            return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "Headless mode");
        }
        if (!isPluginInstalled(server)) {
            return new AvailabilityReport(AvailabilityStatus.NOT_INSTALLED,
                "Plugin '" + LOGINSECURITY_PLUGIN_NAME + "' is not installed.");
        }
        if (!bridge.isPluginEnabled(server)) {
            return new AvailabilityReport(AvailabilityStatus.DISABLED,
                "Plugin '" + LOGINSECURITY_PLUGIN_NAME + "' is installed but not enabled.");
        }
        if (!bridge.isApiAvailable()) {
            return new AvailabilityReport(AvailabilityStatus.API_UNAVAILABLE,
                "LoginSecurity API class '" + LOGINSECURITY_MAIN_CLASS + "' or required methods are unavailable.");
        }
        if (!bridge.isApiInitialized()) {
            return new AvailabilityReport(AvailabilityStatus.API_NOT_INITIALIZED,
                "LoginSecurity.getSessionManager() returned null (not initialized yet).");
        }
        return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "LoginSecurity SessionManager is ready.");
    }

    @Override
    public void validateStartup(Server server) {
        if (server == null) {
            return;
        }
        AvailabilityReport report = checkAvailability(server);
        if (!report.isAvailable()) {
            throw new IllegalStateException(
                "auth.mode=LOGINSECURITY requires LoginSecurity ["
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
                "Account linking is disabled because LoginSecurity is not active.");
        }
        boolean loggedIn;
        try {
            loggedIn = bridge.isLoggedIn(player);
        } catch (RuntimeException failure) {
            return AuthResult.unknown(
                "Unable to verify your LoginSecurity session state; failing closed.");
        }
        if (!loggedIn) {
            return AuthResult.rejected(
                "You must log in with LoginSecurity (/login) before linking your account.");
        }
        UUID uuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(uuid)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }
        return AuthResult.authenticated(uuid);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void registerListeners(JavaPlugin plugin, Consumer<UUID> onSessionInvalidated) {
        if (plugin == null || onSessionInvalidated == null) {
            return;
        }
        PluginManager pm = plugin.getServer().getPluginManager();
        if (pm == null) {
            return;
        }
        try {
            Class<?> rawEvent = Class.forName(AUTH_MODE_CHANGED_EVENT);
            if (!Event.class.isAssignableFrom(rawEvent)) {
                return;
            }
            Class<? extends Event> eventClass = (Class<? extends Event>) rawEvent;
            Method getSession = eventClass.getMethod("getSession");
            Method getCurrentMode = eventClass.getMethod("getCurrentMode");
            Listener listener = new Listener() {};
            pm.registerEvent(
                eventClass,
                listener,
                EventPriority.MONITOR,
                (l, event) -> {
                    if (!eventClass.isInstance(event)) {
                        return;
                    }
                    try {
                        Object newMode = getCurrentMode.invoke(event);
                        if (newMode != null && "AUTHENTICATED".equals(newMode.toString())) {
                            return;
                        }
                        Object session = getSession.invoke(event);
                        if (session == null) {
                            return;
                        }
                        Object playerObj = session.getClass().getMethod("getPlayer").invoke(session);
                        if (playerObj instanceof Player player && player.getUniqueId() != null) {
                            onSessionInvalidated.accept(player.getUniqueId());
                        } else {
                            Object profile = session.getClass().getMethod("getProfile").invoke(session);
                            if (profile != null) {
                                Object rawUuid = profile.getClass().getMethod("getUniqueUserId").invoke(profile);
                                if (rawUuid instanceof String uuidText && !uuidText.isBlank()) {
                                    onSessionInvalidated.accept(UUID.fromString(uuidText));
                                }
                            }
                        }
                    } catch (ReflectiveOperationException | IllegalArgumentException | LinkageError e) {
                        plugin.getLogger().log(Level.WARNING,
                            "Failed to inspect LoginSecurity AuthModeChangedEvent", e);
                    }
                },
                plugin,
                true);
            this.registeredListener = listener;
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // LoginSecurity not installed; PlayerQuitEvent handles disconnect cleanup.
        }
    }

    @Override
    public void unregisterListeners() {
        Listener listener = this.registeredListener;
        this.registeredListener = null;
        if (listener != null) {
            HandlerList.unregisterAll(listener);
        }
    }

    @Override
    public String getProviderName() {
        return "LOGINSECURITY (LoginSecurity)";
    }

    public static boolean isPluginInstalled(Server server) {
        if (server == null) {
            return false;
        }
        PluginManager pm = server.getPluginManager();
        return pm != null && pm.getPlugin(LOGINSECURITY_PLUGIN_NAME) != null;
    }

    interface LoginSecurityBridge {
        boolean isApiAvailable();

        default boolean isApiInitialized() {
            return isApiAvailable();
        }

        boolean isPluginEnabled(Server server);

        boolean isLoggedIn(Player player);
    }

    private static final class ReflectiveLoginSecurityBridge implements LoginSecurityBridge {
        private volatile Method getSessionManagerMethod;
        private volatile Method getPlayerSessionMethod;
        private volatile Method isLoggedInMethod;
        private volatile Method getAuthModeMethod;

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
                return getSessionManagerMethod.invoke(null) != null;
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
            Plugin plugin = pm.getPlugin(LOGINSECURITY_PLUGIN_NAME);
            return plugin != null && plugin.isEnabled();
        }

        @Override
        public boolean isLoggedIn(Player player) {
            try {
                resolveMethods();
                Object sessionManager = getSessionManagerMethod.invoke(null);
                if (sessionManager == null) {
                    throw new IllegalStateException("LoginSecurity SessionManager is null");
                }
                Object session = getPlayerSessionMethod.invoke(sessionManager, player);
                if (session == null) {
                    return false;
                }
                boolean loggedIn = Boolean.TRUE.equals(isLoggedInMethod.invoke(session));
                Object mode = getAuthModeMethod.invoke(session);
                return loggedIn && mode != null && "AUTHENTICATED".equals(mode.toString());
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("Failed to query LoginSecurity PlayerSession", e);
            }
        }

        private void resolveMethods() throws ReflectiveOperationException {
            if (getSessionManagerMethod != null && getPlayerSessionMethod != null
                    && isLoggedInMethod != null && getAuthModeMethod != null) {
                return;
            }
            Class<?> mainClass = Class.forName(LOGINSECURITY_MAIN_CLASS);
            Class<?> sessionManagerClass = Class.forName("com.lenis0012.bukkit.loginsecurity.session.SessionManager");
            Class<?> sessionClass = Class.forName("com.lenis0012.bukkit.loginsecurity.session.PlayerSession");
            Method getSm = mainClass.getMethod("getSessionManager");
            Method getPs = sessionManagerClass.getMethod("getPlayerSession", Player.class);
            Method isLi = sessionClass.getMethod("isLoggedIn");
            Method getAm = sessionClass.getMethod("getAuthMode");
            this.getSessionManagerMethod = getSm;
            this.getPlayerSessionMethod = getPs;
            this.isLoggedInMethod = isLi;
            this.getAuthModeMethod = getAm;
        }
    }
}
