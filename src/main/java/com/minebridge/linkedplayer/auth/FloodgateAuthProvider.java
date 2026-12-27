package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticates Minecraft Bedrock players via the official Floodgate API
 * ({@code org.geysermc.floodgate.api.FloodgateApi}).
 *
 * <p>Uses pure reflection so Floodgate remains an optional {@code softdepend}
 * with zero bundled Floodgate or Geyser classes. Always fails closed when
 * Floodgate is absent, disabled, uninitialized, or returns inconsistent identity
 * data. Never logs raw XUID values.
 */
public final class FloodgateAuthProvider implements PlayerAuthProvider {
    public static final String FLOODGATE_PLUGIN_NAME = "floodgate";
    static final String FLOODGATE_API_CLASS = "org.geysermc.floodgate.api.FloodgateApi";

    private final FloodgateBridge bridge;

    public FloodgateAuthProvider() {
        this(new ReflectiveFloodgateBridge());
    }

    FloodgateAuthProvider(FloodgateBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
    }

    @Override
    public String getId() {
        return "floodgate";
    }

    @Override
    public String getProviderName() {
        return "Floodgate (Minecraft Bedrock)";
    }

    @Override
    public AvailabilityReport checkAvailability(Server server) {
        if (server == null) {
            return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "Headless mode");
        }
        if (!isPluginInstalled(server)) {
            return new AvailabilityReport(AvailabilityStatus.NOT_INSTALLED,
                "Plugin '" + FLOODGATE_PLUGIN_NAME + "' is not installed.");
        }
        if (!bridge.isPluginEnabled(server)) {
            return new AvailabilityReport(AvailabilityStatus.DISABLED,
                "Plugin '" + FLOODGATE_PLUGIN_NAME + "' is installed but not enabled.");
        }
        if (!bridge.isApiClassPresent(server)) {
            return new AvailabilityReport(AvailabilityStatus.API_UNAVAILABLE,
                "Floodgate API class '" + FLOODGATE_API_CLASS + "' or required methods are unavailable.");
        }
        if (!bridge.isApiInitialized(server)) {
            return new AvailabilityReport(AvailabilityStatus.API_NOT_INITIALIZED,
                "FloodgateApi.getInstance() returned null (not initialized yet or proxy data unavailable).");
        }
        return new AvailabilityReport(AvailabilityStatus.AVAILABLE, "Floodgate API is ready.");
    }

    @Override
    public void validateStartup(Server server) {
        if (server == null) {
            return;
        }
        AvailabilityReport report = checkAvailability(server);
        if (!report.isAvailable()) {
            throw new IllegalStateException(
                "auth.mode=FLOODGATE requires Floodgate (" + FLOODGATE_API_CLASS + ") ["
                    + report.status() + "]: " + report.detail() + " Failing closed.");
        }
    }

    /**
     * Returns {@code true} only when Floodgate is active, initialized, and
     * explicitly recognizes {@code player.getUniqueId()} as a Floodgate player.
     * Never guesses from username prefix or UUID format.
     */
    public boolean isRecognizedFloodgatePlayer(Player player) {
        if (player == null || !player.isOnline()) {
            return false;
        }
        Server server = player.getServer();
        if (server == null || !checkAvailability(server).isAvailable()) {
            return false;
        }
        UUID uuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(uuid)) {
            return false;
        }
        try {
            return bridge.isFloodgatePlayer(uuid);
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    @Override
    public AuthResult verify(Player player) {
        if (player == null || !player.isOnline()) {
            return AuthResult.rejected("Player must be online to link.");
        }
        Server server = player.getServer();
        AvailabilityReport availability = checkAvailability(server);
        if (availability.status() == AvailabilityStatus.NOT_INSTALLED
                || availability.status() == AvailabilityStatus.DISABLED
                || availability.status() == AvailabilityStatus.API_UNAVAILABLE) {
            return AuthResult.unavailable(
                "Floodgate Bedrock authentication is unavailable: " + availability.detail());
        }
        if (availability.status() == AvailabilityStatus.API_NOT_INITIALIZED) {
            return AuthResult.unknown(
                "Floodgate API is not initialized yet; please try again shortly.");
        }

        UUID bukkitUuid = player.getUniqueId();
        if (PlayerAuthProvider.isZeroUuid(bukkitUuid)) {
            return AuthResult.rejected("Unable to verify your Minecraft account UUID.");
        }

        boolean isBedrock;
        try {
            isBedrock = bridge.isFloodgatePlayer(bukkitUuid);
        } catch (RuntimeException | LinkageError failure) {
            return AuthResult.unknown(
                "Unable to verify your Floodgate connection state; failing closed.");
        }
        if (!isBedrock) {
            return AuthResult.rejected(
                "This connection is not authenticated through Floodgate.");
        }

        FloodgateIdentity identity;
        try {
            identity = bridge.getPlayerIdentity(bukkitUuid);
        } catch (RuntimeException | LinkageError failure) {
            return AuthResult.unknown(
                "Unable to read Floodgate player identity; failing closed.");
        }
        if (identity == null) {
            return AuthResult.rejected(
                "Floodgate returned no verified player session for this connection.");
        }
        UUID correctUuid = identity.correctUniqueId();
        if (PlayerAuthProvider.isZeroUuid(correctUuid) || !correctUuid.equals(bukkitUuid)) {
            return AuthResult.rejected(
                "Floodgate verified UUID does not match your server player UUID.");
        }
        if (identity.xuid() == null || identity.xuid().isBlank()) {
            return AuthResult.rejected(
                "Floodgate did not provide a valid Bedrock identity (XUID).");
        }
        if (identity.linked()) {
            UUID linkedJavaUuid = identity.linkedJavaUniqueId();
            if (PlayerAuthProvider.isZeroUuid(linkedJavaUuid) || !linkedJavaUuid.equals(correctUuid)) {
                return AuthResult.rejected(
                    "Floodgate linked Java account UUID does not match your server UUID.");
            }
        }
        return AuthResult.authenticated(correctUuid);
    }

    public static boolean isPluginInstalled(Server server) {
        if (server == null) {
            return false;
        }
        PluginManager pm = server.getPluginManager();
        return pm != null && pm.getPlugin(FLOODGATE_PLUGIN_NAME) != null;
    }

    record FloodgateIdentity(
        UUID correctUniqueId,
        String xuid,
        boolean linked,
        UUID linkedJavaUniqueId
    ) {
    }

    interface FloodgateBridge {
        boolean isApiClassPresent();

        default boolean isApiClassPresent(Server server) {
            return isApiClassPresent();
        }

        boolean isApiInitialized();

        default boolean isApiInitialized(Server server) {
            return isApiInitialized();
        }

        boolean isPluginEnabled(Server server);

        boolean isFloodgatePlayer(UUID uuid);

        FloodgateIdentity getPlayerIdentity(UUID uuid);
    }

    static final class ReflectiveFloodgateBridge implements FloodgateBridge {
        private volatile ClassLoader lastClassLoader;
        private volatile Method getInstanceMethod;
        private volatile Method isFloodgatePlayerMethod;
        private volatile Method getPlayerMethod;
        private volatile Method getCorrectUniqueIdMethod;
        private volatile Method getXuidMethod;
        private volatile Method isLinkedMethod;
        private volatile Method getLinkedPlayerMethod;

        @Override
        public boolean isApiClassPresent() {
            return isApiClassPresent(null);
        }

        @Override
        public boolean isApiClassPresent(Server server) {
            try {
                resolveMethods(resolveClassLoader(server));
                return true;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }

        @Override
        public boolean isApiInitialized() {
            return isApiInitialized(null);
        }

        @Override
        public boolean isApiInitialized(Server server) {
            try {
                resolveMethods(resolveClassLoader(server));
                return getInstanceMethod.invoke(null) != null;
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
            Plugin plugin = pm.getPlugin(FLOODGATE_PLUGIN_NAME);
            return plugin != null && plugin.isEnabled();
        }

        @Override
        public boolean isFloodgatePlayer(UUID uuid) {
            try {
                resolveMethods(lastClassLoader);
                Object api = getInstanceMethod.invoke(null);
                if (api == null) {
                    throw new IllegalStateException("FloodgateApi.getInstance() is null");
                }
                return Boolean.TRUE.equals(isFloodgatePlayerMethod.invoke(api, uuid));
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("Failed to invoke FloodgateApi.isFloodgatePlayer", e);
            }
        }

        @Override
        public FloodgateIdentity getPlayerIdentity(UUID uuid) {
            try {
                resolveMethods(lastClassLoader);
                Object api = getInstanceMethod.invoke(null);
                if (api == null) {
                    throw new IllegalStateException("FloodgateApi.getInstance() is null");
                }
                Object fgPlayer = getPlayerMethod.invoke(api, uuid);
                if (fgPlayer == null) {
                    return null;
                }
                UUID correctUuid = (UUID) getCorrectUniqueIdMethod.invoke(fgPlayer);
                String xuid = (String) getXuidMethod.invoke(fgPlayer);
                boolean linked = Boolean.TRUE.equals(isLinkedMethod.invoke(fgPlayer));
                UUID linkedJavaUuid = null;
                if (linked) {
                    Object linkedPlayer = getLinkedPlayerMethod.invoke(fgPlayer);
                    if (linkedPlayer != null) {
                        Method getJavaUniqueId = linkedPlayer.getClass().getMethod("getJavaUniqueId");
                        linkedJavaUuid = (UUID) getJavaUniqueId.invoke(linkedPlayer);
                    }
                }
                return new FloodgateIdentity(correctUuid, xuid, linked, linkedJavaUuid);
            } catch (ReflectiveOperationException | LinkageError e) {
                throw new IllegalStateException("Failed to read FloodgatePlayer identity", e);
            }
        }

        private static ClassLoader resolveClassLoader(Server server) {
            if (server != null && server.getPluginManager() != null) {
                Plugin plugin = server.getPluginManager().getPlugin(FLOODGATE_PLUGIN_NAME);
                if (plugin != null && plugin.getClass().getClassLoader() != null) {
                    return plugin.getClass().getClassLoader();
                }
            }
            return FloodgateAuthProvider.class.getClassLoader();
        }

        private void resolveMethods(ClassLoader loader) throws ReflectiveOperationException {
            ClassLoader effective = loader != null ? loader : FloodgateAuthProvider.class.getClassLoader();
            if (getInstanceMethod != null && getPlayerMethod != null && getCorrectUniqueIdMethod != null
                    && lastClassLoader == effective) {
                return;
            }
            Class<?> apiClass = Class.forName(FLOODGATE_API_CLASS, true, effective);
            Class<?> playerClass = Class.forName("org.geysermc.floodgate.api.player.FloodgatePlayer", true, effective);
            Method getInstance = apiClass.getMethod("getInstance");
            Method isFgPlayer = apiClass.getMethod("isFloodgatePlayer", UUID.class);
            Method getPlayer = apiClass.getMethod("getPlayer", UUID.class);
            Method getCorrectUuid = playerClass.getMethod("getCorrectUniqueId");
            Method getXuid = playerClass.getMethod("getXuid");
            Method isLinked = playerClass.getMethod("isLinked");
            Method getLinkedPlayer = playerClass.getMethod("getLinkedPlayer");
            this.lastClassLoader = effective;
            this.getInstanceMethod = getInstance;
            this.isFloodgatePlayerMethod = isFgPlayer;
            this.getPlayerMethod = getPlayer;
            this.getCorrectUniqueIdMethod = getCorrectUuid;
            this.getXuidMethod = getXuid;
            this.isLinkedMethod = isLinked;
            this.getLinkedPlayerMethod = getLinkedPlayer;
        }
    }
}
