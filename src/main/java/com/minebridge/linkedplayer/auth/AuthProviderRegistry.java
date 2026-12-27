package com.minebridge.linkedplayer.auth;

import com.minebridge.linkedplayer.config.LinkedPlayerConfig;
import org.bukkit.Server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Registry of supported external authentication plugin adapters and their
 * availability diagnostics.
 */
public final class AuthProviderRegistry {

    public record RegisteredProvider(
        String id,
        String pluginName,
        boolean enabledInConfig,
        Supplier<PlayerAuthProvider> factory
    ) {
        public RegisteredProvider {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(pluginName, "pluginName");
            Objects.requireNonNull(factory, "factory");
        }
    }

    private final Map<String, RegisteredProvider> providers;

    public AuthProviderRegistry(LinkedPlayerConfig config) {
        this(defaultProviders(config));
    }

    AuthProviderRegistry(List<RegisteredProvider> entries) {
        Map<String, RegisteredProvider> map = new LinkedHashMap<>();
        for (RegisteredProvider entry : entries) {
            map.put(entry.id().toLowerCase(Locale.ROOT), entry);
        }
        this.providers = Collections.unmodifiableMap(map);
    }

    private static List<RegisteredProvider> defaultProviders(LinkedPlayerConfig config) {
        return List.of(
            new RegisteredProvider(
                "authme",
                AuthMeAuthProvider.AUTHME_PLUGIN_NAME,
                config == null || config.isProviderEnabled("authme"),
                AuthMeAuthProvider::new
            ),
            new RegisteredProvider(
                "nlogin",
                NLoginAuthProvider.NLOGIN_PLUGIN_NAME,
                config == null || config.isProviderEnabled("nlogin"),
                NLoginAuthProvider::new
            ),
            new RegisteredProvider(
                "openlogin",
                OpenLoginAuthProvider.OPENLOGIN_PLUGIN_NAME,
                config == null || config.isProviderEnabled("openlogin"),
                OpenLoginAuthProvider::new
            ),
            new RegisteredProvider(
                "librelogin",
                LibreLoginAuthProvider.LIBRELOGIN_PLUGIN_NAME,
                config == null || config.isProviderEnabled("librelogin"),
                LibreLoginAuthProvider::new
            ),
            new RegisteredProvider(
                "loginsecurity",
                LoginSecurityAuthProvider.LOGINSECURITY_PLUGIN_NAME,
                config == null || config.isProviderEnabled("loginsecurity"),
                LoginSecurityAuthProvider::new
            )
        );
    }

    public Optional<RegisteredProvider> find(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(providers.get(id.trim().toLowerCase(Locale.ROOT)));
    }

    public List<RegisteredProvider> all() {
        return List.copyOf(providers.values());
    }

    public record DetectionOutcome(
        List<PlayerAuthProvider> availableProviders,
        List<String> diagnostics
    ) {
    }

    public DetectionOutcome detectAvailable(Server server) {
        List<PlayerAuthProvider> available = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        if (server == null || server.getPluginManager() == null) {
            return new DetectionOutcome(List.of(), List.of("Server PluginManager is unavailable."));
        }
        for (RegisteredProvider entry : providers.values()) {
            if (!entry.enabledInConfig()) {
                diagnostics.add(entry.id() + ": disabled in config (auth.providers." + entry.id() + ".enabled=false)");
                continue;
            }
            org.bukkit.plugin.Plugin installedPlugin = server.getPluginManager().getPlugin(entry.pluginName());
            if (installedPlugin == null) {
                diagnostics.add(entry.id() + ": NOT_INSTALLED");
                continue;
            }
            if (!installedPlugin.isEnabled()) {
                diagnostics.add(entry.id() + ": DISABLED (plugin '" + entry.pluginName() + "' is not enabled)");
                continue;
            }
            PlayerAuthProvider provider = entry.factory().get();
            try {
                PlayerAuthProvider.AvailabilityReport report = provider.checkAvailability(server);
                if (report.isAvailable()) {
                    available.add(provider);
                    diagnostics.add(entry.id() + ": AVAILABLE (" + provider.getProviderName() + ")");
                } else {
                    diagnostics.add(entry.id() + ": " + report.status() + " (" + report.detail() + ")");
                }
            } catch (IllegalStateException | LinkageError unavailable) {
                diagnostics.add(entry.id() + ": API_UNAVAILABLE (" + unavailable.getMessage() + ")");
            }
        }
        org.bukkit.plugin.Plugin sparkPlugin =
            server.getPluginManager().getPlugin(SparkLoginUnsupportedAuthProvider.SPARK_LOGIN_PLUGIN_NAME);
        if (sparkPlugin != null) {
            diagnostics.add("sparklogin: UNSUPPORTED (enabled=" + sparkPlugin.isEnabled()
                + "; no public authentication-state API)");
        }
        return new DetectionOutcome(List.copyOf(available), List.copyOf(diagnostics));
    }
}
