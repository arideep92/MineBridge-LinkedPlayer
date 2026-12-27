package com.minebridge.linkedplayer.auth;

import org.bukkit.Server;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Automatically selects the strongest verified identity provider per player:
 *
 * <ol>
 *   <li>Verified Floodgate Bedrock connections route to {@link FloodgateAuthProvider}
 *       (on both online-mode and offline-mode servers) without counting as an ambiguity
 *       against Java offline authentication plugins.</li>
 *   <li>Non-Floodgate (Java) players use:
 *     <ul>
 *       <li>{@code PREMIUM} when {@code server.getOnlineMode() == true}</li>
 *       <li>Fail closed when offline-mode and {@code security.require-online-mode == true}</li>
 *       <li>{@code TRUSTED_PROXY} when Paper Velocity modern forwarding is configured</li>
 *       <li>The single enabled &amp; initialized external authentication plugin
 *           (or explicit {@code auth.provider})</li>
 *       <li>Fail closed if ambiguous (&gt;1 external provider) or none available</li>
 *     </ul>
 *   </li>
 * </ol>
 */
public final class AutoAuthProvider implements PlayerAuthProvider {
    private static final String NO_TRUSTED_PROVIDER_MESSAGE =
        "Account linking is disabled: this offline-mode server has no trusted "
            + "authentication provider (configure Velocity modern forwarding or install "
            + "a supported authentication plugin such as AuthMeReloaded, nLogin, "
            + "OpeNLogin, LibreLogin, LoginSecurity, or Floodgate for Bedrock players).";

    private final boolean requireOnlineMode;
    private final String preferredProvider;
    private final AuthProviderRegistry registry;
    private final boolean floodgateEnabled;
    private final FloodgateAuthProvider floodgateCandidate;
    private volatile FloodgateAuthProvider activeFloodgate;
    private volatile PlayerAuthProvider resolved;
    private volatile List<String> diagnostics = List.of();

    public AutoAuthProvider() {
        this(false);
    }

    public AutoAuthProvider(boolean requireOnlineMode) {
        this(requireOnlineMode, "AUTO", new AuthProviderRegistry((com.minebridge.linkedplayer.config.LinkedPlayerConfig) null));
    }

    public AutoAuthProvider(
            boolean requireOnlineMode,
            String preferredProvider,
            AuthProviderRegistry registry) {
        this(requireOnlineMode, preferredProvider, registry, true, new FloodgateAuthProvider());
    }

    public AutoAuthProvider(
            boolean requireOnlineMode,
            String preferredProvider,
            AuthProviderRegistry registry,
            boolean floodgateEnabled,
            FloodgateAuthProvider floodgateCandidate) {
        this.requireOnlineMode = requireOnlineMode;
        this.preferredProvider = normalizePreferred(preferredProvider);
        this.registry = Objects.requireNonNull(registry, "registry");
        this.floodgateEnabled = floodgateEnabled;
        this.floodgateCandidate = Objects.requireNonNull(floodgateCandidate, "floodgateCandidate");
    }

    @Override
    public String getId() {
        PlayerAuthProvider delegate = resolved;
        return delegate != null ? delegate.getId() : "auto";
    }

    @Override
    public void validateStartup(Server server) {
        List<String> diagList = new ArrayList<>();
        if (server == null) {
            activeFloodgate = null;
            resolved = new PremiumAuthProvider();
            diagnostics = List.of("headless: selected PREMIUM");
            return;
        }

        // Check Floodgate independently so Java and Bedrock coexist cleanly.
        if (!floodgateEnabled) {
            activeFloodgate = null;
            diagList.add("floodgate: disabled in config (auth.providers.floodgate.enabled=false)");
        } else {
            AvailabilityReport fgReport = floodgateCandidate.checkAvailability(server);
            if (fgReport.isAvailable()) {
                activeFloodgate = floodgateCandidate;
                diagList.add("floodgate: AVAILABLE (Floodgate (Minecraft Bedrock))");
            } else {
                activeFloodgate = null;
                diagList.add("floodgate: " + fgReport.status() + " (" + fgReport.detail() + ")");
            }
        }

        if (server.getOnlineMode()) {
            PremiumAuthProvider premium = new PremiumAuthProvider();
            premium.validateStartup(server);
            resolved = premium;
            diagList.add("java: online-mode=true -> selected PREMIUM");
            diagnostics = List.copyOf(diagList);
            return;
        }
        if (requireOnlineMode) {
            String msg = "Account linking is disabled: server is in offline-mode while "
                + "security.require-online-mode=true.";
            resolved = new UnavailableOfflineProvider(msg);
            diagList.add("java: " + msg);
            diagnostics = List.copyOf(diagList);
            return;
        }
        if (TrustedProxyAuthProvider.isTrustedVelocityForwarding(server)) {
            TrustedProxyAuthProvider proxy = new TrustedProxyAuthProvider();
            proxy.validateStartup(server);
            resolved = proxy;
            diagList.add("java: Velocity modern forwarding active -> selected TRUSTED_PROXY");
            diagnostics = List.copyOf(diagList);
            return;
        }

        AuthProviderRegistry.DetectionOutcome detection = registry.detectAvailable(server);
        diagList.addAll(detection.diagnostics());
        diagnostics = List.copyOf(diagList);
        List<PlayerAuthProvider> available = detection.availableProviders();

        if (!"auto".equals(preferredProvider)) {
            for (PlayerAuthProvider candidate : available) {
                if (candidate.getId().equals(preferredProvider)) {
                    resolved = candidate;
                    return;
                }
            }
            resolved = new UnavailableOfflineProvider(
                "Account linking is disabled: auth.provider='" + preferredProvider
                    + "' was requested, but it is not installed, enabled, or ready.");
            return;
        }

        if (available.size() == 1) {
            resolved = available.get(0);
            return;
        }
        if (available.size() > 1) {
            String names = available.stream()
                .map(PlayerAuthProvider::getProviderName)
                .collect(Collectors.joining(", "));
            resolved = new UnavailableOfflineProvider(
                "Account linking is disabled: multiple authentication providers detected ("
                    + names + "). Set auth.mode or auth.provider explicitly to disambiguate.");
            return;
        }
        resolved = new UnavailableOfflineProvider(NO_TRUSTED_PROVIDER_MESSAGE);
    }

    @Override
    public AuthResult verify(Player player) {
        FloodgateAuthProvider fg = activeFloodgate;
        if (fg != null && player != null && fg.isRecognizedFloodgatePlayer(player)) {
            return fg.verify(player);
        }
        // Defense-in-depth: if auth.providers.floodgate.enabled=false while Floodgate is
        // still installed/active, never let a Bedrock connection fall through to PREMIUM
        // or another Java provider.
        if (!floodgateEnabled && player != null && floodgateCandidate.isRecognizedFloodgatePlayer(player)) {
            return AuthResult.unavailable(
                "Account linking is disabled for Floodgate Bedrock players (auth.providers.floodgate.enabled=false).");
        }
        PlayerAuthProvider delegate = resolved;
        if (delegate == null) {
            return AuthResult.unavailable(NO_TRUSTED_PROVIDER_MESSAGE);
        }
        return delegate.verify(player);
    }

    public boolean isAvailable() {
        PlayerAuthProvider delegate = resolved;
        return activeFloodgate != null
            || (delegate != null && !(delegate instanceof UnavailableOfflineProvider));
    }

    public PlayerAuthProvider resolvedProvider() {
        return resolved;
    }

    public FloodgateAuthProvider activeFloodgateProvider() {
        return activeFloodgate;
    }

    public List<String> diagnostics() {
        return diagnostics;
    }

    @Override
    public String getProviderName() {
        PlayerAuthProvider delegate = resolved;
        String base = delegate == null ? "AUTO (Unresolved)" : "AUTO -> " + delegate.getProviderName();
        return activeFloodgate != null ? base + " + " + activeFloodgate.getProviderName() : base;
    }

    private static String normalizePreferred(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("liblogin".equals(normalized)) {
            return "librelogin";
        }
        if ("spark_login".equals(normalized)) {
            return "sparklogin";
        }
        if ("bedrock".equals(normalized)) {
            return "floodgate";
        }
        return normalized;
    }

    private static final class UnavailableOfflineProvider implements PlayerAuthProvider {
        private final String message;

        private UnavailableOfflineProvider(String message) {
            this.message = message;
        }

        @Override
        public AuthResult verify(Player player) {
            return AuthResult.unavailable(message);
        }

        @Override
        public String getProviderName() {
            return "NONE (Offline-Mode Linking Disabled)";
        }
    }
}
