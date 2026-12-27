package com.minebridge.linkedplayer.runtime;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.MineBridgeAPI;
import org.bukkit.plugin.Plugin;

/**
 * Enforces the minimum compatible {@code MineBridge-Core} ({@code 1.7.0}) and
 * {@code MineBridge-API} ({@code 1.3.0}) versions required for the deferred
 * post-enable startup barrier and public {@code ExtensionLifecycleService}.
 */
public final class CoreCompatibility {
    public static final String MINIMUM_CORE_VERSION = "1.7.0";
    public static final ApiVersion MINIMUM_API_VERSION = new ApiVersion(1, 3, 0);

    private CoreCompatibility() {
    }

    /**
     * Validates that the running MineBridge Core plugin and API meet minimum
     * compatibility requirements. Throws {@link IllegalStateException} with a
     * clear diagnostic if incompatible; never silently continues.
     */
    public static void requireSupportedCore(Plugin mineBridgePlugin, MineBridgeAPI api) {
        if (mineBridgePlugin != null && mineBridgePlugin.getDescription() != null) {
            String coreVersion = mineBridgePlugin.getDescription().getVersion();
            if (!isVersionAtLeast(coreVersion, MINIMUM_CORE_VERSION)) {
                throw new IllegalStateException(
                    "MineBridge-LinkedPlayer 1.1.0 requires MineBridge-Core >= "
                        + MINIMUM_CORE_VERSION + " (for deferred post-enable startup ordering "
                        + "and public ExtensionLifecycleService), but found Core "
                        + (coreVersion == null ? "<unknown>" : coreVersion)
                        + ". Upgrade MineBridge-Core to " + MINIMUM_CORE_VERSION
                        + "+ and restart the server.");
            }
        }
        if (api != null) {
            ApiVersion apiVersion = api.getApiVersion();
            if (apiVersion == null || apiVersion.compareTo(MINIMUM_API_VERSION) < 0) {
                throw new IllegalStateException(
                    "MineBridge-LinkedPlayer 1.1.0 requires MineBridge-API >= "
                        + formatApiVersion(MINIMUM_API_VERSION) + ", but found API "
                        + (apiVersion == null ? "<unknown>" : formatApiVersion(apiVersion))
                        + ". Upgrade MineBridge-Core to " + MINIMUM_CORE_VERSION
                        + "+ and restart the server.");
            }
            String apiCoreVersion = api.getCoreVersion();
            if (apiCoreVersion != null && !apiCoreVersion.isBlank()
                    && !isVersionAtLeast(apiCoreVersion, MINIMUM_CORE_VERSION)) {
                throw new IllegalStateException(
                    "MineBridge-LinkedPlayer 1.1.0 requires MineBridge-Core >= "
                        + MINIMUM_CORE_VERSION + ", but MineBridgeAPI reported Core "
                        + apiCoreVersion + ". Upgrade MineBridge-Core to "
                        + MINIMUM_CORE_VERSION + "+ and restart the server.");
            }
        }
    }

    private static String formatApiVersion(ApiVersion version) {
        return version.major() + "." + version.minor() + "." + version.patch();
    }

    public static boolean isVersionAtLeast(String actualRaw, String minimumRaw) {
        int[] actual = parseTriplet(actualRaw);
        int[] minimum = parseTriplet(minimumRaw);
        if (actual == null || minimum == null) {
            return false;
        }
        for (int i = 0; i < 3; i++) {
            if (actual[i] != minimum[i]) {
                return actual[i] > minimum[i];
            }
        }
        return true;
    }

    private static int[] parseTriplet(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String core = raw.trim();
        int plusIdx = core.indexOf('+');
        if (plusIdx >= 0) {
            core = core.substring(0, plusIdx);
        }
        int dashIdx = core.indexOf('-');
        if (dashIdx >= 0) {
            core = core.substring(0, dashIdx);
        }
        String[] parts = core.split("\\.");
        if (parts.length < 2 || parts.length > 3) {
            return null;
        }
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            int patch = parts.length == 3 ? Integer.parseInt(parts[2]) : 0;
            if (major < 0 || minor < 0 || patch < 0) {
                return null;
            }
            return new int[]{major, minor, patch};
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}
